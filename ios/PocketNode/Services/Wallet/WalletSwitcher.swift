import Foundation

/// What one ``WalletSwitcher/switchActive(to:expectingActive:)`` came to.
enum SwitchOutcome: Equatable {
    /// The target is active now. The caller runs its after-change routine.
    case switched
    /// The target already was the active wallet, or is not listed. Nothing
    /// was written.
    case unchanged
    case busy(BusyReason)
    /// The active wallet is no longer the one the caller saw. Nothing was
    /// written.
    case stale
    /// The target's keys are absent, invalidated or suspended. The caller
    /// opens the restore for that record; nothing was written.
    case needsRestore(String)
    /// The target's key health could not be read, or this build may not
    /// change wallets right now. Nothing was written.
    case refused
}

/// Changes the active wallet, guarded: never silently blocked, never
/// half-done.
///
/// ## The shape
///
/// 1. Outside the lock, prompt-free: the target's key health, and the
///    session refresh the permission check needs.
/// 2. Under ``WalletWriteLock/withLock(timeout:_:)``, waiting at most three
///    seconds so a tap stuck behind another flow's prompt reports busy
///    instead of landing minutes later. The body is fully synchronous: the
///    activity guard, the DAO flag, the permission check, a fresh list read
///    and `setActive` run with no await between them, so the state checked
///    is the state written.
///
/// Nothing here starts sync. The caller runs its after-change routine, which
/// reroutes and lets the gated activation pick the new wallet up.
@MainActor
final class WalletSwitcher {
    private let walletStore: WalletStore
    private let writeLock: WalletWriteLock
    private let activityGuard: WalletActivityGuard
    private let isDaoBusy: @MainActor () -> Bool
    private let health: @MainActor (String) async -> KeyHealth?
    private let refresh: @MainActor () async -> Void
    private let mayChange: @MainActor () -> Bool
    private let now: @MainActor () -> Int64
    private let lockTimeout: Duration

    init(
        walletStore: WalletStore,
        writeLock: WalletWriteLock,
        activityGuard: WalletActivityGuard,
        isDaoBusy: @escaping @MainActor () -> Bool,
        health: @escaping @MainActor (String) async -> KeyHealth?,
        refresh: @escaping @MainActor () async -> Void,
        mayChange: @escaping @MainActor () -> Bool,
        now: @escaping @MainActor () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) },
        lockTimeout: Duration = .seconds(3)
    ) {
        self.walletStore = walletStore
        self.writeLock = writeLock
        self.activityGuard = activityGuard
        self.isDaoBusy = isDaoBusy
        self.health = health
        self.refresh = refresh
        self.mayChange = mayChange
        self.now = now
        self.lockTimeout = lockTimeout
    }

    func switchActive(to target: String, expectingActive: String) async -> SwitchOutcome {
        // Prompt-free awaits first.
        let targetHealth = await health(target)
        switch targetHealth {
        case .none, .some(.unknown):
            return .refused
        case .some(.absent), .some(.invalidated), .some(.suspended):
            return .needsRestore(target)
        case .some(.usable):
            break
        }
        await refresh()

        do {
            // The body has no await: see the type's doc.
            return try await writeLock.withLock(timeout: lockTimeout) {
                applyLocked(target: target, expectingActive: expectingActive)
            }
        } catch {
            return .busy(.walletChange)
        }
    }

    /// Runs inside the lock, synchronously. Takes no lock itself.
    private func applyLocked(target: String, expectingActive: String) -> SwitchOutcome {
        guard let token = activityGuard.tryBegin(.walletChange) else {
            return .busy(activityGuard.blockingReason ?? .walletChange)
        }
        defer { activityGuard.end(token) }
        if isDaoBusy() { return .busy(.dao) }
        guard mayChange() else { return .refused }
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else { return .refused }
        guard list.activeWalletId == expectingActive else { return .stale }
        guard target != list.activeWalletId, list.records.contains(where: { $0.id == target }) else {
            return .unchanged
        }
        do {
            try walletStore.setActive(target, now: now())
            return .switched
        } catch {
            return .refused
        }
    }
}
