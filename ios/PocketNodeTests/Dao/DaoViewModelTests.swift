@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The DAO screen's decisions over a fake service: phases, polling, the
/// deposit form, the sheets, and which rows offer which action.
@MainActor
final class DaoViewModelTests: XCTestCase {
    private var service: FakeDaoService!
    private var sleeper: RecordingSleeper!
    private var model: DaoViewModel!

    override func setUp() async throws {
        service = FakeDaoService()
        sleeper = RecordingSleeper()
        model = DaoViewModel(service: service, amountLocale: .enUS, sleeper: sleeper)
    }

    override func tearDown() async throws {
        model = nil
        service = nil
        sleeper = nil
    }

    private let ckb = DaoFixtures.ckb

    private func live(_ positions: [DaoPosition], pending: [DaoPendingDeposit] = [], reserved: Set<String> = []) async {
        service.loadResult = .success(DaoScreenData(positions: positions, pendingDeposits: pending, reservedKeys: reserved))
        await model.refresh()
    }

    // MARK: - Lists

    func testActiveRowsAreSortedNewestFirstWithAWeightedApc() async {
        await live([
            DaoFixtures.position("a1", capacity: 100 * ckb, compensation: 1, block: 5, apc: 2.0),
            DaoFixtures.position("a2", capacity: 300 * ckb, compensation: 2, block: 9, apc: 3.0),
            DaoFixtures.position("a3", status: .completed, capacity: 70 * ckb, compensation: 4, block: 1),
        ])

        XCTAssertEqual(model.phase, .live)
        XCTAssertEqual(model.active.map(\.depositBlockNumber), [9, 5])
        XCTAssertEqual(model.completed.count, 1)
        XCTAssertEqual(model.overview.apc, 2.75, accuracy: 1e-9)
        XCTAssertEqual(model.overview.totalCompensation, 7)
        XCTAssertEqual(service.reconcileCalls, 1)
    }

    func testNoMeasuredApcFallsBackToAndroidsFigure() async {
        await live([DaoFixtures.position()])
        XCTAssertEqual(model.overview.apc, 2.47)
    }

    // MARK: - Phases

    func testNoSyncModeAsksForOneAndReadsNothing() async {
        service.syncModeChosen = false

        await model.refresh()

        XCTAssertEqual(model.phase, .needsSyncMode)
        XCTAssertEqual(service.loadCalls, 0)
        XCTAssertEqual(service.localCalls, 0)
    }

    func testBeforeTheLightClientIsReadyTheDevicesRecordsShowReadOnly() async {
        service.isRegistered = false
        service.localResult = [DaoFixtures.position(status: .deposited)]

        await model.refresh()

        XCTAssertEqual(model.phase, .local(reason: DaoCopy.waitingForLightClient))
        XCTAssertEqual(model.active.count, 1)
        XCTAssertFalse(model.canWithdraw(model.active[0]))
        XCTAssertEqual(service.loadCalls, 0)
    }

    func testAReadFailureFallsBackToTheDevicesRecordsWithoutAnAlert() async {
        service.loadResult = .failure(FakeFeedError(message: "cells page 1 unreadable"))
        service.localResult = [DaoFixtures.position(status: .unlockable)]

        await model.refresh()

        XCTAssertEqual(model.phase, .local(reason: DaoCopy.readFailed))
        XCTAssertFalse(model.canUnlock(model.active[0]))
        XCTAssertNil(service.alert)
        XCTAssertNil(model.visibleAlert)
        XCTAssertFalse(model.canContinueDeposit)
    }

    // MARK: - Saved positions while checking

    private func savedRows() -> [DaoPosition] {
        [
            DaoFixtures.position("a1", status: .deposited, block: 9, saved: true),
            DaoFixtures.position("a3", status: .unlockable, block: 5, saved: true),
        ]
    }

    func testBeforeVerificationSavedPositionsListWithNoActionAndAreNeverActionable() async {
        service.isRegistered = false
        service.localResult = []
        service.savedResult = savedRows()

        await model.refresh()

        XCTAssertEqual(model.phase, .checking)
        XCTAssertEqual(model.active.map(\.outPoint.key), savedRows().map(\.outPoint.key))
        for position in model.active {
            XCTAssertFalse(model.canWithdraw(position))
            XCTAssertFalse(model.canUnlock(position))
            XCTAssertNil(model.statusLine(position), "a saved row says nothing about the chain")
            model.requestWithdraw(position)
            model.requestUnlock(position)
        }
        XCTAssertNil(model.withdrawKey)
        XCTAssertNil(model.unlockKey)
        XCTAssertFalse(model.canOpenDeposit)
        XCTAssertEqual(service.loadCalls, 0)
        XCTAssertEqual(service.withdrawCalls.count + service.unlockCalls.count, 0)
    }

    func testAFailedReadBeforeVerificationAlsoListsTheSavedPositionsAsChecking() async {
        service.loadResult = .failure(FakeFeedError(message: "Chain cache verification is not ready"))
        service.localResult = []
        service.savedResult = savedRows()

        await model.refresh()

        XCTAssertEqual(model.phase, .checking)
        XCTAssertEqual(model.active.count, 2)
        XCTAssertFalse(model.canWithdraw(model.active[0]))
    }

    func testTheVerifiedListReplacesTheSavedOneWhenTheCheckCompletes() async {
        service.isRegistered = false
        service.savedResult = savedRows()
        await model.refresh()
        XCTAssertEqual(model.phase, .checking)

        service.isRegistered = true
        await live([DaoFixtures.position("a1", status: .deposited, block: 9)])

        XCTAssertEqual(model.phase, .live)
        XCTAssertEqual(model.active.count, 1)
        XCTAssertFalse(model.active[0].savedUnverified)
        XCTAssertTrue(model.canWithdraw(model.active[0]))
    }

    func testTheOrdinaryLocalListWinsOverSavedRowsOnceItIsVerified() async {
        service.isRegistered = false
        service.localResult = [DaoFixtures.position(status: .deposited)]
        service.savedResult = savedRows()

        await model.refresh()

        XCTAssertEqual(model.phase, .local(reason: DaoCopy.waitingForLightClient))
        XCTAssertEqual(service.savedCalls, 0, "saved rows are asked for only when nothing is verified")
    }

    func testNothingSavedKeepsTheWaitingMessage() async {
        service.isRegistered = false

        await model.refresh()

        XCTAssertEqual(model.phase, .local(reason: DaoCopy.waitingForLightClient))
        XCTAssertTrue(model.active.isEmpty)
    }

    func testSavedRowsReadForAWalletNoLongerActiveAreDropped() async {
        service.isRegistered = false
        service.savedResult = savedRows()
        service.duringLoadSaved = { [unowned self] in self.service.activeWalletId = DaoFixtures.otherWalletId }

        await model.refresh()

        XCTAssertEqual(model.phase, .loading)
        XCTAssertTrue(model.active.isEmpty, "another wallet's rows are never shown")
    }

    // MARK: - Handed-back position

    func testAHandedBackPositionKeepsItsActionAndSaysTheEarlierTransactionWasNotConfirmed() async {
        await live([
            DaoFixtures.position("a1", status: .deposited, block: 9, earlier: true),
            DaoFixtures.position("a3", status: .unlockable, block: 5, earlier: true),
            DaoFixtures.position("a4", status: .deposited, block: 3),
        ])

        let byKey = Dictionary(uniqueKeysWithValues: model.active.map { ($0.outPoint.key, $0) })
        let withdraw = byKey[DaoFixtures.outPoint("a1").key]!
        let unlock = byKey[DaoFixtures.outPoint("a3").key]!
        let plain = byKey[DaoFixtures.outPoint("a4").key]!
        XCTAssertEqual(model.statusLine(withdraw), DaoCopy.earlierTxNotConfirmed)
        XCTAssertEqual(model.statusLine(unlock), DaoCopy.earlierTxNotConfirmed)
        XCTAssertNil(model.statusLine(plain))
        XCTAssertTrue(model.canWithdraw(withdraw))
        XCTAssertTrue(model.canUnlock(unlock))
    }

    func testAnIncompleteScanSaysSo() async {
        service.loadResult = .success(DaoScreenData(positions: [], scanComplete: false))
        await model.refresh()
        XCTAssertFalse(model.scanComplete)
    }

    // MARK: - Refresh

    func testRefreshIsSingleFlight() async {
        service.duringLoad = { await Task.yield() }

        let model = self.model!
        async let first: Void = model.refresh()
        async let second: Void = model.refresh()
        _ = await (first, second)

        XCTAssertEqual(service.loadCalls, 1)
        XCTAssertFalse(model.isRefreshing)
    }

    func testAReadForAWalletNoLongerActiveIsDropped() async {
        service.loadResult = .success(DaoScreenData(positions: [DaoFixtures.position()]))
        service.duringLoad = { [unowned self] in self.service.activeWalletId = DaoFixtures.otherWalletId }

        await model.refresh()

        XCTAssertEqual(model.phase, .loading)
        XCTAssertTrue(model.active.isEmpty)
    }

    // MARK: - A deposit in flight

    private func depositClaim(_ walletId: String = DaoFixtures.walletId, kind: DaoClaim.Kind = .deposit(150 * DaoFixtures.ckb)) -> DaoClaim {
        DaoClaim(token: UUID(), walletId: walletId, kind: kind, key: nil, txHash: nil, startedAt: Date())
    }

    func testWhileADepositIsBeingPreparedDepositIsOffAndTheScreenSaysSo() async {
        await live([])
        XCTAssertTrue(model.canOpenDeposit, "precondition")

        service.claims.inFlight = depositClaim()

        XCTAssertTrue(model.isPreparingDeposit)
        XCTAssertFalse(model.canOpenDeposit)
        model.openDepositSheet()
        XCTAssertFalse(model.isDepositSheetPresented, "a second deposit sheet opened while one was in flight")

        service.claims.inFlight = nil
        XCTAssertFalse(model.isPreparingDeposit)
        XCTAssertTrue(model.canOpenDeposit)
    }

    func testOnlyADepositOfTheWalletOnScreenReadsAsPreparing() async {
        await live([])

        service.claims.inFlight = depositClaim(kind: .withdraw)
        XCTAssertFalse(model.isPreparingDeposit)
        service.claims.inFlight = depositClaim(DaoFixtures.otherWalletId)
        XCTAssertFalse(model.isPreparingDeposit)
    }

    // MARK: - Deep rescan

    func testADeepRescanFailureShowsPlainCopyNotTheRawReason() async {
        await live([DaoFixtures.position(outside: true)])
        service.rescanResult = .failure(
            DaoAlert(walletId: DaoFixtures.walletId, message: "Light client refused script registration", detail: nil)
        )

        await model.confirmDeepRescan()?.value

        XCTAssertEqual(model.notice, DaoCopy.deepRescanFailed)
        XCTAssertFalse(model.isDeepRescanning)
    }

    // MARK: - Polling

    /// One poll loop in a task of its own: the sleeper ends it by cancelling
    /// the task it runs in, which must not be the test's.
    private func poll(_ model: DaoViewModel) async {
        await Task { await model.pollLoop() }.value
    }

    func testThePollIsThirtySecondsWhenIdle() async {
        sleeper.stopAfter = 1
        service.loadResult = .success(DaoScreenData(positions: [DaoFixtures.position()]))

        await poll(model)

        XCTAssertEqual(sleeper.intervals, [30])
        XCTAssertEqual(service.loadCalls, 1)
    }

    func testThePollIsTenSecondsWhileAnythingIsOnItsWay() async {
        sleeper.stopAfter = 1
        service.loadResult = .success(DaoScreenData(positions: [DaoFixtures.position(status: .withdrawing)]))
        await poll(model)
        XCTAssertEqual(sleeper.intervals, [10], "a confirming row")

        let pendingSleeper = RecordingSleeper()
        model = DaoViewModel(service: service, amountLocale: .enUS, sleeper: pendingSleeper)
        service.loadResult = .success(
            DaoScreenData(positions: [], pendingDeposits: [DaoPendingDeposit(txHash: "0x1", amountShannons: 1, createdAtMs: 0)])
        )
        await poll(model)
        XCTAssertEqual(pendingSleeper.intervals, [10], "a pending deposit")

        let heldSleeper = RecordingSleeper()
        model = DaoViewModel(service: service, amountLocale: .enUS, sleeper: heldSleeper)
        service.loadResult = .success(DaoScreenData(positions: [DaoFixtures.position()]))
        let claim = DaoClaim(token: UUID(), walletId: DaoFixtures.walletId, kind: .withdraw, key: "k", txHash: "0x2", startedAt: Date())
        service.claims.held["w1:k"] = claim
        await poll(model)
        XCTAssertEqual(heldSleeper.intervals, [10], "a held claim")
    }

    func testThePollSkipsTheReadWhileAnOperationIsBeingPreparedOrTheSceneIsInactive() async {
        sleeper.stopAfter = 3
        service.isBusy = true
        sleeper.betweenPolls = { [unowned self] in
            if self.sleeper.intervals.count == 1 {
                self.service.isBusy = false
                self.model.isSceneActive = false
            } else {
                self.model.isSceneActive = true
            }
        }

        await poll(model)

        XCTAssertEqual(sleeper.intervals.count, 3)
        XCTAssertEqual(service.loadCalls, 1, "busy skipped the first read, an inactive scene the second")
    }

    // MARK: - Rows

    func testOnlyAnUnlockableRowOffersUnlockAndOnlyADepositedRowOffersWithdraw() async {
        let rows = [
            DaoFixtures.position("a1", status: .deposited),
            DaoFixtures.position("a2", status: .locked, lockHours: 76),
            DaoFixtures.position("a3", status: .unlockable),
            DaoFixtures.position("a4", status: .withdrawing),
            DaoFixtures.position("a5", status: .deposited, outside: true),
            DaoFixtures.position("a6", status: .deposited, awaiting: true),
        ]
        await live(rows)
        let byKey = Dictionary(uniqueKeysWithValues: model.active.map { ($0.outPoint.key, $0) })
        func row(_ b: String) -> DaoPosition { byKey[DaoFixtures.outPoint(b).key]! }

        XCTAssertTrue(model.canWithdraw(row("a1")))
        XCTAssertFalse(model.canUnlock(row("a1")))
        XCTAssertFalse(model.canWithdraw(row("a2")))
        XCTAssertFalse(model.canUnlock(row("a2")))
        XCTAssertTrue(model.canUnlock(row("a3")))
        XCTAssertFalse(model.canWithdraw(row("a4")))
        XCTAssertFalse(model.canWithdraw(row("a5")), "outside the window: read-only on iOS")
        XCTAssertFalse(model.canWithdraw(row("a6")), "awaiting the index: read-only")

        XCTAssertEqual(model.statusLine(row("a2")), "Unlock in 3d 4h")
        XCTAssertEqual(model.statusLine(row("a3")), DaoCopy.readyToUnlock)
        XCTAssertEqual(model.statusLine(row("a4")), DaoCopy.confirming)
        XCTAssertEqual(model.statusLine(row("a5")), DaoCopy.outsideWindow)
        XCTAssertEqual(model.statusLine(row("a6")), DaoCopy.awaitingIndex)
        XCTAssertEqual(model.outsideWindowCount, 1)
    }

    func testALockedRowWithNoHoursSaysSo() async {
        await live([DaoFixtures.position(status: .locked, lockHours: nil)])
        XCTAssertEqual(model.statusLine(model.active[0]), DaoCopy.unlockTimeUnknown)
        XCTAssertEqual(DaoCopy.unlockCountdown(hours: 5), "Unlock in 5h")
    }

    func testAReservedOrHeldRowReadsConfirmingAndOffersNothing() async {
        let p = DaoFixtures.position("a1", status: .deposited)
        await live([p], reserved: [p.outPoint.key])
        XCTAssertEqual(model.statusLine(model.active[0]), DaoCopy.confirming)
        XCTAssertFalse(model.canWithdraw(model.active[0]))
    }

    // MARK: - Sheets

    func testConfirmClearsTheSheetSynchronously() async {
        let p = DaoFixtures.position("a1", status: .deposited)
        await live([p])
        model.requestWithdraw(model.active[0])
        XCTAssertEqual(model.withdrawTarget, p)

        model.confirmWithdraw()

        XCTAssertNil(model.withdrawKey, "cleared before the operation runs")
        XCTAssertNil(model.withdrawTarget)
        await Task.yield()
        await Task.yield()
        XCTAssertEqual(service.withdrawCalls, [p])
    }

    func testAStaleTargetClosesItsSheet() async {
        let p = DaoFixtures.position("a3", status: .unlockable)
        await live([p])
        model.requestUnlock(model.active[0])
        XCTAssertNotNil(model.unlockTarget)

        await live([DaoFixtures.position("a3", status: .unlocking)])

        XCTAssertNil(model.unlockKey)
        XCTAssertNil(model.unlockTarget)
    }

    func testARefusalIsShownInline() async {
        let p = DaoFixtures.position("a1", status: .deposited)
        await live([p])
        service.operationResult = .refused(DaoCopy.busy)
        model.requestWithdraw(model.active[0])

        model.confirmWithdraw()
        for _ in 0..<5 { await Task.yield() }

        XCTAssertEqual(model.notice, DaoCopy.busy)
    }

    func testUnlockReviewShowsTheExactFeeAndTheNetAmount() async {
        let p = DaoFixtures.position("a3", status: .unlockable, capacity: 250 * ckb, compensation: 3_250_000)
        await live([p])

        XCTAssertEqual(model.unlockFee, service.estimateFee(inputs: 1, outputs: 1))
        XCTAssertEqual(model.unlockReceives(p), 250 * ckb + 3_250_000 - model.unlockFee)
        XCTAssertEqual(model.withdrawFee, service.estimateFee(inputs: 2, outputs: 2))
    }

    // MARK: - Alerts

    func testAnAlertForAnotherWalletIsNotShown() {
        service.alert = DaoAlert(walletId: DaoFixtures.walletId, message: "m", detail: nil)
        XCTAssertNotNil(model.visibleAlert)

        service.activeWalletId = DaoFixtures.otherWalletId

        XCTAssertNil(model.visibleAlert)
    }

    // MARK: - Deposit form

    private func type(_ text: String) {
        service.depositDraft = ""
        model.updateDepositDraft(text)
    }

    func testDepositValidation() async {
        await live([])
        service.availableShannons = 1_000 * ckb
        let fee = service.estimateFee(inputs: 1, outputs: 2)

        type("101.99")
        XCTAssertEqual(model.depositError, DaoCopy.minimumDeposit)
        XCTAssertFalse(model.canContinueDeposit)

        type("1000.5")
        XCTAssertEqual(model.depositError, DaoCopy.exceedsBalance)

        type("950")
        XCTAssertEqual(model.depositError, DaoCopy.keepReserve, "950 leaves less than 62 CKB plus the fee")

        type(formatCkbForInput(shannons: 1_000 * ckb - 62 * ckb - fee, locale: AmountLocale.enUS))
        XCTAssertNil(model.depositError)
        XCTAssertTrue(model.canContinueDeposit)

        type("102")
        XCTAssertNil(model.depositError)
    }

    func testMaxKeepsTheReserveAndWaitsForALiveBalance() async {
        await live([])
        service.availableShannons = 1_000 * ckb
        service.balanceIsLive = false

        model.useMax()
        XCTAssertFalse(model.canUseMax)
        XCTAssertEqual(service.depositDraft, "", "MAX does nothing on a cached balance")

        service.balanceIsLive = true
        model.useMax()
        let expected = 1_000 * ckb - DaoViewModel.reserveShannons - service.estimateFee(inputs: 1, outputs: 2)
        XCTAssertEqual(model.maxDepositable, expected)
        XCTAssertEqual(model.depositAmount, expected)
        XCTAssertEqual(DaoViewModel.reserveShannons, 62 * ckb)
    }

    func testContinueOpensTheReviewAndConfirmDeposits() async {
        await live([])
        type("150")
        model.openDepositSheet()

        model.continueDeposit()

        XCTAssertFalse(model.isDepositSheetPresented)
        let review = model.depositReview
        XCTAssertEqual(review?.amountShannons, 150 * ckb)
        XCTAssertEqual(review?.feeShannons, service.estimateFee(inputs: 1, outputs: 2))
        XCTAssertEqual(review?.totalShannons, 150 * ckb + service.estimateFee(inputs: 1, outputs: 2))

        model.confirmDeposit()
        XCTAssertNil(model.depositReview)
        for _ in 0..<3 { await Task.yield() }
        XCTAssertEqual(service.depositCalls, [150 * ckb])
    }
}
