@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// `DaoService`'s operation sequence: one operation at a time, every refusal
/// before a prompt where it can be, the wallet re-checked after the prompt,
/// and the post-broadcast claim released on the rules the shared core sets.
@MainActor
final class DaoServiceTests: XCTestCase {
    private var feed: FakeDaoFeed!
    private var keys: FakeKeyLoader!
    private var auth: StubAuthGate!
    private var sync: FakeDaoSyncState!
    private var background: FakeBackgroundTasks!
    private var activeWallet: DaoWalletSnapshot?
    private var clock = Date(timeIntervalSince1970: 1_700_000_000)
    private var service: DaoService!

    override func setUp() async throws {
        feed = FakeDaoFeed()
        keys = FakeKeyLoader()
        auth = StubAuthGate()
        sync = FakeDaoSyncState()
        background = FakeBackgroundTasks()
        activeWallet = DaoFixtures.wallet()
        clock = Date(timeIntervalSince1970: 1_700_000_000)
        service = DaoService(
            feed: feed,
            keys: keys,
            auth: auth,
            wallet: { [unowned self] in self.activeWallet },
            network: { [unowned self] in self.activeWallet?.network ?? .testnet },
            sync: sync,
            background: background,
            now: { [unowned self] in self.clock }
        )
    }

    override func tearDown() async throws {
        service = nil
        feed = nil
        keys = nil
        auth = nil
        sync = nil
        background = nil
    }

    private let deposited = DaoFixtures.position("a1", status: .deposited)
    private let unlockable = DaoFixtures.position("a3", status: .unlockable)

    // MARK: - Saved positions

    func testSavedPositionsAreReadForTheActiveWalletOnly() async {
        feed.savedResult = .success([DaoFixtures.position("a1", saved: true)])

        let saved = await service.loadSaved()

        XCTAssertEqual(saved.map(\.outPoint), [DaoFixtures.outPoint("a1")])
        XCTAssertEqual(feed.savedWallets, [DaoFixtures.wallet()], "asked for the active wallet's snapshot")
    }

    func testNoWalletOrAFeedFailureListsNoSavedPositions() async {
        feed.savedResult = .failure(FakeFeedError(message: "unreadable"))
        let failed = await service.loadSaved()
        XCTAssertTrue(failed.isEmpty)

        activeWallet = nil
        feed.savedResult = .success([DaoFixtures.position("a1", saved: true)])
        let none = await service.loadSaved()
        XCTAssertTrue(none.isEmpty)
    }

    // MARK: - One at a time

    func testASameRunloopDoubleTapOnWithdrawRunsOnePromptAndOneFeedCall() async {
        let service = self.service!
        let position = deposited
        async let first = service.withdraw(position)
        async let second = service.withdraw(position)
        let results = await [first, second]

        XCTAssertEqual(results.filter { $0 == .sent(DaoFixtures.txHash) }.count, 1)
        XCTAssertEqual(results.filter { $0 == .refused(DaoCopy.busy) }.count, 1)
        XCTAssertEqual(auth.requestCount, 1)
        XCTAssertEqual(auth.keyRequestCount, 1, "a DAO send unwraps the key right after, so it takes the one-prompt key path")
        XCTAssertEqual(auth.lastKeyID, DaoFixtures.wallet().keyID, "the gate is told which wallet's key the DAO send unwraps")
        XCTAssertEqual(keys.loads.count, 1)
        XCTAssertEqual(feed.withdrawCalls, [deposited.outPoint])
        XCTAssertEqual(feed.conflictCalls, 2, "checked once before the prompt and once after")
    }

    func testASecondDepositWhileTheFirstIsInFlightIsRefusedAndTheFirstIsUntouched() async {
        let second = Captured<DaoOpResult>()
        let claimDuringPrompt = Captured<DaoClaim>()
        keys.whileLoading = { [unowned self] in
            claimDuringPrompt.value = self.service.claims.inFlight
            second.value = await self.service.deposit(amount: 200 * DaoFixtures.ckb)
        }

        let first = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(second.value, .refused(DaoCopy.busy))
        XCTAssertEqual(first, .sent(DaoFixtures.txHash))
        XCTAssertEqual(feed.depositCalls, [150 * DaoFixtures.ckb])
        XCTAssertEqual(claimDuringPrompt.value?.kind, .deposit(150 * DaoFixtures.ckb), "the second call left the first claim alone")
        XCTAssertNil(service.claims.inFlight)
        XCTAssertTrue(service.claims.held.isEmpty, "a deposit holds nothing after its broadcast")
    }

    func testAnUnlockWhileADepositIsBeingPreparedIsRefused() async {
        let second = Captured<DaoOpResult>()
        keys.whileLoading = { [unowned self] in
            second.value = await self.service.unlock(self.unlockable)
        }

        _ = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(second.value, .refused(DaoCopy.busy))
        XCTAssertTrue(feed.unlockCalls.isEmpty)
        XCTAssertEqual(feed.preflightCalls, 0)
    }

    // MARK: - Refusals before the prompt

    func testAPreflightRefusalComesBeforeAnyPrompt() async {
        feed.preflightError = FakeFeedError(message: DaoGateway.companion.ALREADY_UNLOCKED_MESSAGE)

        let result = await service.unlock(unlockable)

        XCTAssertEqual(result, .refused(DaoGateway.companion.ALREADY_UNLOCKED_MESSAGE))
        XCTAssertEqual(auth.requestCount, 0)
        XCTAssertTrue(keys.loads.isEmpty)
        XCTAssertNil(service.claims.inFlight)
    }

    func testARefusalIsNotedInTheErrorJournalAndASentOperationIsNot() async {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: file) }
        let journal = ErrorJournal(
            storage: FileJournalStorage(url: file).journalStorage, clock: SystemClock.shared,
            logger: NSLogLogger(), timeZone: DeviceTimeZoneOffset()
        )
        service.journal = journal

        _ = await service.withdraw(deposited)
        XCTAssertTrue(journal.entries().isEmpty)

        feed.preflightError = FakeFeedError(message: DaoGateway.companion.ALREADY_UNLOCKED_MESSAGE)
        _ = await service.unlock(unlockable)

        XCTAssertEqual(journal.entries().map(\.tag), ["dao"])
    }

    /// A journal over a temporary file, attached to the service.
    private func attachJournal() -> ErrorJournal {
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: file) }
        let journal = ErrorJournal(
            storage: FileJournalStorage(url: file).journalStorage, clock: SystemClock.shared,
            logger: NSLogLogger(), timeZone: DeviceTimeZoneOffset()
        )
        service.journal = journal
        return journal
    }

    /// The journal holds the raw reason, never the translated sentence.
    func testEveryPreflightAndConflictRefusalRecordsTheRawReason() async {
        let journal = attachJournal()
        feed.preflightError = FakeFeedError(message: "unlock preflight: header not found")
        _ = await service.unlock(unlockable)
        feed.preflightError = nil

        feed.conflictAnswers = [.failure(FakeFeedError(message: "pending_broadcasts read failed"))]
        let checkFailed = await service.withdraw(deposited)
        XCTAssertEqual(checkFailed, .refused(DaoCopy.conflictCheckFailed))

        feed.conflictAnswers = [.success(DaoConflict.companion.RESERVED_MESSAGE)]
        _ = await service.withdraw(deposited)

        feed.depositPreflightError = FakeFeedError(message: "Dust change refused: this DAO deposit would leave a little")
        _ = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(journal.entries().map(\.message), [
            "unlock preflight: header not found",
            "pending_broadcasts read failed",
            DaoConflict.companion.RESERVED_MESSAGE,
            "Dust change refused: this DAO deposit would leave a little",
        ])
    }

    func testAFailedBroadcastRecordsTheRawReasonRedacted() async {
        let journal = attachJournal()
        feed.operationResult = .failure(FakeFeedError(message: "PoolRejected: Insufficient balance. Need 45000100000, have 40000000000"))

        let result = await service.withdraw(deposited)

        guard case .failed = result else { return XCTFail("expected a failure, got \(result)") }
        XCTAssertEqual(journal.entries().map(\.tag), ["dao"])
        XCTAssertEqual(
            journal.entries().map(\.message),
            ["PoolRejected: Insufficient balance. Need [amount], have [amount]"]
        )
    }

    func testAFailedDeepRescanIsRecordedRaw() async {
        let journal = attachJournal()
        feed.rescanResult = .failure(FakeFeedError(message: "Light client refused script registration"))

        _ = await service.rescan()

        XCTAssertEqual(journal.entries().map(\.message), ["Light client refused script registration"])
    }

    func testADepositWhoseChangeWouldBeDustIsRefusedBeforeAnyPrompt() async {
        // 1000 CKB held as two 500 CKB cells, one of them not spendable right
        // now: the builder's dry run picks the other and is left with about
        // 50 CKB of change. The 62 CKB reserve over the whole balance passes.
        sync.balance = BalanceStatus(shannons: 1_000 * DaoFixtures.ckb, isCached: false, hasValue: true)
        feed.depositPreflightError = FakeFeedError(
            message: "Dust change refused: this DAO deposit would leave 49.99 CKB below the 61 CKB minimum, "
                + "which would be silently absorbed as transaction fee. Adjust the deposit amount and retry."
        )

        let result = await service.deposit(amount: 450 * DaoFixtures.ckb)

        XCTAssertEqual(result, .refused(DaoCopy.depositChangeTooSmall))
        XCTAssertEqual(feed.depositPreflightCalls, [450 * DaoFixtures.ckb])
        XCTAssertEqual(auth.requestCount, 0, "Face ID or the PIN was asked for a deposit the builder refuses")
        XCTAssertTrue(keys.loads.isEmpty)
        XCTAssertTrue(feed.depositCalls.isEmpty)
        XCTAssertNil(service.claims.inFlight)
        XCTAssertNil(service.alert)
    }

    func testADepositDryRunThatRefusesForAnotherReasonSaysSoBeforeAnyPrompt() async {
        feed.depositPreflightError = FakeFeedError(message: "Insufficient balance. Need 45000100000, have 40000000000")

        let result = await service.deposit(amount: 450 * DaoFixtures.ckb)

        // The refusal names both figures, so it says them, in the service's
        // message locale (the en fallback here), as Android's DAO screen does.
        XCTAssertEqual(result, .refused(
            "Insufficient balance for this transaction. You have 400 CKB; it needs at least 450.001 CKB.",
            source: DaoRefusalSource(raw: "Insufficient balance. Need 45000100000, have 40000000000", op: .deposit)
        ))
        XCTAssertEqual(auth.requestCount, 0)
        XCTAssertNil(service.claims.inFlight)
    }

    func testADepositTheDryRunAcceptsGoesOnToThePrompt() async {
        let result = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(result, .sent(DaoFixtures.txHash))
        XCTAssertEqual(feed.depositPreflightCalls, [150 * DaoFixtures.ckb])
        XCTAssertEqual(auth.requestCount, 1)
    }

    func testADryRunThatNeverAnswersTimesOutAndReleasesTheClaim() async {
        let hang = Gate() // never opened: the light client hangs
        feed.depositPreflightGate = hang
        service.depositPreflightTimeout = .milliseconds(50)

        let result = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(result, .refused(DaoCopy.lightClientNoAnswer))
        XCTAssertEqual(auth.requestCount, 0)
        XCTAssertNil(service.claims.inFlight, "a hung dry run kept the claim and blocked every DAO operation")
        XCTAssertFalse(service.isBusy)

        // The next operation is not blocked.
        feed.depositPreflightGate = nil
        let next = await service.withdraw(deposited)
        XCTAssertEqual(next, .sent(DaoFixtures.txHash))
        hang.open()
    }

    func testTheFeeQuoteIsThePlansFee() async {
        feed.depositPreflightFee = 4_321

        let fee = await service.quoteDepositFee(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(fee, 4_321)
        XCTAssertNil(service.claims.inFlight, "a quote must not take the claim")
        XCTAssertEqual(auth.requestCount, 0)
    }

    func testAFeeQuoteThatCannotBePlannedIsNil() async {
        feed.depositPreflightError = FakeFeedError(message: "Dust change refused: this DAO deposit would leave 1 CKB")

        let fee = await service.quoteDepositFee(amount: 150 * DaoFixtures.ckb)

        XCTAssertNil(fee)
    }

    func testADepositHoldsTheClaimUntilItIsBroadcast() async {
        let during = Captured<DaoClaim>()
        feed.duringOperation = { [unowned self] in during.value = self.service.claims.inFlight }

        _ = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(during.value?.kind, .deposit(150 * DaoFixtures.ckb), "no deposit claim while it was being built")
        XCTAssertNil(service.claims.inFlight)
    }

    func testADeepRescanFailureIsPlainCopyWithTheRawReasonKept() async {
        feed.rescanResult = .failure(FakeFeedError(message: "Light client refused script registration"))

        let result = await service.rescan()

        guard case .failure(let alert) = result else { return XCTFail("expected a failure, got \(result)") }
        XCTAssertEqual(alert.message, DaoCopy.deepRescanFailed)
        XCTAssertEqual(alert.detail, "Light client refused script registration")
    }

    func testAConflictRefusalComesBeforeAnyPrompt() async {
        feed.conflictAnswers = [.success(DaoConflict.companion.RESERVED_MESSAGE)]

        let result = await service.withdraw(deposited)

        XCTAssertEqual(result, .refused(DaoConflict.companion.RESERVED_MESSAGE))
        XCTAssertEqual(auth.requestCount, 0)
    }

    func testAConflictCheckThatCannotAnswerRefusesBeforeAnyPrompt() async {
        feed.conflictAnswers = [.failure(FakeFeedError(message: "pending_broadcasts read failed"))]

        let result = await service.withdraw(deposited)

        XCTAssertEqual(result, .refused(DaoCopy.conflictCheckFailed))
        XCTAssertEqual(auth.requestCount, 0)
        XCTAssertTrue(feed.withdrawCalls.isEmpty)
    }

    func testAConflictThatAppearsDuringThePromptStopsTheOperation() async {
        feed.conflictAnswers = [.success(nil), .success(DaoGateway.companion.ALREADY_WITHDRAWING_MESSAGE)]

        let result = await service.withdraw(deposited)

        XCTAssertEqual(result, .refused(DaoGateway.companion.ALREADY_WITHDRAWING_MESSAGE))
        XCTAssertEqual(auth.requestCount, 1)
        XCTAssertTrue(feed.withdrawCalls.isEmpty, "the feed was never asked to sign")
    }

    func testARowThatMayNotBeActedOnIsRefusedWithoutAnyRead() async {
        for p in [
            DaoFixtures.position(status: .withdrawing),
            DaoFixtures.position(status: .deposited, outside: true),
            DaoFixtures.position(status: .deposited, awaiting: true),
            DaoFixtures.position(status: .locked),
        ] {
            let result = await service.withdraw(p)
            XCTAssertEqual(result, .refused(DaoCopy.staleRow), "\(p.status)")
        }
        XCTAssertEqual(feed.conflictCalls, 0)
        XCTAssertEqual(auth.requestCount, 0)
    }

    // MARK: - Cancelling

    func testDismissingTheAppGateIsSilentAndReleasesOnlyThisClaim() async {
        _ = await service.withdraw(deposited)
        let held = service.claims.held
        XCTAssertEqual(held.count, 1)
        auth.granted = false

        let result = await service.unlock(unlockable)

        XCTAssertEqual(result, .cancelled)
        XCTAssertNil(service.alert)
        XCTAssertNil(service.claims.inFlight)
        XCTAssertEqual(service.claims.held, held, "the earlier withdraw's hold is untouched")
    }

    /// A key prompt that the system or app cancelled after our own gate passed
    /// is not the user's refusal: it says so instead of going quiet.
    func testAnInterruptedKeyPromptSaysSoInsteadOfGoingQuiet() async {
        keys.result = .failure(.authenticationInterrupted)

        let result = await service.withdraw(deposited)

        guard case .failed(let alert) = result else { return XCTFail("a cancelled key prompt must not be silent, got \(result)") }
        XCTAssertEqual(alert.message, AuthCopy.interrupted)
        XCTAssertEqual(service.alert?.message, AuthCopy.interrupted)
        XCTAssertNil(service.claims.inFlight)
        XCTAssertTrue(feed.withdrawCalls.isEmpty)
    }

    /// A system prompt that was shown and then failed is said as such, not as
    /// an interruption, and nothing is sent.
    func testAFailedGatePromptSaysItCouldNotVerify() async {
        auth.grantOverride = .failed

        let result = await service.withdraw(deposited)

        guard case .failed(let alert) = result else { return XCTFail("a failed prompt must not be silent, got \(result)") }
        XCTAssertEqual(alert.message, AuthCopy.verificationFailed)
        XCTAssertTrue(keys.loads.isEmpty)
        XCTAssertNil(service.claims.inFlight)
        XCTAssertTrue(feed.withdrawCalls.isEmpty)
    }

    /// The user's own Cancel on the Secure Enclave sheet (PIN path) is quiet.
    func testTheUsersCancelOfTheKeyPromptStaysQuiet() async {
        keys.result = .failure(.authenticationCancelled)

        let result = await service.withdraw(deposited)

        XCTAssertEqual(result, .cancelled)
        XCTAssertNil(service.alert)
        XCTAssertNil(service.claims.inFlight)
        XCTAssertTrue(feed.withdrawCalls.isEmpty)
    }

    // MARK: - The wallet after the prompt

    func testAWalletSwitchDuringThePromptSendsNothing() async {
        auth.whilePrompting = { [unowned self] in self.sync.activeWalletId = DaoFixtures.otherWalletId }

        let result = await service.withdraw(deposited)

        XCTAssertEqual(result, .refused(DaoCopy.walletChanged))
        XCTAssertTrue(feed.withdrawCalls.isEmpty)
    }

    func testTheStoredWalletChangingDuringTheKeyPromptSendsNothing() async {
        keys.whileLoading = { [unowned self] in self.activeWallet = DaoFixtures.wallet(DaoFixtures.otherWalletId) }

        let result = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(result, .refused(DaoCopy.walletChanged))
        XCTAssertTrue(feed.depositCalls.isEmpty)
    }

    func testANetworkChangeDuringThePromptSendsNothing() async {
        auth.whilePrompting = { [unowned self] in self.activeWallet = DaoFixtures.wallet(network: .mainnet) }

        let result = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(result, .refused(DaoCopy.walletChanged))
        XCTAssertTrue(feed.depositCalls.isEmpty)
    }

    func testAWalletThatIsNotTheActiveOneIsRefusedUpFront() async {
        sync.activeWalletId = DaoFixtures.otherWalletId

        let result = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(result, .refused(DaoCopy.walletChanged))
        XCTAssertEqual(auth.requestCount, 0)
    }

    // MARK: - Success and failure

    func testASuccessfulWithdrawHoldsThePositionAndRefreshesTheBalance() async {
        let result = await service.withdraw(deposited)

        XCTAssertEqual(result, .sent(DaoFixtures.txHash))
        let held = service.claims.held[DaoClaims.heldKey(walletId: DaoFixtures.walletId, key: deposited.outPoint.key)]
        XCTAssertEqual(held?.txHash, DaoFixtures.txHash)
        XCTAssertEqual(sync.refreshCount, 1)
        XCTAssertEqual(background.begun, 1)
        XCTAssertEqual(background.ended, 1)
        XCTAssertEqual(auth.lastReason, DaoCopy.withdrawAuthReason)
        XCTAssertEqual(keys.loads.first?.reason, SendService.keyReason)
    }

    func testASuccessfulDepositClearsTheDraft() async {
        service.depositDraft = "150"

        _ = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(service.depositDraft, "")
        XCTAssertEqual(auth.lastReason, DaoCopy.depositAuthReason)
    }

    /// The hold goes before the broadcast, so a wallet change can land while
    /// it is out. A late success then belongs to the wallet that sent it: the
    /// amount typed for the other wallet stays, and no balance of the other
    /// wallet is refreshed on its behalf.
    func testALateDepositSuccessAfterAWalletChangeClearsAndRefreshesNothing() async {
        service.depositDraft = "typed for the new wallet"
        feed.duringOperation = { [unowned self] in self.sync.activeWalletId = DaoFixtures.otherWalletId }

        let result = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(result, .sent(DaoFixtures.txHash))
        XCTAssertEqual(service.depositDraft, "typed for the new wallet")
        XCTAssertEqual(sync.refreshCount, 0)
    }

    func testADepositSuccessOnTheStillActiveWalletClearsTheDraftAndRefreshes() async {
        service.depositDraft = "150"
        feed.duringOperation = {}

        _ = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(service.depositDraft, "")
        XCTAssertEqual(sync.refreshCount, 1)
    }

    func testAFeedFailureRaisesAnAlertTaggedWithItsWallet() async {
        feed.operationResult = .failure(FakeFeedError(message: "Deposit not found"))

        let result = await service.withdraw(deposited)

        guard case .failed(let alert) = result else { return XCTFail("expected a failure, got \(result)") }
        XCTAssertEqual(alert.walletId, DaoFixtures.walletId)
        XCTAssertEqual(alert.message, DaoCopy.notInRecords)
        XCTAssertEqual(alert.detail, "Deposit not found")
        XCTAssertEqual(service.alert, alert)
        XCTAssertNil(service.claims.inFlight)
        XCTAssertTrue(service.claims.held.isEmpty)
    }

    // MARK: - Held claims

    private func withdrawAndHold() async -> String {
        _ = await service.withdraw(deposited)
        return DaoClaims.heldKey(walletId: DaoFixtures.walletId, key: deposited.outPoint.key)
    }

    private func data(_ positions: [DaoPosition], reserved: Set<String> = []) -> DaoScreenData {
        DaoScreenData(positions: positions, reservedKeys: reserved)
    }

    func testAHeldClaimHoldsWhileNothingElseGuardsThePosition() async {
        let key = await withdrawAndHold()
        clock.addTimeInterval(60)

        await service.reconcileClaims(with: data([deposited]))

        XCTAssertNotNil(service.claims.held[key])
    }

    func testAHeldClaimIsReleasedWhenTheTransactionFails() async {
        let key = await withdrawAndHold()
        feed.txStatuses[DaoFixtures.txHash] = "FAILED"

        await service.reconcileClaims(with: data([deposited]))

        XCTAssertNil(service.claims.held[key])
    }

    func testAHeldClaimIsReleasedOnceTheMarkerOrTheReservationShows() async {
        var key = await withdrawAndHold()
        await service.reconcileClaims(with: data([DaoFixtures.position("a1", status: .withdrawing)]))
        XCTAssertNil(service.claims.held[key])

        key = await withdrawAndHold()
        await service.reconcileClaims(with: data([deposited], reserved: [deposited.outPoint.key]))
        XCTAssertNil(service.claims.held[key])
    }

    func testAHeldClaimNeverOutlivesThirtyMinutes() async {
        let key = await withdrawAndHold()
        clock.addTimeInterval(30 * 60)
        await service.reconcileClaims(with: data([deposited]))
        XCTAssertNotNil(service.claims.held[key], "thirty minutes exactly still holds")

        clock.addTimeInterval(1)
        await service.reconcileClaims(with: data([deposited]))
        XCTAssertNil(service.claims.held[key])
    }

    func testAnotherWalletsRefreshNeverReleasesOrConsultsThisWalletsClaim() async {
        let key = await withdrawAndHold()
        sync.activeWalletId = DaoFixtures.otherWalletId
        feed.txStatuses[DaoFixtures.txHash] = "FAILED"

        await service.reconcileClaims(with: data([]))

        XCTAssertNotNil(service.claims.held[key])
        XCTAssertTrue(
            DaoActionRules.canAct(
                deposited, claims: service.claims, activeWalletId: DaoFixtures.otherWalletId,
                reserved: [], phase: .live
            ),
            "wallet A's hold never closes wallet B's row"
        )
    }

    // MARK: - Reads

    func testLoadRefusesBeforeTheLightClientIsReady() async {
        sync.isRegistered = false
        do {
            _ = try await service.load()
            XCTFail("expected notReady")
        } catch let error as DaoLoadError {
            XCTAssertEqual(error, .notReady(DaoCopy.waitingForLightClient))
        } catch {
            XCTFail("unexpected \(error)")
        }
        XCTAssertEqual(feed.snapshotCalls, 0)
    }

    func testABalanceIsLiveOnlyOnceAReadLanded() {
        sync.balance = BalanceStatus(shannons: 5, isCached: true, hasValue: true)
        XCTAssertFalse(service.balanceIsLive)
        sync.balance = BalanceStatus(shannons: 5, isCached: false, hasValue: true)
        XCTAssertTrue(service.balanceIsLive)
    }
}
