import Security
import XCTest

@testable import PocketNode

/// The order of a removal, with nothing standing in for the real parts: the
/// real launch gate (its settle runs in every reroute), the real key store,
/// the real remover and model, and for an active removal the real
/// `WalletChangeRoutine` whose reroute is `gate.restoreRoute()`.
///
/// The rows of a removed wallet may only be purged after the sync layer moved
/// off it. A reroute in the middle of a removal (the one after the Face ID or
/// PIN prompt, the one every wallet change ends in) runs the settle, so the
/// settle has to leave a removal in flight alone.
@MainActor
final class WalletRemovalOrderingTests: XCTestCase {
    private let a = WalletKeyID("A1")!
    private let b = WalletKeyID("B2")!
    private let c = WalletKeyID("C3")!

    private var token: String!
    private var keychain: ScriptableKeychain!
    private var pinKeychain: KeychainStore!
    private var wrappers: TestKeyWrappers!
    private var directory: URL!
    private var walletStore: WalletStore!
    private var defaults: UserDefaults!
    private var suiteName: String!
    private var lock: WalletWriteLock!
    private var keyStore: WalletKeyStore!
    private var gate: LaunchGate!
    private var inFlight: RemovalsInFlight!
    private var remover: WalletRemover!
    private var auth: FakeRemovalAuth!
    private var events: [String] = []
    private var envelopeAtMembershipEnd: [String: Bool] = [:]

    override func setUp() async throws {
        token = String(UUID().uuidString.prefix(8))
        keychain = ScriptableKeychain(service: "com.rjnr.pocketnode.tests.order.keys.\(token!)")
        pinKeychain = KeychainStore(service: "com.rjnr.pocketnode.tests.order.pin.\(token!)")
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.order-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        suiteName = "com.rjnr.pocketnode.tests.order.prefs.\(token!)"
        defaults = UserDefaults(suiteName: suiteName)
        lock = WalletWriteLock()
        inFlight = RemovalsInFlight()
        auth = FakeRemovalAuth()
        events = []
        envelopeAtMembershipEnd = [:]
        let url = walletStore.fileURL
        keyStore = WalletKeyStore(
            keychain: keychain,
            wrappers: wrappers,
            ensureInstallCleared: { true },
            listedWallets: { WalletStore.listedWallets(at: url) }
        )
        gate = LaunchGate(
            walletStore: walletStore,
            walletKeyStore: keyStore,
            keyKeychain: keychain,
            pinKeychain: pinKeychain,
            preferences: UserDefaultsPreferences(defaults: defaults),
            biometrics: StubBiometrics(availability: .unavailable),
            pinCost: .testing,
            writeLock: lock
        )
        gate.removalsInFlight = inFlight
        gate.purgeRemovedWalletData = { [unowned self] id in
            self.events.append("purge:\(id)")
            return ["mainnet", "testnet"]
        }
    }

    override func tearDown() async throws {
        try? KeychainStore(service: "com.rjnr.pocketnode.tests.order.keys.\(token!)").deleteAll()
        try? pinKeychain.deleteAll()
        wrappers.deleteAllKeys(ids: [a, b, c])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
    }

    // MARK: - Fixtures

    private func record(_ id: WalletKeyID) -> WalletRecord {
        WalletRecord(
            id: id.rawValue, name: "W\(id.rawValue)", type: WalletCreator.typeRawKey,
            mainnetAddress: "ckb1-\(id.rawValue)", testnetAddress: "ckt1-\(id.rawValue)", createdAt: 1
        )
    }

    /// A, B and C listed with keys, A active.
    private func seed() async throws {
        try walletStore.save(record(a))
        for id in [b, c] {
            try walletStore.beginAdd(record(id))
            try walletStore.commitAdd(id: id.rawValue)
        }
        for id in [a, b, c] {
            try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: id, listed: [a, b, c])
        }
    }

    private func hasEnvelope(_ id: WalletKeyID) -> Bool { keychain.raw(WalletKeyAccount.envelope(for: id)) != nil }

    /// What the root does for an active removal, with the real routine whose
    /// reroute is the real restore route (and so the real settle).
    private func rootAfterActiveRemoval(moved: Bool = true) -> @MainActor (String, String) async -> Bool {
        { [unowned self] activeId, _ in
            let routine = WalletChangeRoutine(
                resetPath: { self.events.append("resetPath") },
                dismissSendStatus: { _ in },
                clearDaoDraft: {},
                clearSendDraft: {},
                rebuildHome: { self.events.append("rebuildHome") },
                reroute: {
                    self.events.append("reroute")
                    _ = await self.gate.restoreRoute()
                }
            )
            await routine.run(activeId: activeId)
            self.events.append("awaitActivation")
            return moved
        }
    }

    private func makeModel(
        afterActiveRemoved: @escaping @MainActor (String, String) async -> Bool = { _, _ in true },
        applyMembership: @escaping @MainActor (WalletList) async -> Bool = { _ in true }
    ) -> WalletManagerModel {
        let remover = WalletRemover(
            walletStore: walletStore,
            writeLock: lock,
            activityGuard: WalletActivityGuard(),
            auth: auth,
            isDaoBusy: { false },
            health: { [gate] id in await gate!.health(ofWallet: id) },
            legacyPresence: { [keyStore] in await keyStore!.legacyEnvelopePresence },
            refresh: {},
            mayChange: { true },
            inFlight: inFlight,
            applyMembership: applyMembership,
            settle: { [gate] purging in await gate!.settleRemovedWallets(purging: purging) }
        )
        self.remover = remover
        let manager = WalletManager(
            walletStore: walletStore,
            writeLock: lock,
            health: { [] },
            unlisted: { [] },
            adopt: { _ in throw WalletCreationError.cannotAddWallet }
        )
        return WalletManagerModel(
            manager: manager,
            switchTo: { _, _ in nil },
            restore: { _, _ in },
            remover: remover,
            afterActiveRemoved: afterActiveRemoved
        )
    }

    private func removeWallet(_ id: WalletKeyID, with model: WalletManagerModel) async throws -> RemovalOutcome {
        let found = await model.removalPreview(id: id.rawValue)
        let preview = try XCTUnwrap(found)
        return await model.remove(preview)
    }

    // MARK: - Active removal (the reroute settles mid-flight)

    func testAnActiveRemovalPurgesOnlyAfterTheActivationIsAwaited() async throws {
        try await seed()
        let model = makeModel(afterActiveRemoved: rootAfterActiveRemoval())

        let outcome = try await removeWallet(a, with: model)

        XCTAssertEqual(outcome, .removed(activeChanged: true))
        XCTAssertEqual(
            events,
            ["resetPath", "rebuildHome", "reroute", "awaitActivation", "purge:A1"],
            "the reroute's settle did not purge; the purge came after awaitActivation"
        )
        XCTAssertFalse(hasEnvelope(a), "the keys are gone")
        XCTAssertTrue(walletStore.removedWallets().isEmpty, "and the tombstone")
        XCTAssertTrue(inFlight.isEmpty)
        XCTAssertEqual(walletStore.load()?.id, "B2")
    }

    func testTheRerouteInsideAnActiveRemovalLeavesTheKeysAloneToo() async throws {
        try await seed()
        var envelopeAtAwait: Bool?
        let model = makeModel(afterActiveRemoved: { [unowned self] activeId, _ in
            let routine = WalletChangeRoutine(
                resetPath: {}, dismissSendStatus: { _ in }, clearDaoDraft: {}, clearSendDraft: {}, rebuildHome: {},
                reroute: { _ = await self.gate.restoreRoute() }
            )
            await routine.run(activeId: activeId)
            envelopeAtAwait = self.hasEnvelope(self.a)
            return true
        })

        _ = try await removeWallet(a, with: model)

        XCTAssertEqual(envelopeAtAwait, true, "the whole tombstone is skipped while in flight, keys included")
        XCTAssertFalse(hasEnvelope(a))
    }

    // MARK: - Non-active removal (the scene-active reroute settles mid-wait)

    func testANonActiveRemovalPurgesOnlyAfterTheMembershipChangeEnds() async throws {
        try await seed()
        let model = makeModel(applyMembership: { [unowned self] _ in
            self.events.append("membership-start")
            // The reroute the scene going active runs after the prompt.
            _ = await self.gate.restoreRoute()
            self.envelopeAtMembershipEnd["C3"] = self.hasEnvelope(self.c)
            self.events.append("membership-end")
            return true
        })

        let outcome = try await removeWallet(c, with: model)

        XCTAssertEqual(outcome, .removed(activeChanged: false))
        XCTAssertEqual(events, ["membership-start", "membership-end", "purge:C3"])
        XCTAssertEqual(envelopeAtMembershipEnd["C3"], true, "keys untouched until the wait ended")
        XCTAssertFalse(hasEnvelope(c))
        XCTAssertTrue(walletStore.removedWallets().isEmpty)
    }

    // MARK: - A wait that runs out

    func testAMembershipWaitThatTimesOutDeletesTheKeysButNotTheRowsAndKeepsTheTombstone() async throws {
        try await seed()
        let model = makeModel(applyMembership: { _ in false })

        let outcome = try await removeWallet(c, with: model)

        XCTAssertEqual(outcome, .removedCleanupPending(activeChanged: false))
        XCTAssertFalse(hasEnvelope(c), "the record is gone for good, so the keys go")
        XCTAssertFalse(events.contains("purge:C3"), "the rows wait: a registration may still be running")
        let entry = try XCTUnwrap(walletStore.removedWallets().first)
        XCTAssertTrue(entry.keysGone)
        XCTAssertEqual(entry.purgedNetworks, [])

        // The next launch finishes it (a new gate, a new empty in-flight set).
        await relaunchedGate().settleRemovedWallets()
        XCTAssertEqual(events, ["purge:C3"])
        XCTAssertTrue(walletStore.removedWallets().isEmpty)
    }

    func testAnActivationWaitThatTimesOutDoesTheSame() async throws {
        try await seed()
        let model = makeModel(afterActiveRemoved: rootAfterActiveRemoval(moved: false))

        let outcome = try await removeWallet(a, with: model)

        XCTAssertEqual(outcome, .removedCleanupPending(activeChanged: true))
        XCTAssertFalse(hasEnvelope(a))
        XCTAssertFalse(events.contains("purge:A1"))
        XCTAssertEqual(walletStore.removedWallets().map(\.id), ["A1"])
        XCTAssertEqual(walletStore.load()?.id, "B2", "the switch itself stands")
    }

    // MARK: - The in-flight set

    func testTheSettleSkipsAnInFlightTombstoneWholeAndTakesItOnceItEnds() async throws {
        try await seed()
        try walletStore.remove(id: "B2", makeActive: nil, now: 1)
        let mark = inFlight.begin("B2")

        await gate.settleRemovedWallets()
        _ = await gate.restoreRoute()
        XCTAssertTrue(hasEnvelope(b), "keys kept")
        XCTAssertFalse(events.contains("purge:B2"))
        XCTAssertEqual(walletStore.removedWallets().map(\.id), ["B2"])

        inFlight.end(mark)
        await gate.settleRemovedWallets()
        XCTAssertFalse(hasEnvelope(b))
        XCTAssertEqual(events, ["purge:B2"])
    }

    func testAKillClearsTheSetSoTheNextLaunchSettlesAsBefore() async throws {
        try await seed()
        try walletStore.remove(id: "B2", makeActive: nil, now: 1)
        _ = inFlight.begin("B2")
        // The relaunch: a new gate with a new, empty set.
        let relaunched = LaunchGate(
            walletStore: walletStore,
            walletKeyStore: keyStore,
            keyKeychain: keychain,
            pinKeychain: pinKeychain,
            preferences: UserDefaultsPreferences(defaults: defaults),
            biometrics: StubBiometrics(availability: .unavailable),
            pinCost: .testing,
            writeLock: lock
        )
        relaunched.purgeRemovedWalletData = { [unowned self] id in
            self.events.append("purge:\(id)")
            return ["mainnet", "testnet"]
        }

        await relaunched.settleRemovedWallets()

        XCTAssertFalse(hasEnvelope(b))
        XCTAssertTrue(walletStore.removedWallets().isEmpty)
    }

    func testARefusedRemovalIsNotLeftInFlight() async throws {
        try await seed()
        auth.grant = true
        let model = makeModel()
        let found = await model.removalPreview(id: "B2")
        let preview = try XCTUnwrap(found)
        // The wallet changes under the confirmation: the removal is stale.
        try walletStore.update(id: "B2") { _ in
            WalletRecord(
                id: "B2", name: "x", type: WalletCreator.typeRawKey,
                mainnetAddress: "other", testnetAddress: "other", createdAt: 1
            )
        }

        let outcome = await model.remove(preview)

        XCTAssertEqual(outcome, .stale)
        XCTAssertTrue(inFlight.isEmpty)
        XCTAssertTrue(walletStore.removedWallets().isEmpty)
    }

    /// The gate a new launch builds: no marks, no deferred purges.
    private func relaunchedGate() -> LaunchGate {
        let relaunched = LaunchGate(
            walletStore: walletStore, walletKeyStore: keyStore, keyKeychain: keychain, pinKeychain: pinKeychain,
            preferences: UserDefaultsPreferences(defaults: defaults), biometrics: StubBiometrics(availability: .unavailable),
            pinCost: .testing, writeLock: lock
        )
        relaunched.purgeRemovedWalletData = { [unowned self] id in
            self.events.append("purge:\(id)")
            return ["mainnet", "testnet"]
        }
        return relaunched
    }

    // MARK: - After a timeout, the rest of this launch

    func testAMembershipTimeoutThenARerouteInTheSameLaunchDoesNotPurge() async throws {
        try await seed()
        let model = makeModel(applyMembership: { _ in false })

        let outcome = try await removeWallet(c, with: model)
        XCTAssertEqual(outcome, .removedCleanupPending(activeChanged: false))
        XCTAssertFalse(events.contains("purge:C3"))

        _ = await gate.restoreRoute() // the next scene-active reroute, same launch
        await gate.settleRemovedWallets()
        XCTAssertFalse(events.contains("purge:C3"), "purged in the same launch after a timeout: \(events)")
        XCTAssertEqual(walletStore.removedWallets().map(\.id), ["C3"])

        // The next launch: a new gate and a new, empty in-flight set.
        await relaunchedGate().settleRemovedWallets()
        XCTAssertEqual(events, ["purge:C3"])
        XCTAssertTrue(walletStore.removedWallets().isEmpty)
    }

    func testAnActivationTimeoutThenARerouteInTheSameLaunchDoesNotPurge() async throws {
        try await seed()
        let model = makeModel(afterActiveRemoved: rootAfterActiveRemoval(moved: false))

        _ = try await removeWallet(a, with: model)
        _ = await gate.restoreRoute()
        await gate.settleRemovedWallets()

        XCTAssertFalse(events.contains("purge:A1"), "events: \(events)")
        XCTAssertEqual(walletStore.removedWallets().map(\.id), ["A1"])
    }

    // MARK: - Marks belong to the call that made them

    func testASecondRefusedRemovalOfTheSameIdDoesNotClearTheFirstsMark() async throws {
        try await seed()
        var secondOutcome: RemovalOutcome?
        let model = makeModel(applyMembership: { [unowned self] _ in
            self.events.append("membership-start")
            // A second remove of the same id: the wallet is already gone, so it is stale.
            secondOutcome = await self.remover.remove(id: "C3", identity: WalletIdentity(self.record(self.c)))
            _ = await self.gate.restoreRoute()
            self.events.append("membership-end")
            return true
        })

        _ = try await removeWallet(c, with: model)

        XCTAssertEqual(secondOutcome, .stale)
        XCTAssertEqual(events, ["membership-start", "membership-end", "purge:C3"], "the stale call did not end the first mark")
    }

    func testMarksAreTokensAndTheDeferralIsPerId() {
        let flight = RemovalsInFlight()
        let first = flight.begin("X")
        let second = flight.begin("X")
        flight.end(second)
        XCTAssertTrue(flight.contains("X"), "the first call's mark stays")
        flight.end(first)
        XCTAssertFalse(flight.contains("X"))
        XCTAssertTrue(flight.isEmpty)
        flight.end(first) // ending twice is harmless
        XCTAssertFalse(flight.isPurgeDeferred("X"))
        flight.deferPurge("X")
        XCTAssertTrue(flight.isPurgeDeferred("X"))
        XCTAssertFalse(flight.isPurgeDeferred("Y"))
    }

    // MARK: - Background task, copy, guard

    func testTheBackgroundScopeReturnsTheBodysValue() async {
        let value = await BackgroundTaskScope.run(name: "test") { 7 }
        XCTAssertEqual(value, 7)
    }

    func testCopyPluralisesAndCapitalisesAndHasTheFailureLine() {
        XCTAssertEqual(WalletsCopy.removeConfirming(1), "1 transaction from this wallet is still confirming.")
        XCTAssertEqual(WalletsCopy.removeConfirming(3), "3 transactions from this wallet are still confirming.")
        XCTAssertEqual(
            WalletsCopy.removeDao(ckb: "10,200", network: "testnet"),
            "This wallet has 10,200 CKB in Nervos DAO on Testnet. Removing the wallet does not withdraw it."
        )
        XCTAssertEqual(WalletsCopy.removalMessage(for: .failed), "Could not remove the wallet. Try again.")
    }
}
