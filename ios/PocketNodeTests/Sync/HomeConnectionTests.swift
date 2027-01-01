@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// What Home and Send say when the light client has no peers (#657).
@MainActor
final class HomeConnectionTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.homeConnection.prefs"

    private var directory: URL!
    private var walletStore: WalletStore!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!
    private var clock: FakeMonotonicClock!
    private var runner: PeerCountRunner!
    private var lightClient: LightClientService!

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.homeConnection-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        clock = FakeMonotonicClock()
        runner = PeerCountRunner()
        lightClient = LightClientService(
            network: .testnet, autoStart: false, runner: runner, now: { [clock = clock!] in clock.now }
        )
    }

    override func tearDown() async throws {
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func read(peers: Int) async {
        await runner.set(peers: peers)
        await lightClient.refresh()
    }

    private func makeHome(_ sync: FakeSyncStatusProvider) -> HomeViewModel {
        HomeViewModel(
            walletStore: walletStore, preferences: preferences, amountLocale: .enUS,
            sync: sync, lightClient: lightClient
        )
    }

    private func caughtUp(asOfBlock: Int64? = 100) -> FakeSyncStatusProvider {
        FakeSyncStatusProvider(
            status: SyncStatus(isSyncing: false, syncedToBlock: 500, tipBlockNumber: 500, percentage: 100),
            mode: .recent,
            isRegistered: true,
            balance: BalanceStatus(shannons: 12_200_000_000, isCached: false, hasValue: true, asOfBlock: asOfBlock)
        )
    }

    func testHomeNeverReportsSyncedWhileFindingPeersOrOffline() async {
        let home = makeHome(caughtUp())

        await read(peers: 0)
        XCTAssertEqual(home.connection, .findingPeers)
        clock.advance(20)
        await read(peers: 0)
        XCTAssertEqual(home.connection, .offline)
        await read(peers: 1)
        XCTAssertEqual(home.connection, .connected)
        await read(peers: 0)
        XCTAssertEqual(home.connection, .offline)
    }

    func testTheBalanceIsStillShownUnchangedWhileOffline() async {
        let home = makeHome(caughtUp())
        await read(peers: 1)
        let before = home.balanceText
        XCTAssertNil(home.balanceCaption)

        await read(peers: 0)

        XCTAssertTrue(home.hasBalance)
        XCTAssertEqual(home.balanceText, before)
    }

    func testTheOfflineCaptionNamesTheBalancesBlockNotTheSyncPosition() async {
        let home = makeHome(caughtUp(asOfBlock: 100))
        await read(peers: 1)

        await read(peers: 0)

        XCTAssertEqual(home.balanceCaption, HomeCopy.lastKnownBalance(asOfBlock: "100"))
    }

    func testWithNoBalanceBlockTheCaptionNamesNone() async {
        let home = makeHome(caughtUp(asOfBlock: nil))
        await read(peers: 1)

        await read(peers: 0)

        XCTAssertNil(home.balanceCaption)
    }

    func testSendIsNeverBlockedByHavingNoPeers() async {
        let service = FakeSendService()
        let send = SendViewModel(service: service, amountLocale: .enUS, lightClient: lightClient)
        await read(peers: 1)
        await read(peers: 0)
        XCTAssertTrue(send.isOffline)

        send.updateRecipient(SendFixtures.testnetAddress)
        send.updateAmount("100")
        XCTAssertTrue(send.canSubmit)
        await send.submit()

        XCTAssertNotNil(send.review)
    }
}
