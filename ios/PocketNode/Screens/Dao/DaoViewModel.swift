import Foundation
@preconcurrency import PocketNodeCore

/// Waits between polls. A protocol so a test can answer at once and record
/// what it was asked for.
protocol DaoSleeping: Sendable {
    func sleep(seconds: Int) async
}

struct TaskSleeper: DaoSleeping {
    func sleep(seconds: Int) async {
        try? await Task.sleep(for: .seconds(seconds))
    }
}

/// Backs the Nervos DAO screen: what to draw from each read, which rows may be
/// acted on, the deposit form, and the three review sheets.
///
/// Holds no key, bundle or byte array, ever: those live and die inside
/// ``DaoService``. The operations are handed to the service and forgotten, so
/// a lock tearing this object down cannot cancel a confirmed one.
///
/// Every sheet that can lead to a signature is tied to the read it was opened
/// from: it closes when the screen stops being live, when the active wallet
/// changes, or when its position moves on or is reserved by a broadcast. And
/// every confirm hands the service what the screen knew, so the service can
/// refuse on the same facts after the prompt.
@MainActor
@Observable
final class DaoViewModel {

    enum Tab: Hashable { case active, completed }

    /// What the deposit review sheet shows, and the wallet it was opened for.
    struct DepositReview: Identifiable, Equatable {
        let walletId: String
        let amountShannons: Int64
        let feeShannons: Int64
        var totalShannons: Int64 { amountShannons + feeShannons }
        var id: String { "\(walletId):\(amountShannons)" }
    }

    // MARK: - State

    private(set) var phase: DaoScreenPhase = .loading
    private(set) var active: [DaoPosition] = []
    private(set) var completed: [DaoPosition] = []
    private(set) var overview = DaoOverviewData()
    private(set) var pendingDeposits: [DaoPendingDeposit] = []
    private(set) var reservedKeys: Set<String> = []
    private(set) var outsideWindowCount = 0
    private(set) var scanComplete = true

    var tab: Tab = .active
    private(set) var isRefreshing = false
    private(set) var isDeepRescanning = false

    /// An inline message: a refusal, or the deep rescan's outcome. It
    /// survives the next live read and clears on the one after (a rescan
    /// notice only once nothing is outside the window or awaiting the index).
    private(set) var notice: String?

    /// Set when ``notice`` names an amount; it is then worded at draw time.
    private(set) var noticeSource: DaoRefusalSource?

    /// ``notice`` as the screen draws it: a refusal that names an amount in
    /// the store's current symbols, so a locale change redraws it.
    var displayedNotice: String? {
        guard let notice else { return nil }
        return noticeSource?.message(in: amountLocale.current) ?? notice
    }

    /// The failure alert's sentence in the store's current symbols.
    func alertMessage(_ alert: DaoAlert) -> String {
        alert.message(in: amountLocale.current)
    }

    /// The position whose withdraw review is up, by key.
    var withdrawKey: String?
    /// The position whose unlock review is up, by key.
    var unlockKey: String?
    var depositReview: DepositReview?
    var isDepositSheetPresented = false
    var isDeepRescanConfirming = false

    /// Whether the scene is in the foreground; the poll pauses otherwise.
    var isSceneActive = true

    let service: any DaoServicing

    /// The number symbols the deposit amount is typed with.
    private let amountLocale: AmountLocaleStore

    /// The number symbols every amount on the DAO screen, its sheets and its
    /// cards is shown with. Reading it subscribes the reader to a change.
    var displayLocale: AmountLocale { amountLocale.current }

    /// Why the last deposit amount edit was refused, until the next accepted one.
    private(set) var depositInputError: AmountInputError?

    @ObservationIgnored private let sleeper: any DaoSleeping
    @ObservationIgnored private var refreshTask: Task<Void, Never>?
    /// Bumped to make a read in flight irrelevant: its result is dropped.
    @ObservationIgnored private var generation = 0
    /// The wallet the last applied read was for.
    @ObservationIgnored private var appliedWalletId: String?
    @ObservationIgnored private var noticeReadsToSurvive = 0
    @ObservationIgnored private var noticeIsRescan = false

    init(service: any DaoServicing, amountLocale: AmountLocaleStore, sleeper: any DaoSleeping = TaskSleeper()) {
        self.service = service
        self.amountLocale = amountLocale
        self.sleeper = sleeper
        amountLocale.onChange(owner: self) { [weak self] old, new in
            self?.amountLocaleChanged(from: old, to: new)
        }
        reconcileDepositDraft()
    }

    /// A draft kept on the service from an earlier screen may have been typed
    /// under other symbols: the locale can change while no DAO screen is open
    /// to hear it. Re-rendered from the symbols it was accepted under, or
    /// cleared when it still cannot be read, since a draft the parser refuses
    /// would refuse every edit that keeps its separator (backspace included).
    private func reconcileDepositDraft() {
        let draft = service.depositDraft
        guard !draft.isEmpty else { return }
        let current = amountLocale.current
        var reconciled = draft
        if let accepted = service.depositDraftLocale, accepted != current {
            reconciled = AmountDraft.rerender(draft, from: accepted, to: current)
        }
        if parseCkbAmount(text: reconciled, locale: current) is AmountParseInvalid {
            reconciled = ""
        }
        setDepositDraft(reconciled)
    }

    /// Every write of the draft records the symbols it is in.
    private func setDepositDraft(_ text: String) {
        if service.depositDraft != text { service.depositDraft = text }
        service.depositDraftLocale = amountLocale.current
    }

    // MARK: - Polling

    /// Refresh, then wait, until cancelled. Run by the view's `.task`, keyed on
    /// the active wallet so a switch starts over. Skips the read while an
    /// operation is being prepared, so the operation is not queued behind it.
    func pollLoop() async {
        while !Task.isCancelled {
            if isSceneActive && !service.isBusy {
                await refresh()
            }
            if Task.isCancelled { return }
            await sleeper.sleep(seconds: pollInterval)
        }
    }

    /// 10 seconds while anything is on its way, 30 otherwise.
    var pollInterval: Int {
        let confirming = active.contains { $0.status == .withdrawing || $0.status == .unlocking }
        let holding = service.activeWalletId.map { id in service.claims.held.values.contains { $0.walletId == id } } ?? false
        return confirming || holding || phase == .checking || !pendingDeposits.isEmpty || !reservedKeys.isEmpty ? 10 : 30
    }

    /// One read at a time: a second caller waits for the one running.
    ///
    /// - Parameter fresh: the caller needs a read that starts after now (an
    ///   operation just broadcast). A read already running started before
    ///   the broadcast, so its result is dropped and a new one runs after it.
    func refresh(fresh: Bool = false) async {
        if fresh { generation += 1 }
        if let running = refreshTask {
            await running.value
            // The joined read serves a plain caller, unless it was dropped
            // because the active wallet changed under it: then this caller
            // reads again, for the wallet that is active now.
            guard fresh || appliedWalletId != service.activeWalletId else { return }
            // Someone else may have started a newer read meanwhile.
            if let newer = refreshTask, newer != running {
                await newer.value
                return
            }
        }
        let gen = generation
        let task = Task { @MainActor in await self.performRefresh(generation: gen) }
        refreshTask = task
        isRefreshing = true
        await task.value
        if refreshTask == task {
            refreshTask = nil
            isRefreshing = false
        }
    }

    private func performRefresh(generation gen: Int) async {
        let walletId = service.activeWalletId
        func current() -> Bool { gen == generation && walletId == service.activeWalletId }
        guard service.syncModeChosen else {
            apply(DaoScreenData(positions: []), phase: .needsSyncMode, walletId: walletId)
            return
        }
        guard service.isRegistered else {
            let local = await service.loadLocal()
            guard current() else { return }
            if let saved = await savedWhileChecking(local: local) {
                guard current() else { return }
                apply(DaoScreenData(positions: saved), phase: .checking, walletId: walletId)
                return
            }
            guard current() else { return }
            apply(DaoScreenData(positions: local), phase: .local(reason: DaoCopy.waitingForLightClient), walletId: walletId)
            return
        }
        do {
            let data = try await service.load()
            guard current() else { return }
            apply(data, phase: .live, walletId: walletId)
            await service.reconcileClaims(with: data)
        } catch {
            // A read failure is never an alert: the screen falls back to this
            // device's records and says so inline.
            let local = await service.loadLocal()
            guard current() else { return }
            if let saved = await savedWhileChecking(local: local) {
                guard current() else { return }
                apply(DaoScreenData(positions: saved), phase: .checking, walletId: walletId)
                return
            }
            guard current() else { return }
            apply(DaoScreenData(positions: local), phase: .local(reason: DaoCopy.readFailed), walletId: walletId)
        }
    }

    /// The saved positions to list greyed while the network check for this node
    /// run is still going, or nil when there is nothing to show that way.
    ///
    /// The verified local read is empty only while the cache is unverified
    /// (the saved read lists the same rows), so a non-empty `local` means the
    /// check is done and the ordinary read-only list applies. Display only:
    /// the phase this produces never offers an action.
    private func savedWhileChecking(local: [DaoPosition]) async -> [DaoPosition]? {
        guard local.isEmpty else { return nil }
        let saved = await service.loadSaved()
        return saved.isEmpty ? nil : saved
    }

    private func apply(_ data: DaoScreenData, phase: DaoScreenPhase, walletId: String?) {
        if appliedWalletId != walletId {
            // Another wallet: nothing opened for the previous one may survive.
            if appliedWalletId != nil {
                setDepositDraft("")
                depositInputError = nil
                isDepositSheetPresented = false
                depositReview = nil
                withdrawKey = nil
                unlockKey = nil
                clearNotice()
            }
            appliedWalletId = walletId
        }
        let overview = DaoActionRules.overview(data.positions)
        self.overview = overview
        self.active = overview.active
        self.completed = overview.completed
        self.pendingDeposits = phase == .live ? data.pendingDeposits : []
        self.reservedKeys = data.reservedKeys
        self.scanComplete = data.scanComplete
        self.outsideWindowCount = DaoActionRules.outsideWindowPromptCount(data.positions)
        self.phase = phase
        if phase == .live {
            ageNotice(positions: data.positions)
        } else {
            // A read-only screen offers nothing to sign.
            isDepositSheetPresented = false
            depositReview = nil
            withdrawKey = nil
            unlockKey = nil
        }
        // A sheet whose position moved on, left the list, or was reserved by a
        // broadcast closes.
        if withdrawTarget == nil || withdrawKey.map(reservedKeys.contains) == true { withdrawKey = nil }
        if unlockTarget == nil || unlockKey.map(reservedKeys.contains) == true { unlockKey = nil }
    }

    // MARK: - Notices

    private func show(_ text: String, rescan: Bool = false, source: DaoRefusalSource? = nil) {
        notice = text
        noticeSource = source
        noticeIsRescan = rescan
        noticeReadsToSurvive = 1
    }

    private func clearNotice() {
        notice = nil
        noticeSource = nil
        noticeIsRescan = false
        noticeReadsToSurvive = 0
    }

    private func ageNotice(positions: [DaoPosition]) {
        guard notice != nil else { return }
        if noticeReadsToSurvive > 0 {
            noticeReadsToSurvive -= 1
            return
        }
        if noticeIsRescan {
            let stillScanning = positions.contains { $0.awaitingIndex || ($0.outsideSyncWindow && $0.status != .completed) }
            if stillScanning { return }
        }
        clearNotice()
    }

    // MARK: - Rows

    func canWithdraw(_ position: DaoPosition) -> Bool {
        position.status == .deposited && canAct(position)
    }

    func canUnlock(_ position: DaoPosition) -> Bool {
        position.status == .unlockable && canAct(position)
    }

    private func canAct(_ position: DaoPosition) -> Bool {
        DaoActionRules.canAct(
            position,
            claims: service.claims,
            activeWalletId: service.activeWalletId,
            reserved: reservedKeys,
            phase: phase,
            allowOutsideWindow: false
        )
    }

    func isConfirming(_ position: DaoPosition) -> Bool {
        DaoActionRules.isConfirming(
            position,
            claims: service.claims,
            activeWalletId: service.activeWalletId,
            reserved: reservedKeys
        )
    }

    /// The one line under a card's figures, or nil.
    func statusLine(_ position: DaoPosition) -> String? {
        // A saved row says nothing about the chain until it is verified.
        if position.savedUnverified { return nil }
        if isConfirming(position) { return DaoCopy.confirming }
        if position.awaitingIndex { return DaoCopy.awaitingIndex }
        if position.outsideSyncWindow { return DaoCopy.outsideWindow }
        if position.earlierTxNotConfirmed, position.status == .deposited || position.status == .unlockable {
            return DaoCopy.earlierTxNotConfirmed
        }
        switch position.status {
        case .locked:
            return position.lockRemainingHours.map(DaoCopy.unlockCountdown(hours:)) ?? DaoCopy.unlockTimeUnknown
        case .unlockable:
            return DaoCopy.readyToUnlock
        case .unknown:
            return DaoCopy.statusUnknown
        default:
            return nil
        }
    }

    /// What the screen knows right now, handed to the service with a confirm.
    /// Names the wallet the rows on screen were read for, and is nil when
    /// that is no longer the active wallet: a sheet opened from one wallet's
    /// rows must never be confirmed as another's.
    private var context: DaoScreenContext? {
        guard let walletId = appliedWalletId, walletId == service.activeWalletId else { return nil }
        return DaoScreenContext(walletId: walletId, phase: phase, reserved: reservedKeys)
    }

    /// Why a confirm had no ``context``: no wallet at all, or another one.
    private var contextRefusal: String {
        service.activeWalletId == nil ? DaoCopy.noActiveWallet : DaoCopy.walletChanged
    }

    // MARK: - Withdraw and unlock

    var withdrawTarget: DaoPosition? {
        DaoActionRules.resolveTarget(active, key: withdrawKey, status: .deposited)
    }

    var unlockTarget: DaoPosition? {
        DaoActionRules.resolveTarget(active, key: unlockKey, status: .unlockable)
    }

    func requestWithdraw(_ position: DaoPosition) {
        guard canWithdraw(position) else { return }
        clearNotice()
        withdrawKey = position.outPoint.key
    }

    func requestUnlock(_ position: DaoPosition) {
        guard canUnlock(position) else { return }
        clearNotice()
        unlockKey = position.outPoint.key
    }

    /// Clears the sheet before anything else, so a second tap has nothing to
    /// confirm, then hands the operation to the service with what the screen
    /// knows.
    func confirmWithdraw() {
        let position = withdrawTarget
        withdrawKey = nil
        guard let position, canWithdraw(position) else { return }
        guard let context else {
            show(contextRefusal)
            return
        }
        Task { await self.handle(await self.service.withdraw(position, from: context)) }
    }

    func confirmUnlock() {
        let position = unlockTarget
        unlockKey = nil
        guard let position, canUnlock(position) else { return }
        guard let context else {
            show(contextRefusal)
            return
        }
        Task { await self.handle(await self.service.unlock(position, from: context)) }
    }

    var withdrawFee: Int64 { service.estimateFee(inputs: 2, outputs: 2) }

    /// Exactly what the unlock builder charges: one input, one output.
    var unlockFee: Int64 { service.estimateFee(inputs: 1, outputs: 1) }

    /// What the unlock pays out: the deposit plus its compensation, less the fee.
    func unlockReceives(_ position: DaoPosition) -> Int64 {
        position.capacity + position.compensation - unlockFee
    }

    // MARK: - Deposit

    static let minimumDepositShannons: Int64 = DaoConstants.shared.MIN_DEPOSIT_SHANNONS
    static let reserveShannons: Int64 = 62 * 100_000_000

    var depositFee: Int64 { service.estimateFee(inputs: 1, outputs: 2) }

    /// The largest deposit that still keeps 62 CKB back for fees.
    var maxDepositable: Int64 {
        max(0, service.availableShannons - Self.reserveShannons - depositFee)
    }

    /// The draft read with the device's decimal separator.
    private var depositParse: any AmountParse {
        parseCkbAmount(text: service.depositDraft, locale: amountLocale.current)
    }

    var depositAmount: Int64? {
        depositParse.shannonsOrNull()?.int64Value
    }

    /// The amount field's error, or nil.
    ///
    /// A draft the parser refuses can only be one kept from before a change
    /// of locale (an edit is refused before it reaches the draft); it says why
    /// rather than nothing.
    var depositError: String? {
        guard !service.depositDraft.isEmpty else { return nil }
        let parsed = depositParse
        if let invalid = parsed as? AmountParseInvalid {
            return AmountInputErrorCopy.message(for: invalid.error, separator: amountLocale.current.decimalSeparator)
        }
        guard let amount = parsed.shannonsOrNull()?.int64Value else { return nil }
        return Self.depositError(amount, available: service.availableShannons, max: maxDepositable)
    }

    /// The inline line for a refused edit, naming the decimal separator the
    /// field expects. Shown in place of ``depositError`` while it is set.
    var depositInputErrorText: String? {
        depositInputError.map {
            AmountInputErrorCopy.message(for: $0, separator: amountLocale.current.decimalSeparator)
        }
    }

    private static func depositError(_ amount: Int64, available: Int64, max: Int64) -> String? {
        if amount < minimumDepositShannons { return DaoCopy.minimumDeposit }
        if amount > available { return DaoCopy.exceedsBalance }
        if amount > max { return DaoCopy.keepReserve }
        return nil
    }

    /// Continue, like MAX, waits for a live balance: the reserve is only
    /// worth checking against a reading that is not stale.
    var canContinueDeposit: Bool {
        guard let amount = depositAmount, amount > 0 else { return false }
        return depositInputError == nil && depositError == nil && phase == .live && service.balanceIsLive
    }

    /// MAX waits for a live balance: a cached one may be stale.
    var canUseMax: Bool { service.balanceIsLive }

    /// The same rules as the Send amount: an amount, an empty field or the
    /// separator alone is kept exactly as typed; anything else rejects the
    /// whole edit, keeps the prior text and says why. The text the draft
    /// already holds is a no-op, so the sheet's write-back after a refusal
    /// does not clear the reason.
    func updateDepositDraft(_ text: String) {
        guard text != service.depositDraft else { return }
        let parsed = parseCkbAmount(text: text, locale: amountLocale.current)
        if let invalid = parsed as? AmountParseInvalid {
            depositInputError = invalid.error
            return
        }
        setDepositDraft(text)
        depositInputError = nil
    }

    func useMax() {
        guard canUseMax else { return }
        setDepositDraft(formatCkbForInput(shannons: maxDepositable, locale: amountLocale.current))
        depositInputError = nil
    }

    /// The draft is written out again in the new symbols; the amount it means
    /// does not change.
    private func amountLocaleChanged(from old: AmountLocale, to new: AmountLocale) {
        depositInputError = nil
        setDepositDraft(AmountDraft.rerender(service.depositDraft, from: old, to: new))
    }

    /// A deposit for the wallet on screen holds the claim: confirmed, and not
    /// yet broadcast or refused. It has no row to say "Confirming...", so the
    /// screen says it here and offers no second deposit.
    var isPreparingDeposit: Bool {
        guard let claim = service.claims.inFlight, claim.walletId == service.activeWalletId else { return false }
        if case .deposit = claim.kind { return true }
        return false
    }

    /// Deposit and Make First Deposit: a live screen with no deposit in flight.
    var canOpenDeposit: Bool { phase == .live && !isPreparingDeposit }

    func openDepositSheet() {
        guard canOpenDeposit else { return }
        clearNotice()
        // A reason left from an earlier sheet would sit over a valid draft.
        depositInputError = nil
        isDepositSheetPresented = true
    }

    func continueDeposit() {
        guard canContinueDeposit, let amount = depositAmount, let walletId = service.activeWalletId else { return }
        isDepositSheetPresented = false
        let review = DepositReview(walletId: walletId, amountShannons: amount, feeShannons: depositFee)
        depositReview = review
        // The sheet opens on the one-input estimate, then shows the fee the
        // builder's plan over the spendable cells actually pays.
        Task {
            guard let fee = await self.service.quoteDepositFee(amount: amount),
                  self.depositReview == review
            else { return }
            self.depositReview = DepositReview(walletId: walletId, amountShannons: amount, feeShannons: fee)
        }
    }

    /// Checks the reviewed amount again against the balance as it is now: the
    /// sheet may have been open across a refresh.
    func confirmDeposit() {
        guard let review = depositReview else { return }
        depositReview = nil
        guard let context, review.walletId == context.walletId else {
            show(contextRefusal)
            return
        }
        guard phase == .live,
              service.balanceIsLive,
              Self.depositError(review.amountShannons, available: service.availableShannons, max: maxDepositable) == nil
        else {
            show(DaoCopy.keepReserve)
            return
        }
        Task {
            await self.handle(
                await self.service.deposit(amount: review.amountShannons, keepBack: Self.reserveShannons, from: context)
            )
        }
    }

    /// Estimated reward over `days`, from the overview's APC.
    func estimatedReward(days: Int) -> Int64? {
        guard let amount = depositAmount, amount > 0 else { return nil }
        return Int64((Double(amount) * overview.apc / 100 * Double(days) / 360).rounded())
    }

    // MARK: - Deep rescan

    func requestDeepRescan() {
        isDeepRescanConfirming = true
    }

    /// Returns the rescan's task, so a caller (a test) can wait for it and the
    /// read that follows it.
    @discardableResult
    func confirmDeepRescan() -> Task<Void, Never>? {
        isDeepRescanConfirming = false
        guard !isDeepRescanning else { return nil }
        isDeepRescanning = true
        return Task {
            let result = await self.service.rescan()
            self.isDeepRescanning = false
            switch result {
            case .success(let block): self.show(DaoCopy.deepRescanStarted(block: block), rescan: true)
            case .failure: self.show(DaoCopy.deepRescanFailed)
            }
            await self.refresh(fresh: true)
        }
    }

    // MARK: - Alerts

    /// The service's failure, only for the wallet on screen.
    var visibleAlert: DaoAlert? {
        guard let alert = service.alert, alert.walletId == service.activeWalletId else { return nil }
        return alert
    }

    func dismissAlert() { service.dismissAlert() }

    private func handle(_ result: DaoOpResult) async {
        switch result {
        case .sent:
            await refresh(fresh: true)
        case .refused(let message, let source):
            show(message, source: source)
        case .cancelled, .failed:
            // A dismissed prompt is an answer; a failure is the service's alert.
            break
        }
    }
}
