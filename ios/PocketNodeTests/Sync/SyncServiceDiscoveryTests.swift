@preconcurrency import PocketNodeCore
import SQLite3
import XCTest

@testable import PocketNode

/// What the sync layer does with sub-account discovery candidates: record them
/// on both networks' databases (insert-ignore, best effort), move a slot to
/// restored or back to pending on both, and read the found ones from the open
/// network only.
@MainActor
final class SyncServiceDiscoveryTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.syncDiscovery.prefs"

    private var directory: URL!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.syncDiscovery-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
    }

    override func tearDown() async throws {
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    /// A testnet address whose lock decodes: the parent "P" of the copyProgress tests.
    private let parentAddress = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn"

    /// The light client ``makeSync()`` builds the service over.
    private var api: GatedCapacityApi!

    /// A light client that is not running but answers `get_scripts` with an
    /// empty set: no script is registered and no sync record is readable, so
    /// a parent has no sync position until ``parentScanned(to:)`` gives it a cursor.
    private func makeSync() -> SyncService {
        let api = GatedCapacityApi()
        api.scriptsJson = "[]"
        self.api = api
        let sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: api,
            preferences: preferences,
            databaseDirectory: directory
        )
        addTeardownBlock { [sync] in await sync.shutdown() }
        return sync
    }

    /// Activates the parent "P", so copyProgress can read its lock from the wallet list.
    private func activateParent(_ sync: SyncService) {
        sync.activate(list: WalletList(
            records: [WalletRecord(
                id: "P", name: "Wallet", type: WalletCreator.typeMnemonic,
                derivationPath: WalletCreator.derivationPath,
                mainnetAddress: "", testnetAddress: parentAddress, createdAt: 0, lastActiveAt: 0
            )],
            activeWalletId: "P"
        ))
    }

    private func path(_ network: NetworkType) -> String {
        SyncService.databasePath(network: network, in: directory)
    }

    private func execute(_ sql: String, at path: String, file: StaticString = #filePath, line: UInt = #line) {
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(path, &db), SQLITE_OK, file: file, line: line)
        XCTAssertEqual(sqlite3_exec(db, sql, nil, nil, nil), SQLITE_OK, sql, file: file, line: line)
        sqlite3_close(db)
    }

    private func count(where clause: String = "1", at path: String) -> Int {
        var db: OpaquePointer?
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement); sqlite3_close(db) }
        guard sqlite3_open(path, &db) == SQLITE_OK,
              sqlite3_prepare_v2(db, "SELECT COUNT(*) FROM sub_account_candidates WHERE \(clause)", -1, &statement, nil) == SQLITE_OK,
              sqlite3_step(statement) == SQLITE_ROW
        else { return -1 }
        return Int(sqlite3_column_int64(statement, 0))
    }

    private func state(of index: Int, parent: String = "P", at path: String) -> String? {
        var db: OpaquePointer?
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement); sqlite3_close(db) }
        guard sqlite3_open(path, &db) == SQLITE_OK,
              sqlite3_prepare_v2(
                db, "SELECT state FROM sub_account_candidates WHERE parentWalletId = '\(parent)' AND accountIndex = \(index)",
                -1, &statement, nil
              ) == SQLITE_OK,
              sqlite3_step(statement) == SQLITE_ROW,
              let text = sqlite3_column_text(statement, 0)
        else { return nil }
        return String(cString: text)
    }

    private func candidates(_ range: ClosedRange<Int> = 1...10) -> [DiscoveryCandidate] {
        range.map { DiscoveryCandidate(accountIndex: $0, scriptArgs: "0x" + String(format: "%02x", $0).padding(toLength: 40, withPad: "ab", startingAt: 0)) }
    }

    /// Creates the v3 schema at `path`.
    private func createDatabase(at path: String) async throws {
        let db = createIosPocketNodeCoreDatabase(path: path, queryContext: SharedRuntime.shared.defaultContext)
        _ = try await db.contacts().count()
        db.close()
    }

    // MARK: - recordCandidates

    func testRecordingWritesTheSlotsToBothNetworksDatabases() async throws {
        let testnet = path(.testnet), mainnet = path(.mainnet)
        let sync = makeSync()

        await sync.recordCandidates(parentId: "P", candidates: candidates())

        for db in [testnet, mainnet] {
            XCTAssertEqual(count(where: "parentWalletId = 'P'", at: db), 10, "ten slots in \(db)")
            XCTAssertEqual(count(where: "state = 'PENDING'", at: db), 10)
            XCTAssertEqual(count(where: "accountIndex = 0", at: db), 0, "no chain-axis slot")
            XCTAssertEqual(count(where: "derivationPath NOT LIKE \"m/44'/309'/%'/0/0\"", at: db), 0)
            XCTAssertEqual(count(where: "registeredFromBlock = 0", at: db), 10)
        }
    }

    func testARepeatNeverResetsAFoundOrRestoredSlot() async throws {
        let sync = makeSync()
        await sync.recordCandidates(parentId: "P", candidates: candidates(1...3))
        for db in [path(.testnet), path(.mainnet)] {
            execute("UPDATE sub_account_candidates SET state = 'FOUND' WHERE accountIndex = 1", at: db)
            execute("UPDATE sub_account_candidates SET state = 'RESTORED' WHERE accountIndex = 2", at: db)
        }

        await sync.recordCandidates(parentId: "P", candidates: candidates(1...3))

        for db in [path(.testnet), path(.mainnet)] {
            XCTAssertEqual(state(of: 1, at: db), "FOUND")
            XCTAssertEqual(state(of: 2, at: db), "RESTORED")
            XCTAssertEqual(state(of: 3, at: db), "PENDING")
            XCTAssertEqual(count(at: db), 3)
        }
    }

    func testAWriteThatFailsOnTheOtherNetworkIsBestEffortAndTheOpenOneStillLands() async throws {
        // A directory where the other network's database file should be: it
        // cannot be opened as a database.
        let mainnet = path(.mainnet)
        try FileManager.default.createDirectory(atPath: mainnet, withIntermediateDirectories: true)
        let sync = makeSync()

        await sync.recordCandidates(parentId: "P", candidates: candidates(1...4))

        XCTAssertEqual(count(at: path(.testnet)), 4, "the open network's slots are there")
    }

    func testRecordingNothingTouchesNoDatabase() async throws {
        let sync = makeSync()
        await sync.recordCandidates(parentId: "P", candidates: [])
        XCTAssertFalse(FileManager.default.fileExists(atPath: path(.mainnet)), "the other network's file was not created for nothing")
    }

    // MARK: - markCandidateRestored and resetCandidate

    func testMarkingRestoredAndResettingMoveTheSlotOnBothNetworks() async throws {
        let sync = makeSync()
        await sync.recordCandidates(parentId: "P", candidates: candidates(1...3))
        await sync.recordCandidates(parentId: "Q", candidates: candidates(1...1))

        await sync.markCandidateRestored(parentId: "P", accountIndex: 2)
        for db in [path(.testnet), path(.mainnet)] {
            XCTAssertEqual(state(of: 2, at: db), "RESTORED")
            XCTAssertEqual(state(of: 1, at: db), "PENDING")
            XCTAssertEqual(state(of: 1, parent: "Q", at: db), "PENDING", "another parent's slot is left alone")
        }

        await sync.resetCandidate(parentId: "P", accountIndex: 2)
        for db in [path(.testnet), path(.mainnet)] {
            XCTAssertEqual(state(of: 2, at: db), "PENDING", "a removed account can be found again")
        }
    }

    func testMarkingASlotThatIsNotThereCreatesNothingAndDoesNotCreateTheOtherDatabase() async throws {
        let sync = makeSync()
        await sync.markCandidateRestored(parentId: "P", accountIndex: 4)
        await sync.resetCandidate(parentId: "P", accountIndex: 4)
        XCTAssertEqual(count(at: path(.testnet)), 0)
        XCTAssertFalse(FileManager.default.fileExists(atPath: path(.mainnet)))
    }

    // MARK: - foundCandidates and hasCandidates

    func testFoundCandidatesComeFromTheOpenNetworkOnly() async throws {
        let sync = makeSync()
        await sync.recordCandidates(parentId: "P", candidates: candidates(1...3))
        // Account 2 is FOUND on mainnet only; account 3 on testnet only.
        execute("UPDATE sub_account_candidates SET state = 'FOUND' WHERE accountIndex = 2", at: path(.mainnet))
        execute("UPDATE sub_account_candidates SET state = 'FOUND' WHERE accountIndex = 3", at: path(.testnet))

        let found = await sync.foundCandidates()

        XCTAssertEqual(found, [FoundCandidate(parentId: "P", accountIndex: 3)], "the other network's stale state never shows")
    }

    func testHasCandidatesReadsTheOpenNetworkForOneParent() async throws {
        let sync = makeSync()
        let before = await sync.hasCandidates(parentId: "P")
        XCTAssertFalse(before)
        await sync.recordCandidates(parentId: "P", candidates: candidates(1...2))
        let after = await sync.hasCandidates(parentId: "P")
        let other = await sync.hasCandidates(parentId: "Q")
        XCTAssertTrue(after)
        XCTAssertFalse(other)
    }

    // MARK: - copyProgress (a restored account never starts above its own scan)

    private func start(of wallet: String, at path: String) -> Int? {
        var db: OpaquePointer?
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement); sqlite3_close(db) }
        guard sqlite3_open(path, &db) == SQLITE_OK,
              sqlite3_prepare_v2(
                db, "SELECT startBlock FROM sync_start WHERE walletId = '\(wallet)'",
                -1, &statement, nil
              ) == SQLITE_OK,
              sqlite3_step(statement) == SQLITE_ROW
        else { return nil }
        return Int(sqlite3_column_int64(statement, 0))
    }

    /// The light client lists the parent's lock with its cursor at `block`.
    private func parentScanned(to block: Int64) throws {
        let lock = try XCTUnwrap(AddressUtils.shared.parseAddress(address: parentAddress))
        api.scriptsJson = #"[{"script":{"code_hash":"\#(lock.codeHash)","hash_type":"\#(lock.hashType)","args":"\#(lock.args)"},"#
            + #""script_type":"lock","block_number":"0x\#(String(block, radix: 16))"}]"#
    }

    /// The reviewer's probe: candidate registered at 100k, parent scanned to 299k. The
    /// candidate's live cursor is unknown here, so the registration start is the
    /// candidate's own progress.
    func testARestoredAccountStartsAtItsOwnRegistrationNotTheParentsHeight() async throws {
        let sync = makeSync()
        activateParent(sync)
        await sync.recordCandidates(parentId: "P", candidates: candidates(1...2))
        let db = path(.testnet)
        execute("UPDATE sub_account_candidates SET registeredFromBlock = 100000 WHERE accountIndex = 1", at: db)
        execute("INSERT INTO sync_start VALUES ('P', 'TESTNET', 250000, 3)", at: db)
        try parentScanned(to: 299_000)

        await sync.copyProgress(from: "P", to: "C1", accountIndex: 1)

        let child = try XCTUnwrap(start(of: "C1", at: db))
        XCTAssertEqual(child, 100_000, "never the parent's 299000 or its 250000 start")
    }

    func testAnAccountLevelWithTheParentTakesTheParentsHeight() async throws {
        let sync = makeSync()
        activateParent(sync)
        await sync.recordCandidates(parentId: "P", candidates: candidates(1...1))
        let db = path(.testnet)
        execute("UPDATE sub_account_candidates SET registeredFromBlock = 400000 WHERE accountIndex = 1", at: db)
        execute("INSERT INTO sync_start VALUES ('P', 'TESTNET', 250000, 3)", at: db)
        try parentScanned(to: 299_000)

        await sync.copyProgress(from: "P", to: "C1", accountIndex: 1)

        // The lower of the parent's position (299000) and the parent's start.
        XCTAssertEqual(start(of: "C1", at: db), 250_000)
    }

    func testNothingIsCopiedWhenTheAccountsOwnProgressIsUnknownOrTheParentHasNoRow() async throws {
        let sync = makeSync()
        activateParent(sync)
        await sync.recordCandidates(parentId: "P", candidates: candidates(1...1))
        let db = path(.testnet)
        execute("INSERT INTO sync_start VALUES ('P', 'TESTNET', 250000, 3)", at: db)
        try parentScanned(to: 299_000)

        await sync.copyProgress(from: "P", to: "C1", accountIndex: 1)
        XCTAssertNil(start(of: "C1", at: db), "registeredFromBlock 0 and no cursor: no start is seeded")

        await sync.copyProgress(from: "NOPE", to: "C2", accountIndex: 1)
        XCTAssertNil(start(of: "C2", at: db))
        await sync.copyProgress(from: "P", to: "C3", accountIndex: 9)
        XCTAssertNil(start(of: "C3", at: db), "no candidate at that index")
    }

    /// With no sync record and no cursor the parent's start choice stands in for
    /// its position: the account is seeded at the parent's start, not left unseeded.
    func testTheParentStartStandsInWhenTheParentHasNoSyncPosition() async throws {
        let sync = makeSync()
        activateParent(sync)
        await sync.recordCandidates(parentId: "P", candidates: candidates(1...1))
        let db = path(.testnet)
        execute("UPDATE sub_account_candidates SET registeredFromBlock = 400000 WHERE accountIndex = 1", at: db)
        execute("INSERT INTO sync_start VALUES ('P', 'TESTNET', 250000, 3)", at: db)

        await sync.copyProgress(from: "P", to: "C1", accountIndex: 1)

        XCTAssertEqual(start(of: "C1", at: db), 250_000)
    }

    func testTheScanNotNeededMarkRoundTripsPerWallet() {
        let sync = makeSync()
        let id = "mark-\(UUID().uuidString)"
        defer { UserDefaults.standard.removeObject(forKey: "pocketnode.discovery.noScan.\(id)") }
        XCTAssertFalse(sync.isScanNotNeeded(id))
        sync.markScanNotNeeded(id)
        XCTAssertTrue(sync.isScanNotNeeded(id))
        XCTAssertFalse(sync.isScanNotNeeded("other-\(id)"))
    }

    func testCopyProgressUsesTheThrowingStartStore() throws {
        let source = try String(contentsOf: SourceFiles.app("Services/Sync/SyncService.swift"), encoding: .utf8)
        let start = try XCTUnwrap(source.range(of: "func copyProgress(from parentId: String"))
        let body = String(source[start.lowerBound...].prefix(3000))
        XCTAssertTrue(body.contains("startStore.get("))
        XCTAssertTrue(body.contains("startStore.seed("))
        XCTAssertTrue(body.contains("startStore.lower("))
        XCTAssertFalse(body.contains("getAllForNetwork"))
        XCTAssertFalse(body.contains(".upsert("))
    }

    func testTheSyncServiceBuildsTheReconcilerOverTheLightClientProbe() throws {
        let source = try String(contentsOf: SourceFiles.app("Services/Sync/SyncService.swift"), encoding: .utf8)
        XCTAssertTrue(source.contains("reconciler: SubAccountReconciler("))
        XCTAssertTrue(source.contains("LightClientActivityProbe(api: api"))
    }
}
