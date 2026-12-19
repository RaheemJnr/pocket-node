@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The DAO stack as `AppContainer` builds it, over a real `SyncService` and
/// `SendService` on a throwaway database: it shares the send path's pipeline
/// (one `sendMutex`), the watchdog's transaction store and the send path's
/// scope, and its Kotlin callbacks are safe off the main actor.
@MainActor
final class DaoWiringTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.daoWiring.prefs"
    private var directory: URL!
    private var defaults: UserDefaults!
    private var sync: SyncService!
    private var send: SendService!

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.daoWiring-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        let preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
        sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: GatedCapacityApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
        send = SendService(
            sync: sync,
            walletStore: WalletStore(directory: directory),
            walletKeyStore: WalletKeyStore(
                keychain: KeychainStore(service: "\(suiteName).keys"),
                wrapper: SecureEnclaveKeyWrapper(tag: "\(suiteName).wrapper")
            ),
            auth: StubAuthGate(),
            preferences: preferences
        )
    }

    override func tearDown() async throws {
        send.shutdown()
        await sync.shutdown()
        send = nil
        sync = nil
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func stack() -> AppContainer.DaoStack {
        AppContainer.makeDaoStack(
            sync: sync,
            send: send,
            keys: FakeKeyLoader(),
            auth: StubAuthGate(),
            wallet: { DaoFixtures.wallet() },
            network: { .testnet }
        )
    }

    func testTheGatewaySharesTheSendPipelineAndTheWatchdogsStore() {
        let stack = stack()

        XCTAssertTrue(stack.pipeline === send.pipeline, "a second pipeline would split sendMutex")
        XCTAssertTrue(stack.transactionStore === sync.transactions, "the store BroadcastWatchdog writes")
        XCTAssertTrue(stack.service.kotlinFeed === stack.feed)
    }

    func testEveryTargetCarriesTheSendPathsScope() throws {
        let target = try stack().feed.target(DaoFixtures.wallet())

        XCTAssertTrue((target.sendContext.scope as AnyObject) === (send.pipelineScope as AnyObject))
        XCTAssertEqual(target.sendContext.walletId, DaoFixtures.walletId)
        XCTAssertEqual(target.sendContext.network, .testnet)
        XCTAssertEqual(target.address, DaoFixtures.address)
        XCTAssertNotNil(target.sendContext.activeScript)
    }

    func testTheSyncingSupplierIsSafeOffTheMainActor() async throws {
        let context = try stack().feed.target(DaoFixtures.wallet()).sendContext
        // The service's progress observation replays its first value, which
        // writes the flag: wait for that emission, then set the flag after it.
        let deadline = ContinuousClock.now.advanced(by: .seconds(10))
        while sync.progressEmissionCount == 0 {
            guard ContinuousClock.now < deadline else { return XCTFail("the progress observation never emitted") }
            await Task.yield()
        }
        sync.syncingFlag.set(true)

        // The pipeline calls this from Dispatchers.Default. An isolation
        // inherited from the main actor would trap the process here.
        let value = await Task.detached { context.isSyncing().boolValue }.value

        XCTAssertTrue(value)
    }

    func testAnUnreadableAddressThrowsInsteadOfTargetingNothing() {
        let bad = DaoWalletSnapshot(walletId: "w1", keyID: WalletKeyID("w1")!, network: .testnet, address: "not-an-address")
        XCTAssertThrowsError(try stack().feed.target(bad))
    }
}
