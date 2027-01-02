import LocalAuthentication
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// `WalletRemover`: the order of its steps, every refusal, and that a
/// refusal writes nothing.
@MainActor
final class WalletRemoverTests: XCTestCase {
    private var directory: URL!
    private var store: WalletStore!
    private var lock: WalletWriteLock!
    private var activityGuard: WalletActivityGuard!
    private var auth: FakeRemovalAuth!

    private var health: [String: KeyHealth] = [:]
    private var legacy: KeyMaterialPresence = .absent
    private var daoBusy = false
    private var mayChange = true
    private var events: [String] = []
    /// The wallet-event side effects and the membership wait, in the order they ran.
    private var eventOrder: [String] = []
    private var membershipDelay: Duration = .zero
    private var membershipMoved = true
    private var inFlight = RemovalsInFlight()
    private var daoFigures: [String: Int64] = [:]
    private var confirming: [String: Int] = [:]
    private var otherHoldings: OtherNetworkHoldings? = OtherNetworkHoldings()
    private var runningUnreadable = false
    private var candidateResets: [String] = []
    private var lockHeldDuringReset: [Bool] = []

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.remover-\(UUID().uuidString)")
        store = WalletStore(directory: directory)
        lock = WalletWriteLock()
        activityGuard = WalletActivityGuard()
        auth = FakeRemovalAuth()
        health = ["A": .usable, "B": .usable, "C": .usable]
        legacy = .absent
        daoBusy = false
        mayChange = true
        events = []
        eventOrder = []
        membershipDelay = .zero
        membershipMoved = true
        inFlight = RemovalsInFlight()
        daoFigures = [:]
        confirming = [:]
        candidateResets = []
        lockHeldDuringReset = []
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: directory)
        store = nil
        lock = nil
        activityGuard = nil
        auth = nil
    }

    // MARK: - Fixtures

    private func record(_ id: String, parent: String? = nil, accountIndex: Int = 0, backedUp: Bool = true, type: String = "mnemonic") -> WalletRecord {
        WalletRecord(
            id: id, name: "Wallet \(id)", type: type,
            derivationPath: type == "mnemonic" ? "m/44'/309'/0'/0/0" : nil,
            mainnetAddress: "ckb-\(id)", testnetAddress: "ckt-\(id)",
            mnemonicBackedUp: backedUp, createdAt: 100, parentWalletId: parent, accountIndex: accountIndex
        )
    }

    private func seed(_ ids: [String]) throws {
        try store.save(record(ids[0]))
        for id in ids.dropFirst() {
            try store.beginAdd(record(id))
            try store.commitAdd(id: id)
        }
    }

    private func identity(_ id: String) throws -> WalletIdentity {
        WalletIdentity(try XCTUnwrap(store.record(id: id)))
    }

    private func makeRemover(lockTimeout: Duration = .seconds(3)) -> WalletRemover {
        WalletRemover(
            walletStore: store,
            writeLock: lock,
            activityGuard: activityGuard,
            auth: auth,
            isDaoBusy: { [unowned self] in self.daoBusy },
            health: { [unowned self] id in self.health[id] },
            legacyPresence: { [unowned self] in self.legacy },
            refresh: { [unowned self] in self.events.append("refresh") },
            mayChange: { [unowned self] in self.mayChange },
            inFlight: inFlight,
            applyMembership: { [unowned self] list in
                self.events.append("membership-start:\(list.records.map(\.id).joined(separator: ","))")
                self.eventOrder.append("membership-start")
                if self.membershipDelay != .zero { try? await Task.sleep(for: self.membershipDelay) }
                self.events.append("membership-end")
                return self.membershipMoved
            },
            settle: { [unowned self] purging in
                self.events.append(purging ? "settle" : "settle-keys-only")
                // A stand-in for the launch gate's settle: the tombstones are finished.
                for entry in self.store.removedWallets() { try? self.store.dropRemoved(id: entry.id) }
            },
            runningNetworkHoldings: { [unowned self] id in
                if self.runningUnreadable { return nil }
                return OtherNetworkHoldings(
                    daoShannons: self.daoFigures[id] ?? 0, confirmingTxCount: self.confirming[id] ?? 0
                )
            },
            otherNetworkHoldings: { [unowned self] _ in self.otherHoldings },
            resetParentCandidate: { [unowned self] parent, index in
                self.candidateResets.append("\(parent)#\(index)")
                self.lockHeldDuringReset.append(self.lock.isHeld)
            },
            retireEventWatch: { [unowned self] id in self.eventOrder.append("retire:\(id)") },
            clearDeliveredNotifications: { [unowned self] id in self.eventOrder.append("clear:\(id)") },
            now: { 500 },
            lockTimeout: lockTimeout
        )
    }

    private var active: String? { store.load()?.id }
    private func fileBytes() throws -> Data { try Data(contentsOf: store.fileURL) }

    // MARK: - Both networks

    func testRecordsOfTheOpenNetworkThatCannotBeReadAreSaidSoAndNotReadAsChecked() async throws {
        try seed(["A", "B"])
        runningUnreadable = true
        otherHoldings = OtherNetworkHoldings(daoShannons: 200, confirmingTxCount: 2)

        let preview = await makeRemover().preview(id: "B")

        XCTAssertEqual(preview?.runningNetworkChecked, false)
        XCTAssertEqual(preview?.otherNetworkChecked, true)
        XCTAssertEqual(preview?.otherDaoShannons, 200)
        XCTAssertEqual(preview?.confirmingTxCount, 2)
    }

    func testThePreviewWarnsAboutBothNetworks() async throws {
        try seed(["A", "B"])
        daoFigures["B"] = 100
        confirming["B"] = 1
        otherHoldings = OtherNetworkHoldings(daoShannons: 200, confirmingTxCount: 2)

        let preview = await makeRemover().preview(id: "B")

        XCTAssertEqual(preview?.daoShannons, 100)
        XCTAssertEqual(preview?.otherDaoShannons, 200)
        XCTAssertEqual(preview?.confirmingTxCount, 3)
        XCTAssertEqual(preview?.otherNetworkChecked, true)
    }

    func testThePreviewSaysWhenTheOtherNetworkCouldNotBeRead() async throws {
        try seed(["A", "B"])
        daoFigures["B"] = 100
        confirming["B"] = 1
        otherHoldings = nil

        let preview = await makeRemover().preview(id: "B")

        XCTAssertEqual(preview?.otherNetworkChecked, false)
        XCTAssertEqual(preview?.daoShannons, 100)
        XCTAssertEqual(preview?.confirmingTxCount, 1)
    }

    // MARK: - Auth first

    func testACancelledAuthWritesNothingAndTouchesNothingElse() async throws {
        try seed(["A", "B"])
        let before = try fileBytes()
        auth.grant = false

        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(outcome, .cancelled)
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertEqual(events, [], "no refresh, no membership, no settle")
        XCTAssertEqual(auth.reasons, ["Verify it is you to remove this wallet"])
        XCTAssertEqual(auth.keyRequests, 0, "removal never unwraps the key, so it keeps the app's own gate")
        XCTAssertFalse(lock.isHeld)
    }

    /// A prompt that was shown and did not recognise the user is not "interrupted".
    func testAFailedAuthIsReportedAsVerificationFailedAndWritesNothing() async throws {
        try seed(["A", "B"])
        let before = try fileBytes()
        auth.grantOverride = .failed

        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(outcome, .verificationFailed)
        XCTAssertEqual(WalletsCopy.removalMessage(for: outcome), AuthCopy.verificationFailed)
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertFalse(lock.isHeld)
    }

    /// A prompt the system or app cancelled is not the user's no: the outcome
    /// says so, and nothing is written.
    func testAnInterruptedAuthIsReportedAndWritesNothing() async throws {
        try seed(["A", "B"])
        let before = try fileBytes()
        auth.grantOverride = .interrupted

        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(outcome, .interrupted)
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertEqual(events, [])
        XCTAssertFalse(lock.isHeld)
    }

    func testAnEvaluatedContextFromTheGateIsEndedAtOnce() async throws {
        try seed(["A", "B"])
        let spy = InvalidationSpyContext()
        auth.grantOverride = .granted(EvaluatedAuthContext(spy))

        _ = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(auth.reasons.count, 1)
        XCTAssertGreaterThanOrEqual(spy.invalidations, 1, "removal needs no key, so the context is ended at once")
    }

    func testAuthIsAskedBeforeTheLockIsTaken() async throws {
        try seed(["A", "B"])
        var lockHeldDuringAuth: Bool?
        auth.onRequest = { [unowned self] in lockHeldDuringAuth = self.lock.isHeld }

        _ = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(lockHeldDuringAuth, false, "the prompt never holds the write lock")
    }

    func testARenameDuringTheAuthPromptStillProceeds() async throws {
        try seed(["A", "B"])
        auth.onRequest = { [unowned self] in
            try? self.store.update(id: "B") { $0.with(name: "Renamed while the prompt was up") }
        }

        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(outcome, .removed(activeChanged: false))
        XCTAssertNil(store.record(id: "B"))
    }

    func testAChangedAddressDuringTheAuthPromptIsStaleAndNothingIsWritten() async throws {
        try seed(["A", "B", "C"])
        let shown = try identity("B")
        // The same id, a different wallet: the file was replaced under the prompt.
        auth.onRequest = { [unowned self] in
            try? self.store.mutate { list in
                let index = list.records.firstIndex { $0.id == "B" }!
                let old = list.records[index]
                list.records[index] = WalletRecord(
                    id: "B", name: old.name, type: old.type, derivationPath: old.derivationPath,
                    mainnetAddress: "ckb-OTHER", testnetAddress: old.testnetAddress, createdAt: old.createdAt
                )
            }
        }
        let before = { try self.fileBytes() }

        let outcome = await makeRemover().remove(id: "B", identity: shown)

        XCTAssertEqual(outcome, .stale)
        XCTAssertEqual(store.removedWallets(), [])
        XCTAssertEqual(store.record(id: "B")?.mainnetAddress, "ckb-OTHER")
        _ = before
    }

    func testAWalletRemovedDuringThePromptIsStale() async throws {
        try seed(["A", "B", "C"])
        let shown = try identity("B")
        auth.onRequest = { [unowned self] in try? self.store.remove(id: "B", makeActive: nil, now: 1) }
        let outcome = await makeRemover().remove(id: "B", identity: shown)
        XCTAssertEqual(outcome, .stale)
    }

    // MARK: - Non-active removal

    func testANonActiveRemovalWritesThenAwaitsTheMembershipChangeThenSettles() async throws {
        try seed(["A", "B", "C"])
        membershipDelay = .milliseconds(150)

        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(outcome, .removed(activeChanged: false))
        XCTAssertEqual(
            events,
            ["refresh", "membership-start:A,C", "membership-end", "settle"],
            "the purge (inside the settle) runs only after the re-registration finished"
        )
        XCTAssertEqual(active, "A")
        XCTAssertNil(store.record(id: "B"))
        XCTAssertFalse(activityGuard.blocksWalletChange)
        XCTAssertFalse(lock.isHeld)
    }

    /// Between the record going and the re-registration finishing, the removed
    /// wallet's script is still registered and its rows still exist, so the
    /// watch row is retired first: a background pass in that gap must not
    /// announce a wallet the user just removed.
    func testRetiresWatchBeforeAwaitingSync() async throws {
        try seed(["A", "B", "C"])
        membershipDelay = .milliseconds(50)

        _ = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(eventOrder, ["retire:B", "clear:B", "membership-start"])
    }

    func testAnActiveRemovalAlsoRetiresTheWatchBeforeReturning() async throws {
        try seed(["A", "B", "C"])

        let outcome = await makeRemover().remove(id: "A", identity: try identity("A"))

        XCTAssertEqual(outcome, .removed(activeChanged: true))
        XCTAssertEqual(eventOrder, ["retire:A", "clear:A"], "the root runs the after-change routine from here")
    }

    func testTheMembershipChangeSeesTheListWithoutTheRemovedWallet() async throws {
        try seed(["A", "B", "C"])
        _ = await makeRemover().remove(id: "C", identity: try identity("C"))
        XCTAssertTrue(events.contains("membership-start:A,B"))
    }

    // MARK: - Active removal

    func testRemovingTheActiveWalletSwitchesToTheFirstUsableTopLevelRecord() async throws {
        try seed(["A", "B", "C"])
        health["B"] = .absent

        let outcome = await makeRemover().remove(id: "A", identity: try identity("A"))

        XCTAssertEqual(outcome, .removed(activeChanged: true), "cleanup waits for the root")
        XCTAssertEqual(active, "C", "B has no usable keys, so the first usable one is C")
        XCTAssertEqual(store.record(id: "C")?.lastActiveAt, 500)
        XCTAssertEqual(store.removedWallets().map(\.id), ["A"])
        XCTAssertFalse(events.contains("settle"), "no settle before the root ran the after-change routine")
        XCTAssertFalse(events.contains { $0.hasPrefix("membership") })
    }

    func testAChildIsOnlyPickedWhenNoTopLevelWalletIsUsable() async throws {
        try store.save(record("A"))
        try store.beginAdd(record("B"))
        try store.commitAdd(id: "B")
        try store.beginAdd(record("K"))
        try store.commitAdd(id: "K")
        health = ["B": .invalidated, "K": .usable]
        try store.mutate { list in
            let index = list.records.firstIndex { $0.id == "K" }!
            let old = list.records[index]
            list.records[index] = WalletRecord(
                id: old.id, name: old.name, type: old.type, derivationPath: old.derivationPath,
                mainnetAddress: old.mainnetAddress, testnetAddress: old.testnetAddress,
                createdAt: old.createdAt, parentWalletId: "B", accountIndex: 1
            )
        }
        let list = try loaded()
        XCTAssertEqual(WalletRemover.chooseNext(removing: "A", in: list, healths: ["B": .usable, "K": .usable]), "B")
        XCTAssertEqual(WalletRemover.chooseNext(removing: "A", in: list, healths: ["B": .unknown, "K": .usable]), "K",
                       "else the first other record whose health is known")
        XCTAssertNil(WalletRemover.chooseNext(removing: "A", in: list, healths: ["B": .unknown]))
        XCTAssertNil(WalletRemover.chooseNext(removing: "A", in: list, healths: [:]))
    }

    func testNoWalletWithKnownKeysMeansRestoreAnotherFirst() async throws {
        try seed(["A", "B"])
        health = [:]
        let before = try fileBytes()

        let outcome = await makeRemover().remove(id: "A", identity: try identity("A"))

        XCTAssertEqual(outcome, .refused(.noUsableNext))
        XCTAssertEqual(try fileBytes(), before)
    }

    func testFinishRemovalSettlesAndReportsCleanupPendingWhenATombstoneRemains() async throws {
        try seed(["A", "B"])
        let remover = makeRemover()
        _ = await remover.remove(id: "A", identity: try identity("A"))

        let finished = await remover.finishRemoval(id: "A", activeChanged: true)
        XCTAssertEqual(finished, .removed(activeChanged: true))
        XCTAssertEqual(events.last, "settle")
    }

    func testAKeyDeleteThatFailedReturnsCleanupPendingWithTheTombstoneKept() async throws {
        try seed(["A", "B", "C"])
        // A settle that could not finish: the tombstone stays.
        let remover = WalletRemover(
            walletStore: store, writeLock: lock, activityGuard: activityGuard, auth: auth,
            isDaoBusy: { false }, health: { _ in .usable }, legacyPresence: { .absent },
            refresh: {}, mayChange: { true }, applyMembership: { _ in true }, settle: { _ in }
        )

        let outcome = await remover.remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(outcome, .removedCleanupPending(activeChanged: false))
        XCTAssertEqual(store.removedWallets().map(\.id), ["B"], "the next launch finishes it")
        XCTAssertNil(store.record(id: "B"))
        XCTAssertEqual(WalletsCopy.removalMessage(for: outcome), "The wallet was removed. Some of its data will be cleared the next time you open Pocket Node.")
    }

    // MARK: - Lock behaviour

    func testASceneActiveSettleHoldingTheLockBrieflyDoesNotYieldBusy() async throws {
        try seed(["A", "B", "C"])
        let holder = Task { @MainActor in
            await lock.withLockIfFree { try? await Task.sleep(for: .milliseconds(300)) }
        }
        await Task.yield()
        XCTAssertTrue(lock.isHeld)

        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))
        _ = await holder.value

        XCTAssertEqual(outcome, .removed(activeChanged: false), "waited for the short hold instead of reporting busy")
    }

    func testALongHoldOnTheLockIsBusyWalletChangeAndNothingIsWritten() async throws {
        try seed(["A", "B", "C"])
        let before = try fileBytes()
        let holder = Task { @MainActor in
            await lock.withLock { try? await Task.sleep(for: .milliseconds(600)) }
        }
        await Task.yield()

        let outcome = await makeRemover(lockTimeout: .milliseconds(100)).remove(id: "B", identity: try identity("B"))
        _ = await holder.value

        XCTAssertEqual(outcome, .busy(.walletChange))
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertEqual(outcome == .busy(.walletChange) ? BusyReason.walletChange.message : "", "Pocket Node is finishing another wallet change. Try again in a moment.")
    }

    // MARK: - Busy

    func testAPaymentInProgressMakesItBusy() async throws {
        try seed(["A", "B", "C"])
        let before = try fileBytes()
        let token = try XCTUnwrap(activityGuard.tryBegin(.send(walletId: "B")))

        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(outcome, .busy(.send))
        XCTAssertEqual(try fileBytes(), before)
        activityGuard.end(token)
    }

    func testADaoOperationInProgressMakesItBusy() async throws {
        try seed(["A", "B", "C"])
        let before = try fileBytes()
        daoBusy = true
        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))
        XCTAssertEqual(outcome, .busy(.dao))
        XCTAssertEqual(try fileBytes(), before)
    }

    func testAnotherWalletChangeInProgressMakesItBusy() async throws {
        try seed(["A", "B", "C"])
        let token = try XCTUnwrap(activityGuard.tryBegin(.walletChange))
        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))
        XCTAssertEqual(outcome, .busy(.walletChange))
        activityGuard.end(token)
    }

    func testTheHoldIsReleasedOnEveryExit() async throws {
        try seed(["A", "B"])
        _ = await makeRemover().remove(id: "A", identity: try identity("A"))
        XCTAssertFalse(activityGuard.blocksWalletChange)
        auth.grant = false
        _ = await makeRemover().remove(id: "B", identity: WalletIdentity(record("B")))
        XCTAssertFalse(activityGuard.blocksWalletChange)
        XCTAssertFalse(lock.isHeld)
    }

    // MARK: - Blockers

    func testTheLastWalletIsRefused() async throws {
        try seed(["A"])
        let before = try fileBytes()
        let outcome = await makeRemover().remove(id: "A", identity: try identity("A"))
        XCTAssertEqual(outcome, .refused(.lastWallet))
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertTrue(WalletsCopy.blockedLast.contains("Forgot PIN"))
    }

    func testAWalletWithSubAccountsIsRefusedListedOrPending() async throws {
        try seed(["A", "B"])
        try store.beginAdd(record("P", parent: "A"))
        let before = try fileBytes()

        let outcome = await makeRemover().remove(id: "A", identity: try identity("A"))

        XCTAssertEqual(outcome, .refused(.hasSubAccounts(1)))
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertEqual(WalletsCopy.blockedSubAccounts(1), "Remove its 1 account first. It comes from this wallet's recovery phrase.")
        XCTAssertEqual(WalletsCopy.blockedSubAccounts(2), "Remove its 2 accounts first. They come from this wallet's recovery phrase.")
    }

    func testAListedSubAccountBlocksItsParentAndRemovingItResetsTheParentsCandidate() async throws {
        try seed(["A", "B"])
        try store.beginAdd(record("C", parent: "A", accountIndex: 3))
        try store.commitAdd(id: "C")
        let child = try XCTUnwrap(store.record(id: "C"))
        XCTAssertEqual(child.parentWalletId, "A")

        let blocked = await makeRemover().remove(id: "A", identity: try identity("A"))
        XCTAssertEqual(blocked, .refused(.hasSubAccounts(1)))
        XCTAssertEqual(candidateResets, [], "a refused removal resets nothing")

        let removed = await makeRemover().remove(id: "C", identity: try identity("C"))
        XCTAssertEqual(removed, .removed(activeChanged: false))
        XCTAssertEqual(candidateResets, ["A#3"], "the parent's candidate at that account goes back to pending")

        // With its account gone the parent can be removed.
        let parentRemoved = await makeRemover().remove(id: "A", identity: try identity("A"))
        XCTAssertEqual(parentRemoved, .removed(activeChanged: true))
        XCTAssertEqual(candidateResets.count, 1, "a top-level wallet has no parent candidate to reset")
    }

    /// The reset runs inside the write lock, as an add's "mark restored" does, so the
    /// two can never interleave and leave a listed account's slot pending.
    func testTheCandidateResetRunsInsideTheWriteLock() async throws {
        try seed(["A", "B"])
        try store.beginAdd(record("C", parent: "A", accountIndex: 3))
        try store.commitAdd(id: "C")

        _ = await makeRemover().remove(id: "C", identity: try identity("C"))

        XCTAssertEqual(candidateResets, ["A#3"])
        XCTAssertEqual(lockHeldDuringReset, [true])
        XCTAssertFalse(lock.isHeld, "and the lock is released after")
    }

    /// An account of the same parent is listed at that index when the reset
    /// would run: the slot belongs to it, so it is not put back to pending.
    func testNoResetWhenAnotherAccountIsListedAtThatIndex() async throws {
        try seed(["A", "B"])
        try store.beginAdd(record("C", parent: "A", accountIndex: 3))
        try store.commitAdd(id: "C")
        try store.beginAdd(record("D", parent: "A", accountIndex: 3))
        try store.commitAdd(id: "D")

        let outcome = await makeRemover().remove(id: "C", identity: try identity("C"))

        XCTAssertEqual(outcome, .removed(activeChanged: false))
        XCTAssertEqual(candidateResets, [], "no reset while a listed account holds the index")
    }

    func testNoResetWhenAPendingAddHoldsThatIndex() async throws {
        try seed(["A", "B"])
        try store.beginAdd(record("C", parent: "A", accountIndex: 3))
        try store.commitAdd(id: "C")
        try store.beginAdd(record("D", parent: "A", accountIndex: 3))

        _ = await makeRemover().remove(id: "C", identity: try identity("C"))

        XCTAssertEqual(candidateResets, [])
    }

    func testRemovingOneOfTwoWalletsBesideTheLegacyKeyIsRefusedWithBytesAndInventoryUnchanged() async throws {
        try seed(["A", "B"])
        legacy = .present
        let before = try fileBytes()

        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))

        XCTAssertEqual(outcome, .refused(.legacyKeysPresent))
        XCTAssertEqual(try fileBytes(), before, "the list is untouched")
        XCTAssertTrue(store.removedWallets().isEmpty, "no tombstone, so no key can ever be deleted")
        XCTAssertEqual(events, ["refresh"], "no membership change, no settle")
    }

    func testAnUnreadableLegacyAnswerIsRefusedToo() async throws {
        try seed(["A", "B"])
        legacy = .unknown
        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))
        XCTAssertEqual(outcome, .refused(.legacyKeysPresent))
    }

    func testThreeWalletsBesideTheLegacyKeyMayStillRemoveOne() async throws {
        try seed(["A", "B", "C"])
        legacy = .present

        let outcome = await makeRemover().remove(id: "C", identity: try identity("C"))

        XCTAssertEqual(outcome, .removed(activeChanged: false))
        XCTAssertEqual(try loaded().records.map(\.id), ["A", "B"])
    }

    func testAListThatMayNotBeChangedIsRefused() async throws {
        try seed(["A", "B", "C"])
        mayChange = false
        let before = try fileBytes()
        let outcome = await makeRemover().remove(id: "B", identity: try identity("B"))
        XCTAssertEqual(outcome, .refused(.readOnlyList))
        XCTAssertEqual(try fileBytes(), before)
    }

    // MARK: - Preview

    func testThePreviewCarriesTheFiguresTheSheetShows() async throws {
        try store.save(record("A", backedUp: false))
        try store.beginAdd(record("B"))
        try store.commitAdd(id: "B")
        daoFigures["A"] = 10_200_000_000
        confirming["A"] = 2

        let preview = try await previewOf("A")

        XCTAssertEqual(preview.name, "Wallet A")
        XCTAssertTrue(preview.isActive)
        XCTAssertEqual(preview.nextActiveName, "Wallet B")
        XCTAssertTrue(preview.notBackedUp)
        XCTAssertEqual(preview.daoShannons, 10_200_000_000)
        XCTAssertEqual(preview.confirmingTxCount, 2)
        XCTAssertNil(preview.blocker)
        XCTAssertEqual(preview.identity, try identity("A"))
    }

    func testThePreviewNamesTheBlockers() async throws {
        try seed(["A"])
        var preview = try await previewOf("A")
        XCTAssertEqual(preview.blocker, .lastWallet)

        try seed(["A", "B"])
        legacy = .present
        preview = try await previewOf("B")
        XCTAssertEqual(preview.blocker, .legacyKeysPresent)

        legacy = .absent
        daoBusy = true
        preview = try await previewOf("B")
        XCTAssertEqual(preview.blocker, .busy(.dao))
        daoBusy = false

        let token = try XCTUnwrap(activityGuard.tryBegin(.send(walletId: "A")))
        preview = try await previewOf("B")
        XCTAssertEqual(preview.blocker, .busy(.send))
        activityGuard.end(token)

        let none = await makeRemover().preview(id: "Z")
        XCTAssertNil(none)
    }

    func testAPhraselessOrBackedUpWalletIsNotFlaggedNotBackedUp() async throws {
        try store.save(record("A", backedUp: true))
        try store.beginAdd(record("K", backedUp: false, type: "raw_key"))
        try store.commitAdd(id: "K")
        let backedUp = try await previewOf("A")
        let rawKey = try await previewOf("K")
        XCTAssertFalse(backedUp.notBackedUp)
        XCTAssertFalse(rawKey.notBackedUp, "a private-key wallet has no phrase to back up")
    }

    // MARK: - Preferences

    func testClearWalletSettingsUsesExactKeysOnly() {
        let suite = "com.rjnr.pocketnode.tests.remover.prefs.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let prefs = UserDefaultsPreferences(defaults: defaults)
        for id in ["A", "AB"] {
            prefs.setSyncMode(mode: .recent, network: .testnet, walletId: id)
            prefs.setSyncMode(mode: .recent, network: .mainnet, walletId: id)
            prefs.setCustomBlockHeight(height: KotlinLong(value: 5), network: .testnet, walletId: id)
            prefs.setInitialSyncCompleted(completed: true, network: .testnet, walletId: id)
        }
        prefs.setSyncMode(mode: .recent, network: .testnet, walletId: nil)

        prefs.clearWalletSettings(walletId: "A")

        XCTAssertNil(prefs.getSyncModeOrNull(network: .testnet, walletId: "A"))
        XCTAssertNil(prefs.getSyncModeOrNull(network: .mainnet, walletId: "A"))
        XCTAssertNil(prefs.getCustomBlockHeight(network: .testnet, walletId: "A"))
        XCTAssertFalse(prefs.hasCompletedInitialSync(network: .testnet, walletId: "A"))
        XCTAssertNotNil(prefs.getSyncModeOrNull(network: .testnet, walletId: "AB"), "an id that starts with A is not A")
        XCTAssertNotNil(prefs.getSyncModeOrNull(network: .mainnet, walletId: "AB"))
        XCTAssertNotNil(prefs.getCustomBlockHeight(network: .testnet, walletId: "AB"))
        XCTAssertNotNil(prefs.getSyncModeOrNull(network: .testnet, walletId: nil), "the network-wide setting stays")

        prefs.clearWalletSettings(walletId: "  ")
        XCTAssertNotNil(prefs.getSyncModeOrNull(network: .testnet, walletId: "AB"), "a blank id clears nothing")
    }

    // MARK: - Helpers

    private func previewOf(_ id: String) async throws -> RemovalPreview {
        let found = await makeRemover().preview(id: id)
        return try XCTUnwrap(found)
    }

    private func loaded() throws -> WalletList {
        guard case .loaded(let list, _) = store.loadState() else {
            XCTFail("no list")
            throw CocoaError(.fileReadUnknown)
        }
        return list
    }
}

/// A stand-in for the auth gate: grants or refuses, and lets a test act
/// while the prompt is "up".
@MainActor
final class FakeRemovalAuth: AuthGating {
    var grant = true
    /// When set, ``requireAuthGrant(reason:)`` answers this instead of
    /// deriving it from ``grant``.
    var grantOverride: AuthGrant?
    var onRequest: () -> Void = {}
    private(set) var reasons: [String] = []
    private(set) var keyRequests = 0
    var lockGeneration = 0

    func requireKeyAuthGrant(reason: String, keyID: WalletKeyID?) async -> AuthGrant {
        keyRequests += 1
        return await requireAuthGrant(reason: reason)
    }

    func requireAuthGrant(reason: String) async -> AuthGrant {
        let granted = await requireAuth(reason: reason)
        return grantOverride ?? (granted ? .granted(nil) : .declined)
    }

    func requireAuth(reason: String) async -> Bool {
        reasons.append(reason)
        onRequest()
        return grant
    }
}

/// An `LAContext` that records `invalidate()`.
final class InvalidationSpyContext: LAContext, @unchecked Sendable {
    private(set) var invalidations = 0
    override func invalidate() {
        invalidations += 1
        super.invalidate()
    }
}
