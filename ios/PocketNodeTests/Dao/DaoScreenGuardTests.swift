@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The screen's guards around a confirm: the reserve against the balance as it
/// is at confirm, the wallet a sheet was opened for, read-only phases closing
/// every sheet, the read after a broadcast, and how long a notice stays.
@MainActor
final class DaoScreenGuardTests: XCTestCase {
    private var service: FakeDaoService!
    private var model: DaoViewModel!
    private let ckb = DaoFixtures.ckb

    override func setUp() async throws {
        service = FakeDaoService()
        model = DaoViewModel(service: service, amountLocale: .enUS, sleeper: RecordingSleeper())
    }

    override func tearDown() async throws {
        model = nil
        service = nil
    }

    private func settle(_ n: Int = 200) async {
        for _ in 0..<n { await Task.yield() }
    }

    private func live(_ positions: [DaoPosition], pending: [DaoPendingDeposit] = [], reserved: Set<String> = []) async {
        service.loadResult = .success(DaoScreenData(positions: positions, pendingDeposits: pending, reservedKeys: reserved))
        await model.refresh()
    }

    // MARK: - The reserve

    func testContinueWaitsForALiveBalance() async {
        await live([])
        service.availableShannons = 300 * ckb
        service.balanceIsLive = false
        model.updateDepositDraft("200")

        XCTAssertNil(model.depositError)
        XCTAssertFalse(model.canContinueDeposit)
        model.continueDeposit()
        XCTAssertNil(model.depositReview)
    }

    func testConfirmChecksTheReserveAgainstTheBalanceAsItIsNow() async {
        await live([])
        service.availableShannons = 300 * ckb
        model.updateDepositDraft("237.99")
        model.continueDeposit()
        XCTAssertNotNil(model.depositReview, "precondition: the review opened on a live 300 CKB")
        service.availableShannons = 29_900_090_000 // 299.0009 CKB, live
        XCTAssertEqual(model.depositError, DaoCopy.keepReserve, "precondition: the draft now breaks the reserve")

        model.confirmDeposit()
        await settle()

        XCTAssertEqual(service.depositCalls, [], "deposit sent although it leaves less than 62 CKB")
        XCTAssertEqual(model.notice, DaoCopy.keepReserve)
        XCTAssertNil(model.depositReview)
    }

    func testConfirmHandsTheServiceTheReserveAndTheScreen() async {
        await live([])
        model.updateDepositDraft("150")
        model.continueDeposit()

        model.confirmDeposit()
        await settle()

        XCTAssertEqual(service.depositCalls, [150 * ckb])
        XCTAssertEqual(service.keepBacks, [DaoViewModel.reserveShannons])
        XCTAssertEqual(service.contexts, [.live()])
    }

    // MARK: - The wallet

    func testADepositReviewIsDroppedWhenTheActiveWalletChanges() async {
        await live([])
        model.updateDepositDraft("200")
        model.continueDeposit()
        XCTAssertNotNil(model.depositReview)

        service.activeWalletId = DaoFixtures.otherWalletId
        await live([])

        XCTAssertNil(model.depositReview, "a review opened for w1 survived a switch to w2")
        XCTAssertEqual(service.depositDraft, "", "the draft belongs to the previous wallet")
        model.confirmDeposit()
        await settle()
        XCTAssertEqual(service.depositCalls, [])
    }

    func testAReviewForAnotherWalletIsRefusedAtConfirm() async {
        await live([])
        model.depositReview = DaoViewModel.DepositReview(walletId: DaoFixtures.otherWalletId, amountShannons: 150 * ckb, feeShannons: 1)

        model.confirmDeposit()
        await settle()

        XCTAssertEqual(service.depositCalls, [])
        XCTAssertEqual(model.notice, DaoCopy.walletChanged)
    }

    func testOpenSheetsCloseWhenTheWalletChanges() async {
        let row = DaoFixtures.position("a1", status: .deposited)
        await live([row])
        model.requestWithdraw(model.active[0])

        service.activeWalletId = DaoFixtures.otherWalletId
        await live([row])

        XCTAssertNil(model.withdrawKey)
    }

    func testAWithdrawReviewLeftUpByADroppedReadIsRefusedForTheNewWallet() async {
        let row = DaoFixtures.position("a1", status: .deposited)
        await live([row])
        model.requestWithdraw(model.active[0])
        let gate = Gate()
        service.duringLoad = { await gate.wait() }
        let model = self.model!
        let read = Task { await model.refresh() }
        await settle()
        service.activeWalletId = DaoFixtures.otherWalletId
        gate.open()
        await read.value
        XCTAssertNotNil(model.withdrawKey, "precondition: the dropped read left w1's review up")

        model.confirmWithdraw()
        await settle()

        XCTAssertEqual(service.contexts, [], "w1's row was confirmed as w2's")
        XCTAssertTrue(service.withdrawCalls.isEmpty)
        XCTAssertEqual(model.notice, DaoCopy.walletChanged)
    }

    func testAnUnlockReviewLeftUpByADroppedReadIsRefusedToo() async {
        let row = DaoFixtures.position("a3", status: .unlockable)
        await live([row])
        model.requestUnlock(model.active[0])
        let gate = Gate()
        service.duringLoad = { await gate.wait() }
        let model = self.model!
        let read = Task { await model.refresh() }
        await settle()
        service.activeWalletId = DaoFixtures.otherWalletId
        gate.open()
        await read.value

        model.confirmUnlock()
        await settle()

        XCTAssertTrue(service.unlockCalls.isEmpty)
        XCTAssertEqual(model.notice, DaoCopy.walletChanged)
    }

    func testAConfirmWithNoActiveWalletSaysSo() async {
        let row = DaoFixtures.position("a1", status: .deposited)
        await live([row])
        model.requestWithdraw(model.active[0])

        service.activeWalletId = nil
        model.confirmWithdraw()
        await settle()

        XCTAssertTrue(service.withdrawCalls.isEmpty)
        XCTAssertEqual(model.notice, DaoCopy.noActiveWallet)
    }

    func testTheDepositReviewShowsThePlansFee() async {
        await live([])
        service.quotedDepositFee = 4_321
        model.updateDepositDraft("150")

        model.continueDeposit()
        await settle()

        XCTAssertEqual(model.depositReview?.feeShannons, 4_321)
        XCTAssertEqual(model.depositReview?.amountShannons, 150 * ckb)
    }

    func testTheReviewKeepsTheEstimateWhenNoPlanIsQuoted() async {
        await live([])
        model.updateDepositDraft("150")

        model.continueDeposit()
        await settle()

        XCTAssertEqual(model.depositReview?.feeShannons, model.depositFee)
    }

    func testAPollThatJoinedADroppedReadReadsAgainForTheActiveWallet() async {
        await live([])
        let gate = Gate()
        service.duringLoad = { await gate.wait() }
        let model = self.model!
        let owner = Task { await model.refresh() }
        await settle()
        let joiner = Task { await model.refresh() }
        await settle()
        XCTAssertEqual(service.loadCalls, 2, "precondition: the second refresh joined the first")

        service.activeWalletId = DaoFixtures.otherWalletId
        service.duringLoad = nil
        let theirs = DaoFixtures.position("b1", status: .deposited)
        service.loadResult = .success(DaoScreenData(positions: [theirs]))
        gate.open()
        await owner.value
        await joiner.value

        XCTAssertEqual(service.loadCalls, 3, "the joined read was dropped and nothing read for w2")
        XCTAssertEqual(model.active.map(\.outPoint), [theirs.outPoint])
        XCTAssertFalse(model.isRefreshing)
    }

    func testAPollThatJoinedAReadForTheSameWalletDoesNotReadAgain() async {
        await live([])
        let gate = Gate()
        service.duringLoad = { await gate.wait() }
        let model = self.model!
        let owner = Task { await model.refresh() }
        await settle()
        let joiner = Task { await model.refresh() }
        await settle()

        gate.open()
        await owner.value
        await joiner.value

        XCTAssertEqual(service.loadCalls, 2)
    }

    // MARK: - Read-only phases

    func testAReadOnlyScreenClosesAnOpenWithdrawReview() async {
        let row = DaoFixtures.position("a1", status: .deposited)
        await live([row])
        model.requestWithdraw(model.active[0])
        XCTAssertNotNil(model.withdrawKey, "precondition")
        service.loadResult = .failure(FakeFeedError(message: "boom"))
        service.localResult = [row]

        await model.refresh()

        XCTAssertEqual(model.phase, .local(reason: DaoCopy.readFailed))
        XCTAssertNil(model.withdrawKey, "withdraw review still up in a read-only phase")
        model.confirmWithdraw()
        await settle()
        XCTAssertTrue(service.withdrawCalls.isEmpty, "a read-only screen handed a withdraw to the service")
    }

    func testAReadOnlyScreenClosesTheDepositSheetsToo() async {
        await live([])
        model.updateDepositDraft("150")
        model.continueDeposit()
        model.openDepositSheet()
        service.isRegistered = false

        await model.refresh()

        XCTAssertNil(model.depositReview)
        XCTAssertFalse(model.isDepositSheetPresented)
    }

    func testAReviewWhosePositionIsReservedCloses() async {
        let row = DaoFixtures.position("a3", status: .unlockable)
        await live([row])
        model.requestUnlock(model.active[0])

        await live([row], reserved: [row.outPoint.key])

        XCTAssertNil(model.unlockKey)
    }

    func testAConfirmCarriesTheScreensPhaseAndReservations() async {
        let row = DaoFixtures.position("a1", status: .deposited)
        let other = DaoFixtures.position("a2", status: .deposited)
        await live([row, other], reserved: [other.outPoint.key])
        model.requestWithdraw(model.active.first { $0.outPoint == row.outPoint }!)

        model.confirmWithdraw()
        await settle()

        XCTAssertEqual(service.contexts, [.live(reserved: [other.outPoint.key])])
    }

    // MARK: - The read after a broadcast

    func testASentOperationGetsAFreshReadEvenWithOneInFlight() async {
        await live([])
        let gate = Gate()
        service.duringLoad = { [unowned self] in
            if self.service.loadCalls == 2 { await gate.wait() }
        }
        let model = self.model!
        let first = Task { await model.refresh() }
        for _ in 0..<500 where service.loadCalls < 2 { await Task.yield() }
        XCTAssertEqual(service.loadCalls, 2)
        model.depositReview = DaoViewModel.DepositReview(walletId: DaoFixtures.walletId, amountShannons: 200 * ckb, feeShannons: 1_200)
        model.confirmDeposit()
        for _ in 0..<500 where service.depositCalls.isEmpty { await Task.yield() }
        await settle()
        service.loadResult = .success(DaoScreenData(
            positions: [],
            pendingDeposits: [DaoPendingDeposit(txHash: DaoFixtures.txHash, amountShannons: 200 * ckb, createdAtMs: 0)]
        ))

        gate.open()
        await first.value
        await settle()

        XCTAssertEqual(service.loadCalls, 3, "the post-broadcast refresh joined the stale read")
        XCTAssertFalse(model.pendingDeposits.isEmpty, "no trace of the new deposit")
    }

    func testAReadSupersededByAFreshOneIsDropped() async {
        let gate = Gate()
        service.loadResult = .success(DaoScreenData(positions: [DaoFixtures.position("a1")]))
        service.duringLoad = { [unowned self] in
            if self.service.loadCalls == 1 { await gate.wait() }
        }
        let model = self.model!
        let stale = Task { await model.refresh() }
        for _ in 0..<500 where service.loadCalls < 1 { await Task.yield() }
        let fresh = Task { await model.refresh(fresh: true) }
        await settle()
        service.loadResult = .success(DaoScreenData(positions: []))

        gate.open()
        await stale.value
        await fresh.value

        XCTAssertEqual(service.loadCalls, 2)
        XCTAssertTrue(model.active.isEmpty, "only the fresh read was applied")
    }

    // MARK: - Notices

    func testARescanNoticeClearsOnceTheScanHasNothingLeftToFind() async {
        await live([])
        await model.confirmDeepRescan()?.value
        XCTAssertEqual(model.notice, DaoCopy.deepRescanStarted(block: 0), "precondition")

        await live([])
        await live([])

        XCTAssertNil(model.notice, "rescan notice still up with nothing awaiting the index")
    }

    func testARescanNoticeStaysWhileRowsAwaitTheIndex() async {
        let awaiting = DaoFixtures.position("a6", status: .deposited, awaiting: true)
        await live([awaiting])
        await model.confirmDeepRescan()?.value

        await live([awaiting])
        await live([awaiting])
        XCTAssertNotNil(model.notice)

        await live([DaoFixtures.position("a6", status: .deposited)])
        XCTAssertNil(model.notice)
    }

    func testARefusalNoticeClearsOnALaterLiveRead() async {
        let row = DaoFixtures.position("a1", status: .deposited)
        await live([row])
        service.operationResult = .refused(DaoCopy.busy)
        model.requestWithdraw(model.active[0])
        model.confirmWithdraw()
        for _ in 0..<500 where model.notice == nil { await Task.yield() }
        XCTAssertEqual(model.notice, DaoCopy.busy, "precondition")

        await live([row])
        XCTAssertEqual(model.notice, DaoCopy.busy, "it survives the next read")
        await live([row])

        XCTAssertNil(model.notice, "refusal notice still up after later live reads")
    }

    // MARK: - Unknown status

    func testAnUnknownStatusOffersNothingAndSaysSo() async {
        let row = DaoFixtures.position("a1", status: .unknown)
        await live([row])

        XCTAssertFalse(model.canWithdraw(model.active[0]))
        XCTAssertFalse(model.canUnlock(model.active[0]))
        XCTAssertEqual(model.statusLine(model.active[0]), DaoCopy.statusUnknown)
        XCTAssertFalse(
            DaoActionRules.canAct(row, claims: DaoClaims(), activeWalletId: DaoFixtures.walletId, reserved: [], phase: .live)
        )
    }

    func testEveryKotlinStatusMapsToItsOwnCase() {
        let pairs: [(DaoCellStatus, DaoPositionStatus)] = [
            (.depositing, .depositing), (.deposited, .deposited), (.withdrawing, .withdrawing),
            (.locked, .locked), (.unlockable, .unlockable), (.unlocking, .unlocking), (.completed, .completed),
        ]
        for (kotlin, swift) in pairs {
            XCTAssertEqual(DaoPositionStatus(kotlin), swift, "\(kotlin)")
        }
    }

    // MARK: - Copy

    func testTheDepositSheetAndItsReviewHaveDifferentTitles() {
        XCTAssertNotEqual(DaoCopy.depositSheetTitle, DaoCopy.depositReviewTitle)
        XCTAssertEqual(DaoCopy.depositReviewTitle, "Review deposit")
    }
}
