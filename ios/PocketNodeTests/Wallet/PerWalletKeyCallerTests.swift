import Security
import XCTest

@testable import PocketNode

/// The launch gate and the wallet creator over per-wallet slots and a device
/// from before them: a migrated wallet is always a wallet, the migration runs
/// before health is read, and the record and the key slot always share an id.
@MainActor
final class PerWalletKeyCallerTests: XCTestCase {
    private let pinService = "com.rjnr.pocketnode.tests.callers.pin"
    private let suiteName = "com.rjnr.pocketnode.tests.callers.prefs"

    private var keyService: String!
    private var keychain: ScriptableKeychain!
    private var pinKeychain: KeychainStore!
    private var wrappers: TestKeyWrappers!
    private var fixtures: LegacyFixtures!
    private var directory: URL!
    private var walletStore: WalletStore!
    private var defaults: UserDefaults!
    private var cleared = true

    override func setUp() async throws {
        keyService = "com.rjnr.pocketnode.tests.callers.\(UUID().uuidString)"
        keychain = ScriptableKeychain(service: keyService)
        pinKeychain = KeychainStore(service: pinService)
        try? pinKeychain.deleteAll()
        wrappers = TestKeyWrappers()
        fixtures = LegacyFixtures(keychainService: keyService, wrappers: wrappers)
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("\(keyService!)-dir")
        walletStore = WalletStore(directory: directory)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        cleared = true
    }

    override func tearDown() async throws {
        try? KeychainStore(service: keyService).deleteAll()
        try? pinKeychain.deleteAll()
        wrappers.deleteAllKeys(ids: [TestWallet.id, TestWallet.other])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
    }

    private var preferences: UserDefaultsPreferences { UserDefaultsPreferences(defaults: defaults) }

    private func keyStore() -> WalletKeyStore {
        let isCleared = cleared
        return WalletKeyStore(keychain: keychain, wrappers: wrappers, ensureInstallCleared: { isCleared })
    }

    private func makeGate() -> LaunchGate {
        LaunchGate(
            walletStore: walletStore,
            walletKeyStore: keyStore(),
            keyKeychain: keychain,
            pinKeychain: pinKeychain,
            preferences: preferences,
            biometrics: StubBiometrics(availability: .unavailable),
            pinCost: .testing
        )
    }

    private func creator(newWalletID: @escaping @Sendable () -> WalletKeyID = { WalletKeyID.random() }) -> WalletCreator {
        WalletCreator(keyStore: keyStore(), walletStore: walletStore, newWalletID: newWalletID)
    }

    private func record(id: String) -> WalletRecord {
        WalletRecord(
            id: id, name: "n", type: WalletCreator.typeRawKey,
            mainnetAddress: WalletCreatorTests.testMainnetAddress,
            testnetAddress: WalletCreatorTests.testTestnetAddress,
            mnemonicBackedUp: true, createdAt: 0
        )
    }

    /// The legacy envelope moved to `id`'s adopted account, as the migration
    /// leaves it.
    private func plantMigratedWallet(_ id: WalletKeyID = TestWallet.id) async throws {
        try await fixtures.plantLegacy()
        let bytes = try XCTUnwrap(keychain.raw(WalletKeyAccount.legacyEnvelope))
        try keychain.set(bytes, account: WalletKeyAccount.adopted(for: id))
        try keychain.delete(account: WalletKeyAccount.legacyEnvelope)
    }

    private var walletFile: URL { directory.appendingPathComponent("wallet.json") }

    // MARK: - Presence

    func testAMigratedWalletIsNotSetAsideOrLeftWithoutItsPin() async throws {
        try await plantMigratedWallet()
        try await PinService(keychain: pinKeychain, cost: .testing).setPin("111111")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data("not json".utf8).write(to: walletFile)

        let gate = makeGate()

        XCTAssertTrue(walletStore.hasWallet, "the undecodable record stays beside a migrated wallet")
        XCTAssertEqual(gate.pinService.pinPresence, .present, "the PIN in front of it stays")
        let hasWallet = await gate.hasWallet
        XCTAssertTrue(hasWallet)
    }

    func testAPerWalletOnlyWalletIsNotSetAside() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.other)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try Data("not json".utf8).write(to: walletFile)

        _ = makeGate()

        XCTAssertTrue(walletStore.hasWallet)
    }

    // MARK: - Migration at launch

    func testRestoreRouteMigratesALegacyDeviceAndFindsNothingToRecover() async throws {
        try await fixtures.plantLegacy()
        try walletStore.save(record(id: TestWallet.id.rawValue))

        let route = await makeGate().restoreRoute()

        XCTAssertEqual(route, .none)
        XCTAssertNil(keychain.raw(WalletKeyAccount.legacyEnvelope))
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.adopted(for: TestWallet.id)))
    }

    func testMaySyncMigratesAndSyncsAUsableLegacyWallet() async throws {
        try await fixtures.plantLegacy()
        try walletStore.save(record(id: TestWallet.id.rawValue))
        try await PinService(keychain: pinKeychain, cost: .testing).setPin("111111")

        let maySync = await makeGate().maySync(pendingRestore: false)

        XCTAssertTrue(maySync)
        XCTAssertNil(keychain.raw(WalletKeyAccount.legacyEnvelope))
    }

    func testARecordWhoseIdNamesNoSlotWaitsAndAdoptsNothing() async throws {
        try await fixtures.plantLegacy()
        try walletStore.save(record(id: "not.a.slot"))

        let route = await makeGate().restoreRoute()

        XCTAssertEqual(route, .none, "unknown health waits; nothing is restored")
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.legacyEnvelope))
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.legacyEnvelope])
    }

    func testMissingMetadataAdoptsUnderAMintedIdAndTheRebuiltRecordCarriesIt() async throws {
        try await fixtures.plantLegacy()

        let route = await makeGate().restoreRoute()

        XCTAssertEqual(route, .restore(.rebuildMetadata))
        let owner = await keyStore().soleOwner()
        guard case .wallet(let minted) = owner else { return XCTFail("\(owner)") }
        let rebuilt = try await creator().rebuildMetadata(reason: "test")
        XCTAssertEqual(rebuilt.id, minted.rawValue)
        let health = await keyStore().keyHealth(for: minted)
        XCTAssertEqual(health, .usable)
    }

    func testImportingOverDeadKeysWithNoRecordKeepsTheMintedId() async throws {
        try await fixtures.plantLegacy()
        try fixtures.replaceLegacyKey()

        let created = try await creator().replaceUnusableKeys(privateKeyHex: WalletCreatorTests.testPrivateKeyHex, name: "Key")

        let id = try XCTUnwrap(created.record.keyID)
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.envelope(for: id)), "the new keys are in the record's own slot")
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.envelope(for: id)])
        let health = await keyStore().keyHealth(for: id)
        XCTAssertEqual(health, .usable)
    }

    /// Two wallets' keys and no record: no single owner to rebuild for, so
    /// the same way forward as for unmatched keys, and nothing is deleted.
    func testSeveralWalletsKeysWithNoRecordRouteToTheUnmatchedRestore() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        try await keyStore().store(LegacyFixtures.otherBundle, for: TestWallet.other)

        let gate = makeGate()
        let route = await gate.restoreRoute()
        XCTAssertEqual(route, .restore(.unmatchedKeys))
        let sole = await keyStore().soleKeyHealth
        XCTAssertEqual(sole, .unknown)
        XCTAssertEqual(Set(keychain.rawAccounts()), [
            WalletKeyAccount.envelope(for: TestWallet.id),
            WalletKeyAccount.envelope(for: TestWallet.other),
        ])
    }

    // MARK: - Ids for legacy keys come only from the migration (review F1, F2)

    /// While the migration cannot land, a record-less rebuild refuses
    /// (retryably) instead of minting an id of its own for the legacy
    /// envelope; once it lands, the record carries the adopted id.
    func testRebuildNeverMintsAnIdForAnUnadoptedLegacyEnvelope() async throws {
        try await fixtures.plantLegacy()
        keychain.script(failSetsWithPrefix: WalletKeyAccount.adoptedPrefix)
        let counting = creator(newWalletID: {
            XCTFail("the creator must never mint an id for legacy keys")
            return WalletKeyID("never")!
        })

        do {
            _ = try await counting.rebuildMetadata(reason: "test")
            XCTFail("must refuse while the migration cannot land")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .keyStorageFailed(.migrationPending))
        }
        XCTAssertFalse(walletStore.hasWallet)
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.legacyEnvelope])

        keychain.script()
        let rebuilt = try await counting.rebuildMetadata(reason: "test")
        let owner = await keyStore().soleOwner()
        guard case .wallet(let adopted) = owner else { return XCTFail("\(owner)") }
        XCTAssertEqual(rebuilt.id, adopted.rawValue)
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.adopted(for: adopted)])
        _ = await keyStore().migrateLegacyKeysIfNeeded(metadata: .record(adopted))
        let health = await keyStore().keyHealth(for: try XCTUnwrap(rebuilt.keyID))
        XCTAssertEqual(health, .usable)
    }

    /// The same for importing over dead legacy keys with no record.
    func testImportingOverDeadLegacyKeysRefusesWhileTheMigrationCannotLand() async throws {
        try await fixtures.plantLegacy()
        try fixtures.replaceLegacyKey()
        keychain.script(failSetsWithPrefix: WalletKeyAccount.adoptedPrefix)

        do {
            _ = try await creator().replaceUnusableKeys(privateKeyHex: WalletCreatorTests.testPrivateKeyHex, name: "Key")
            XCTFail("must refuse")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .keyStorageFailed(.migrationPending))
        }
        keychain.script()
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.legacyEnvelope])
        XCTAssertFalse(walletStore.hasWallet)
    }

    /// The keys move to another id while the rebuild's prompt is up (a
    /// migration pass queued behind it): no record is written for an id that
    /// would read as missing keys, and the retry names the keys' new home.
    func testRebuildWritesNoRecordWhenTheKeysMovedDuringThePrompt() async throws {
        try await plantMigratedWallet()
        let moved = WalletKeyID("M")!
        let svc = keyService!
        let x = TestWallet.id
        wrappers.stub(forTag: wrappers.legacyTag).beforeUnwrap = {
            let kc = KeychainStore(service: svc)
            if let bytes = try? kc.get(account: WalletKeyAccount.adopted(for: x)) {
                try? kc.set(bytes, account: WalletKeyAccount.adopted(for: moved))
                try? kc.delete(account: WalletKeyAccount.adopted(for: x))
            }
        }

        do {
            _ = try await creator().rebuildMetadata(reason: "test")
            XCTFail("must not record the id the keys left")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .keyStorageFailed(.migrationPending))
        }
        XCTAssertFalse(walletStore.hasWallet)

        wrappers.stub(forTag: wrappers.legacyTag).beforeUnwrap = nil
        let rebuilt = try await creator().rebuildMetadata(reason: "test")
        XCTAssertEqual(rebuilt.id, moved.rawValue)
        let health = await keyStore().keyHealth(for: moved)
        XCTAssertEqual(health, .usable)
    }

    /// The probe's interleaving at store level: an id named before a prompt
    /// is checked again after it, and a migration that minted another id
    /// meanwhile is seen.
    func testRoutesSeesKeysMovedByAMigrationAfterTheyWereOpened() async throws {
        try await fixtures.plantLegacy()
        let store = keyStore()
        let z = WalletKeyID("Z")!
        let (_, opened) = try await store.loadWithEnvelope(for: z, reason: "test")
        let before = await store.routes(z, toEnvelope: opened)
        XCTAssertTrue(before)

        let outcome = await store.migrateLegacyKeysIfNeeded(metadata: .missing)

        guard case .migrated(let m) = outcome else { return XCTFail("\(outcome)") }
        XCTAssertNotEqual(m, z)
        let stale = await store.routes(z, toEnvelope: opened)
        let current = await store.routes(m, toEnvelope: opened)
        XCTAssertFalse(stale, "a record for z would read as missing keys")
        XCTAssertTrue(current)
    }

    // MARK: - Nothing is written before the reinstall wipe (review F3)

    func testRebuildRefusesUntilTheInstallIsCleared() async throws {
        try await fixtures.plantLegacy()
        cleared = false

        do {
            _ = try await creator().rebuildMetadata(reason: "test")
            XCTFail("must refuse: these may be a previous install's keys")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .keyStorageFailed(.installCleanupPending))
        }
        XCTAssertFalse(walletStore.hasWallet)
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.legacyEnvelope])
    }

    func testImportingOverDeadKeysRefusesUntilTheInstallIsCleared() async throws {
        try await fixtures.plantLegacy()
        try fixtures.replaceLegacyKey()
        let before = keychain.raw(WalletKeyAccount.legacyEnvelope)
        cleared = false

        do {
            _ = try await creator().replaceUnusableKeys(privateKeyHex: WalletCreatorTests.testPrivateKeyHex, name: "Key")
            XCTFail("must refuse")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .keyStorageFailed(.installCleanupPending))
        }
        XCTAssertEqual(keychain.raw(WalletKeyAccount.legacyEnvelope), before)
        XCTAssertFalse(walletStore.hasWallet)
    }

    // MARK: - Unproven ownership (review F7)

    /// A legacy envelope beside a per-wallet wallet with no record belongs to
    /// nobody provably: no record is rebuilt for either, and the legacy
    /// envelope is never deleted.
    func testRebuildBesideAnUnownedLegacyEnvelopeKeepsIt() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        try await fixtures.plantLegacy(LegacyFixtures.otherBundle)
        let before = try XCTUnwrap(keychain.raw(WalletKeyAccount.legacyEnvelope))

        let first = await keyStore().migrateLegacyKeysIfNeeded(metadata: .missing)
        XCTAssertEqual(first, .waiting(.ambiguous))
        let owner = await keyStore().soleOwner()
        XCTAssertEqual(owner, .ambiguous)
        let rebuilt = try? await creator().rebuildMetadata(reason: "test")
        XCTAssertNil(rebuilt, "no record is written for unproven keys")
        let route = await makeGate().restoreRoute()
        XCTAssertEqual(route, .restore(.unmatchedKeys), "the one way forward is the phrase restore")

        XCTAssertEqual(keychain.raw(WalletKeyAccount.legacyEnvelope), before)
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.envelope(for: TestWallet.id)))
    }

    // MARK: - Unmatched keys have a way forward (review R2)

    /// Keys with no record and no provable owner: the launch routes to the
    /// recovery-phrase restore, never to a backup step with no wallet; the
    /// restore stores the phrase's keys under a new id beside the leftovers,
    /// which stay byte-identical, and later migrations leave them alone.
    func testUnmatchedKeysRouteToAPhraseRestoreUnderANewIdAndKeepEveryLeftover() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        try await fixtures.plantLegacy(LegacyFixtures.otherBundle)
        let legacyBefore = try XCTUnwrap(keychain.raw(WalletKeyAccount.legacyEnvelope))
        let perWalletBefore = try XCTUnwrap(keychain.raw(WalletKeyAccount.envelope(for: TestWallet.id)))

        let gate = makeGate()
        let route = await gate.restoreRoute()
        XCTAssertEqual(route, .restore(.unmatchedKeys))
        let destination = await gate.launchDestination
        XCTAssertEqual(destination, .recoverUnmatchedKeys, "never the backup step with no wallet id")
        let sole = await keyStore().soleKeyHealth
        XCTAssertEqual(sole, .unknown)

        // Rebuild and a plain import stay refused: the keys are not theirs.
        do {
            _ = try await creator().rebuildMetadata(reason: "test")
            XCTFail("rebuild must refuse")
        } catch {}
        do {
            _ = try await creator().importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "K")
            XCTFail("a plain import must refuse")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .walletAlreadyExists)
        }

        let fresh = WalletKeyID("RESTORED-1")!
        let restored = try await creator(newWalletID: { fresh })
            .restoreUnmatchedKeys(privateKeyHex: WalletCreatorTests.testPrivateKeyHex, name: "Restored")

        XCTAssertEqual(restored.record.id, fresh.rawValue)
        XCTAssertEqual(walletStore.load()?.id, fresh.rawValue)
        let health = await keyStore().keyHealth(for: fresh)
        XCTAssertEqual(health, .usable)
        let loaded = try await keyStore().load(for: fresh, reason: "test")
        XCTAssertEqual(loaded.privateKeyHex, WalletCreatorTests.testPrivateKeyHex)

        // Every launch after: the record's own slot wins, the migration
        // waits, and nothing already here is touched.
        for _ in 0..<2 {
            let outcome = await keyStore().migrateLegacyKeysIfNeeded(metadata: .record(fresh))
            XCTAssertEqual(outcome, .waiting(.ambiguous))
            let after = await makeGate().restoreRoute()
            XCTAssertEqual(after, .none)
        }
        XCTAssertEqual(keychain.raw(WalletKeyAccount.legacyEnvelope), legacyBefore)
        XCTAssertEqual(keychain.raw(WalletKeyAccount.envelope(for: TestWallet.id)), perWalletBefore)
        XCTAssertTrue(fixtures.legacyKey.hasKey)
        let report = await keyStore().diagnostics(for: fresh)
        XCTAssertTrue(report.contains("L present: true"), report)
        XCTAssertTrue(report.contains("E ids: [RESTORED-1,w1]"), report)
    }

    /// The narrow store path is only for unmatched keys: a lone legacy
    /// envelope still refuses a second wallet, by either path.
    func testTheUnmatchedRestorePathIsRefusedOutsideThatState() async throws {
        try await fixtures.plantLegacy()
        try walletStore.save(record(id: TestWallet.id.rawValue))

        // Store level first, while the legacy envelope is still unadopted.
        do {
            try await keyStore().storeBesideUnmatchedKeys(LegacyFixtures.otherBundle, for: TestWallet.other)
            XCTFail("must refuse")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .notReplaceable)
        }
        do {
            try await keyStore().store(LegacyFixtures.otherBundle, for: TestWallet.other)
            XCTFail("must refuse")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .migrationPending)
        }
        // And the creator path, which also adopts the legacy envelope for
        // the record on the way (a single owner: nothing unmatched). It
        // hands back to the launch routing rather than refusing.
        do {
            _ = try await creator().restoreUnmatchedKeys(privateKeyHex: WalletCreatorTests.testPrivateKeyHex, name: "K")
            XCTFail("must not restore")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .unmatchedKeysResolved)
        }
        XCTAssertNil(keychain.raw(WalletKeyAccount.envelope(for: TestWallet.other)))
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.adopted(for: TestWallet.id)])
    }

    // MARK: - The unmatched restore is offered only when it can succeed (review round 3)

    /// Every record-less launch that lands on the unmatched-keys restore
    /// must be one whose restore succeeds; everything else goes to the
    /// wallet phase's stand-in (or a rebuild), which asks again on every
    /// return to the front.
    private func launchWithNoRecord() async -> (LaunchGate.RestoreRoute, OnboardingViewModel.LaunchDestination) {
        let gate = makeGate()
        let route = await gate.restoreRoute()
        let destination = await gate.launchDestination
        return (route, destination)
    }

    func testAKeyReadRefusedAtLaunchGoesToTheStandInNotTheUnmatchedRestore() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        keychain.script(failGets: [WalletKeyAccount.envelope(for: TestWallet.id)])

        let (route, destination) = await launchWithNoRecord()
        keychain.script()

        XCTAssertEqual(route, .none, "unknown health waits")
        XCTAssertEqual(destination, .wallet, "the stand-in, which retries on foreground")
        // Once the Keychain reads, the same launch routing rebuilds.
        let next = await makeGate().restoreRoute()
        XCTAssertEqual(next, .restore(.rebuildMetadata))
    }

    func testAMigrationStillInFlightGoesToTheStandInNotTheUnmatchedRestore() async throws {
        try await fixtures.plantLegacy()
        let bytes = try XCTUnwrap(keychain.raw(WalletKeyAccount.legacyEnvelope))
        try keychain.set(bytes, account: WalletKeyAccount.adopted(for: TestWallet.id))
        keychain.script(failDeletes: [WalletKeyAccount.legacyEnvelope])

        let (route, destination) = await launchWithNoRecord()
        keychain.script()

        XCTAssertEqual(route, .none)
        XCTAssertEqual(destination, .wallet)
        let next = await makeGate().restoreRoute()
        XCTAssertEqual(next, .restore(.rebuildMetadata), "the migration finishes and the rebuild takes over")
    }

    func testAnUndecodableRecordWithUsableKeysRebuilds() async throws {
        _ = try await creator(newWalletID: { TestWallet.id }).importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "Key")
        try Data("not json".utf8).write(to: walletFile)

        let route = await makeGate().restoreRoute()

        XCTAssertEqual(route, .restore(.rebuildMetadata))
    }

    /// A malformed account with no record is unmatched: the restore is
    /// offered and succeeds, and the malformed account stays where it is.
    func testAMalformedAccountWithNoRecordOffersARestoreThatSucceeds() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        let malformed = "wallet.envelope.pending.x"
        try keychain.set(Data([1]), account: malformed)

        let (route, destination) = await launchWithNoRecord()
        XCTAssertEqual(route, .restore(.unmatchedKeys))
        XCTAssertEqual(destination, .recoverUnmatchedKeys)

        let fresh = WalletKeyID("RESTORED-2")!
        let restored = try await creator(newWalletID: { fresh })
            .restoreUnmatchedKeys(privateKeyHex: WalletCreatorTests.testPrivateKeyHex, name: "K")

        XCTAssertEqual(restored.record.id, fresh.rawValue)
        XCTAssertEqual(keychain.raw(malformed), Data([1]), "the malformed account is untouched")
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.envelope(for: TestWallet.id)))
        let health = await keyStore().keyHealth(for: fresh)
        XCTAssertEqual(health, .usable)
        // The next launch reads the new record's own slot.
        let next = await makeGate().restoreRoute()
        XCTAssertEqual(next, .none)
    }

    /// Unmatched at launch, resolved by the time the user submits (a record
    /// reappeared): no refusal on a screen with no way past it. The restore
    /// hands back to the launch routing, and so does the foreground recheck.
    func testAnUnmatchedRestoreThatResolvedMeanwhileHandsBackToTheLaunchRouting() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        try await keyStore().store(LegacyFixtures.otherBundle, for: TestWallet.other)
        let (route, _) = await launchWithNoRecord()
        XCTAssertEqual(route, .restore(.unmatchedKeys))

        let model = OnboardingViewModel.restoringUnmatchedKeys(creator: creator(), hasPin: { false })
        await model.recheckUnmatchedKeys()
        XCTAssertEqual(model.step, .importWallet, "still unmatched: the screen stays")

        try walletStore.save(record(id: TestWallet.id.rawValue))
        let before = Set(keychain.rawAccounts())
        await model.importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "K")

        XCTAssertEqual(model.step, .done, "back to the launch routing")
        XCTAssertNil(model.errorMessage)
        XCTAssertEqual(Set(keychain.rawAccounts()), before, "nothing written")

        let rechecked = OnboardingViewModel.restoringUnmatchedKeys(creator: creator(), hasPin: { false })
        await rechecked.recheckUnmatchedKeys()
        XCTAssertEqual(rechecked.step, .done)
    }

    /// One rule decides both sides (review round 4): a decodable record
    /// whose id names no slot is not "no record", so the launch never offers
    /// the unmatched restore for it (the creator would hand straight back,
    /// a loop); it goes to the stand-in.
    func testUnmatchedRestoreOfferedOnlyWhenTheCreatorAccepts() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        try await keyStore().store(LegacyFixtures.otherBundle, for: TestWallet.other)
        // A generated phrase not yet backed up: the resume would be the
        // backup step, which needs a key id.
        try walletStore.save(WalletRecord(
            id: "bad.id", name: "n", type: WalletCreator.typeMnemonic,
            mainnetAddress: WalletCreatorTests.testMainnetAddress,
            testnetAddress: WalletCreatorTests.testTestnetAddress,
            mnemonicBackedUp: false, createdAt: 0
        ))

        let gate = makeGate()
        let route = await gate.restoreRoute()
        let destination = await gate.launchDestination
        let applies = await UnmatchedKeysRestore.applies(keyStore: keyStore(), walletStore: walletStore)

        XCTAssertEqual(route, .none)
        XCTAssertEqual(destination, .wallet)
        XCTAssertEqual(applies, false)
        do {
            _ = try await creator().restoreUnmatchedKeys(privateKeyHex: WalletCreatorTests.testPrivateKeyHex, name: "K")
            XCTFail("the creator applies the same rule")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .unmatchedKeysResolved)
        }

        // With the record gone, both sides agree the other way.
        try walletStore.delete()
        let offered = await makeGate().launchDestination
        XCTAssertEqual(offered, .recoverUnmatchedKeys)
        let fresh = WalletKeyID("RESTORED-3")!
        let restored = try await creator(newWalletID: { fresh })
            .restoreUnmatchedKeys(privateKeyHex: WalletCreatorTests.testPrivateKeyHex, name: "K")
        XCTAssertEqual(restored.record.id, fresh.rawValue)
    }

    // MARK: - A malformed account (review R2)

    func testAMalformedAccountBesideAWalletsOwnEnvelopeDoesNotHideIt() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        try walletStore.save(record(id: TestWallet.id.rawValue))
        try keychain.set(Data([1]), account: "wallet.envelope.pending.\(TestWallet.id.rawValue)")

        let health = await keyStore().keyHealth(for: TestWallet.id)
        XCTAssertEqual(health, .usable)
        let route = await makeGate().restoreRoute()
        XCTAssertEqual(route, .none)
        let loaded = try await keyStore().load(for: TestWallet.id, reason: "test")
        XCTAssertEqual(loaded, LegacyFixtures.bundle)
        // Still present for every walletless decision, and nothing is adopted.
        let presence = WalletKeyAccount.anyEnvelopePresence(in: keychain)
        XCTAssertEqual(presence, .present)
    }

    // MARK: - Storage not ready (review R2)

    func testStorageNotReadyErrorsHaveTheirOwnCopy() {
        let generic = "Could not save your wallet. Try again."
        let setup = OnboardingViewModel.message(for: WalletCreationError.keyStorageFailed(.installCleanupPending))
        let moving = OnboardingViewModel.message(for: WalletCreationError.keyStorageFailed(.migrationPending))
        XCTAssertEqual(setup, OnboardingViewModel.storageSetupPendingMessage)
        XCTAssertEqual(moving, OnboardingViewModel.keyMovePendingMessage)
        XCTAssertNotEqual(setup, generic)
        XCTAssertNotEqual(moving, generic)
        for copy in [OnboardingViewModel.storageSetupPendingMessage, OnboardingViewModel.keyMovePendingMessage, OnboardingViewModel.unmatchedKeysMessage] {
            XCTAssertFalse(copy.contains("\u{2014}"), "no em dashes in user copy")
            XCTAssertFalse(copy.lowercased().contains("delete"), "never suggests deleting the app")
        }
    }

    func testStorageNotReadyIsNeverATapRetryCountedTowardTheReinstallHint() {
        for reason in [WalletKeyStoreError.installCleanupPending, .migrationPending] {
            for health in [KeyHealth.usable, .invalidated, .unknown, .suspended] {
                let outcome = LaunchGate.rebuildOutcome(error: WalletCreationError.keyStorageFailed(reason), healthAfter: health)
                XCTAssertEqual(outcome, .storageNotReady, "\(reason) \(health)")
            }
        }
        XCTAssertEqual(
            LaunchGate.rebuildOutcome(error: WalletCreationError.keyReadFailed(.authenticationFailed), healthAfter: .usable),
            .retryOnRequest
        )
    }

    /// The production wiring of the key store's install check, over this
    /// test's container folder and a defaults suite of its own.
    private func markerWiredStore(
        keychain: any KeyValueStoring,
        suite: String
    ) -> WalletKeyStore {
        let wrappers = self.wrappers!
        let directory = self.directory!
        return WalletKeyStore(keychain: keychain, wrappers: wrappers, ensureInstallCleared: {
            InstallMarker(defaults: UserDefaults(suiteName: suite)!, directory: directory, protectedDataAvailable: { true })
                .ensureRecorded(keychain: keychain, wrappers: wrappers)
        })
    }

    /// The launch could not read the Keychain, so the reinstall wipe was
    /// deferred. Once the iPhone is unlocked, the next attempt in the same
    /// process runs the wipe and goes ahead: no restart needed.
    func testADeferredReinstallWipeIsRetriedInProcess() async throws {
        let suite = "com.rjnr.pocketnode.tests.callers.marker.\(UUID().uuidString)"
        let markerDefaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { markerDefaults.removePersistentDomain(forName: suite) }
        let failing = FailingKeyValueStore(service: keyService)
        failing.failAccounts(errSecInteractionNotAllowed)
        let marker = InstallMarker(defaults: markerDefaults, directory: directory, protectedDataAvailable: { true })
        XCTAssertEqual(marker.check(keychain: failing, wrappers: wrappers), .pending)

        let creator = WalletCreator(keyStore: markerWiredStore(keychain: failing, suite: suite), walletStore: walletStore, newWalletID: { TestWallet.id })

        // Still locked: refused with exactly the error whose copy says so.
        do {
            _ = try await creator.importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "K")
            XCTFail("must refuse while the Keychain cannot be read")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .keyStorageFailed(.installCleanupPending))
        }

        failing.failAccounts(nil)
        let created = try await creator.importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "K")
        XCTAssertEqual(created.record.id, TestWallet.id.rawValue)
        XCTAssertTrue(marker.isRecorded)
    }

    /// The same, with a previous install's wallet still in the Keychain: once
    /// the Keychain reads, the deferred wipe removes it (all three signals
    /// confirm a fresh install), and the new wallet goes ahead.
    func testADeferredWipeOfAPreviousInstallsWalletRunsInProcess() async throws {
        let suite = "com.rjnr.pocketnode.tests.callers.marker.\(UUID().uuidString)"
        let markerDefaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { markerDefaults.removePersistentDomain(forName: suite) }
        let failing = FailingKeyValueStore(service: keyService)
        try await WalletKeyStore(keychain: failing, wrappers: wrappers).store(LegacyFixtures.otherBundle, for: TestWallet.other)
        failing.failAccounts(errSecInteractionNotAllowed)
        let marker = InstallMarker(defaults: markerDefaults, directory: directory, protectedDataAvailable: { true })
        XCTAssertEqual(marker.check(keychain: failing, wrappers: wrappers), .pending)

        let creator = WalletCreator(keyStore: markerWiredStore(keychain: failing, suite: suite), walletStore: walletStore, newWalletID: { TestWallet.id })
        do {
            _ = try await creator.importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "K")
            XCTFail("must refuse while the Keychain cannot be read")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .keyStorageFailed(.installCleanupPending))
        }
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.envelope(for: TestWallet.other)), "nothing wiped while locked")

        failing.failAccounts(nil)
        let created = try await creator.importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "K")

        XCTAssertEqual(created.record.id, TestWallet.id.rawValue)
        XCTAssertNil(keychain.raw(WalletKeyAccount.envelope(for: TestWallet.other)), "the previous install's wallet is gone")
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.envelope(for: TestWallet.id)])
        XCTAssertTrue(marker.isRecorded)
    }

    // MARK: - A stale-empty marker read never wipes a live wallet (review round 3)

    /// A prewarm read the defaults as empty before the first unlock; later in
    /// the same process the Keychain reads. The live wallet's metadata in the
    /// container proves the install is not fresh: the launch routing, the
    /// migration and every store path leave its keys alone.
    func testAStaleMarkerReadNeverWipesALiveWalletInProcess() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        try walletStore.save(record(id: TestWallet.id.rawValue))
        let suite = "com.rjnr.pocketnode.tests.callers.stale.\(UUID().uuidString)"
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        let store = markerWiredStore(keychain: keychain, suite: suite)

        let route = await LaunchGate(
            walletStore: walletStore,
            walletKeyStore: store,
            keyKeychain: keychain,
            pinKeychain: pinKeychain,
            preferences: preferences,
            biometrics: StubBiometrics(availability: .unavailable),
            pinCost: .testing
        ).restoreRoute()
        _ = await store.migrateLegacyKeysIfNeeded(metadata: .record(TestWallet.id))

        XCTAssertEqual(route, .none)
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertEqual(wrappers.perWallet().keyPresence, .present)
        let health = await keyStore().keyHealth(for: TestWallet.id)
        XCTAssertEqual(health, .usable)
        XCTAssertTrue(InstallMarker(defaults: UserDefaults(suiteName: suite)!, directory: directory, protectedDataAvailable: { true }).isRecorded, "recorded, not wiped")
    }

    /// The same with the file marker as the proof: `wallet.json` lost, the
    /// file marker still there.
    func testAStaleMarkerReadBesideTheFileMarkerNeverWipesKeysWithNoRecord() async throws {
        try await keyStore().store(LegacyFixtures.bundle, for: TestWallet.id)
        try Data("1".utf8).write(to: directory.appendingPathComponent(InstallMarker.fileMarkerName))
        let suite = "com.rjnr.pocketnode.tests.callers.stale.\(UUID().uuidString)"
        defer { UserDefaults.standard.removePersistentDomain(forName: suite) }
        let store = markerWiredStore(keychain: keychain, suite: suite)

        let cleared = await store.isInstallCleared

        XCTAssertTrue(cleared)
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertEqual(wrappers.perWallet().keyPresence, .present)
    }

    // MARK: - Creating wallets

    func testANewWalletsIdIsMintedFirstAndNamesItsSlot() async throws {
        let created = try await creator().importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "Key")

        let id = try XCTUnwrap(created.record.keyID)
        XCTAssertEqual(walletStore.load()?.id, id.rawValue)
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.envelope(for: id)])
        let bundle = try await keyStore().load(for: id, reason: "test")
        XCTAssertEqual(bundle.privateKeyHex, WalletCreatorTests.testPrivateKeyHex)
    }

    func testAFailedRecordSaveDeletesOnlyThatIdsSlot() async throws {
        let blocked = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.blocked-\(UUID().uuidString)")
        try Data("not a directory".utf8).write(to: blocked)
        defer { try? FileManager.default.removeItem(at: blocked) }
        let id = WalletKeyID("fresh-id")!
        let blockedCreator = WalletCreator(keyStore: keyStore(), walletStore: WalletStore(directory: blocked), newWalletID: { id })
        keychain.resetMutations()

        do {
            _ = try await blockedCreator.importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "Key")
            XCTFail("the record cannot be saved")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .metadataStorageFailed)
        }

        XCTAssertEqual(keychain.mutations, [
            "set:\(WalletKeyAccount.envelope(for: id))",
            "delete:\(WalletKeyAccount.envelope(for: id))",
        ])
        XCTAssertFalse(SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(id)).hasKey)
        try? SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(id)).deleteKey()
    }

    func testCreationIsRefusedRetryablyUntilTheInstallIsCleared() async throws {
        cleared = false

        do {
            _ = try await creator().importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "Key")
            XCTFail("must refuse")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .keyStorageFailed(.installCleanupPending))
        }
        XCTAssertEqual(keychain.rawAccounts(), [])
        XCTAssertFalse(walletStore.hasWallet)

        cleared = true
        _ = try await creator().importPrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, name: "Key")
        XCTAssertTrue(walletStore.hasWallet)
    }

    func testALegacyEnvelopeAloneIsAWalletThatRefusesANewOne() async throws {
        try await fixtures.plantLegacy()

        do {
            _ = try await creator().createWallet(wordCount: 12, name: "Second")
            XCTFail("must refuse")
        } catch let error as WalletCreationError {
            XCTAssertEqual(error, .walletAlreadyExists)
        }
        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.legacyEnvelope])
    }

    func testARestoreOverAMigratedWalletWithLostKeysWritesItsOwnSlot() async throws {
        try await plantMigratedWallet()
        try fixtures.legacyKey.deleteKey()
        let saved = record(id: TestWallet.id.rawValue)
        try walletStore.save(saved)

        _ = try await creator().restorePrivateKey(hex: WalletCreatorTests.testPrivateKeyHex, replacing: saved)

        XCTAssertEqual(keychain.rawAccounts(), [WalletKeyAccount.envelope(for: TestWallet.id)])
        let health = await keyStore().keyHealth(for: TestWallet.id)
        XCTAssertEqual(health, .usable)
    }
}
