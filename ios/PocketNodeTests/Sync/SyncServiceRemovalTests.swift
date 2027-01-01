@preconcurrency import PocketNodeCore
import SQLite3
import XCTest

@testable import PocketNode

/// What the sync layer does for a removed wallet: delete its rows from both
/// networks' databases and nothing else, wait for the node to stop watching
/// it, and wait for the next wallet's activation.
@MainActor
final class SyncServiceRemovalTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.syncRemoval.prefs"

    private var directory: URL!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!

    private let addressA = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn"
    private let addressB = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgcexzrj"

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.syncRemoval-\(UUID().uuidString)")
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

    private func makeSync() -> SyncService {
        let sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
        addTeardownBlock { [sync] in await sync.shutdown() }
        return sync
    }

    private func path(_ network: NetworkType) -> String {
        SyncService.databasePath(network: network, in: directory)
    }

    /// Creates the v3 schema at `path`.
    private func createDatabase(at path: String) async throws {
        let db = createIosPocketNodeCoreDatabase(path: path, queryContext: SharedRuntime.shared.defaultContext)
        _ = try await db.contacts().count()
        db.close()
    }

    private func execute(_ sql: String, at path: String, file: StaticString = #filePath, line: UInt = #line) {
        var db: OpaquePointer?
        XCTAssertEqual(sqlite3_open(path, &db), SQLITE_OK, file: file, line: line)
        XCTAssertEqual(sqlite3_exec(db, sql, nil, nil, nil), SQLITE_OK, sql, file: file, line: line)
        sqlite3_close(db)
    }

    private func count(_ table: String, where clause: String = "1", at path: String) -> Int {
        var db: OpaquePointer?
        var statement: OpaquePointer?
        defer { sqlite3_finalize(statement); sqlite3_close(db) }
        guard sqlite3_open(path, &db) == SQLITE_OK,
              sqlite3_prepare_v2(db, "SELECT COUNT(*) FROM \(table) WHERE \(clause)", -1, &statement, nil) == SQLITE_OK,
              sqlite3_step(statement) == SQLITE_ROW
        else { return -1 }
        return Int(sqlite3_column_int64(statement, 0))
    }

    /// Rows for `w` in the wallet-scoped tables that take plain inserts.
    private func seed(wallet w: String, at path: String, network: String) {
        execute("INSERT INTO sync_start VALUES ('\(w)', '\(network)', 1, 3)", at: path)
        execute("INSERT INTO balance_cache VALUES ('\(w)', '\(network)', 'a', '0x1', '1', '0x1', 1)", at: path)
        execute("INSERT INTO pending_dao_unlocks VALUES ('0xw\(w)', '0x1', '0xu', '\(w)', '\(network)', 4)", at: path)
        execute("INSERT INTO pending_dao_withdraws VALUES ('0xd\(w)', '0x2', '0xwt', '\(w)', '\(network)', 5)", at: path)
        execute("INSERT INTO wallets (walletId, name, type, derivationPath, parentWalletId, accountIndex, mainnetAddress, testnetAddress, isActive, createdAt, lastActiveAt, colorIndex) VALUES ('\(w)', 'n', 'raw_key', NULL, NULL, 0, '', '', 0, 0, 0, 0)", at: path)
        execute("INSERT INTO sub_account_candidates (parentWalletId, derivationPath, accountIndex, scriptArgs, state, createdAt, registeredFromBlock) VALUES ('\(w)', \"m/44'/309'/1'/0/0\", 1, '0xargs\(w)', 'PENDING', 1, 0)", at: path)
        execute("INSERT INTO contacts (id, walletId, name, address, network, notes, tags, createdAt, updatedAt, lastUsedAt, useCount) VALUES ('c-\(w)', '\(w)', 'alice', 'ckt1alice\(w)', '\(network)', NULL, NULL, 1, 2, NULL, 0)", at: path)
        execute("INSERT INTO header_cache VALUES ('0xh\(w)', '0x10', '0xep', '0x5', '0xdao', '\(network)', 3)", at: path)
    }

    private let wallet = ["sync_start", "balance_cache", "pending_dao_unlocks", "pending_dao_withdraws", "wallets"]

    // MARK: - purgeWallet

    func testPurgingAWalletDeletesOnlyItsRowsOnBothNetworks() async throws {
        let testnet = path(.testnet), mainnet = path(.mainnet)
        try await createDatabase(at: testnet)
        try await createDatabase(at: mainnet)
        for w in ["w1", "w2"] {
            seed(wallet: w, at: testnet, network: "TESTNET")
            seed(wallet: w, at: mainnet, network: "MAINNET")
        }
        let sync = makeSync()

        let clean = await sync.purgeWallet("w1")

        XCTAssertEqual(clean, ["testnet", "mainnet"])
        for db in [testnet, mainnet] {
            for table in wallet {
                let column = table == "wallets" ? "walletId" : "walletId"
                XCTAssertEqual(count(table, where: "\(column) = 'w1'", at: db), 0, "\(table) w1 in \(db)")
                XCTAssertEqual(count(table, where: "\(column) = 'w2'", at: db), 1, "\(table) w2 in \(db)")
            }
            XCTAssertEqual(count("sub_account_candidates", where: "parentWalletId = 'w1'", at: db), 0)
            XCTAssertEqual(count("sub_account_candidates", where: "parentWalletId = 'w2'", at: db), 1)
            XCTAssertEqual(count("contacts", at: db), 2, "the address book is kept")
            XCTAssertEqual(count("header_cache", at: db), 2, "chain headers are kept")
        }
    }

    func testPurgingAWalletThatHasNoRowsIsHarmless() async throws {
        try await createDatabase(at: path(.testnet))
        let sync = makeSync()
        let clean = await sync.purgeWallet("never-existed")
        XCTAssertEqual(clean.contains("testnet"), true)
    }

    func testTheOtherNetworksMissingDatabaseIsCleanAndIsNotCreated() async throws {
        try await createDatabase(at: path(.testnet))
        let sync = makeSync()

        let clean = await sync.purgeWallet("w1")

        XCTAssertEqual(clean, ["testnet", "mainnet"])
        XCTAssertFalse(FileManager.default.fileExists(atPath: path(.mainnet)))
    }

    func testAnOtherNetworkDatabaseThatCannotBeOpenedIsLeftAloneAndNotReportedClean() async throws {
        try await createDatabase(at: path(.testnet))
        execute("CREATE TABLE contacts (id TEXT PRIMARY KEY, name TEXT); INSERT INTO contacts VALUES ('c1','alice'); PRAGMA user_version = 99;", at: path(.mainnet))
        let sync = makeSync()

        let clean = await sync.purgeWallet("w1")

        XCTAssertEqual(clean, ["testnet"], "the other network is retried later")
        XCTAssertTrue(FileManager.default.fileExists(atPath: path(.mainnet)), "never deleted")
        XCTAssertEqual(count("contacts", at: path(.mainnet)), 1)
    }

    func testABlankWalletIdDeletesNothing() async throws {
        let testnet = path(.testnet)
        try await createDatabase(at: testnet)
        seed(wallet: "w1", at: testnet, network: "TESTNET")
        let sync = makeSync()

        _ = await sync.purgeWallet("")

        XCTAssertEqual(count("sync_start", at: testnet), 1)
    }

    // MARK: - otherNetworkHoldings

    /// The running network is testnet here, so the other one is mainnet.
    func testTheOtherNetworksHoldingsAreReadAndLeftAsTheyWere() async throws {
        let mainnet = path(.mainnet)
        try await createDatabase(at: mainnet)
        execute("INSERT INTO pending_broadcasts (txHash, walletId, network, signedTxJson, reservedInputs, state, submittedAtTipBlock, nullCount, createdAt, lastCheckedAt) VALUES ('0xt', 'A', 'MAINNET', '{}', '[]', 'BROADCAST', 1, 0, 1, 1)", at: mainnet)
        let db = createIosPocketNodeCoreDatabase(path: mainnet, queryContext: SharedRuntime.shared.defaultContext)
        try await RoomKmpDaoCellStore(dao: db.daoCells()).upsert(row: DaoCellRow(
            txHash: "0xd", index: "0x0", capacity: 12_345, status: "DEPOSITED", depositBlockNumber: 1,
            depositBlockHash: "0xh", depositEpochHex: nil, withdrawBlockNumber: nil, withdrawBlockHash: nil,
            withdrawEpochHex: nil, compensation: 0, unlockEpochHex: nil, depositTimestamp: 0,
            network: "MAINNET", lastUpdatedAt: 0, walletId: "A"
        ))
        db.close()
        let sync = makeSync()

        let held = await sync.otherNetworkHoldings("A")
        let none = await sync.otherNetworkHoldings("B")

        XCTAssertEqual(held, OtherNetworkHoldings(daoShannons: 12_345, confirmingTxCount: 1))
        XCTAssertEqual(none, OtherNetworkHoldings())
        XCTAssertEqual(count("dao_cells", at: mainnet), 1)
        XCTAssertEqual(count("pending_broadcasts", at: mainnet), 1)
    }

    func testAMissingOtherNetworkDatabaseHoldsNothingAndIsNotCreated() async {
        let sync = makeSync()

        let held = await sync.otherNetworkHoldings("A")

        XCTAssertEqual(held, OtherNetworkHoldings())
        XCTAssertFalse(FileManager.default.fileExists(atPath: path(.mainnet)))
    }

    func testAnUnreadableOtherNetworkDatabaseIsReportedAndLeftAlone() async throws {
        let bytes = Data(repeating: 0x5a, count: 4096)
        let sync = makeSync()
        try bytes.write(to: URL(fileURLWithPath: path(.mainnet)))

        let held = await sync.otherNetworkHoldings("A")

        XCTAssertNil(held)
        XCTAssertEqual(try Data(contentsOf: URL(fileURLWithPath: path(.mainnet))), bytes)
    }

    // MARK: - applyMembershipChange

    private func record(_ id: String, address: String) -> WalletRecord {
        WalletRecord(
            id: id, name: "W\(id)", type: WalletCreator.typeMnemonic, derivationPath: WalletCreator.derivationPath,
            mainnetAddress: "", testnetAddress: address, createdAt: 0
        )
    }

    private func list(_ ids: [String], active: String = "A") -> WalletList {
        WalletList(
            records: ids.map { record($0, address: $0 == "B" ? addressB : addressA) },
            activeWalletId: active
        )
    }

    func testAMembershipChangeWithoutASyncModeReturnsAtOnceAfterPushingTheList() async {
        let sync = makeSync()
        sync.activate(list: list(["A", "B", "C"]))

        let started = ContinuousClock.now
        await sync.applyMembershipChange(list(["A", "B"]))

        XCTAssertLessThan(ContinuousClock.now - started, .seconds(2))
        XCTAssertEqual(sync.membershipReregisterRequests, 0, "nothing registered, nothing to wait for")
        XCTAssertEqual(sync.activeWalletId, "A")
    }

    /// The removal's purge waits on this call, so it must really wait for the
    /// re-registration: it is still pending after a while, and it returns when
    /// the registration ends (here: cancelled by an erase).
    func testAMembershipChangeWithAModeWaitsForTheReregistration() async throws {
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: "A")
        let sync = makeSync()
        sync.activate(list: list(["A", "B", "C"]))

        let finished = Flag()
        let waiter = Task { @MainActor in
            await sync.applyMembershipChange(self.list(["A", "B"]))
            finished.set()
        }
        try await Task.sleep(for: .milliseconds(400))
        XCTAssertEqual(sync.membershipReregisterRequests, 1)
        XCTAssertFalse(finished.value, "still waiting for the node, so the purge has not started")

        await sync.quiesceForErase()
        await waiter.value
        XCTAssertTrue(finished.value)
    }

    // MARK: - Moved off, and no gate on the membership push

    /// R2: a reroute that never started sync for the new wallet (it may not
    /// run) leaves the sync layer on the removed one, whatever the activation
    /// wait said.
    func testTheSyncLayerHasNotMovedOffAWalletItIsStillOn() {
        let sync = makeSync()
        sync.activate(list: list(["A", "B"], active: "A"))

        XCTAssertFalse(sync.hasMovedOff("A", activationFinished: true), "still on A, even with no activation to wait for")
        XCTAssertFalse(sync.hasMovedOff("B", activationFinished: false), "an unfinished wait is not moved")
        XCTAssertTrue(sync.hasMovedOff("B", activationFinished: true), "it is on A, not B")

        sync.activate(list: list(["B"], active: "B"))
        XCTAssertTrue(sync.hasMovedOff("A", activationFinished: true))
    }

    func testNothingActivatedMeansNothingToMoveOff() {
        let sync = makeSync()
        XCTAssertTrue(sync.hasMovedOff("A", activationFinished: true))
    }

    /// R3: with sync running, the membership push re-registers whatever a
    /// start gate would say; the call has no gate and never starts sync.
    func testTheMembershipPushReregistersWithNoGateInTheWay() async {
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: "A")
        let sync = makeSync()
        sync.activate(list: list(["A", "B", "C"]))

        let finished = await sync.applyMembershipChange(list(["A", "B"]), timeout: .milliseconds(300))

        XCTAssertEqual(sync.membershipReregisterRequests, 1, "re-registered before the purge")
        XCTAssertFalse(finished, "the node never starts here, so the wait ran out")
    }

    func testTheContainerDoesNotGateTheMembershipPush() throws {
        let source = try String(contentsOf: SourceFiles.app("AppContainer.swift"), encoding: .utf8)
        let start = try XCTUnwrap(source.range(of: "applyMembership:"))
        let end = try XCTUnwrap(source.range(of: "settle:", range: start.upperBound..<source.endIndex))
        XCTAssertFalse(source[start.lowerBound..<end.lowerBound].contains("maySync"))
    }

    // MARK: - awaitActivation

    func testAwaitActivationReturnsAtOnceWithNoActivation() async {
        let sync = makeSync()
        let started = ContinuousClock.now
        await sync.awaitActivation(timeout: .seconds(30))
        XCTAssertLessThan(ContinuousClock.now - started, .seconds(2))
    }

    func testAwaitActivationGivesUpAtTheTimeout() async {
        let sync = makeSync()
        sync.activate(list: list(["A", "B"]))

        let started = ContinuousClock.now
        await sync.awaitActivation(timeout: .milliseconds(300))
        let elapsed = ContinuousClock.now - started

        XCTAssertGreaterThanOrEqual(elapsed, .milliseconds(250), "it waited for the activation")
        XCTAssertLessThan(elapsed, .seconds(5), "and no longer than the timeout")
    }
}

@MainActor
private final class Flag {
    private(set) var value = false
    func set() { value = true }
}
