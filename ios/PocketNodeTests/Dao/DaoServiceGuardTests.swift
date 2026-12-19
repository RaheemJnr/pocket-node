@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// `DaoService` refusing on what the screen knew: the wallet the sheet was
/// opened for, a read-only phase, a reserved outpoint, and a deposit that no
/// longer keeps the reserve once the prompt is answered.
@MainActor
final class DaoServiceGuardTests: XCTestCase {
    private var feed: FakeDaoFeed!
    private var keys: FakeKeyLoader!
    private var auth: StubAuthGate!
    private var sync: FakeDaoSyncState!
    private var activeWallet: DaoWalletSnapshot?
    private var service: DaoService!
    private let ckb = DaoFixtures.ckb

    override func setUp() async throws {
        feed = FakeDaoFeed()
        keys = FakeKeyLoader()
        auth = StubAuthGate()
        sync = FakeDaoSyncState()
        activeWallet = DaoFixtures.wallet()
        service = DaoService(
            feed: feed,
            keys: keys,
            auth: auth,
            wallet: { [unowned self] in self.activeWallet },
            network: { .testnet },
            sync: sync,
            background: FakeBackgroundTasks()
        )
    }

    override func tearDown() async throws {
        service = nil
        feed = nil
        keys = nil
        auth = nil
        sync = nil
    }

    private let deposited = DaoFixtures.position("a1", status: .deposited)

    func testAConfirmFromAnotherWalletsScreenIsRefusedUpFront() async {
        // The review was opened for w1; the app has since switched to w2.
        activeWallet = DaoFixtures.wallet(DaoFixtures.otherWalletId)
        sync.activeWalletId = DaoFixtures.otherWalletId

        let result = await service.deposit(amount: 200 * ckb, keepBack: DaoViewModel.reserveShannons, from: .live())

        XCTAssertEqual(result, .refused(DaoCopy.walletChanged))
        XCTAssertTrue(feed.walletsSeen.isEmpty, "signed from w2 for a review opened on w1")
        XCTAssertEqual(auth.requestCount, 0)
    }

    func testAReadOnlyScreenCannotStartAnOperation() async {
        let screen = DaoScreenContext(walletId: DaoFixtures.walletId, phase: .local(reason: DaoCopy.readFailed), reserved: [])

        let withdraw = await service.withdraw(deposited, from: screen)
        let deposit = await service.deposit(amount: 150 * ckb, keepBack: DaoViewModel.reserveShannons, from: screen)

        XCTAssertEqual(withdraw, .refused(DaoCopy.notLive))
        XCTAssertEqual(deposit, .refused(DaoCopy.notLive))
        XCTAssertEqual(auth.requestCount, 0)
    }

    func testAnOutpointTheScreenSawReservedIsRefusedUpFront() async {
        let result = await service.withdraw(deposited, from: .live(reserved: [deposited.outPoint.key]))

        XCTAssertEqual(result, .refused(DaoCopy.staleRow))
        XCTAssertEqual(feed.conflictCalls, 0)
        XCTAssertEqual(auth.requestCount, 0)
    }

    func testADepositOnACachedBalanceIsRefusedBeforeThePrompt() async {
        sync.balance = BalanceStatus(shannons: 1_000 * ckb, isCached: true, hasValue: true)

        let result = await service.deposit(amount: 150 * ckb)

        XCTAssertEqual(result, .refused(DaoCopy.keepReserve))
        XCTAssertEqual(auth.requestCount, 0)
    }

    func testADepositThatNoLongerKeepsTheReserveAfterThePromptIsRefused() async {
        sync.balance = BalanceStatus(shannons: 300 * ckb, isCached: false, hasValue: true)
        keys.whileLoading = { [unowned self] in
            // A send from elsewhere landed while Face ID was up.
            self.sync.balance = BalanceStatus(shannons: 29_900_090_000, isCached: false, hasValue: true)
        }
        let issued = Captured<KotlinByteArray>()
        service.onKeyIssued = { issued.value = $0 }

        let result = await service.deposit(amount: 23_799_000_000, keepBack: DaoViewModel.reserveShannons, from: .live())

        XCTAssertEqual(result, .refused(DaoCopy.keepReserve))
        XCTAssertTrue(feed.depositCalls.isEmpty)
        XCTAssertTrue(issued.value?.data.allSatisfy { $0 == 0 } ?? false, "the key was zeroed on the refusal")
        XCTAssertNil(service.claims.inFlight)
    }

    func testADepositThatKeepsTheReserveGoesThrough() async {
        sync.balance = BalanceStatus(shannons: 300 * ckb, isCached: false, hasValue: true)
        let max = 300 * ckb - DaoViewModel.reserveShannons - feed.estimateFee(inputs: 1, outputs: 2)

        let result = await service.deposit(amount: max, keepBack: DaoViewModel.reserveShannons, from: .live())

        XCTAssertEqual(result, .sent(DaoFixtures.txHash))
        XCTAssertEqual(feed.depositCalls, [max])
    }

    // MARK: - Fixture mode

    func testInFixtureModeAConfirmedWithdrawReachesTheFixtureFeed() async {
        FixtureDaoFeed.operationCalls = 0
        let wallet = DaoWalletSnapshot(
            walletId: AppContainer.seededTestWalletId,
            keyID: WalletKeyID(AppContainer.seededTestWalletId)!,
            network: .testnet,
            address: DaoFixtures.address
        )
        let fixture = DaoService(
            feed: FixtureDaoFeed(), keys: FixtureKeyLoader(), auth: StubAuthGate(),
            wallet: { wallet }, network: { .testnet },
            sync: FixtureDaoSyncState(walletId: AppContainer.seededTestWalletId),
            background: FakeBackgroundTasks()
        )

        let result = await fixture.withdraw(
            FixtureDaoFeed.positions[0], from: .live(AppContainer.seededTestWalletId)
        )

        guard case .sent = result else { return XCTFail("expected the fixture to answer, got \(result)") }
        XCTAssertEqual(FixtureDaoFeed.operationCalls, 1, "so the UI test's 'nothing reached the feed' can fail")
        FixtureDaoFeed.operationCalls = 0
    }
}
