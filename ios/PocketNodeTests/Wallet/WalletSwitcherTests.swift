import XCTest

@testable import PocketNode

/// `WalletSwitcher`: what it checks, in what order, and that the final
/// re-read and the write have no suspension between them.
@MainActor
final class WalletSwitcherTests: XCTestCase {
    private var directory: URL!
    private var store: WalletStore!
    private var lock: WalletWriteLock!
    private var activityGuard: WalletActivityGuard!

    private var health: [String: KeyHealth] = [:]
    private var daoBusy = false
    private var mayChange = true
    private var refreshCount = 0
    private var onMayChange: (@MainActor () -> Void)?

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.switcher-\(UUID().uuidString)")
        store = WalletStore(directory: directory)
        lock = WalletWriteLock()
        activityGuard = WalletActivityGuard()
        health = ["A": .usable, "B": .usable, "C": .usable]
        daoBusy = false
        mayChange = true
        refreshCount = 0
        onMayChange = nil
        try store.save(record("A"))
        for id in ["B", "C"] {
            try store.beginAdd(record(id))
            try store.commitAdd(id: id)
        }
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: directory)
        store = nil
        lock = nil
        activityGuard = nil
    }

    private func record(_ id: String) -> WalletRecord {
        WalletRecord(
            id: id,
            name: "Wallet \(id)",
            type: WalletCreator.typeMnemonic,
            derivationPath: WalletCreator.derivationPath,
            mainnetAddress: "ckb-\(id)",
            testnetAddress: "ckt-\(id)",
            createdAt: 0
        )
    }

    private func makeSwitcher(lockTimeout: Duration = .seconds(3)) -> WalletSwitcher {
        WalletSwitcher(
            walletStore: store,
            writeLock: lock,
            activityGuard: activityGuard,
            isDaoBusy: { [unowned self] in self.daoBusy },
            health: { [unowned self] id in self.health[id] },
            refresh: { [unowned self] in self.refreshCount += 1 },
            mayChange: { [unowned self] in
                self.onMayChange?()
                return self.mayChange
            },
            now: { 77 },
            lockTimeout: lockTimeout
        )
    }

    private var active: String? { store.load()?.id }

    func testASwitchWritesTheTargetAndStampsIt() async {
        let outcome = await makeSwitcher().switchActive(to: "B", expectingActive: "A")

        XCTAssertEqual(outcome, .switched)
        XCTAssertEqual(active, "B")
        XCTAssertEqual(store.load()?.lastActiveAt, 77)
        XCTAssertEqual(refreshCount, 1)
        XCTAssertFalse(activityGuard.blocksWalletChange, "the hold is released")
        XCTAssertFalse(lock.isHeld)
    }

    func testTheActiveWalletAsTargetIsUnchanged() async {
        let outcome = await makeSwitcher().switchActive(to: "A", expectingActive: "A")

        XCTAssertEqual(outcome, .unchanged)
        XCTAssertEqual(active, "A")
    }

    func testAnUnlistedTargetIsUnchangedOnceItsHealthIsKnown() async {
        health["Z"] = .usable

        let outcome = await makeSwitcher().switchActive(to: "Z", expectingActive: "A")

        XCTAssertEqual(outcome, .unchanged)
        XCTAssertEqual(active, "A")
    }

    func testAnActiveWalletThatMovedOnIsStale() async throws {
        try store.setActive("C", now: 1)

        let outcome = await makeSwitcher().switchActive(to: "B", expectingActive: "A")

        XCTAssertEqual(outcome, .stale)
        XCTAssertEqual(active, "C")
    }

    func testABrokenTargetNeedsItsRestoreAndNothingIsWritten() async {
        for broken in [KeyHealth.absent, .invalidated, .suspended] {
            health["B"] = broken
            let outcome = await makeSwitcher().switchActive(to: "B", expectingActive: "A")
            XCTAssertEqual(outcome, .needsRestore("B"), "\(broken)")
            XCTAssertEqual(active, "A")
        }
        XCTAssertEqual(refreshCount, 0, "refused before anything else was asked")
    }

    func testAnUnknownHealthIsRefusedNotTreatedAsBroken() async {
        health["B"] = .unknown
        let unknown = await makeSwitcher().switchActive(to: "B", expectingActive: "A")
        XCTAssertEqual(unknown, .refused)

        health["B"] = nil
        let unreadable = await makeSwitcher().switchActive(to: "B", expectingActive: "A")
        XCTAssertEqual(unreadable, .refused)
        XCTAssertEqual(active, "A")
    }

    func testAPaymentInProgressMakesItBusy() async throws {
        let send = try XCTUnwrap(activityGuard.tryBegin(.send(walletId: "A")))

        let outcome = await makeSwitcher().switchActive(to: "B", expectingActive: "A")

        XCTAssertEqual(outcome, .busy(.send))
        XCTAssertEqual(active, "A")
        activityGuard.end(send)
        let later = await makeSwitcher().switchActive(to: "B", expectingActive: "A")
        XCTAssertEqual(later, .switched)
    }

    func testADaoOperationInProgressMakesItBusy() async throws {
        let dao = try XCTUnwrap(activityGuard.tryBegin(.dao(walletId: "A")))
        let outcome = await makeSwitcher().switchActive(to: "B", expectingActive: "A")
        XCTAssertEqual(outcome, .busy(.dao))
        activityGuard.end(dao)

        daoBusy = true
        let flagged = await makeSwitcher().switchActive(to: "B", expectingActive: "A")
        XCTAssertEqual(flagged, .busy(.dao), "a claim the guard does not know of still counts")
        XCTAssertEqual(active, "A")
        XCTAssertFalse(activityGuard.blocksWalletChange)
    }

    func testAWalletThatMayNotChangeIsRefused() async {
        mayChange = false

        let outcome = await makeSwitcher().switchActive(to: "B", expectingActive: "A")

        XCTAssertEqual(outcome, .refused)
        XCTAssertEqual(active, "A")
    }

    /// A short settle (another flow holding the lock for a moment) must not
    /// read as busy: this is what `withLockIfFree` would get wrong.
    func testAShortHoldOnTheLockSettlesInsteadOfReportingBusy() async {
        let lock = self.lock!
        let holder = Task { @MainActor in
            await lock.withLock { try? await Task.sleep(for: .milliseconds(300)) }
        }
        await Task.yield()
        XCTAssertTrue(lock.isHeld)

        let outcome = await makeSwitcher().switchActive(to: "B", expectingActive: "A")

        XCTAssertEqual(outcome, .switched)
        await holder.value
    }

    func testALongHoldOnTheLockTimesOutAsBusyWalletChange() async {
        let lock = self.lock!
        let holder = Task { @MainActor in
            await lock.withLock { try? await Task.sleep(for: .milliseconds(600)) }
        }
        await Task.yield()

        let outcome = await makeSwitcher(lockTimeout: .milliseconds(100)).switchActive(to: "B", expectingActive: "A")

        XCTAssertEqual(outcome, .busy(.walletChange))
        XCTAssertEqual(active, "A", "the body never ran")
        await holder.value
    }

    /// W2: nothing may run between the final read and the write. A task
    /// started inside the permission check (before the read) runs only once
    /// the body ends if the body never suspends, so its write lands last.
    func testNothingRunsBetweenTheFinalReadAndTheWrite() async {
        let store = self.store!
        onMayChange = {
            Task { @MainActor in try? store.setActive("C", now: 5) }
        }

        let outcome = await makeSwitcher().switchActive(to: "B", expectingActive: "A")
        // Let the interleaving task run.
        for _ in 0..<5 { await Task.yield() }

        XCTAssertEqual(outcome, .switched)
        XCTAssertEqual(active, "C", "the switch was written first; the other task came after")
    }

    func testTheHoldIsReleasedOnEveryExit() async {
        mayChange = false
        _ = await makeSwitcher().switchActive(to: "B", expectingActive: "A")
        XCTAssertFalse(activityGuard.blocksWalletChange)
        _ = await makeSwitcher().switchActive(to: "B", expectingActive: "X")
        XCTAssertFalse(activityGuard.blocksWalletChange)
    }
}
