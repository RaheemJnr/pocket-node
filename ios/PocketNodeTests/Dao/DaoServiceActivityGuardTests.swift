@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// `DaoService` and the wallet activity guard: an operation holds it from its
/// claim to `finish`, on every path, and a wallet change refuses it.
@MainActor
final class DaoServiceActivityGuardTests: XCTestCase {
    private var feed: FakeDaoFeed!
    private var keys: FakeKeyLoader!
    private var auth: StubAuthGate!
    private var sync: FakeDaoSyncState!
    private var activityGuard: WalletActivityGuard!
    private var service: DaoService!
    private let ckb = DaoFixtures.ckb
    private let deposited = DaoFixtures.position("a1", status: .deposited)

    override func setUp() async throws {
        feed = FakeDaoFeed()
        keys = FakeKeyLoader()
        auth = StubAuthGate()
        sync = FakeDaoSyncState()
        activityGuard = WalletActivityGuard()
        service = DaoService(
            feed: feed,
            keys: keys,
            auth: auth,
            wallet: { DaoFixtures.wallet() },
            network: { .testnet },
            sync: sync,
            background: FakeBackgroundTasks(),
            activityGuard: activityGuard
        )
    }

    override func tearDown() async throws {
        service = nil
        feed = nil
        keys = nil
        auth = nil
        sync = nil
        activityGuard = nil
    }

    func testTheGuardIsHeldWhileThePromptIsUpAndReleasedAfterASend() async {
        let heldDuringPrompt = Captured<Bool>()
        keys.whileLoading = { [unowned self] in heldDuringPrompt.value = self.activityGuard.blocksWalletChange }

        let result = await service.deposit(amount: 150 * ckb)

        XCTAssertEqual(result, .sent(DaoFixtures.txHash))
        XCTAssertEqual(heldDuringPrompt.value, true)
        XCTAssertEqual(activityGuard.blockingReason, nil)
    }

    func testTheGuardBlocksAWalletChangeWhileAnOperationIsInFlight() async {
        let reason = Captured<BusyReason?>()
        keys.whileLoading = { [unowned self] in reason.value = .some(self.activityGuard.blockingReason) }

        _ = await service.withdraw(deposited)

        XCTAssertEqual(reason.value, .some(.dao))
    }

    func testTheGuardIsReleasedOnEveryWayOut() async {
        // A refusal before the prompt.
        feed.preflightError = FakeFeedError(message: DaoGateway.companion.ALREADY_UNLOCKED_MESSAGE)
        _ = await service.unlock(DaoFixtures.position("a3", status: .unlockable))
        XCTAssertFalse(activityGuard.blocksWalletChange, "refused before the prompt")
        feed.preflightError = nil

        // A dismissed prompt.
        auth.granted = false
        _ = await service.withdraw(deposited)
        XCTAssertFalse(activityGuard.blocksWalletChange, "auth dismissed")
        auth.granted = true

        // A failed key read.
        keys.result = .failure(.notFound)
        _ = await service.withdraw(deposited)
        XCTAssertFalse(activityGuard.blocksWalletChange, "key unreadable")
        keys.result = .success(PocketNode.WalletKeyBundle(privateKeyHex: DaoFixtures.keyHex, mnemonic: "abandon abandon about"))

        // A broadcast that fails.
        feed.operationResult = .failure(FakeFeedError(message: "rejected"))
        _ = await service.withdraw(deposited)
        XCTAssertFalse(activityGuard.blocksWalletChange, "broadcast failed")
        feed.operationResult = .success(DaoFixtures.txHash)

        // A broadcast that lands.
        _ = await service.withdraw(deposited)
        XCTAssertFalse(activityGuard.blocksWalletChange, "sent")
        XCTAssertNil(service.claims.inFlight)
    }

    func testAWalletChangeInProgressRefusesTheOperationBeforeAnyPrompt() async throws {
        let change = try XCTUnwrap(activityGuard.tryBegin(.walletChange))

        let result = await service.deposit(amount: 150 * ckb)

        XCTAssertEqual(result, .refused(DaoCopy.walletChanging))
        XCTAssertEqual(DaoCopy.walletChanging, "Switching wallets. Try again in a moment.")
        XCTAssertEqual(auth.requestCount, 0)
        XCTAssertNil(service.claims.inFlight)
        activityGuard.end(change)
    }

    /// A broadcast that hangs after every prompt is answered must not hold
    /// wallet changes off, but still refuses a second DAO operation.
    func testAHungDaoBroadcastDoesNotBlockAWalletChangeButStillRefusesAnotherOperation() async throws {
        let entered = Captured<Bool>()
        let release = Captured<CheckedContinuation<Void, Never>>()
        feed.duringOperation = {
            entered.value = true
            await withCheckedContinuation { release.value = $0 }
        }
        let service = self.service!
        let first = Task { @MainActor in await service.deposit(amount: 150 * self.ckb) }
        for _ in 0..<300 where entered.value != true { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertEqual(entered.value, true)

        XCTAssertFalse(activityGuard.blocksWalletChange, "the hold went before the broadcast")
        let change = try XCTUnwrap(activityGuard.tryBegin(.walletChange), "a wallet change may start")
        activityGuard.end(change)
        let second = await service.deposit(amount: 200 * ckb)
        XCTAssertEqual(second, .refused(DaoCopy.busy), "the in-flight claim still refuses a second operation")
        XCTAssertNotNil(service.claims.inFlight)

        release.value?.resume()
        _ = await first.value
        XCTAssertNil(service.claims.inFlight)
    }

    func testClearDraftForgetsTheTypedAmount() {
        service.depositDraft = "150"

        service.clearDraft()

        XCTAssertEqual(service.depositDraft, "")
    }

    func testClearClaimsForAWalletKeepsTheOthers() async {
        _ = await service.withdraw(deposited)
        let mine = DaoClaims.heldKey(walletId: DaoFixtures.walletId, key: deposited.outPoint.key)
        XCTAssertNotNil(service.claims.held[mine])

        service.clearClaims(forWallet: DaoFixtures.otherWalletId)
        XCTAssertNotNil(service.claims.held[mine], "another wallet's claims are not this one's")

        service.clearClaims(forWallet: DaoFixtures.walletId)
        XCTAssertNil(service.claims.held[mine])
    }
}
