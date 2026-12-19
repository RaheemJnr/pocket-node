import Foundation
@preconcurrency import PocketNodeCore
import XCTest
@testable import PocketNode

@MainActor
final class SyncServiceRecoveryLifecycleTests: XCTestCase {
    private let wallet = WalletRecord(id: "fresh-wallet", name: "Fixture", type: WalletCreator.typeMnemonic,
        derivationPath: "m/44'/309'/0'/0/0",
        mainnetAddress: "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqhp5jft",
        testnetAddress: "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn",
        mnemonicBackedUp: true, createdAt: 1)

    func testFreshModeChoicesResumeAfterServiceRecreationWithoutInventedRecovery() async throws {
        for (mode, start) in [(SyncMode.theNewWallet, Int64(500_000)), (.recent, 300_000), (.custom, 123)] {
            let directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
            let suite = "sync-lifecycle-\(UUID().uuidString)"
            let defaults = UserDefaults(suiteName: suite)!
            defer { defaults.removePersistentDomain(forName: suite); try? FileManager.default.removeItem(at: directory) }
            let preferences = UserDefaultsPreferences(defaults: defaults)
            preferences.setSelectedNetwork(network: .testnet)
            let api = RecoveryLifecycleApi()
            var service = SyncService(lightClient: RecoveryLifecycleNode(), api: api, preferences: preferences, storageDirectory: directory)
            try await service.ensureVerifiedCache() // Empty handoff before a wallet is activated.
            service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
            try await service.ensureVerifiedCache()
            let accepted = await service.choose(mode: mode, customBlockHeight: mode == .custom ? 123 : nil)
            XCTAssertTrue(accepted)
            XCTAssertEqual(preferences.getSyncModeOrNull(network: .testnet, walletId: wallet.id), mode)
            XCTAssertEqual(api.lastStart, start)
            XCTAssertEqual(try String(contentsOf: directory.appendingPathComponent("verified-chain-generation"), encoding: .utf8), RecoveryLifecycleApi.generation)
            await service.shutdown()
            defaults.synchronize()
            api.clearRequests()
            service = SyncService(lightClient: RecoveryLifecycleNode(), api: api,
                preferences: UserDefaultsPreferences(defaults: UserDefaults(suiteName: suite)!), storageDirectory: directory)
            service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
            try await service.ensureVerifiedCache()
            for _ in 0..<200 where api.lastStart == nil { try await Task.sleep(for: .milliseconds(10)) }
            XCTAssertEqual(api.lastStart, start, "ordinary restart must retain the chosen range")
            let probe = RecoveryLifecycleDatabase(directory: directory)
            let job = try await probe.job(walletId: wallet.id)
            XCTAssertNil(job, "fresh configuration is neither recovery COMPLETE nor PENDING")
            probe.close()
            await service.shutdown()
        }
    }

    /// P4: the first launch after the database auto-migration over a store
    /// whose generation was already applied. Only the epoch row is new: it is
    /// recorded, progress is kept, nothing is invalidated and no job is queued.
    func testSameGenerationFirstLaunchAfterUpgradeKeepsProgressAndQueuesNothing() async throws {
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        fixture.preferences.setSyncMode(mode: .recent, network: .testnet, walletId: wallet.id)
        try fixture.writeGeneration()
        let probe = RecoveryLifecycleDatabase(directory: fixture.directory)
        try await probe.seedProgress(walletId: wallet.id, block: 450_000)
        let service = fixture.service()
        service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
        try await service.ensureVerifiedCache()
        try await waitForRegistration(fixture.api)
        XCTAssertEqual(fixture.api.lastStart, 450_000, "resumes at its saved block")
        let job = try await probe.job(walletId: wallet.id)
        XCTAssertNil(job, "no recovery job on upgrade")
        let epoch = try await probe.epoch()
        XCTAssertEqual(epoch, RecoveryLifecycleApi.generation)
        probe.close()
        await service.shutdown()
    }

    /// A handoff rebases every wallet to its own start, and a Full history wallet's own
    /// start is genesis whether or not it is the active one: the inactive one must not be
    /// rescanned from its saved block instead.
    func testHandoffKeepsEveryFullHistoryWalletAtGenesisNotJustTheActiveOne() async throws {
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        let other = WalletRecord(id: "second-wallet", name: "Second", type: WalletCreator.typeMnemonic,
            derivationPath: "m/44'/309'/0'/0/0", mainnetAddress: wallet.mainnetAddress,
            testnetAddress: wallet.testnetAddress, mnemonicBackedUp: true, createdAt: 2)
        // A wallet that is not Full history: its own start is where it began, never genesis
        // and never the tip.
        let recent = WalletRecord(id: "third-wallet", name: "Third", type: WalletCreator.typeMnemonic,
            derivationPath: "m/44'/309'/0'/0/0", mainnetAddress: wallet.mainnetAddress,
            testnetAddress: wallet.testnetAddress, mnemonicBackedUp: true, createdAt: 3)
        for record in [wallet, other] {
            fixture.preferences.setSyncMode(mode: .fullHistory, network: .testnet, walletId: record.id)
        }
        fixture.preferences.setSyncMode(mode: .recent, network: .testnet, walletId: recent.id)
        let probe = RecoveryLifecycleDatabase(directory: fixture.directory)
        try await probe.seedProgress(walletId: wallet.id, block: 450_000)
        try await probe.seedProgress(walletId: other.id, block: 450_000)
        try await probe.seedProgress(walletId: recent.id, block: 300_000)
        // No `verified-chain-generation` marker: the first read is a real handoff.
        let service = fixture.service()
        service.activate(list: WalletList(records: [wallet, other, recent], activeWalletId: wallet.id))
        try await service.ensureVerifiedCache()
        for record in [wallet, other] {
            let row = try await probe.progress(walletId: record.id)
            XCTAssertNotEqual(row?.localSavedBlockNumber, 450_000, "\(record.id) must not be rebased to its saved block")
            XCTAssertLessThanOrEqual(row?.lightStartBlockNumber ?? 0, 1, "\(record.id) keeps its Full history start")
        }
        let own = try await probe.progress(walletId: recent.id)
        XCTAssertEqual(own?.lightStartBlockNumber, 300_000, "a non-Full wallet keeps its own start")
        XCTAssertEqual(own?.localSavedBlockNumber, 300_000, "and is rebased to it: not genesis, not the tip (500,000)")
        probe.close()
        await service.shutdown()
    }

    /// Closing the database under a running query is a native crash, so a
    /// shutdown whose observers are not idle after the wait leaves it open.
    func testShutdownLeavesTheDatabaseOpenWhenObserversAreStillRunning() async throws {
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        let service = fixture.service()
        service.shutdownBound = .milliseconds(200)
        service.observationsIdleWait = { _ in false }

        await service.shutdown()

        XCTAssertFalse(service.didCloseDatabase, "a query may still be running: the file stays open")
    }

    func testShutdownClosesTheDatabaseOnceObserversAreIdle() async throws {
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        let service = fixture.service()
        service.shutdownBound = .milliseconds(200)
        service.observationsIdleWait = { _ in true }

        await service.shutdown()

        XCTAssertTrue(service.didCloseDatabase)
    }

    /// The activity feed's join (its scope also runs history walks) is under the same bound:
    /// one that ends in time lets the database close.
    func testShutdownClosesTheDatabaseWhenTheActivityJoinFinishesInTime() async throws {
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        let service = fixture.service()
        service.shutdownBound = .seconds(2)
        service.observationsIdleWait = { _ in true }
        service.activityCloseOverride = { try await Task.sleep(for: .milliseconds(50)) }

        await service.shutdown()

        XCTAssertTrue(service.didCloseDatabase)
    }

    /// A walk that does not end within the bound must not have the database closed under it,
    /// and shutdown still returns.
    func testShutdownLeavesTheDatabaseOpenWhenTheActivityJoinOutlastsTheBound() async throws {
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        let service = fixture.service()
        service.shutdownBound = .milliseconds(200)
        service.observationsIdleWait = { _ in true }
        service.activityCloseOverride = { try await Task.sleep(for: .seconds(3)) }
        let clock = ContinuousClock()
        let start = clock.now

        await service.shutdown()

        XCTAssertFalse(service.didCloseDatabase, "a walk may still be writing: the file stays open")
        XCTAssertLessThan(start.duration(to: clock.now), .seconds(2), "shutdown returned at the bound, not at the join")
    }

    /// A join that throws is not a closed feed.
    func testShutdownLeavesTheDatabaseOpenWhenTheActivityJoinThrows() async throws {
        struct JoinFailed: Error {}
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        let service = fixture.service()
        service.shutdownBound = .milliseconds(200)
        service.observationsIdleWait = { _ in true }
        service.activityCloseOverride = { throw JoinFailed() }

        await service.shutdown()

        XCTAssertFalse(service.didCloseDatabase)
    }

    /// The tasks are waited for together under one bound, not one bound each.
    func testShutdownWaitsForAllTasksUnderOneBound() async {
        let hung = (0..<7).map { _ in Task<Void, Never> { try? await Task.sleep(for: .seconds(60)) } }
        defer { hung.forEach { $0.cancel() } }
        let clock = ContinuousClock()
        let start = clock.now

        let ended = await SyncService.waitBounded(forAll: hung, timeout: .milliseconds(300))

        XCTAssertFalse(ended)
        XCTAssertLessThan(start.duration(to: clock.now), .milliseconds(1_200), "seven tasks must not wait seven bounds in turn")
    }

    func testCompletedRecoveryRetainsNormalResume() async throws {
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        fixture.preferences.setSyncMode(mode: .custom, network: .testnet, walletId: wallet.id)
        fixture.preferences.setCustomBlockHeight(height: KotlinLong(longLong: 123), network: .testnet, walletId: wallet.id)
        let probe = RecoveryLifecycleDatabase(directory: fixture.directory)
        try await probe.prepare()
        // Fixture represents a previously proof-completed job; the service must
        // preserve it, not turn same-generation missing provenance into a new job.
        try await probe.seedCompleted(walletId: wallet.id)
        try fixture.writeGeneration()
        let service = fixture.service()
        service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
        try await service.ensureVerifiedCache()
        try await waitForRegistration(fixture.api)
        XCTAssertEqual(fixture.api.lastStart, 123)
        let job = try await probe.job(walletId: wallet.id)
        XCTAssertEqual(job?.status, "COMPLETE")
        probe.close()
        await service.shutdown()
    }

    /// Missing or stale provenance no longer invents a genesis recovery for a
    /// configured wallet: it resumes from its chosen start.
    func testMissingMalformedAndStaleProvenanceDoNotInventRecovery() async throws {
        for replacement in [nil, "broken", "stale", "wrong-network"] as [String?] {
            let fixture = try LifecycleFixture()
            defer { fixture.close() }
            var service = fixture.service()
            service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
            try await service.ensureVerifiedCache()
            let accepted = await service.choose(mode: .custom, customBlockHeight: 123)
            XCTAssertTrue(accepted)
            await service.shutdown()
            let file = fixture.directory.appendingPathComponent("fresh-sync-configuration-v1.json")
            if let replacement {
                var contents = try String(contentsOf: file, encoding: .utf8)
                if replacement == "broken" { contents = "broken" }
                if replacement == "stale" { contents = contents.replacingOccurrences(of: RecoveryLifecycleApi.generation, with: String(repeating: "b", count: 32)) }
                if replacement == "wrong-network" { contents = contents.replacingOccurrences(of: "TESTNET", with: "MAINNET") }
                try Data(contents.utf8).write(to: file, options: .atomic)
            } else { try FileManager.default.removeItem(at: file) }
            fixture.api.clearRequests()
            service = fixture.service()
            service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
            try await service.ensureVerifiedCache()
            try await waitForRegistration(fixture.api)
            XCTAssertEqual(fixture.api.lastStart, 123)
            await service.shutdown()
        }
    }

    func testFreshProvenanceNeverSuppressesExistingOrNewGenerationObligations() async throws {
        for newGeneration in [false, true] {
            let fixture = try LifecycleFixture()
            defer { fixture.close() }
            var service = fixture.service()
            service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
            try await service.ensureVerifiedCache()
            let accepted = await service.choose(mode: .recent, customBlockHeight: nil)
            XCTAssertTrue(accepted)
            await service.shutdown()
            let probe = RecoveryLifecycleDatabase(directory: fixture.directory)
            if newGeneration {
                fixture.api.generationToken.set(String(repeating: "b", count: 32))
            } else {
                try await probe.seedPending(walletId: wallet.id)
            }
            fixture.api.clearRequests()
            service = fixture.service()
            service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
            try await service.ensureVerifiedCache()
            try await waitForRegistration(fixture.api)
            if newGeneration {
                // P5: a new generation (a set-aside store) rescans from the
                // wallet's own start, its previous registration start for the
                // Recent window (tip 500,000 - 200,000), never genesis, and
                // queues no job.
                XCTAssertEqual(fixture.api.lastStart, 300_000)
                let job = try await probe.job(walletId: wallet.id)
                XCTAssertNil(job)
                probe.close()
                await service.shutdown()
                continue
            }
            // An explicit recovery job is still honoured from genesis.
            XCTAssertEqual(fixture.api.lastStart, 0)
            // Native registration precedes the durable Room commit.
            for _ in 0..<200 {
                let job = try await probe.job(walletId: wallet.id)
                if job?.generation == fixture.api.generationToken.get(), job?.status == "REGISTERED" { break }
                try await Task.sleep(for: .milliseconds(10))
            }
            let job = try await probe.job(walletId: wallet.id)
            XCTAssertEqual(job?.generation, fixture.api.generationToken.get())
            XCTAssertEqual(job?.status, "REGISTERED")
            probe.close()
            await service.shutdown()
        }
    }

    func testFreshProvenanceWriteFailureKeepsModeSelectionClosed() async throws {
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        try FileManager.default.createDirectory(at: fixture.directory.appendingPathComponent("fresh-sync-configuration-v1.json"), withIntermediateDirectories: false)
        let service = fixture.service()
        service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
        let accepted = await service.choose(mode: .theNewWallet, customBlockHeight: nil)
        XCTAssertFalse(accepted)
        XCTAssertNil(fixture.preferences.getSyncModeOrNull(network: .testnet, walletId: wallet.id))
        XCTAssertNil(fixture.api.lastStart)
        await service.shutdown()
    }

    /// Codex P2: a wallet whose stored address does not parse must not close
    /// the verified gate or clear the recovery state of the wallet that stays
    /// active.
    func testUnreadableAddressLeavesThePreviousWalletVerified() async throws {
        let fixture = try LifecycleFixture()
        defer { fixture.close() }
        let probe = RecoveryLifecycleDatabase(directory: fixture.directory)
        try await probe.prepare()
        try await probe.seedPending(walletId: wallet.id)
        try fixture.writeGeneration()
        probe.close()
        let service = fixture.service()
        service.activate(list: WalletList(records: [wallet], activeWalletId: wallet.id))
        try await service.ensureVerifiedCache()
        for _ in 0..<200 where service.recovery == nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNotNil(service.recovery)
        let reads = fixture.api.verificationReads

        let broken = WalletRecord(id: "broken-wallet", name: "Broken", type: WalletCreator.typeMnemonic,
            derivationPath: "m/44'/309'/0'/0/0", mainnetAddress: "not-an-address",
            testnetAddress: "not-an-address", mnemonicBackedUp: true, createdAt: 2)
        service.activate(list: WalletList(records: [broken], activeWalletId: broken.id))

        XCTAssertNotNil(service.lastError)
        XCTAssertNotNil(service.recovery, "the active wallet's recovery state stays")
        try await service.ensureVerifiedCache()
        XCTAssertEqual(fixture.api.verificationReads, reads, "the active wallet's gate stayed open")
        await service.shutdown()
    }

    private func waitForRegistration(_ api: RecoveryLifecycleApi) async throws {
        for _ in 0..<200 where api.lastStart == nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNotNil(api.lastStart)
    }

}

@MainActor
private final class RecoveryLifecycleNode: SyncNodeLifecycle {
    let status = NodeStatus.running
    var controls: NodeControls { NodeControls(status: status, isInitialized: true) }
    let tipNumber = 500_000
    let tipHash = String(repeating: "a", count: 64)
    func start() async {}
    func refresh() async {}
}

private final class RecoveryLifecycleDatabase: @unchecked Sendable {
    let database: PocketNodeCoreDatabase
    @MainActor init(directory: URL) {
        database = createIosPocketNodeCoreDatabase(path: directory.appendingPathComponent("pocket_node.db").path,
            queryContext: SharedRuntime.shared.defaultContext)
    }
    func job(walletId: String) async throws -> HistoryRecoveryJob? {
        try await database.historyRecovery().job(walletId: walletId, network: "TESTNET")
    }
    /// Records the store's epoch, as a completed handoff leaves it.
    func prepare() async throws {
        try await database.historyRecovery().recordEpoch(network: "TESTNET", generation: RecoveryLifecycleApi.generation)
    }
    func progress(walletId: String) async throws -> SyncProgressRow? {
        try await database.syncProgress().get(walletId: walletId, network: "TESTNET")
    }
    func seedProgress(walletId: String, block: Int64) async throws {
        try await database.historyRecovery().seedProgress(walletId: walletId, network: "TESTNET", start: block, now: 1)
    }
    func epoch() async throws -> String? {
        try await database.historyRecovery().generation(network: "TESTNET")
    }
    func seedPending(walletId: String) async throws {
        try await database.historyRecovery().ensureWallet(walletId: walletId, network: "TESTNET", generation: RecoveryLifecycleApi.generation)
    }
    func seedCompleted(walletId: String) async throws {
        let dao = database.historyRecovery()
        try await dao.ensureWallet(walletId: walletId, network: "TESTNET", generation: RecoveryLifecycleApi.generation)
        try await dao.registered(walletId: walletId, network: "TESTNET", generation: RecoveryLifecycleApi.generation, target: 500_000, scriptJson: "fixture")
        try await dao.complete(walletId: walletId, network: "TESTNET", generation: RecoveryLifecycleApi.generation, scriptJson: "fixture", tip: 500_000)
    }
    func close() { database.close() }
}

private final class RecoveryLifecycleApi: NSObject, LightClientApi, @unchecked Sendable {
    static let generation = String(repeating: "a", count: 32)
    let generationToken = SharedValueBox<String>(RecoveryLifecycleApi.generation)
    private let lock = NSLock()
    private var scripts = "[]"
    private var requests: [String] = []
    private var rpcCalls = 0
    /// How many times the verification epoch was read: one per gate reconcile.
    var verificationReads: Int { lock.withLock { rpcCalls } }
    var lastStart: Int64? { lock.withLock {
        guard let raw = requests.last, let data = raw.data(using: .utf8),
              let rows = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]],
              let number = rows.first?["block_number"] as? String else { return nil }
        return Int64(number.replacingOccurrences(of: "0x", with: ""), radix: 16)
    } }
    func clearRequests() { lock.withLock { requests = [] } }
    func setScripts(scriptsJson: String, command: Int32) -> Bool {
        lock.withLock { scripts = scriptsJson; requests.append(scriptsJson) }; return true
    }
    func getScripts() -> String? { lock.withLock { scripts } }
    func callRpc(method: String) -> String? {
        lock.withLock { rpcCalls += 1 }
        return "{\"result\":{\"version\":1,\"generation\":\"\(generationToken.get())\"}}"
    }
    func getTipHeader() -> String? {
        "{\"hash\":\"0x\(String(repeating: "a", count: 64))\",\"number\":\"0x7a120\",\"epoch\":\"0x0\",\"timestamp\":\"0x0\",\"parent_hash\":\"0x0\",\"transactions_root\":\"0x0\",\"proposals_hash\":\"0x0\",\"extra_hash\":\"0x0\",\"dao\":\"0x0\",\"nonce\":\"0x0\"}"
    }
    func doInit(configPath: String, dataDir: String, listener: (any LightClientStatusListener)?) -> Bool { true }
    func start() -> Bool { true }
    func stop() -> Bool { true }
    func status() -> Int32 { 1 }
    func isInitialized() -> Bool { true }
    func getHistorySnapshot(scriptJson: String) -> String? { nil }
    func getGenesisBlock() -> String? { nil }
    func getHeader(hash: String) -> String? { nil }
    func fetchHeader(hash: String) -> String? { nil }
    func getHeaderByNumber(blockNumber: String) -> String? { nil }
    func getCells(searchKeyJson: String, order: String, limit: Int32, cursor: String?) -> String? { nil }
    func getTransactions(searchKeyJson: String, order: String, limit: Int32, cursor: String?) -> String? { nil }
    func getCellsCapacity(searchKeyJson: String) -> String? { nil }
    func sendTransaction(txJson: String) -> String? { nil }
    func getTransaction(hash: String) -> String? { nil }
    func fetchTransaction(hash: String) -> String? { nil }
    func estimateCycles(txJson: String) -> String? { nil }
    func requestDaoRecovery(txHash: String) -> String? { nil }
    func pollDaoRecovery(requestId: String) -> String? { nil }
    func validateDaoRecovery(requestId: String, receiptId: String) -> String? { nil }
    func cancelDaoRecovery(requestId: String) -> String? { nil }
    func localNodeInfo() -> String? { nil }
    func getPeers() -> String? { nil }
    func extractDaoFields(daoHex: String) -> String? { nil }
    func calculateMaxWithdraw(depositHeaderDaoHex: String, withdrawHeaderDaoHex: String, depositCapacity: Int64, occupiedCapacity: Int64) -> Int64 { -1 }
    func calculateUnlockEpoch(depositEpochHex: String, withdrawEpochHex: String) -> String? { nil }
}


@MainActor
private final class LifecycleFixture {
    let directory: URL
    let suite = "sync-lifecycle-\(UUID().uuidString)"
    let defaults: UserDefaults
    let preferences: UserDefaultsPreferences
    let api = RecoveryLifecycleApi()
    init() throws {
        directory = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        defaults = UserDefaults(suiteName: suite)!
        preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
    }
    func service() -> SyncService {
        SyncService(lightClient: RecoveryLifecycleNode(), api: api, preferences: preferences, storageDirectory: directory)
    }
    func writeGeneration() throws {
        try Data(RecoveryLifecycleApi.generation.utf8).write(to: directory.appendingPathComponent("verified-chain-generation"), options: .atomic)
    }
    func close() {
        defaults.removePersistentDomain(forName: suite)
        try? FileManager.default.removeItem(at: directory)
    }
}

/// `HistoryRecoveryJob` is a Kotlin `data class` (a Room row) with `val`
/// properties only: Strings, Longs and nullable Longs/Strings. The probe above
/// returns it from a nonisolated async call into these main-actor tests, which
/// Xcode 16 rejects for a non-`Sendable` result. Only the tests hand it across.
extension HistoryRecoveryJob: @retroactive @unchecked Sendable {}
