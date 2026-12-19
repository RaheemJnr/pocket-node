@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// Right after a wallet change, Home is rebuilt before the reroute activates
/// sync for the new wallet. Until it does, the sync layer still holds the
/// previous wallet's state, and none of it may be shown as the new one's.
@MainActor
final class HomeWalletGateTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.homeGate.prefs"
    private var directory: URL!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!
    private var sync: SyncService!
    private var store: WalletStore!

    private let addressA = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn"
    private let addressB = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgcexzrj"

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.homeGate-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
        sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
        await sync.markCacheVerifiedForTesting()
        store = WalletStore(directory: directory)
        try store.save(record("w1", address: addressA))
        try store.beginAdd(record("w2", address: addressB))
        try store.commitAdd(id: "w2")
    }

    override func tearDown() async throws {
        await sync.shutdown()
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func record(_ id: String, address: String) -> WalletRecord {
        WalletRecord(id: id, name: "Wallet \(id)", type: WalletCreator.typeMnemonic,
                     derivationPath: WalletCreator.derivationPath, mainnetAddress: "",
                     testnetAddress: address, createdAt: 0)
    }

    private func activateAWithABalance() throws {
        guard case .loaded(let list, _) = store.loadState() else { return XCTFail() }
        sync.activate(list: list)
        sync.publish(BalanceResponse(address: addressA, capacity: "0x64", capacityCkb: "0", asOfBlock: "0x1"), isCached: false)
        XCTAssertEqual(sync.balance.shannons, 100)
    }

    func testHomeForTheSameWalletShowsItsBalance() throws {
        try activateAWithABalance()

        let home = HomeViewModel(walletStore: store, preferences: preferences, amountLocale: .enUS, sync: sync)

        XCTAssertTrue(home.hasBalance)
        XCTAssertEqual(home.balance.shannons, 100)
    }

    func testARebuiltHomeForTheNextWalletShowsNoBalanceUntilSyncIsActivated() throws {
        try activateAWithABalance()
        try store.setActive("w2", now: 5)

        let home = HomeViewModel(walletStore: store, preferences: preferences, amountLocale: .enUS, sync: sync)

        XCTAssertEqual(home.walletName, "Wallet w2")
        XCTAssertFalse(home.hasBalance, "A's balance is not B's")
        XCTAssertEqual(home.balance, BalanceStatus())
        XCTAssertFalse(home.isBalanceCached)
    }

    /// The rest of what Home reads from sync is gated the same way.
    func testARebuiltHomeShowsNoSyncStateOfThePreviousWallet() throws {
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: "w1")
        try activateAWithABalance()
        XCTAssertEqual(sync.mode, .recent)
        try store.setActive("w2", now: 5)

        let home = HomeViewModel(walletStore: store, preferences: preferences, amountLocale: .enUS, sync: sync)

        XCTAssertNil(home.syncMode, "A's mode is not B's")
        XCTAssertFalse(home.needsSyncMode, "no mode prompt before sync is pointed at B")
        XCTAssertFalse(home.isRegistered)
        XCTAssertNil(home.syncError)
        XCTAssertEqual(home.syncStatus, SyncStatus())
    }

    func testHomeShowsTheNewWalletsBalanceOnceSyncIsActivatedForIt() throws {
        try activateAWithABalance()
        try store.setActive("w2", now: 5)
        guard case .loaded(let list, _) = store.loadState() else { return XCTFail() }
        sync.activate(list: list)
        sync.publish(BalanceResponse(address: addressB, capacity: "0xc8", capacityCkb: "0", asOfBlock: "0x1"), isCached: false)

        let home = HomeViewModel(walletStore: store, preferences: preferences, amountLocale: .enUS, sync: sync)

        XCTAssertEqual(home.balance.shannons, 200)
    }

    func testTheDaoBalanceIsGatedOnTheActiveWalletToo() throws {
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: "w1")
        try activateAWithABalance()
        let sync = self.sync!
        let service = DaoService(
            feed: FakeDaoFeed(),
            keys: FakeKeyLoader(),
            auth: StubAuthGate(),
            wallet: { [store] in
                store?.load().flatMap { record in
                    DaoWalletSnapshot(walletId: record.id, keyID: record.keyID!, network: .testnet, address: record.testnetAddress)
                }
            },
            network: { .testnet },
            sync: sync,
            background: FakeBackgroundTasks()
        )
        XCTAssertEqual(service.availableShannons, 100)
        XCTAssertTrue(service.syncModeChosen)

        try store.setActive("w2", now: 5)

        XCTAssertEqual(service.availableShannons, 0)
        XCTAssertFalse(service.balanceIsLive)
        XCTAssertFalse(service.syncModeChosen, "A's mode is not B's")
        XCTAssertFalse(service.isRegistered)
    }
}
