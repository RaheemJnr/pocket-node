import Foundation
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// A light client whose capacity read for one script can be held open, and
/// which counts how many such reads run at once. Everything else answers
/// nothing.
final class GatedCapacityApi: NSObject, LightClientApi, @unchecked Sendable {
    private let lock = NSLock()
    /// Lock args whose capacity read blocks on ``gate``.
    var blockArgs: String?
    var capacityJson: String? = #"{"capacity":"0x5f5e100","block_number":"0x1","block_hash":"0x00"}"#
    private var inFlightBlocked = 0
    private var maxInFlightBlocked = 0
    private var blockedEntered = 0
    let gate = DispatchSemaphore(value: 0)

    func snapshot() -> (entered: Int, maxInFlight: Int) {
        lock.lock()
        defer { lock.unlock() }
        return (blockedEntered, maxInFlightBlocked)
    }

    func doInit(configPath: String, dataDir: String, listener: (any LightClientStatusListener)?) -> Bool { false }
    func start() -> Bool { false }
    func stop() -> Bool { false }
    func status() -> Int32 { 0 }
    func isInitialized() -> Bool { false }
    func getTipHeader() -> String? { nil }
    func getGenesisBlock() -> String? { nil }
    func getHeader(hash: String) -> String? { nil }
    func fetchHeader(hash: String) -> String? { nil }
    func getHeaderByNumber(blockNumber: String) -> String? { nil }
    func setScripts(scriptsJson: String, command: Int32) -> Bool { false }
    /// The `get_scripts` answer; nil (the default) reads as a failed read.
    var scriptsJson: String?
    func getScripts() -> String? { scriptsJson }
    /// One plain cell under the queried lock, worth the capacity reading: the
    /// balance is the sum of the plain cells, the capacity call only gates it.
    func getCells(searchKeyJson: String, order: String, limit: Int32, cursor: String?) -> String? {
        guard let key = try? JSONSerialization.jsonObject(with: Data(searchKeyJson.utf8)) as? [String: Any],
              let script = key["script"],
              let lock = try? JSONSerialization.data(withJSONObject: script),
              let lockJson = String(data: lock, encoding: .utf8) else { return nil }
        return #"{"objects":[{"output":{"capacity":"0x5f5e100","lock":"# + lockJson +
            #","type":null},"output_data":"0x","out_point":{"tx_hash":"0x"# + String(repeating: "ab", count: 32) +
            #"","index":"0x0"},"block_number":"0x1","tx_index":"0x0"}],"last_cursor":null}"#
    }
    func getTransactions(searchKeyJson: String, order: String, limit: Int32, cursor: String?) -> String? {
        #"{"objects":[],"last_cursor":null}"#
    }
    func getCellsCapacity(searchKeyJson: String) -> String? {
        if let blocked = blockArgs {
            if searchKeyJson.lowercased().contains(blocked.lowercased()) {
                lock.lock()
                inFlightBlocked += 1
                blockedEntered += 1
                maxInFlightBlocked = max(maxInFlightBlocked, inFlightBlocked)
                lock.unlock()
                _ = gate.wait(timeout: .now() + 4)
                lock.lock()
                inFlightBlocked -= 1
                lock.unlock()
            }
            return nil
        }
        return capacityJson
    }
    func sendTransaction(txJson: String) -> String? { nil }
    func getTransaction(hash: String) -> String? { nil }
    func fetchTransaction(hash: String) -> String? { nil }
    func estimateCycles(txJson: String) -> String? { nil }
    func localNodeInfo() -> String? { nil }
    func getPeers() -> String? { nil }
    func callRpc(method: String) -> String? { nil }
    func extractDaoFields(daoHex: String) -> String? { nil }
    func calculateMaxWithdraw(
        depositHeaderDaoHex: String,
        withdrawHeaderDaoHex: String,
        depositCapacity: Int64,
        occupiedCapacity: Int64
    ) -> Int64 { -1 }
    func calculateUnlockEpoch(depositEpochHex: String, withdrawEpochHex: String) -> String? { nil }
    func getHistorySnapshot(scriptJson: String) -> String? { nil }
    func requestDaoRecovery(txHash: String) -> String? { nil }
    func pollDaoRecovery(requestId: String) -> String? { nil }
    func validateDaoRecovery(requestId: String, receiptId: String) -> String? { nil }
    func cancelDaoRecovery(requestId: String) -> String? { nil }
}

/// The balance read across a swap of the active wallet: one cell walk at a
/// time for the new wallet, and the cached reading back on screen when the
/// user swaps back.
@MainActor
final class BalanceSwapTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.balanceSwap.prefs"
    private var directory: URL!
    private var defaults: UserDefaults!
    private var sync: SyncService!
    private var api: GatedCapacityApi!

    private let addressA = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn"
    private let addressB = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgcexzrj"

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.balanceSwap-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        let preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
        api = GatedCapacityApi()
        sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: api,
            preferences: preferences,
            databaseDirectory: directory
        )
        // No node runs here, so the verification handoff that gates balance
        // reads in the app is marked done directly.
        await sync.markCacheVerifiedForTesting()
    }

    override func tearDown() async throws {
        for _ in 0..<4 { api.gate.signal() }
        await sync.shutdown()
        sync = nil
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func record(_ id: String, address: String) -> WalletRecord {
        WalletRecord(
            id: id, name: "Wallet", type: WalletCreator.typeMnemonic,
            derivationPath: WalletCreator.derivationPath,
            mainnetAddress: "", testnetAddress: address, createdAt: 0, lastActiveAt: 0
        )
    }

    private func list(active: String) -> WalletList {
        WalletList(records: [record("A", address: addressA), record("B", address: addressB)], activeWalletId: active)
    }

    private func waitUntil(_ seconds: Double, _ condition: () -> Bool) async {
        let end = Date().addingTimeInterval(seconds)
        while !condition() && Date() < end {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
    }

    /// The cancelled read of the previous wallet finishes after the new
    /// wallet's read has started; it must not clear the new read's handle, or
    /// the next tick starts a second walk beside it.
    func testASwapNeverLetsTwoReadsRunForTheNewWallet() async throws {
        let argsB = try XCTUnwrap(AddressUtils.shared.parseAddress(address: addressB)).args
        api.blockArgs = argsB
        sync.activate(list: list(active: "A"))
        sync.refreshBalance()
        sync.activate(list: list(active: "B"))
        sync.refreshBalance()
        await waitUntil(3) { api.snapshot().entered >= 1 }
        XCTAssertEqual(api.snapshot().entered, 1, "B's walk is in flight")
        // Long enough for A's cancelled read to finish and run its cleanup.
        try await Task.sleep(nanoseconds: 300_000_000)

        sync.refreshBalance()
        try await Task.sleep(nanoseconds: 700_000_000)

        XCTAssertEqual(api.snapshot().maxInFlight, 1, "one walk at a time for B")
    }

    /// Swapping back to a wallet whose cached reading is still the feed's
    /// current value: re-priming an equal value emits nothing from the flow,
    /// so the activation has to publish it itself.
    func testSwappingBackShowsTheCachedBalanceAgain() async throws {
        let scriptA = AddressUtils.shared.parseAddress(address: addressA)
        _ = try await sync.activity.refreshBalance(address: addressA, script: scriptA, network: .testnet, walletId: "A")

        // The cached balance goes up once the verification handoff is done,
        // which an activation reaches only with a running node; there is none
        // here, so the post-handoff load is called the way activation calls it.
        sync.activate(list: list(active: "A"))
        sync.loadCachedBalance(walletId: "A")
        await waitUntil(3) { sync.balance.hasValue }
        XCTAssertTrue(sync.balance.hasValue, "A's cached balance shows on the first activation")
        XCTAssertTrue(sync.balance.isCached)
        let shannons = sync.balance.shannons

        sync.activate(list: list(active: "B"))
        try await Task.sleep(nanoseconds: 300_000_000)
        XCTAssertFalse(sync.balance.hasValue, "B has no cached reading")

        sync.activate(list: list(active: "A"))
        sync.loadCachedBalance(walletId: "A")
        await waitUntil(3) { sync.balance.hasValue }

        XCTAssertTrue(sync.balance.hasValue, "A's cached balance shows again after swapping back")
        XCTAssertTrue(sync.balance.isCached)
        XCTAssertEqual(sync.balance.shannons, shannons)
    }
}
