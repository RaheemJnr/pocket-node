import XCTest

@testable import PocketNode

/// The one lock every wallet write flow holds.
@MainActor
final class WalletWriteLockTests: XCTestCase {
    private var reentries = 0

    private func makeLock() -> WalletWriteLock {
        WalletWriteLock(onReentry: { [weak self] in self?.reentries += 1 })
    }

    /// Waiters run one at a time, in the order they arrived.
    func testWaitersRunInArrivalOrder() async {
        let lock = makeLock()
        let log = Log()
        let release = AsyncGate()

        let holder = Task {
            await lock.withLock {
                log.order.append(0)
                await release.wait()
            }
        }
        while !lock.isHeld { await Task.yield() }
        XCTAssertTrue(lock.isHeld)

        var waiters: [Task<Void, Never>] = []
        for index in 1...3 {
            waiters.append(Task {
                await lock.withLock { log.order.append(index) }
            })
            // Let each one reach the queue before the next.
            for _ in 0..<5 { await Task.yield() }
        }
        XCTAssertEqual(log.order, [0], "nobody runs while the lock is held")

        release.open()
        await holder.value
        for waiter in waiters { await waiter.value }

        XCTAssertEqual(log.order, [0, 1, 2, 3])
        XCTAssertFalse(lock.isHeld)
        XCTAssertEqual(reentries, 0)
    }

    func testWithLockIfFreeSkipsWhileHeld() async {
        let lock = makeLock()
        let release = AsyncGate()
        let holder = Task { await lock.withLock { await release.wait() } }
        while !lock.isHeld { await Task.yield() }

        let log = Log()
        let skipped: Void? = await Task { await lock.withLockIfFree { log.ran = true } }.value

        XCTAssertNil(skipped)
        XCTAssertFalse(log.ran)
        release.open()
        await holder.value

        let answered = await lock.withLockIfFree { 42 }
        XCTAssertEqual(answered, 42, "free again")
    }

    func testATimedOutWaitNeverRunsTheBody() async {
        let lock = makeLock()
        let release = AsyncGate()
        let holder = Task { await lock.withLock { await release.wait() } }
        while !lock.isHeld { await Task.yield() }

        let log = Log()
        do {
            try await lock.withLock(timeout: .milliseconds(50)) { log.ran = true }
            XCTFail("the wait did not time out")
        } catch {
            XCTAssertTrue(error is WalletWriteLock.TimedOut)
        }
        XCTAssertFalse(log.ran)
        XCTAssertTrue(lock.isHeld, "the holder still has it")

        release.open()
        await holder.value
        XCTAssertFalse(lock.isHeld, "a timed-out waiter is not handed the lock")
        let after = try? await lock.withLock(timeout: .milliseconds(50)) { 1 }
        XCTAssertEqual(after, 1)
    }

    /// A flow that takes the lock again from inside its own body is caught
    /// (a trap in the app's debug builds).
    func testReentryIsDetected() async {
        let lock = makeLock()
        await lock.withLock {
            _ = await lock.withLockIfFree { 1 }
        }
        XCTAssertEqual(reentries, 1)
    }

    /// Flows that run one after another are not re-entries.
    func testSequentialFlowsAreNotReentry() async {
        let lock = makeLock()
        await lock.withLock {}
        await lock.withLock {}
        _ = await lock.withLockIfFree { 1 }
        XCTAssertEqual(reentries, 0)
    }
}

/// What the bodies did, on the main actor.
@MainActor
private final class Log {
    var order: [Int] = []
    var ran = false
}

/// A one-shot gate a test opens to let a parked task go on.
@MainActor
final class AsyncGate {
    private var isOpen = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func wait() async {
        guard !isOpen else { return }
        await withCheckedContinuation { waiters.append($0) }
    }

    func open() {
        isOpen = true
        let parked = waiters
        waiters = []
        for waiter in parked { waiter.resume() }
    }
}
