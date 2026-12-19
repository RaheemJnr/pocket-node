import Foundation

/// One lock for every flow that writes wallets: creating, importing, adding,
/// restoring, replacing, rebuilding the metadata, settling a pending add,
/// switching away from a broken wallet, and Forgot PIN.
///
/// Those flows all run on the main actor, but each awaits (a key store
/// call, a prompt), and at every await another one could start and change
/// `wallet.json` or the Keychain under it. Holding this lock across the
/// whole flow serialises them, so a restore can never land after an erase it
/// interleaved with, and the pending-add settle never commits an add that is
/// still running.
///
/// Waiters are served in arrival order. The lock is not reentrant: a body
/// must never take it again (it would wait for itself). In debug builds a
/// re-entry from inside a body traps at once instead of hanging.
@MainActor
final class WalletWriteLock {
    /// ``withLock(timeout:_:)`` gave up waiting. The body did not run.
    struct TimedOut: Error, Equatable {}

    private var held = false
    private var waiters: [(id: Int, continuation: CheckedContinuation<Bool, Never>)] = []
    private var nextWaiterID = 0

    #if DEBUG
    /// Set while a body runs, for the re-entry trap.
    @TaskLocal private static var insideBody = false
    #endif

    /// What a re-entry does in a debug build. A trap by default; a test
    /// passes a recorder so it can prove the check fires.
    private let onReentry: @MainActor () -> Void

    init(onReentry: @escaping @MainActor () -> Void = {
        preconditionFailure("WalletWriteLock is not reentrant: a wallet write flow called another one")
    }) {
        self.onReentry = onReentry
    }

    /// True while a body runs or a waiter has been handed the lock.
    var isHeld: Bool { held }

    /// Runs `body` holding the lock, waiting behind whoever holds it.
    func withLock<T>(_ body: @MainActor () async throws -> T) async rethrows -> T {
        trapOnReentry()
        if held {
            _ = await wait(timeout: nil)
        } else {
            held = true
        }
        defer { release() }
        return try await runBody(body)
    }

    /// Runs `body` only if the lock is free right now; nil, with the body not
    /// run, when it is held. For work that may simply happen next time (the
    /// pending-add settle).
    func withLockIfFree<T>(_ body: @MainActor () async throws -> T) async rethrows -> T? {
        trapOnReentry()
        guard !held else { return nil }
        held = true
        defer { release() }
        return try await runBody(body)
    }

    /// Runs `body` holding the lock, waiting at most `timeout` for it.
    /// Throws ``TimedOut`` without running the body when the wait runs out.
    func withLock<T>(timeout: Duration, _ body: @MainActor () async throws -> T) async throws -> T {
        trapOnReentry()
        if held {
            guard await wait(timeout: timeout) else { throw TimedOut() }
        } else {
            held = true
        }
        defer { release() }
        return try await runBody(body)
    }

    // MARK: - Internals

    private func runBody<T>(_ body: @MainActor () async throws -> T) async rethrows -> T {
        #if DEBUG
        return try await Self.$insideBody.withValue(true) { try await body() }
        #else
        return try await body()
        #endif
    }

    private func trapOnReentry() {
        #if DEBUG
        if Self.insideBody {
            onReentry()
        }
        #endif
    }

    /// Parks the caller until the lock is handed to it (true) or the timeout
    /// fires first (false). The lock is handed over in ``release()``, so a
    /// woken waiter already holds it.
    private func wait(timeout: Duration?) async -> Bool {
        let id = nextWaiterID
        nextWaiterID += 1
        var timer: Task<Void, Never>?
        let granted = await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
            waiters.append((id, continuation))
            if let timeout {
                timer = Task { [weak self] in
                    try? await Task.sleep(for: timeout)
                    guard !Task.isCancelled else { return }
                    self?.expire(id)
                }
            }
        }
        timer?.cancel()
        return granted
    }

    /// The timeout for waiter `id` fired: it leaves the queue unserved.
    private func expire(_ id: Int) {
        guard let index = waiters.firstIndex(where: { $0.id == id }) else { return }
        let waiter = waiters.remove(at: index)
        waiter.continuation.resume(returning: false)
    }

    /// Hands the lock to the next waiter, or frees it.
    private func release() {
        if waiters.isEmpty {
            held = false
        } else {
            let next = waiters.removeFirst()
            next.continuation.resume(returning: true)
        }
    }
}
