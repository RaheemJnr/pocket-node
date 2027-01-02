@preconcurrency import PocketNodeCore
import Security
import SQLite3
import XCTest

@testable import PocketNode

/// The second pass over the several-wallet and Forgot PIN paths: adopting
/// unlisted keys beside the legacy envelope, the erase's light-client script
/// clear and other-network database, the confirmation's counts, settings
/// cleared on a retried erase, a journal entry still waiting, and the
/// reinstall hint without a PIN. Throwaway Keychain services, Secure Enclave
/// namespace, folders and defaults suite.
@MainActor
final class MultiWalletHardeningTests: XCTestCase {
    let a = WalletKeyID("A1")!
    let b = WalletKeyID("B2")!
    let n = WalletKeyID("N4")!
    let x = WalletKeyID("X3")!
    let y = WalletKeyID("Y5")!

    static let thirdBundle = PocketNode.WalletKeyBundle(privateKeyHex: String(repeating: "2", count: 64), mnemonic: nil)

    private var keyService: String!
    private var pinService: String!
    private var keyKeychain: KeychainStore!
    private var pinKeychain: KeychainStore!
    private var wrappers: TestKeyWrappers!
    private var directory: URL!
    private var walletStore: WalletStore!
    private var suiteName: String!
    private var defaults: UserDefaults!
    private var lock: WalletWriteLock!
    private var keyStore: WalletKeyStore!
    private var gate: LaunchGate!
    private var ids: WalletIDQueue!
    private var creator: WalletCreator!

    override func setUp() async throws {
        let token = UUID().uuidString.prefix(8)
        keyService = "com.rjnr.pocketnode.tests.harden.keys.\(token)"
        pinService = "com.rjnr.pocketnode.tests.harden.pin.\(token)"
        keyKeychain = KeychainStore(service: keyService)
        pinKeychain = KeychainStore(service: pinService)
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.harden-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        suiteName = "com.rjnr.pocketnode.tests.harden.prefs.\(token)"
        defaults = UserDefaults(suiteName: suiteName)
        lock = WalletWriteLock()
        let url = walletStore.fileURL
        keyStore = WalletKeyStore(
            keychain: keyKeychain, wrappers: wrappers, ensureInstallCleared: { true },
            listedWallets: { WalletStore.listedWallets(at: url) }
        )
        gate = LaunchGate(
            walletStore: walletStore, walletKeyStore: keyStore, keyKeychain: keyKeychain, pinKeychain: pinKeychain,
            preferences: preferences, biometrics: StubBiometrics(availability: .unavailable), pinCost: .testing,
            writeLock: lock
        )
        ids = WalletIDQueue()
        let ids = ids!
        creator = WalletCreator(
            keyStore: keyStore, walletStore: walletStore, now: { 1_700_000_000_000 },
            newWalletID: { ids.next() }, writeLock: lock,
            mayAdd: { [weak self] in await self?.gate.mayAddWallet() ?? false }
        )
    }

    override func tearDown() async throws {
        try? keyKeychain.deleteAll()
        try? pinKeychain.deleteAll()
        wrappers.deleteAllKeys(ids: [a, b, n, x, y])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
    }

    // MARK: - Helpers

    private var preferences: UserDefaultsPreferences { UserDefaultsPreferences(defaults: defaults) }
    private var fixtures: LegacyFixtures { LegacyFixtures(keychainService: keyService, wrappers: wrappers) }

    private func makeReset(data: any LocalWalletDataErasing) -> LocalWalletReset {
        LocalWalletReset(
            walletStore: walletStore, walletKeyStore: keyStore, keyKeychain: keyKeychain, pinKeychain: pinKeychain,
            preferences: preferences, auth: gate.auth, data: data, writeLock: lock,
            protectedDataAvailable: { true }, clearMemory: {}, clearJournal: {}
        )
    }

    private func record(_ id: WalletKeyID) -> WalletRecord {
        WalletRecord(
            id: id.rawValue, name: "W-\(id.rawValue)", type: WalletCreator.typeRawKey,
            mainnetAddress: "ckb1-\(id.rawValue)", testnetAddress: "ckt1-\(id.rawValue)", createdAt: 1
        )
    }

    /// Plants `bundle` as a legacy envelope, then moves it to `adopted.<id>`.
    private func plantAdopted(_ bundle: PocketNode.WalletKeyBundle, for id: WalletKeyID, version1: Bool) async throws {
        try await fixtures.plantLegacy(bundle, version1: version1)
        let bytes = try XCTUnwrap(keyKeychain.get(account: WalletKeyAccount.legacyEnvelope))
        try keyKeychain.delete(account: WalletKeyAccount.legacyEnvelope)
        try keyKeychain.set(bytes, account: WalletKeyAccount.adopted(for: id))
    }

    private static func mainnetAddress(of bundle: PocketNode.WalletKeyBundle) -> String {
        let bytes = WalletCreator.decodePrivateKey(bundle.privateKeyHex)!
        return WalletDerivation.shared.walletInfo(privateKey: KotlinByteArray.from(bytes)).mainnetAddress
    }

    private func assertAdoptRefused(_ id: WalletKeyID, _ expected: WalletCreationError, line: UInt = #line) async {
        do {
            _ = try await creator.adoptUnlistedKeys(id: id, reason: "test")
            XCTFail("adopted", line: line)
        } catch {
            XCTAssertEqual(error as? WalletCreationError, expected, line: line)
        }
    }

    // MARK: - Adopting beside the legacy envelope

    /// Adopting a second wallet while the only listed one still lives on the
    /// legacy envelope would stop that envelope routing for it for good.
    func testAdoptingIsRefusedWhileTheActiveWalletIsOnTheLegacyEnvelope() async throws {
        try walletStore.save(record(a))
        try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [])
        // An unprovable foreign adopted copy (version 1: no label proof).
        try await plantAdopted(Self.thirdBundle, for: y, version1: true)
        try await fixtures.plantLegacy(LegacyFixtures.bundle)
        let outcome = await keyStore.migrateLegacyKeysIfNeeded(metadata: .record(a))
        XCTAssertEqual(outcome, .waiting(.foreignAdoptedCopy), "the migration cannot move it")
        let before = await keyStore.keyHealth(for: a)
        XCTAssertEqual(before, .usable)

        await assertAdoptRefused(x, .keyStorageFailed(.migrationPending))

        XCTAssertEqual(walletStore.loadState(), .loaded(WalletList(records: [record(a)], activeWalletId: a.rawValue), isReadOnly: false))
        let after = await keyStore.keyHealth(for: a)
        XCTAssertEqual(after, .usable, "the active wallet still routes to its keys")
    }

    /// Beside the legacy envelope an adopted-only id is refused, never read
    /// through the legacy rule and listed with another wallet's addresses.
    func testAnAdoptedOnlyIdBesideTheLegacyEnvelopeIsRefused() async throws {
        try walletStore.save(record(n))
        try await keyStore.storeAdditional(Self.thirdBundle, for: n, listed: [])
        try await plantAdopted(LegacyFixtures.otherBundle, for: x, version1: false)
        try await fixtures.plantLegacy(LegacyFixtures.bundle)

        await assertAdoptRefused(x, .keyStorageFailed(.migrationPending))
        XCTAssertNil(walletStore.record(id: x.rawValue))
        let unlisted = await gate.unlistedKeyIDs()
        XCTAssertEqual(unlisted, [x], "still reported for its real owner")
    }

    /// With no legacy envelope, an adopted-only id is read from its own
    /// adopted account: the record carries that account's addresses.
    func testAnAdoptedOnlyIdIsReadFromItsOwnAccount() async throws {
        try walletStore.save(record(n))
        try await keyStore.storeAdditional(Self.thirdBundle, for: n, listed: [])
        try await plantAdopted(LegacyFixtures.otherBundle, for: x, version1: false)

        let adopted = try await creator.adoptUnlistedKeys(id: x, reason: "test")

        XCTAssertEqual(adopted.mainnetAddress, Self.mainnetAddress(of: LegacyFixtures.otherBundle))
    }

    func testAdoptingIsRefusedWhileTheKeychainCannotAnswer() async throws {
        try walletStore.save(record(n))
        let refusing = FailingKeyValueStore(service: keyService)
        refusing.failAccounts(errSecInteractionNotAllowed)
        let url = walletStore.fileURL
        let locked = WalletCreator(
            keyStore: WalletKeyStore(keychain: refusing, wrappers: wrappers, listedWallets: { WalletStore.listedWallets(at: url) }),
            walletStore: walletStore, writeLock: lock
        )
        do {
            _ = try await locked.adoptUnlistedKeys(id: x, reason: "test")
            XCTFail("adopted with an unreadable Keychain")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .keyStorageFailed(.keychain(errSecInteractionNotAllowed)))
        }
    }

    /// The exact read never touches the legacy envelope.
    func testLoadExactReadsOnlyTheIdsOwnAccounts() async throws {
        try await plantAdopted(LegacyFixtures.otherBundle, for: x, version1: false)
        try await fixtures.plantLegacy(LegacyFixtures.bundle)

        let fromAdopted = try await keyStore.loadExact(for: x, reason: "test")
        XCTAssertEqual(fromAdopted.privateKeyHex, LegacyFixtures.otherBundle.privateKeyHex, "its adopted copy, not the legacy envelope")

        do {
            _ = try await keyStore.loadExact(for: y, reason: "test")
            XCTFail("read the legacy envelope under an id with no account of its own")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .notFound)
        }
    }

    /// The launch report and the adoption use one rule.
    func testTheUnlistedRuleIsShared() async throws {
        try walletStore.save(record(n))
        try await keyStore.storeAdditional(Self.thirdBundle, for: n, listed: [])
        try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [n])
        try walletStore.beginAdd(record(b))
        try await keyStore.storeAdditional(LegacyFixtures.bundle, for: b, listed: [n])

        let shared = await UnlistedKeys.ids(keyStore: keyStore, walletStore: walletStore)
        let reported = await gate.unlistedKeyIDs()
        XCTAssertEqual(shared, [x], "a pending add is not unlisted")
        XCTAssertEqual(reported, shared)
    }

    // MARK: - The erase's light-client script clear

    private func makeSync(network: NetworkType, databaseDirectory: URL) -> SyncService {
        preferences.setSelectedNetwork(network: network)
        return SyncService(
            lightClient: LightClientService(network: network, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: databaseDirectory
        )
    }

    /// With the node down at the erase, both networks keep a pending clear
    /// for their node's next ready; nothing is sent and nothing settles while
    /// the node is not running.
    func testAnEraseWithTheNodeDownLeavesTheClearPendingOnBothNetworks() async throws {
        let sync = makeSync(network: .testnet, databaseDirectory: directory.appendingPathComponent("db", isDirectory: true))
        addTeardownBlock { [sync] in await sync.shutdown() }

        await sync.quiesceForErase()

        XCTAssertTrue(preferences.isScriptClearPending(network: .testnet), "this network: the node was down")
        XCTAssertTrue(preferences.isScriptClearPending(network: .mainnet), "the other network: its node never ran")
        await sync.settleScriptClearIfPending()
        XCTAssertTrue(preferences.isScriptClearPending(network: .testnet), "still pending until a node answers")
    }

    func testThePendingClearIsNotWalletDataAndSurvivesTheSettingsErase() {
        preferences.setScriptClearPending(true, network: .mainnet)
        preferences.clearAllWalletSettings()
        XCTAssertTrue(preferences.isScriptClearPending(network: .mainnet))
        preferences.setScriptClearPending(false, network: .mainnet)
        XCTAssertFalse(preferences.isScriptClearPending(network: .mainnet))
    }

    // MARK: - The other network's database

    private func execute(_ sql: String, at path: String) {
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(path, &db), SQLITE_OK)
        XCTAssertEqual(sqlite3_exec(db, sql, nil, nil, nil), SQLITE_OK, sql)
        sqlite3_close(db)
    }

    private func count(_ table: String, at path: String) -> Int {
        var db: OpaquePointer?
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement); sqlite3_close(db) }
        guard sqlite3_open(path, &db) == SQLITE_OK,
              sqlite3_prepare_v2(db, "SELECT COUNT(*) FROM \(table)", -1, &statement, nil) == SQLITE_OK,
              sqlite3_step(statement) == SQLITE_ROW
        else { return -1 }
        return Int(sqlite3_column_int64(statement, 0))
    }

    /// The other network's database is erased in place: its wallet rows go,
    /// its contacts stay, and the file is never deleted.
    func testTheOtherNetworksDatabaseIsErasedInPlaceAndKeepsItsContacts() async throws {
        let dbDir = directory.appendingPathComponent("db", isDirectory: true)
        let otherPath = SyncService.databasePath(network: .mainnet, in: dbDir)
        let seed = createIosPocketNodeCoreDatabase(path: otherPath, queryContext: SharedRuntime.shared.defaultContext)
        _ = try await seed.contacts().count()
        seed.close()
        execute(
            "INSERT INTO contacts (id, walletId, name, address, network, notes, tags, createdAt, updatedAt, lastUsedAt, useCount) " +
                "VALUES ('c1', 'w1', 'alice', 'ckb1alice', 'MAINNET', NULL, NULL, 1, 2, NULL, 0)",
            at: otherPath
        )
        execute("INSERT INTO sync_start VALUES ('w1', 'MAINNET', 1, 3)", at: otherPath)
        let sync = makeSync(network: .testnet, databaseDirectory: dbDir)
        addTeardownBlock { [sync] in await sync.shutdown() }

        await sync.eraseLocalData()

        XCTAssertTrue(FileManager.default.fileExists(atPath: otherPath))
        XCTAssertEqual(count("contacts", at: otherPath), 1, "the address book is kept")
        XCTAssertEqual(count("sync_start", at: otherPath), 0, "the wallet rows are gone")
    }

    /// One that cannot be opened as this build's database is left alone and
    /// its network's script clear stays pending.
    func testAnOtherNetworkDatabaseThatCannotBeOpenedIsLeftAlone() async throws {
        let dbDir = directory.appendingPathComponent("db", isDirectory: true)
        let otherPath = SyncService.databasePath(network: .mainnet, in: dbDir)
        execute("CREATE TABLE contacts (id TEXT PRIMARY KEY, name TEXT); INSERT INTO contacts VALUES ('c1','alice'); PRAGMA user_version = 99;", at: otherPath)
        let sync = makeSync(network: .testnet, databaseDirectory: dbDir)
        addTeardownBlock { [sync] in await sync.shutdown() }

        await sync.eraseLocalData()

        XCTAssertTrue(FileManager.default.fileExists(atPath: otherPath), "never deleted")
        XCTAssertEqual(count("contacts", at: otherPath), 1)
        XCTAssertTrue(preferences.isScriptClearPending(network: .mainnet))
    }

    func testAnOtherNetworkDatabaseThatIsNotThereIsNotCreated() async throws {
        let dbDir = directory.appendingPathComponent("db", isDirectory: true)
        let sync = makeSync(network: .testnet, databaseDirectory: dbDir)
        addTeardownBlock { [sync] in await sync.shutdown() }

        await sync.eraseLocalData()

        XCTAssertFalse(FileManager.default.fileExists(atPath: SyncService.databasePath(network: .mainnet, in: dbDir)))
    }

    // MARK: - The confirmation's counts

    func testKeysWithNoListAreEveryWalletNeverZero() async throws {
        try await keyStore.store(LegacyFixtures.bundle, for: a)
        let summary = await makeReset(data: FakeWalletDataEraser(keychain: keyKeychain)).summary()

        XCTAssertFalse(summary.isComplete)
        XCTAssertEqual(AuthCopy.forgotPinConfirmTitle(summary), "Erase every wallet on this iPhone?")
        XCTAssertEqual(AuthCopy.forgotPinConfirmMessage(summary), "This cannot be undone. Some wallets may not be backed up.")
    }

    func testANewerBuildsListIsEveryWallet() async throws {
        var doc = try JSONSerialization.jsonObject(with: JSONEncoder().encode(record(a))) as! [String: Any]
        doc["format"] = 3
        doc["wallets"] = [["id": "A1"], ["id": "B2"], ["id": "X3"]]
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try JSONSerialization.data(withJSONObject: doc).write(to: walletStore.fileURL)
        for (id, bundle) in [(a, LegacyFixtures.bundle), (b, LegacyFixtures.otherBundle), (x, Self.thirdBundle)] {
            try await keyStore.storeAdditional(bundle, for: id, listed: [])
        }

        let summary = await makeReset(data: FakeWalletDataEraser(keychain: keyKeychain)).summary()

        XCTAssertFalse(summary.isComplete)
        XCTAssertEqual(summary.walletCount, 3, "the envelopes count too")
        XCTAssertEqual(AuthCopy.forgotPinConfirmTitle(summary), "Erase every wallet on this iPhone?")
    }

    func testUnlistedKeysBesideAListAreCountedAndFlagged() async throws {
        try walletStore.save(record(n))
        try await keyStore.storeAdditional(Self.thirdBundle, for: n, listed: [])
        try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [n])

        let summary = await makeReset(data: FakeWalletDataEraser(keychain: keyKeychain)).summary()

        XCTAssertEqual(summary.walletCount, 2)
        XCTAssertFalse(summary.isComplete)
        XCTAssertEqual(AuthCopy.forgotPinConfirmMessage(summary), "This cannot be undone. Some wallets may not be backed up.")
    }

    func testAWholeListIsCountedExactly() async throws {
        try walletStore.save(record(n))
        try await keyStore.storeAdditional(Self.thirdBundle, for: n, listed: [])

        let summary = await makeReset(data: FakeWalletDataEraser(keychain: keyKeychain)).summary()

        XCTAssertEqual(summary, LocalWalletReset.Summary(walletCount: 1, notBackedUp: 0, isComplete: true))
        XCTAssertEqual(AuthCopy.forgotPinConfirmTitle(summary), "Erase this wallet?")
    }

    // MARK: - Settings on a retried erase

    func testARetriedEraseStillClearsEveryWalletsSettings() async throws {
        ids.push(a)
        _ = try await creator.importMnemonic(words: WalletCreatorTests.testPhrase, name: "A")
        try await gate.auth.setPin("123456")
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: a.rawValue)
        preferences.setGapLimitSignalDetected(detected: true, network: .mainnet, walletId: a.rawValue)
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: nil)

        let data = FakeWalletDataEraser(keychain: keyKeychain)
        let keychain = keyKeychain!
        let stray = WalletKeyID("Z9")!
        data.duringDataErase = { try? keychain.set(Data([1]), account: WalletKeyAccount.envelope(for: stray)) }
        do {
            try await makeReset(data: data).eraseEverything()
            XCTFail("the first run should stop at the PIN")
        } catch {
            XCTAssertEqual(error as? LocalWalletReset.Failure, .pinRemains)
        }
        data.duringDataErase = nil
        try keyKeychain.delete(account: WalletKeyAccount.envelope(for: stray))
        // A setting the first run's clear could have missed.
        preferences.setSyncMode(mode: .recent, network: .mainnet, walletId: "C7")

        try await makeReset(data: data).eraseEverything()

        XCTAssertNil(preferences.getSyncModeOrNull(network: .testnet, walletId: a.rawValue))
        XCTAssertFalse(preferences.isGapLimitSignalDetected(network: .mainnet, walletId: a.rawValue))
        XCTAssertNil(preferences.getSyncModeOrNull(network: .mainnet, walletId: "C7"), "cleared by shape, not by a list that is gone")
        XCTAssertEqual(preferences.getSyncModeOrNull(network: .testnet, walletId: nil), .recent, "network-wide settings are kept")
    }

    // MARK: - A journal entry still waiting

    func testAPhraseWhoseAddIsStillWaitingSaysSo() async throws {
        ids.push(a)
        _ = try await creator.importMnemonic(words: WalletCreatorTests.testPhrase, name: "A")
        try await gate.auth.setPin("123456")

        let seed = Bip39.shared.toSeed(words: MultiWalletSecurityTests.secondPhrase, passphrase: "")
        let key = Bip32.shared.deriveCkbPrivateKey(seed: seed, accountIndex: 0, chainIndex: 0, addressIndex: 0)
        let info = WalletDerivation.shared.walletInfo(privateKey: key)
        let pending = WalletRecord(
            id: b.rawValue, name: "P", type: WalletCreator.typeMnemonic,
            mainnetAddress: info.mainnetAddress, testnetAddress: info.testnetAddress, createdAt: 1
        )
        try walletStore.beginAdd(pending)
        // A malformed account keeps the envelope lookup from confirming an absence.
        try keyKeychain.set(Data([1]), account: "wallet.envelope.a.b")

        await gate.settlePendingWallets()
        XCTAssertEqual(walletStore.pendingAdds().map(\.id), [b.rawValue], "an unknown answer waits")

        ids.push(x)
        do {
            _ = try await creator.addImportedWallet(words: MultiWalletSecurityTests.secondPhrase, name: "Again")
            XCTFail("added beside its own pending entry")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .walletBeingAdded)
            XCTAssertEqual(OnboardingViewModel.message(for: error), "This wallet is still being added. Try again in a moment.")
        }
    }

    /// A confirmed absence (readable, nothing malformed) drops the entry, so
    /// the phrase can be added again.
    func testAnEntryWhoseKeysAreConfirmedAbsentIsDroppedAndTheAddWorks() async throws {
        ids.push(a)
        _ = try await creator.importMnemonic(words: WalletCreatorTests.testPhrase, name: "A")
        try await gate.auth.setPin("123456")
        ids.push(b)
        let added = try await creator.addImportedWallet(words: MultiWalletSecurityTests.secondPhrase, name: "B")
        // Back to the state of an add killed before its keys landed.
        try walletStore.mutate { $0.records.removeAll { $0.id == added.record.id } }
        try keyKeychain.delete(account: WalletKeyAccount.envelope(for: b))
        try walletStore.beginAdd(added.record)

        await gate.settlePendingWallets()
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)

        ids.push(x)
        let again = try await creator.addImportedWallet(words: MultiWalletSecurityTests.secondPhrase, name: "Again")
        XCTAssertEqual(again.record.id, x.rawValue)
    }

    // MARK: - The reinstall hint without a PIN

    func testTheHintWithoutAPinIsTheReinstallAdvice() async throws {
        try await keyStore.store(LegacyFixtures.bundle, for: a)
        let route = await gate.restoreRoute()
        XCTAssertEqual(route, .restore(.rebuildMetadata), "a rebuild runs with no PIN")
        gate.auth.lock()
        XCTAssertFalse(gate.auth.isGated, "no lock screen without a PIN, so no Forgot PIN")

        XCTAssertEqual(
            OnboardingViewModel.reinstallHint(hasPin: false),
            "If this keeps failing, delete Pocket Node, install it again and restore with your recovery phrase."
        )
        XCTAssertFalse(OnboardingViewModel.reinstallHint(hasPin: false).contains("Forgot PIN"))
        XCTAssertTrue(OnboardingViewModel.reinstallHint(hasPin: true).contains("Forgot PIN"))
    }

    /// The restore screen has no lock control, so the with-PIN hint says how
    /// to reach the lock screen; beside other wallets it offers switching
    /// first, so a healthy wallet is not erased for this one's sake.
    func testTheWithPinHintNamesAWayThereAndOffersTheOtherWalletsFirst() async throws {
        let record = WalletRecord(
            id: "A1", name: "A", type: WalletCreator.typeMnemonic,
            mainnetAddress: "ckb1", testnetAddress: "ckt1", createdAt: 0
        )
        let model = OnboardingViewModel(
            creator: creator, restoring: record, hasPin: { true },
            retryUnlock: { throw WalletCreationError.keyStorageFailed(.authenticationFailed) }
        )
        for _ in 0..<3 { await model.retryUnlock() }
        XCTAssertTrue(model.canRetryUnlock && model.showsReinstallHint, "the restore screen shows the hint")
        XCTAssertFalse(model.isUnsupportedRestore, "and this screen has no lock control")

        XCTAssertEqual(
            model.reinstallHintText,
            "If this keeps failing, close Pocket Node, open it again and use Forgot PIN on the lock screen to erase this iPhone's wallets, then restore each one from its recovery phrase."
        )

        model.offerSwitch(to: [.init(id: "B2", name: "B")], listedWalletCount: 2) { _ in .refused }
        XCTAssertEqual(
            model.reinstallHintText,
            "If this keeps failing, use a different wallet for now, or close Pocket Node, open it again and use Forgot PIN on the lock screen to erase this iPhone's wallets, then restore each one from its recovery phrase."
        )
        for hint in [model.reinstallHintText, OnboardingViewModel.reinstallHint(hasPin: true)] {
            XCTAssertFalse(hint.contains("lock Pocket Node"))
            XCTAssertFalse(hint.contains("\u{2014}"))
        }
    }
}
