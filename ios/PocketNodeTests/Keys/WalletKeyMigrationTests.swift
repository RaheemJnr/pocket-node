import Security
import XCTest

@testable import PocketNode

/// The legacy key migration and the per-wallet store, over a throwaway
/// Keychain service and a throwaway tag namespace, with the simulator's
/// software keys. Every state an older build, a killed process or a locked
/// device can leave is set up with the real crypto and the real Keychain.
final class WalletKeyMigrationTests: XCTestCase {
    private var service: String!
    private var keychain: ScriptableKeychain!
    private var wrappers: TestKeyWrappers!
    private var fixtures: LegacyFixtures!
    private var cleared = true

    private let x = TestWallet.id
    private let other = TestWallet.other

    override func setUp() {
        super.setUp()
        service = "com.rjnr.pocketnode.tests.migration.\(UUID().uuidString)"
        keychain = ScriptableKeychain(service: service)
        wrappers = TestKeyWrappers()
        fixtures = LegacyFixtures(keychainService: service, wrappers: wrappers)
        cleared = true
    }

    override func tearDown() {
        try? KeychainStore(service: service).deleteAll()
        wrappers.deleteAllKeys(ids: [x, other, WalletKeyID("N")!, WalletKeyID("B")!])
        keychain = nil
        wrappers = nil
        fixtures = nil
        super.tearDown()
    }

    private func makeStore() -> WalletKeyStore {
        let isCleared = cleared
        return WalletKeyStore(keychain: keychain, wrappers: wrappers, ensureInstallCleared: { isCleared })
    }

    private var legacy: Data? { keychain.raw(WalletKeyAccount.legacyEnvelope) }
    private func adopted(_ id: WalletKeyID) -> Data? { keychain.raw(WalletKeyAccount.adopted(for: id)) }
    private func perWallet(_ id: WalletKeyID) -> Data? { keychain.raw(WalletKeyAccount.envelope(for: id)) }
    private var legacyKeyLabel: WrappingKeyLabel { fixtures.legacyKey.keyLabel }

    // MARK: - Adoption keeps health and keys

    private enum Fixture: CaseIterable {
        case usableV2, usableV1, labelMismatch, retiredStructural, retiredKeyRefused, keyAbsent, unparseable
    }

    private func plant(_ fixture: Fixture) async throws {
        switch fixture {
        case .usableV2:
            try await fixtures.plantLegacy()
        case .usableV1:
            try await fixtures.plantLegacy(version1: true)
        case .labelMismatch:
            try await fixtures.plantLegacy()
            try fixtures.replaceLegacyKey()
        case .retiredStructural:
            try await fixtures.plantLegacy()
            try keychain.set(WalletKeyEnvelope.retired(legacy!, reason: .structural)!, account: WalletKeyAccount.legacyEnvelope)
        case .retiredKeyRefused:
            try await fixtures.plantLegacy()
            try keychain.set(WalletKeyEnvelope.retired(legacy!, reason: .keyRefused)!, account: WalletKeyAccount.legacyEnvelope)
        case .keyAbsent:
            try await fixtures.plantLegacy()
            try fixtures.legacyKey.deleteKey()
        case .unparseable:
            try keychain.set(Data([0x02, 0x00]), account: WalletKeyAccount.legacyEnvelope)
        }
    }

    func testAdoptionKeepsEveryFixturesHealthAndTheUsableOnesLoad() async throws {
        let expected: [Fixture: KeyHealth] = [
            .usableV2: .usable, .usableV1: .usable, .labelMismatch: .invalidated, .retiredStructural: .invalidated,
            .retiredKeyRefused: .suspended, .keyAbsent: .invalidated, .unparseable: .invalidated,
        ]
        for fixture in Fixture.allCases {
            try? KeychainStore(service: service).deleteAll()
            try? fixtures.legacyKey.deleteKey()
            try await plant(fixture)
            let labelBefore = legacyKeyLabel
            let bytesBefore = legacy
            let store = makeStore()
            let before = await store.soleKeyHealth
            XCTAssertEqual(before, expected[fixture], "\(fixture) before")
            let viaRoute = await store.keyHealth(for: x)
            XCTAssertEqual(viaRoute, before, "\(fixture): the legacy envelope serves the record's id")

            let outcome = await store.migrateLegacyKeysIfNeeded(metadata: .record(x))

            XCTAssertEqual(outcome, .migrated(x), "\(fixture)")
            XCTAssertNil(legacy, "\(fixture)")
            XCTAssertEqual(adopted(x), bytesBefore, "\(fixture): moved byte for byte")
            let after = await store.keyHealth(for: x)
            XCTAssertEqual(after, before, "\(fixture) after")
            XCTAssertEqual(legacyKeyLabel, labelBefore, "\(fixture): the legacy key is untouched")
            if before == .usable {
                let loaded = try await store.load(for: x, reason: "test")
                XCTAssertEqual(loaded, LegacyFixtures.bundle, "\(fixture)")
            }
        }
    }

    // MARK: - Kill safety

    func testAKillAfterEveryMigrationStepLeavesAWorkingWalletAndConverges() async throws {
        for step in [WalletKeyStore.MigrationStep.copied, .verified, .legacyDeleted] {
            try? KeychainStore(service: service).deleteAll()
            try? fixtures.legacyKey.deleteKey()
            try await fixtures.plantLegacy()
            let original = legacy

            let dying = makeStore()
            await dying.simulateMigrationKill(after: step)
            let outcome = await dying.migrateLegacyKeysIfNeeded(metadata: .record(x))
            XCTAssertEqual(outcome, .waiting(.unreadable), "\(step)")

            // Relaunch.
            let relaunched = makeStore()
            let health = await relaunched.keyHealth(for: x)
            XCTAssertEqual(health, .usable, "\(step): intermediate state reads usable")
            let loaded = try await relaunched.load(for: x, reason: "test")
            XCTAssertEqual(loaded, LegacyFixtures.bundle, "\(step)")

            let converged = await relaunched.migrateLegacyKeysIfNeeded(metadata: .record(x))
            XCTAssertTrue(converged == .migrated(x) || converged == .notNeeded, "\(step): \(converged)")
            XCTAssertNil(legacy, "\(step)")
            XCTAssertEqual(adopted(x), original, "\(step)")
            XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.adopted(for: x)], "\(step)")
        }
    }

    /// The foreign-copy delete of the downgrade drill, killed after it, and
    /// every later step of that drill.
    func testKillsDuringTheForeignCopyDrillConverge() async throws {
        let n = WalletKeyID("N")!
        for step in [WalletKeyStore.MigrationStep.foreignDeleted, .copied, .verified, .legacyDeleted] {
            try? KeychainStore(service: service).deleteAll()
            try? fixtures.legacyKey.deleteKey()
            try await fixtures.plantLegacy()
            _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
            try fixtures.legacyKey.deleteKey()
            try await fixtures.plantLegacy(LegacyFixtures.otherBundle)

            let dying = makeStore()
            await dying.simulateMigrationKill(after: step)
            _ = await dying.migrateLegacyKeysIfNeeded(metadata: .record(n))

            let relaunched = makeStore()
            let health = await relaunched.keyHealth(for: n)
            XCTAssertEqual(health, .usable, "\(step)")
            let loaded = try await relaunched.load(for: n, reason: "test")
            XCTAssertEqual(loaded, LegacyFixtures.otherBundle, "\(step)")
            _ = await relaunched.migrateLegacyKeysIfNeeded(metadata: .record(n))
            XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.adopted(for: n)], "\(step)")
        }
    }

    /// The adopted-leftover delete after a replacement committed from an
    /// adopted slot, killed after it.
    func testAKillAfterTheAdoptedLeftoverDeleteConverges() async throws {
        try await fixtures.plantLegacy()
        _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        try fixtures.replaceLegacyKey()
        let replacing = makeStore()
        await replacing.simulateKill(after: .perWalletCommitted)
        _ = try? await replacing.replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)

        let dying = makeStore()
        await dying.simulateMigrationKill(after: .adoptedDeleted)
        _ = await dying.migrateLegacyKeysIfNeeded(metadata: .record(x))
        XCTAssertNil(adopted(x))
        XCTAssertTrue(fixtures.legacyKey.hasKey, "killed before the orphan key delete")

        _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        try await assertSwappedToPerWallet()
    }

    /// Every kill point of a replacement from the legacy envelope: before the
    /// commit the old slot stays routed and the restore is offered again;
    /// after it the new slot wins. Either way a retry or the migration
    /// converges on the per-wallet slot alone.
    func testEveryKillPointOfALegacyReplacementConverges() async throws {
        for step in [WalletKeyStore.ReplacementStep.oldKeyDeleted, .freshKeyWrapped, .perWalletCommitted] {
            try? KeychainStore(service: service).deleteAll()
            try? fixtures.legacyKey.deleteKey()
            try? SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(x)).deleteKey()
            try await plant(.labelMismatch)

            let dying = makeStore()
            await dying.simulateKill(after: step)
            _ = try? await dying.replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)

            let health = await makeStore().keyHealth(for: x)
            if step == .perWalletCommitted {
                XCTAssertEqual(health, .usable, "\(step)")
                _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
            } else {
                XCTAssertEqual(health, .invalidated, "\(step): the restore is offered again")
                try await makeStore().replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)
            }
            try await assertSwappedToPerWallet()
        }
    }

    /// `store` has three operations: delete a stray key, wrap (which makes
    /// the fresh key), write the envelope. A process killed after either of
    /// the first two leaves at most a key with no envelope: the wallet reads
    /// absent, nothing counts as a wallet, and the next store succeeds.
    func testAKillPartWayThroughAStoreLeavesNoWalletAndTheRetrySucceeds() async throws {
        // Killed after the wrap: the fresh key is there, the envelope is not.
        _ = try SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(x)).wrap(Data(repeating: 0x01, count: 32))
        let store = makeStore()
        let health = await store.keyHealth(for: x)
        let any = await store.hasAnyWallet
        XCTAssertEqual(health, .absent)
        XCTAssertFalse(any)

        try await makeStore().store(LegacyFixtures.bundle, for: x)
        let loaded = try await makeStore().load(for: x, reason: "test")
        XCTAssertEqual(loaded, LegacyFixtures.bundle)
    }

    // MARK: - Idempotency

    func testASecondPassOnAMigratedDeviceWritesNothing() async throws {
        try await fixtures.plantLegacy()
        let counting = CountingKeyWrapper(tag: wrappers.legacyTag)
        wrappers.use(counting, forTag: wrappers.legacyTag)
        let store = makeStore()
        _ = await store.migrateLegacyKeysIfNeeded(metadata: .record(x))
        keychain.resetMutations()

        let again = await store.migrateLegacyKeysIfNeeded(metadata: .record(x))

        XCTAssertEqual(again, .notNeeded)
        XCTAssertEqual(keychain.mutations, [])
        XCTAssertEqual(counting.deletes, 0)
    }

    func testAPerWalletOnlyDeviceWritesNothing() async throws {
        let store = makeStore()
        try await store.store(LegacyFixtures.bundle, for: x)
        keychain.resetMutations()

        let outcome = await store.migrateLegacyKeysIfNeeded(metadata: .record(x))

        XCTAssertEqual(outcome, .notNeeded)
        XCTAssertEqual(keychain.mutations, [])
    }

    // MARK: - Transient failures

    func testEveryTransientFailureWaitsWithTheLegacyWalletIntact() async throws {
        let scripts: [(String, () -> Void)] = [
            ("accounts", { self.keychain.script(failAccounts: true) }),
            ("get legacy", { self.keychain.script(failGets: [WalletKeyAccount.legacyEnvelope]) }),
            ("set adopted", { self.keychain.script(failSets: [WalletKeyAccount.adopted(for: self.x)]) }),
            ("read-back mismatch", { self.keychain.script(alterReads: [WalletKeyAccount.adopted(for: self.x)]) }),
            ("delete legacy", { self.keychain.script(failDeletes: [WalletKeyAccount.legacyEnvelope]) }),
        ]
        for (name, script) in scripts {
            try? KeychainStore(service: service).deleteAll()
            try? fixtures.legacyKey.deleteKey()
            try await fixtures.plantLegacy()
            let original = legacy
            let label = legacyKeyLabel

            script()
            let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
            guard case .waiting = outcome else { return XCTFail("\(name): \(outcome)") }
            keychain.script()

            XCTAssertEqual(legacy, original, "\(name): the legacy envelope is byte-identical")
            XCTAssertEqual(legacyKeyLabel, label, "\(name): the legacy key is present and unchanged")
            let health = await makeStore().keyHealth(for: x)
            XCTAssertEqual(health, .usable, name)

            let healed = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
            XCTAssertEqual(healed, .migrated(x), name)
        }
    }

    func testHealthIsUnknownNeverAbsentWhileTheInventoryIsUnreadable() async throws {
        try await fixtures.plantLegacy()
        keychain.script(failAccounts: true)
        let store = makeStore()
        let health = await store.keyHealth(for: x)
        let sole = await store.soleKeyHealth
        let presence = await store.anyEnvelopePresence
        XCTAssertEqual(health, .unknown)
        XCTAssertEqual(sole, .unknown)
        XCTAssertEqual(presence, .unknown)
        keychain.script()
    }

    // MARK: - Divergence

    func testARewriteOfTheLegacyEnvelopeAfterTheCopyWins() async throws {
        try await fixtures.plantLegacy()
        let store = makeStore()
        await store.simulateMigrationKill(after: .verified)
        _ = await store.migrateLegacyKeysIfNeeded(metadata: .record(x))
        XCTAssertNotNil(legacy)
        XCTAssertEqual(adopted(x), legacy)

        // A retire lands on the legacy envelope (route rule 3).
        await store.retireUnusableBundle(ifStill: legacy!, for: x)
        let rewritten = legacy
        XCTAssertNotEqual(adopted(x), rewritten)

        let outcome = await store.migrateLegacyKeysIfNeeded(metadata: .record(x))

        XCTAssertEqual(outcome, .migrated(x))
        XCTAssertNil(legacy)
        XCTAssertEqual(adopted(x), rewritten, "the legacy envelope wins")
        let health = await store.keyHealth(for: x)
        XCTAssertEqual(health, .invalidated)
    }

    func testARetireIssuedBeforeTheMigrationStillRetiresTheAdoptedEnvelope() async throws {
        try await fixtures.plantLegacy()
        let store = makeStore()
        let (_, opened) = try await store.loadWithEnvelope(for: x, reason: "test")

        _ = await store.migrateLegacyKeysIfNeeded(metadata: .record(x))
        await store.retireUnusableBundle(ifStill: opened, for: x)

        let health = await store.keyHealth(for: x)
        XCTAssertEqual(health, .invalidated)
    }

    // MARK: - No record

    func testMissingMetadataAdoptsUnderAMintedId() async throws {
        try await fixtures.plantLegacy()
        let store = makeStore()

        let outcome = await store.migrateLegacyKeysIfNeeded(metadata: .missing)

        guard case .migrated(let minted) = outcome else { return XCTFail("\(outcome)") }
        XCTAssertNotNil(adopted(minted))
        XCTAssertNil(legacy)
        let owner = await store.soleOwner()
        XCTAssertEqual(owner, .wallet(minted))
        let sole = await store.soleKeyHealth
        XCTAssertEqual(sole, .usable)
    }

    func testAKillAfterTheCopyWithNoRecordResumesOnTheMintedId() async throws {
        try await fixtures.plantLegacy()
        let dying = makeStore()
        await dying.simulateMigrationKill(after: .verified)
        _ = await dying.migrateLegacyKeysIfNeeded(metadata: .missing)
        // The legacy envelope beside its copy names no owner yet (no
        // record); the copy's account name records the minted id.
        let owner = await dying.soleOwner()
        XCTAssertEqual(owner, .ambiguous)
        let adoptedIDs = keychain.rawAccounts().compactMap { account -> WalletKeyID? in
            guard case .adopted(let id) = WalletKeyAccount.parse(account) else { return nil }
            return id
        }
        let minted = try XCTUnwrap(adoptedIDs.first)
        XCTAssertEqual(adoptedIDs.count, 1)

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .missing)

        XCTAssertEqual(outcome, .migrated(minted))
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.adopted(for: minted)])
    }

    func testUnreadableMetadataWritesNothing() async throws {
        try await fixtures.plantLegacy()
        keychain.resetMutations()

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .unreadable)

        XCTAssertEqual(outcome, .waiting(.metadataUnreadable))
        XCTAssertEqual(keychain.mutations, [])
        XCTAssertNotNil(legacy)
    }

    func testNothingIsAdoptedBeforeTheInstallIsCleared() async throws {
        try await fixtures.plantLegacy()
        cleared = false
        keychain.resetMutations()

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))

        XCTAssertEqual(outcome, .waiting(.notCleared))
        XCTAssertEqual(keychain.mutations, [])
    }

    // MARK: - Downgrade drills

    /// (a) An older build restored the same wallet under a new legacy key
    /// after the migration: the new legacy envelope wins and is adopted.
    func testDowngradeRestoreOfTheSameWalletHeals() async throws {
        try await fixtures.plantLegacy()
        _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        // The older build deletes the legacy key and stores again under a new one.
        try fixtures.legacyKey.deleteKey()
        try await fixtures.plantLegacy()
        let newLegacy = legacy

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))

        XCTAssertEqual(outcome, .migrated(x))
        XCTAssertEqual(adopted(x), newLegacy)
        XCTAssertNil(legacy)
        let loaded = try await makeStore().load(for: x, reason: "test")
        XCTAssertEqual(loaded, LegacyFixtures.bundle)
    }

    /// (b) An older build with `wallet.json` lost created wallet N under a
    /// new legacy key: the dead adopted copy is deleted on label proof and
    /// the legacy envelope is adopted for N.
    func testDowngradeNewWalletDeletesTheDeadAdoptedCopyOnLabelProof() async throws {
        let n = WalletKeyID("N")!
        try await fixtures.plantLegacy()
        _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        try fixtures.legacyKey.deleteKey()
        try await fixtures.plantLegacy(LegacyFixtures.otherBundle)

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(n))

        XCTAssertEqual(outcome, .migrated(n))
        XCTAssertNil(adopted(x))
        XCTAssertNil(legacy)
        let loaded = try await makeStore().load(for: n, reason: "test")
        XCTAssertEqual(loaded, LegacyFixtures.otherBundle)
    }

    /// Without label proof (a version 1 legacy envelope) nothing is deleted,
    /// and wallet N still reads usable through the legacy envelope.
    func testDowngradeNewWalletWithoutProofWaitsAndStaysUsable() async throws {
        let n = WalletKeyID("N")!
        try await fixtures.plantLegacy()
        _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        let foreign = adopted(x)
        try fixtures.legacyKey.deleteKey()
        try await fixtures.plantLegacy(LegacyFixtures.otherBundle, version1: true)

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(n))

        XCTAssertEqual(outcome, .waiting(.foreignAdoptedCopy))
        XCTAssertEqual(adopted(x), foreign)
        XCTAssertNotNil(legacy)
        let health = await makeStore().keyHealth(for: n)
        XCTAssertEqual(health, .usable)
        let loaded = try await makeStore().load(for: n, reason: "test")
        XCTAssertEqual(loaded, LegacyFixtures.otherBundle)
    }

    /// (c) An older build restored over a per-wallet wallet B: the legacy
    /// envelope goes only because B's own envelope reads usable, then the
    /// orphaned legacy key.
    func testDowngradeOverAPerWalletWalletDeletesTheLegacyPairOnlyBesideAUsableSlot() async throws {
        let b = WalletKeyID("B")!
        try await makeStore().store(LegacyFixtures.bundle, for: b)
        try await fixtures.plantLegacy()

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(b))

        XCTAssertEqual(outcome, .cleaned)
        XCTAssertNil(legacy)
        XCTAssertFalse(fixtures.legacyKey.hasKey)
        XCTAssertNotNil(perWallet(b))
        let loaded = try await makeStore().load(for: b, reason: "test")
        XCTAssertEqual(loaded, LegacyFixtures.bundle)
    }

    func testDowngradeOverAnUnusablePerWalletWalletDeletesNothing() async throws {
        let b = WalletKeyID("B")!
        try await makeStore().store(LegacyFixtures.bundle, for: b)
        try SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(b)).deleteKey()
        try await fixtures.plantLegacy()
        keychain.resetMutations()

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(b))

        XCTAssertEqual(outcome, .waiting(.perWalletNotUsable))
        XCTAssertEqual(keychain.mutations, [])
        XCTAssertNotNil(legacy)
        XCTAssertTrue(fixtures.legacyKey.hasKey)
    }

    // MARK: - Replacing a legacy-tag slot

    private func assertSwappedToPerWallet(_ file: StaticString = #filePath, line: UInt = #line) async throws {
        XCTAssertNotNil(perWallet(x), file: file, line: line)
        XCTAssertNil(legacy, file: file, line: line)
        XCTAssertNil(adopted(x), file: file, line: line)
        XCTAssertFalse(fixtures.legacyKey.hasKey, "the legacy key goes once nothing needs it", file: file, line: line)
        let store = makeStore()
        let health = await store.keyHealth(for: x)
        XCTAssertEqual(health, .usable, file: file, line: line)
        let loaded = try await store.load(for: x, reason: "test")
        XCTAssertEqual(loaded, LegacyFixtures.otherBundle, file: file, line: line)
    }

    func testReplacingAnInvalidatedLegacyEnvelopeWritesThePerWalletSlot() async throws {
        try await plant(.labelMismatch)
        try await makeStore().replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)
        try await assertSwappedToPerWallet()
    }

    func testReplacingAnInvalidatedAdoptedEnvelopeWritesThePerWalletSlot() async throws {
        try await fixtures.plantLegacy()
        _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        try fixtures.replaceLegacyKey()
        let health = await makeStore().keyHealth(for: x)
        XCTAssertEqual(health, .invalidated)

        try await makeStore().replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)
        try await assertSwappedToPerWallet()
    }

    func testReplacingASuspendedLegacyEnvelopeNeedsAllowingSuspended() async throws {
        try await plant(.retiredKeyRefused)
        do {
            try await makeStore().replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)
            XCTFail("suspended keys need allowingSuspended")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .notReplaceable)
        }
        try await makeStore().replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle, allowingSuspended: true)
        try await assertSwappedToPerWallet()
    }

    func testAKillBeforeTheCommitLeavesTheOldSlotRoutedAndTheRetryCleansTheStrayKey() async throws {
        try await plant(.labelMismatch)
        let store = makeStore()
        await store.simulateKill(after: .freshKeyWrapped)
        do {
            try await store.replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)
            XCTFail("killed")
        } catch is WalletKeyStore.SimulatedKill {}

        XCTAssertNotNil(legacy)
        XCTAssertNil(perWallet(x))
        XCTAssertTrue(SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(x)).hasKey, "the stray fresh key")
        let health = await makeStore().keyHealth(for: x)
        XCTAssertEqual(health, .invalidated, "the restore is offered again")

        try await makeStore().replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)
        try await assertSwappedToPerWallet()
    }

    func testAKillAfterTheCommitRoutesThePerWalletSlotAndTheMigrationClearsTheLeftovers() async throws {
        try await plant(.labelMismatch)
        let store = makeStore()
        await store.simulateKill(after: .perWalletCommitted)
        do {
            try await store.replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)
            XCTFail("killed")
        } catch is WalletKeyStore.SimulatedKill {}

        XCTAssertNotNil(legacy, "the leftover legacy envelope")
        let health = await makeStore().keyHealth(for: x)
        XCTAssertEqual(health, .usable, "the committed per-wallet envelope wins")

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        XCTAssertEqual(outcome, .cleaned)
        try await assertSwappedToPerWallet()
    }

    func testAKillAfterTheCommitFromAnAdoptedSlotIsClearedToo() async throws {
        try await fixtures.plantLegacy()
        _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        try fixtures.replaceLegacyKey()
        let store = makeStore()
        await store.simulateKill(after: .perWalletCommitted)
        do {
            try await store.replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)
            XCTFail("killed")
        } catch is WalletKeyStore.SimulatedKill {}
        XCTAssertNotNil(adopted(x))

        let outcome = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        XCTAssertEqual(outcome, .cleaned)
        try await assertSwappedToPerWallet()
    }

    // MARK: - Per-wallet isolation

    private struct Snapshot: Equatable {
        let envelope: Data?
        let label: WrappingKeyLabel
        let health: KeyHealth
    }

    private func snapshot(_ id: WalletKeyID) async -> Snapshot {
        Snapshot(
            envelope: perWallet(id),
            label: SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(id)).keyLabel,
            health: await makeStore().keyHealth(for: id)
        )
    }

    func testEveryOperationOnOneWalletLeavesTheOtherUntouched() async throws {
        let store = makeStore()
        try await store.store(LegacyFixtures.bundle, for: x)
        try await store.store(LegacyFixtures.otherBundle, for: other)
        let before = await snapshot(other)
        XCTAssertEqual(before.health, .usable)

        // Retire x, replace it, kill a replacement part way, delete it.
        let (_, opened) = try await store.loadWithEnvelope(for: x, reason: "test")
        await store.retireUnusableBundle(ifStill: opened, for: x)
        let afterRetire = await snapshot(other)
        XCTAssertEqual(afterRetire, before)

        await store.simulateKill(after: .oldKeyDeleted)
        _ = try? await store.replaceUnusableKeys(for: x, with: LegacyFixtures.bundle)
        let afterKill = await snapshot(other)
        XCTAssertEqual(afterKill, before)

        try await store.replaceUnusableKeys(for: x, with: LegacyFixtures.bundle)
        let afterReplace = await snapshot(other)
        XCTAssertEqual(afterReplace, before)

        try await store.delete(walletID: x)
        let afterDelete = await snapshot(other)
        XCTAssertEqual(afterDelete, before)
        XCTAssertNil(perWallet(x))
        let loaded = try await store.load(for: other, reason: "test")
        XCTAssertEqual(loaded, LegacyFixtures.otherBundle)
    }

    func testStoreDeletesOnlyTheStrayKeyAtItsOwnTag() async throws {
        let strayX = SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(x))
        _ = try strayX.wrap(Data(repeating: 0x01, count: 32))
        let strayLabel = strayX.keyLabel
        try await makeStore().store(LegacyFixtures.otherBundle, for: other)
        let otherBefore = await snapshot(other)

        try await makeStore().store(LegacyFixtures.bundle, for: x)

        XCTAssertNotEqual(strayX.keyLabel, strayLabel, "a fresh key replaced the stray one")
        let otherAfter = await snapshot(other)
        XCTAssertEqual(otherAfter, otherBefore)
    }

    // MARK: - Store guards

    func testStoreRefusesBeforeTheInstallIsClearedAndTouchesNothing() async throws {
        cleared = false
        wrappers.resetRequests()
        do {
            try await makeStore().store(LegacyFixtures.bundle, for: x)
            XCTFail("must refuse")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .installCleanupPending)
            XCTAssertFalse(error.provesKeysUnusable)
        }
        XCTAssertEqual(wrappers.requestedTags, [])
        XCTAssertEqual(keychain.rawAccounts(), [])
    }

    /// Replacing keys that may be a previous install's would be undone by
    /// the pending wipe: refused, nothing touched (review F3).
    func testReplaceRefusesBeforeTheInstallIsCleared() async throws {
        try await plant(.labelMismatch)
        let before = legacy
        cleared = false
        let store = makeStore()
        let health = await store.soleKeyHealth
        XCTAssertEqual(health, .invalidated, "precondition")
        wrappers.resetRequests()

        do {
            try await store.replaceUnusableKeys(for: x, with: LegacyFixtures.otherBundle)
            XCTFail("must refuse")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .installCleanupPending)
            XCTAssertFalse(error.provesKeysUnusable)
        }
        XCTAssertEqual(legacy, before)
        XCTAssertNil(perWallet(x))
        XCTAssertEqual(wrappers.requestedTags, [])
    }

    func testStoreRefusesAnUnreadableInventoryBeforeLookingUpAnyKey() async throws {
        keychain.script(failAccounts: true)
        wrappers.resetRequests()
        do {
            try await makeStore().store(LegacyFixtures.bundle, for: x)
            XCTFail("must refuse")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .keychain(errSecInteractionNotAllowed))
        }
        XCTAssertEqual(wrappers.requestedTags, [], "no wrapper constructed")
        keychain.script()
        XCTAssertEqual(keychain.rawAccounts(), [])
    }

    func testStoreRefusesWhileTheLegacyEnvelopeWaits() async throws {
        try await fixtures.plantLegacy()
        do {
            try await makeStore().store(LegacyFixtures.otherBundle, for: other)
            XCTFail("must refuse")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .migrationPending)
            XCTAssertFalse(error.provesKeysUnusable)
        }
        XCTAssertNil(perWallet(other))
    }

    func testStoreRefusesAnOccupiedOrAdoptedSlot() async throws {
        try await fixtures.plantLegacy()
        _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        do {
            try await makeStore().store(LegacyFixtures.otherBundle, for: x)
            XCTFail("must refuse")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .slotOccupied)
            XCTAssertFalse(error.provesKeysUnusable)
        }
        XCTAssertNil(perWallet(x))
    }

    func testAFailedEnvelopeWriteDeletesTheFreshKey() async throws {
        keychain.script(failSets: [WalletKeyAccount.envelope(for: x)])
        do {
            try await makeStore().store(LegacyFixtures.bundle, for: x)
            XCTFail("must fail")
        } catch {}
        keychain.script()
        XCTAssertFalse(SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(x)).hasKey)
    }

    // MARK: - delete(walletID:)

    func testDeleteRefusesAnUnreadableInventoryAndALegacyTagSlot() async throws {
        try await fixtures.plantLegacy()
        keychain.script(failAccounts: true)
        do {
            try await makeStore().delete(walletID: x)
            XCTFail("must refuse")
        } catch {}
        keychain.script()

        do {
            try await makeStore().delete(walletID: x)
            XCTFail("must refuse the legacy envelope")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .notReplaceable)
        }
        _ = await makeStore().migrateLegacyKeysIfNeeded(metadata: .record(x))
        do {
            try await makeStore().delete(walletID: x)
            XCTFail("must refuse the adopted envelope")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .notReplaceable)
        }
        XCTAssertNotNil(adopted(x))
        XCTAssertTrue(fixtures.legacyKey.hasKey)
    }

    /// The envelope goes first, so a failed envelope delete never leaves an
    /// envelope without its key (which would read as invalidated keys).
    func testDeleteRemovesTheEnvelopeFirstThenTheKeyOfThatIdOnly() async throws {
        let store = makeStore()
        try await store.store(LegacyFixtures.bundle, for: x)
        try await store.store(LegacyFixtures.otherBundle, for: other)
        let otherBefore = await snapshot(other)

        keychain.script(failDeletes: [WalletKeyAccount.envelope(for: x)])
        do {
            try await store.delete(walletID: x)
            XCTFail("the envelope delete fails")
        } catch {}
        keychain.script()
        XCTAssertTrue(SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(x)).hasKey, "the key stays with its envelope")
        XCTAssertNotNil(perWallet(x))
        let health = await store.keyHealth(for: x)
        XCTAssertEqual(health, .usable, "a failed delete leaves a working wallet, never invalidated keys")

        // A failed key delete after the envelope went leaves only a stray
        // key: no wallet, and the next store at this id sweeps it.
        let failingKey = wrappers.stub(forTag: wrappers.perWalletTag(x))
        failingKey.fail(with: .deleteFailed(errSecIO))
        do {
            try await store.delete(walletID: x)
            XCTFail("the key delete fails")
        } catch {}
        failingKey.fail(with: nil)
        XCTAssertNil(perWallet(x))
        let afterStray = await store.keyHealth(for: x)
        XCTAssertEqual(afterStray, .absent)
        try await store.store(LegacyFixtures.bundle, for: x)
        try await store.delete(walletID: x)
        let otherAfterStray = await snapshot(other)
        XCTAssertEqual(otherAfterStray, otherBefore)

        try await store.delete(walletID: x)
        XCTAssertNil(perWallet(x))
        let otherAfter = await snapshot(other)
        XCTAssertEqual(otherAfter, otherBefore)
    }

    // MARK: - Diagnostics

    func testDiagnosticsNameTheRouteAndNoKeyMaterial() async throws {
        try await fixtures.plantLegacy()
        let store = makeStore()
        _ = await store.migrateLegacyKeysIfNeeded(metadata: .record(x))

        let report = await store.diagnostics(for: x)

        XCTAssertTrue(report.contains("route: A"), report)
        XCTAssertTrue(report.contains("tag kind: legacy"), report)
        XCTAssertTrue(report.contains("L present: false"), report)
        XCTAssertTrue(report.contains("A ids: [w1]"), report)
        XCTAssertTrue(report.contains("last migration: migrated"), report)
        XCTAssertFalse(report.contains(LegacyFixtures.bundle.privateKeyHex))
    }
}
