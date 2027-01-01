import Foundation
import os
@preconcurrency import PocketNodeCore

/// What the inline line under the recipient field says.
///
/// Recomputed on every keystroke, like Android's `AddressValidationIndicator`.
/// The wrong-network case is a warning and not a block: a user who has
/// deliberately switched networks mid-paste is better served by being told
/// than by a disabled button with no explanation.
enum AddressIndicator: Equatable {
    case invalid
    case wrongNetwork(scanned: String, selected: String)
    case valid(network: String)
    case policy(message: String, canSend: Bool)

    var message: String {
        switch self {
        case .invalid:
            return SendCopy.invalidAddress
        case let .wrongNetwork(scanned, selected):
            return SendCopy.wrongNetwork(scanned: scanned, selected: selected)
        case .valid:
            return SendCopy.validAddress
        case let .policy(message, _):
            return message
        }
    }

    var isProblem: Bool {
        if case .valid = self { return false }
        return true
    }
}

/// A send the user is about to confirm.
///
/// A snapshot rather than a set of flags on the view model, for the reason
/// Android's `SendReview` is one: the sheet can then never disagree with the
/// amount that is about to be signed, because editing the form is only
/// reachable after Cancel has cleared it.
struct SendReview: Equatable {
    let intent: ReviewedTransfer
    let recipient: String
    let amountShannons: Int64
    let feeShannons: Int64
    /// Non-nil when this send would leave the wallet with next to nothing.
    let sweep: SweepNotice?

    var totalShannons: Int64 { amountShannons + feeShannons }
    var destinationGuidance: String? {
        guard let assessment = intent.destinationAssessments.first, assessment.isCustom else { return nil }
        return SendCopy.customLock
    }
}

/// The leave-something-behind warning, already worded.
struct SweepNotice: Equatable {
    let remainingShannons: Int64
    let belowMinCell: Bool

    /// The warning with the leftover in `locale`'s number format.
    func message(_ locale: AmountLocale) -> String {
        let remaining = formatCkbAmount(shannons: remainingShannons, locale: locale)
        if belowMinCell {
            return SendCopy.sweepBelowMinimum(remaining: remaining)
        }
        return SendCopy.sweep(remaining: remaining)
    }

    init(remainingShannons: Int64, belowMinCell: Bool) {
        self.remainingShannons = remainingShannons
        self.belowMinCell = belowMinCell
    }

    init(_ warning: SweepWarning) {
        self.init(remainingShannons: warning.remainingShannons, belowMinCell: warning.belowMinCell)
    }
}

/// The one failure dialog, for a refused form and a refused broadcast alike.
///
/// Android shows both through the same "Transaction Failed" dialog, and the
/// reason is worth keeping: a user who typed 5 CKB and a user whose node
/// rejected the transaction are both looking at a send that did not happen,
/// and two different-looking dialogs would suggest two different severities.
struct SendAlert: Identifiable, Equatable {
    let id = UUID()
    let message: String
    /// The raw reason, shown in monospace and capped, so a bug report can
    /// quote the exact words the node used.
    let detail: String?
    /// Offered only after a broadcast actually failed, never after a
    /// validation refusal.
    let canRetry: Bool

    /// The dialog's heading. "Transaction Failed" is for a send that was
    /// actually attempted and failed; a form that was refused before anything
    /// was built says what to check instead.
    let title: String

    /// Why a form was refused, when the sentence needs a number that is
    /// worded in the device's symbols at display time.
    enum Refusal: Equatable {
        /// The typed amount would leave change under one minimal cell. The
        /// payload is the largest amount that would not, 0 when none would.
        /// Nil when the limit is unknown (the lookup failed) or would not be
        /// smaller than the refused amount: the message then names no figure.
        case changeNotPossible(maxKeepingChangeShannons: Int64?)
    }
    let refusal: Refusal?

    /// Whether the dialog offers "Use maximum". Only the change refusal does:
    /// sending everything is the one amount that is always valid there.
    var offersMaximum: Bool {
        if case .changeNotPossible = refusal { return true }
        return false
    }

    /// From the shared classification of ``detail``: whether a refusal names
    /// an amount (dust change, a refused sweep, an insufficient balance's have
    /// and need; carried as shannons), and
    /// whether the raw text carries machine-format amounts and so stays out
    /// of the dialog ("60.123 CKB" reads as 60123 in es_ES). Plain values,
    /// so the alert stays a value type with nothing from Kotlin in it.
    private let namesAnAmount: Bool
    private let withholdsDetail: Bool

    /// The advice Android attaches to a failure, by cause rather than by the
    /// words of the message, which are translated.
    enum Tip: Equatable {
        case coverAmountAndFee
        case minimumOutput
    }

    /// Which tips this alert shows.
    let tipKinds: [Tip]

    /// `tips` names the cause of a refusal the app made itself; a failure with
    /// a `detail` takes its tips from the shared classification of it.
    init(
        message: String, detail: String?, canRetry: Bool, tips: [Tip]? = nil,
        title: String = SendCopy.failedTitle, refusal: Refusal? = nil
    ) {
        self.message = message
        self.detail = detail
        self.canRetry = canRetry
        self.title = title
        self.refusal = refusal
        let classified = detail.map { classifySendError(raw: $0) }
        namesAnAmount = classified?.namesAnAmount ?? false
        withholdsDetail = classified != nil && classified?.shownDetail == nil
        tipKinds = tips ?? classified.map { Self.tips(for: $0.key) } ?? []
    }

    /// The tips for a classified send failure.
    static func tips(for key: SendErrorKey) -> [Tip] {
        switch key {
        case SendErrorKey.insufficientBalance: return [.coverAmountAndFee]
        case SendErrorKey.belowMinimumCell, SendErrorKey.dustChange, SendErrorKey.sweepRefused: return [.minimumOutput]
        default: return []
        }
    }

    static func == (lhs: SendAlert, rhs: SendAlert) -> Bool {
        lhs.message == rhs.message && lhs.detail == rhs.detail && lhs.canRetry == rhs.canRetry
            && lhs.tipKinds == rhs.tipKinds && lhs.title == rhs.title && lhs.refusal == rhs.refusal
    }

    /// At most this much of the raw reason reaches the dialog.
    static let detailLimit = 200

    /// The sentence the dialog shows, in `locale`. A refusal that names an
    /// amount is written from the shannons with `locale`'s symbols; every
    /// other alert reads as ``message``. Computed in the view from the
    /// observed store, so a locale change redraws it.
    func message(in locale: AmountLocale) -> String {
        if case let .changeNotPossible(limit) = refusal { return Self.changeMessage(limit, locale) }
        guard namesAnAmount, let detail else { return message }
        return SendErrorCopy.message(for: classifySendError(raw: detail), locale: locale)
    }

    /// "Send at most X CKB, or send everything", or the everything-only
    /// wording when no smaller amount keeps valid change.
    static func changeMessage(_ limit: Int64?, _ locale: AmountLocale) -> String {
        guard let limit else { return SendCopy.changeNotPossibleGeneric }
        guard limit > 0 else { return SendCopy.changeNotPossibleEverythingOnly }
        return SendCopy.changeNotPossible(max: formatCkbTrimmed(shannons: limit, locale: locale))
    }

    /// A refused form: a validation `title` and nothing to retry.
    static func validation(_ message: String, title: String, tips: [Tip]? = nil) -> SendAlert {
        SendAlert(message: message, detail: nil, canRetry: false, tips: tips, title: title)
    }

    var truncatedDetail: String? {
        guard let detail, !detail.isEmpty, detail != message, !withholdsDetail else { return nil }
        return String(detail.prefix(Self.detailLimit))
    }

    /// The two tips Android attaches to the matching failures, worded.
    var tips: [String] {
        tipKinds.map { tip in
            switch tip {
            case .coverAmountAndFee: return SendCopy.tipInsufficient
            case .minimumOutput: return SendCopy.tipMinimum
            }
        }
    }
}

/// Drives the Send screen.
///
/// The one rule the whole type is arranged around: nothing is built, priced
/// against a key, or signed until the user has confirmed the review sheet.
/// ``submit()`` validates and prices; ``confirm()`` is the only thing that
/// reaches the key.
@MainActor
@Observable
final class SendViewModel {

    // MARK: - Form

    private(set) var recipient = ""
    /// Exactly what the user typed: never rewritten with a normalised copy,
    /// so native digits, full-width forms and an IME composition stay as typed.
    /// Only MAX, a locale change and a cleared form write it otherwise.
    private(set) var amount = ""

    /// Why the last amount edit was refused, until the next accepted one.
    private(set) var amountInputError: AmountInputError?

    /// The form's fee line. A one-input guess until a plan replaces it, which
    /// is exactly why the review sheet quotes the plan instead (#490).
    private(set) var estimatedFeeShannons: Int64 = 0

    /// The unspendable change the typed amount would leave, nil when there is
    /// none. Kept as shannons so ``dustWarning`` is worded in the symbols of
    /// the moment it is read, not of the moment the amount was typed.
    private var dustChangeShannons: Int64?

    /// Set while the typed amount would leave unspendable change.
    var dustWarning: String? {
        guard let change = dustChangeShannons else { return nil }
        let lost = formatCkbTrimmed(shannons: change, locale: amountLocale.current)
        return SendCopy.dustWarning(lost: lost)
    }

    /// True while the preview is running, which is the only thing the Send
    /// button waits on.
    private(set) var isPreparing = false
    private(set) var preparingMessage = ""

    private(set) var review: SendReview?
    @ObservationIgnored private let draftGeneration = SharedValueBox<Int64>(0)
    @ObservationIgnored private var maxRequest: Task<Int64, Error>?

    @ObservationIgnored private let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "SendViewModel")

    private func invalidateDraft() {
        draftGeneration.update { $0 += 1 }
        maxRequest?.cancel()
        review = nil
        sweepAcknowledged = false
    }

    private func sourceMatches(_ intent: ReviewedTransfer) -> Bool {
        service.walletId == intent.walletId && service.fromAddress == intent.fromAddress &&
            service.network == intent.network && draftGeneration.get() == intent.generation
    }

    /// "I understand" on the sweep warning. Reset with every new review, so an
    /// acknowledgement never carries over to a different draft.
    var sweepAcknowledged = false

    private(set) var alert: SendAlert?

    /// What the cell selection could spend when last asked, with the wallet and
    /// network it was asked for. Nil until the first answer, and ignored if the
    /// wallet or network has changed since.
    private struct SpendableReading {
        let walletId: String?
        let network: NetworkType
        let shannons: Int64
        /// An unconfirmed broadcast of this wallet exists.
        let hasPending: Bool
    }
    private var spendableReading: SpendableReading?

    /// Whether the QR scanner sheet is up.
    var isScannerPresented = false

    /// Whether the contact picker sheet is up.
    var isContactPickerPresented = false

    /// The address of a just-sent payment that is not in the address book yet,
    /// while the offer to save it is up. Set only after a broadcast was
    /// accepted, never after a failure.
    private(set) var saveContactPrompt: String?

    /// The offer as the screen shows it: withdrawn if the watched transaction
    /// has since failed, since a payment that did not go through is not one to
    /// save a recipient for.
    var saveContactOffer: String? {
        status.phase == .failed ? nil : saveContactPrompt
    }

    /// Why the last attempt to save from the offer was refused.
    private(set) var saveContactError: String?

    /// Addresses whose offer was dismissed. Interaction history, not a render
    /// input, and kept for the life of the view model like Android's.
    @ObservationIgnored private var dismissedSavePrompts: Set<String> = []

    /// Set once a confirmed send has been dismissed, so the screen can pop.
    private(set) var isFinished = false

    private let service: any SendServicing

    /// Where the peer state comes from, nil in the tests of the form alone.
    private let lightClient: LightClientService?

    /// The light client has no peers, so a send cannot reach the network yet
    /// (#657). Informs, never blocks.
    var isOffline: Bool { lightClient?.isOffline ?? false }

    /// Peers are read while the screen is up.
    func pollPeers() async {
        await lightClient?.pollPeers()
    }

    /// The number symbols amounts are typed with.
    private let amountLocale: AmountLocaleStore

    /// The address book, nil where there is none (a test of the form alone).
    /// The Send screen reads it for the picker and, after a broadcast is
    /// accepted, for the usage bump and the save offer. Nothing on the signing
    /// or broadcast path touches it.
    private let contacts: (any ContactBook)?

    /// Keeps the typed form across an app lock, nil where there is nothing to
    /// keep it across (a test of the form alone). Memory only.
    private let drafts: SendDraftStore?

    /// Where a failed send is noted for a bug report, nil in the tests of the
    /// form alone.
    private let journal: ErrorJournal?

    init(
        service: any SendServicing,
        amountLocale: AmountLocaleStore,
        contacts: (any ContactBook)? = nil,
        drafts: SendDraftStore? = nil,
        lightClient: LightClientService? = nil,
        journal: ErrorJournal? = nil
    ) {
        self.journal = journal
        self.lightClient = lightClient
        self.service = service
        self.amountLocale = amountLocale
        self.contacts = contacts
        self.drafts = drafts
        self.formWalletId = service.walletId
        self.formNetwork = service.network
        restoreDraft()
        epoch = drafts?.generation ?? 0
        recomputeFee()
        amountLocale.onChange(owner: self) { [weak self] old, new in
            self?.amountLocaleChanged(from: old, to: new)
        }
    }

    // MARK: - Reads

    var status: SendStatus { service.status }

    #if DEBUG
    /// See ``SendService/showStatusForScreenshots(_:)``.
    func showStatusForScreenshots(_ fixture: SendStatus) {
        (service as? SendService)?.showStatusForScreenshots(fixture)
    }
    #endif
    /// The balance the sync layer last read, reserved coins included.
    var balanceShannons: Int64 { service.availableShannons }

    /// True once the balance is a verified read for this wallet. Until then
    /// the form shows the last known figure, but Send and MAX wait, like
    /// Android: a cached figure may allow an amount the coins do not.
    var isBalanceLive: Bool { service.balanceIsLive }

    /// The Available row's figure is the last known one, not a fresh read.
    var isShowingLastKnownBalance: Bool { service.availableIsCached }

    /// What this form may spend: the balance less any coins an unconfirmed
    /// send has reserved. Until the cell selection has been asked this is the
    /// balance, and a reading for another wallet or network is ignored.
    var availableShannons: Int64 {
        let balance = service.availableShannons
        guard let reading = currentReading else { return balance }
        return Swift.min(balance, reading.shannons)
    }

    /// True when there is a balance but none of it can be spent, because an
    /// earlier send has reserved it and has not confirmed yet.
    /// Only with a real pending broadcast behind it: a balance that has no
    /// spendable cells for any other reason is not "waiting" for anything.
    var isWaitingForPendingSend: Bool {
        currentReading?.hasPending == true && balanceShannons > 0 && availableShannons == 0
    }

    /// The reading, if it is for the wallet and network this form is on.
    private var currentReading: SpendableReading? {
        guard let reading = spendableReading, reading.walletId == service.walletId,
              reading.network == service.network else { return nil }
        return reading
    }

    /// True when a pending send holds back part of the balance.
    private var hasReservedCoins: Bool {
        currentReading?.hasPending == true && balanceShannons > availableShannons
    }

    /// Asks the cell selection what is spendable and keeps the answer. The
    /// screen calls it when it appears and whenever the balance or the send's
    /// phase changes; a failed read keeps what was known.
    ///
    /// Reads are coalesced: a request that arrives while one is running makes
    /// that one run once more when it ends, instead of starting a second walk
    /// of the wallet's cells. A failed read drops the reading, so the form
    /// falls back to the balance and says nothing about waiting.
    func refreshSpendable() async {
        if spendableRunning {
            spendableAgain = true
            return
        }
        spendableRunning = true
        defer {
            spendableRunning = false
            let waiters = spendableWaiters
            spendableWaiters = [:]
            for waiter in waiters.values { waiter.resume(returning: true) }
        }
        repeat {
            spendableAgain = false
            let wallet = service.walletId
            let network = service.network
            do {
                let amount = try await service.spendable()
                guard service.walletId == wallet, service.network == network else { continue }
                spendableReading = SpendableReading(
                    walletId: wallet, network: network, shannons: amount.shannons, hasPending: amount.hasPending
                )
            } catch {
                spendableReading = nil
            }
        } while spendableAgain
    }

    /// ``refreshSpendable()`` for a caller that is about to decide on the
    /// answer (MAX): it does not return until a read that started after this
    /// call has finished. A read already in flight is not trusted, because it
    /// may have started before the coins it reports on were released; it is
    /// asked to run once more and this call waits for that run.
    ///
    /// The wait is bounded and follows task cancellation: it returns false when
    /// `timeout` passes or the caller is cancelled before that read has ended.
    @discardableResult
    func refreshSpendableAndWait(timeout: Duration = .seconds(10)) async -> Bool {
        guard spendableRunning else {
            await refreshSpendable()
            return true
        }
        spendableAgain = true
        let id = UUID()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
                if Task.isCancelled {
                    continuation.resume(returning: false)
                    return
                }
                spendableWaiters[id] = continuation
                Task { @MainActor [weak self] in
                    try? await Task.sleep(for: timeout)
                    self?.endSpendableWait(id)
                }
            }
        } onCancel: {
            Task { @MainActor [weak self] in self?.endSpendableWait(id) }
        }
    }

    /// Gives up one waiter (timeout or cancellation). A waiter the read already
    /// released is no longer there, so a late call does nothing.
    private func endSpendableWait(_ id: UUID) {
        spendableWaiters.removeValue(forKey: id)?.resume(returning: false)
    }

    @ObservationIgnored private var spendableRunning = false
    @ObservationIgnored private var spendableAgain = false
    /// How long MAX waits for a read before saying the balance is still being worked out.
    @ObservationIgnored var spendableWaitTimeout: Duration = .seconds(10)
    @ObservationIgnored private var spendableWaiters: [UUID: CheckedContinuation<Bool, Never>] = [:]

    var network: NetworkType { service.network }

    /// The number symbols every amount on this screen and its review sheet is
    /// shown with. Reading it subscribes the reader to a change of them.
    var displayLocale: AmountLocale { amountLocale.current }

    /// "12,345.60" in en_US, "12.345,60" in es_ES, as the Available row shows it.
    var availableText: String {
        formatCkbBalanceNeverUp(shannons: availableShannons, locale: amountLocale.current)
    }

    /// The typed amount, read with the device's decimal separator; nil while
    /// the field holds no amount yet (empty, or the separator alone).
    var amountShannons: Int64? {
        parseCkbAmount(text: amount, locale: amountLocale.current).shannonsOrNull()?.int64Value
    }

    /// The inline line under the amount field for a refused edit, naming the
    /// decimal separator the field expects.
    var amountErrorText: String? {
        amountInputError.map {
            AmountInputErrorCopy.message(for: $0, separator: amountLocale.current.decimalSeparator)
        }
    }

    /// "~0.001000 CKB" in en_US ("~0,001000 CKB" in es_ES), or "~0 CKB" before
    /// there is anything to price.
    var estimatedFeeText: String {
        guard estimatedFeeShannons > 0 else { return "~\(formatCkbFixed(shannons: 0, decimals: 0, locale: amountLocale.current)) CKB" }
        return "~\(formatCkbFixed(shannons: estimatedFeeShannons, decimals: 6, locale: amountLocale.current)) CKB"
    }

    /// True from the moment Send is tapped until there is an outcome: the
    /// preview, the authentication, the signing and the broadcast all count.
    /// The CTA carries a spinner through all of it, because until a hash
    /// exists there is no status sheet to carry it instead.
    var isBusy: Bool {
        isPreparing || sendInFlight || status.phase == .sending
    }

    /// What the CTA's spinner says. The preview's own line while it runs, the
    /// shared send copy after that.
    var busyMessage: String {
        let message = isPreparing ? preparingMessage : status.displayMessage
        return message.isEmpty ? SendCopy.sending : message
    }

    /// The status sheet appears only once a broadcast has returned a hash,
    /// which is what Android gates its dialog on too. Before that a failure
    /// has no transaction to report on, and a sheet saying "Transaction
    /// Failed" would cover the alert that says WHY.
    var showsStatusSheet: Bool {
        hasWatchedTransaction && !isStatusSheetHidden
    }

    /// A broadcast is being watched, whether or not its sheet is on screen.
    /// What the "transaction in progress" row on the form turns on.
    var hasWatchedTransaction: Bool {
        status.isActive && status.txHash != nil
    }

    /// True once Hide has been tapped, until the sheet is reopened or the
    /// transaction is dismissed for good.
    private(set) var isStatusSheetHidden = false

    var canSubmit: Bool {
        !isBusy && !recipient.isEmpty && !amount.isEmpty
    }

    var isMaxEnabled: Bool {
        !isBusy && (availableShannons > 0 || isWaitingForPendingSend)
    }

    /// Nil while the field is empty: an indicator under an empty field would
    /// call every new send invalid before it began.
    var addressIndicator: AddressIndicator? {
        let trimmed = recipient.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        guard AddressUtils.shared.isValid(address: trimmed) else { return .invalid }
        let selected = network
        guard let scanned = AddressUtils.shared.getNetwork(address: trimmed) else { return .invalid }
        guard scanned == selected else {
            return .wrongNetwork(
                scanned: Self.name(of: scanned),
                selected: Self.name(of: selected)
            )
        }
        let assessment = DestinationPolicy.shared.assess(address: trimmed, network: selected)
        if assessment.isCustom || !assessment.canSend {
            return .policy(message: Self.destinationMessage(assessment, address: trimmed, selected: selected), canSend: assessment.canSend)
        }
        return .valid(network: Self.name(of: selected))
    }

    /// Confirm is blocked until an acknowledged sweep is acknowledged.
    var canConfirm: Bool {
        guard let review else { return false }
        return review.sweep == nil || sweepAcknowledged
    }

    // MARK: - Editing

    func updateRecipient(_ text: String) {
        // The field's own text again (a focus change or a closing sheet makes
        // SwiftUI write the binding back) is not an edit and must not drop a
        // review or stop a send in flight.
        guard text != recipient else { return }
        invalidateDraft()
        recipient = text
        alert = nil
        recomputeFee()
        persistDraft()
    }

    /// A recipient handed in from outside the form (an address book entry, a
    /// scanned code, a link) starts the form over: it replaces whatever draft
    /// was kept rather than joining it.
    func applyPrefill(_ address: String) {
        invalidateDraft()
        prefillSource = address
        recipient = address
        amount = ""
        amountInputError = nil
        alert = nil
        recomputeFee()
        persistDraft()
    }

    /// Puts back the form the lock took away, if it was typed for this wallet
    /// on this network. Only the two typed fields come back: a review is
    /// rebuilt from them on the next Review tap, so a stale one can never be
    /// confirmed. An amount the field would refuse is left out; anything else
    /// invalid (balance, cells) is reported by the normal validation.
    private func restoreDraft() {
        guard let draft = drafts?.restore(owner: self, walletId: formWalletId, network: formNetwork) else { return }
        didRestoreDraft = true
        prefillSource = draft.prefillSource
        recipient = draft.recipient
        // Typed under the symbols of the moment it was kept; a region change
        // while locked must not turn it into an error.
        let rendered = AmountDraft.rerender(draft.amount, from: draft.locale, to: amountLocale.current)
        if !(parseCkbAmount(text: rendered, locale: amountLocale.current) is AmountParseInvalid) {
            amount = rendered
        }
    }

    /// True when this form was rebuilt from a kept draft rather than started
    /// empty.
    private(set) var didRestoreDraft = false

    /// The address the route that opened this form prefilled, nil for a plain
    /// Send. Kept with the draft, so it survives the rebuild after a lock.
    @ObservationIgnored private(set) var prefillSource: String?

    /// Whether the route should apply `prefill` to this form: unless this is
    /// the rebuild of that same route after a lock, which already restored
    /// what the user typed, recipient edits included. Any other prefill is a
    /// new send and replaces the draft.
    func shouldApplyPrefill(_ prefill: String) -> Bool {
        !(didRestoreDraft && prefillSource == prefill)
    }

    /// The wallet and network this form was built for, fixed at init. Every
    /// write is keyed to these and never to what the service says later, so a
    /// wallet switch can never carry this form's fields into another wallet.
    private let formWalletId: String?
    private let formNetwork: NetworkType

    /// The store's generation when this form was built. Any forgetting after
    /// that ends it: it cannot write again.
    @ObservationIgnored private var epoch = 0

    /// True from the moment Confirm takes the draft until that call ends. The
    /// fields still hold the payment being sent, and none of it may be
    /// written back to the store meanwhile.
    private var sendInFlight = false

    /// Writes the current fields to the store, through the one gate every
    /// write passes: not while this form's own payment is in flight, and only
    /// while it is the owner of the slot in its own epoch (the store checks).
    private func persistDraft() {
        guard !sendInFlight, let drafts, let formWalletId else { return }
        drafts.save(
            owner: self, epoch: epoch, walletId: formWalletId, network: formNetwork, recipient: recipient,
            amount: amount, locale: amountLocale.current, prefillSource: prefillSource
        )
    }

    /// Runs the shared parser, with the device's decimal separator, on every
    /// keystroke. An amount, an empty field or the separator alone is kept
    /// exactly as typed. Anything else (the other separator, a thousands
    /// separator, a sign, a ninth decimal, a letter) rejects the whole edit,
    /// keeps the prior text, and says why under the field.
    ///
    /// The text the field already holds is a no-op: it is what the mirror in
    /// `SendView` writes back after a refusal, and treating it as a new edit
    /// would clear the reason the moment it appeared.
    func updateAmount(_ text: String) {
        guard text != amount else { return }
        let parsed = parseCkbAmount(text: text, locale: amountLocale.current)
        if let invalid = parsed as? AmountParseInvalid {
            amountInputError = invalid.error
            return
        }
        acceptAmount(text)
    }

    private func acceptAmount(_ text: String) {
        invalidateDraft()
        amount = text
        amountInputError = nil
        alert = nil
        recomputeFee()
        persistDraft()
    }

    /// The draft is written out again in the new symbols, so the field never
    /// holds a text the new locale would refuse. The amount it means does not
    /// change, so a review already up stays valid.
    private func amountLocaleChanged(from old: AmountLocale, to new: AmountLocale) {
        amountInputError = nil
        let rerendered = AmountDraft.rerender(amount, from: old, to: new)
        guard rerendered != amount else { return }
        amount = rerendered
        recomputeFee()
        persistDraft()
    }

    /// The scan button's result.
    func acceptScanned(address: String) {
        updateRecipient(address)
        isScannerPresented = false
    }

    // MARK: - Contacts

    /// True when the screen has an address book to offer.
    var hasContactBook: Bool { contacts != nil }

    /// The picker's model, nil without an address book.
    func makeContactPicker() -> ContactPickerModel? {
        contacts.map(ContactPickerModel.init)
    }

    /// The saved name for `address`, for the review sheet. Nil when it is not
    /// saved or the book cannot be read.
    func contactName(for address: String) async -> String? {
        guard let contacts else { return nil }
        return (try? await contacts.contact(address: address))?.name
    }

    /// A contact chosen in the picker fills the recipient, exactly as a
    /// pasted or scanned address would.
    func pickContact(_ contact: Contact) {
        updateRecipient(contact.address)
        isContactPickerPresented = false
    }

    /// Drops the offer once the watched transaction has failed, and keeps it
    /// dropped: the status resets to idle on Close, so hiding it only while the
    /// phase reads failed would bring it back on the form. The screen calls this
    /// when the phase changes, and ``dismissStatus()`` calls it before the reset.
    func withdrawSaveContactOfferIfFailed() {
        guard status.phase == .failed, saveContactPrompt != nil else { return }
        saveContactPrompt = nil
        saveContactError = nil
    }

    /// "Not now" on the save offer.
    func dismissSaveContactPrompt() {
        if let address = saveContactPrompt { dismissedSavePrompts.insert(address) }
        saveContactPrompt = nil
        saveContactError = nil
    }

    /// "Save" on the offer. The contact is stored through the same validated
    /// add the address book uses; a refusal keeps the offer up with its reason.
    func saveContactFromPrompt(name: String) async {
        guard let address = saveContactPrompt, let contacts else { return }
        do {
            let outcome = try await contacts.add(name: name, address: address, notes: nil)
            switch outcome {
            case .saved:
                await contacts.markUsed(address: address)
                saveContactPrompt = nil
                saveContactError = nil
            case .failed(let failure):
                if failure.isDuplicate {
                    // Saved meanwhile from the address book: nothing left to offer.
                    saveContactPrompt = nil
                    saveContactError = nil
                } else {
                    saveContactError = ContactsCopy.message(for: failure)
                }
            }
        } catch {
            saveContactError = ContactsCopy.genericSave
        }
    }

    /// Runs once a broadcast has been accepted. Bumps the use count of a saved
    /// recipient; offers to save one that is not.
    private func afterBroadcastAccepted(recipient: String) async {
        guard let contacts else { return }
        await contacts.markUsed(address: recipient)
        guard !dismissedSavePrompts.contains(recipient) else { return }
        // A lookup that fails offers nothing: the offer is a convenience.
        let existing: Contact?
        do {
            existing = try await contacts.contact(address: recipient)
        } catch {
            return
        }
        guard existing == nil else { return }
        saveContactPrompt = recipient
        saveContactError = nil
    }

    /// The MAX pill.
    func setMaxAmount() async {
        // Not while a send is signing: that is a change to the payment.
        guard !sendInFlight else { return }
        // A last known balance can be higher than the coins: wait for a live one.
        guard isBalanceLive else {
            alert = .validation(SendCopy.balanceUpdating, title: SendCopy.notReadyTitle)
            return
        }
        invalidateDraft()
        // Everything is reserved by a send that has not confirmed: MAX would
        // fill 0 and the form would then call that "below the minimum".
        // Asked again before refusing: a send that failed or was dropped may
        // have released its coins since the form last looked.
        // Also asked when no reading has landed yet or one is in flight: with
        // a pending send holding every coin, deciding on a missing or older
        // reading would say "Not enough to send" for what is only a wait.
        let generation = draftGeneration.get()
        let source = service.fromAddress
        let wallet = service.walletId
        let network = service.network
        if spendableRunning || currentReading == nil || isWaitingForPendingSend {
            let answered = await refreshSpendableAndWait(timeout: spendableWaitTimeout)
            // The user typed, switched wallet or network, or left, while this
            // waited: the tap no longer describes the form, so it does nothing.
            guard !Task.isCancelled, draftGeneration.get() == generation, service.fromAddress == source,
                  service.walletId == wallet, service.network == network else { return }
            if isWaitingForPendingSend || !answered {
                alert = .validation(SendCopy.waitingForLastSend, title: SendCopy.waitingTitle)
                return
            }
        }
        let destination = recipient
        let request = Task { try await service.maxSendableShannons(recipientAddress: destination) }
        maxRequest = request
        let spendable: Int64
        do {
            spendable = try await request.value
        } catch {
            guard !Task.isCancelled, draftGeneration.get() == generation, service.fromAddress == source,
                  service.walletId == wallet, service.network == network else { return }
            alert = Self.alert(for: error)
            return
        }
        // Clamped to the balance ``validate()`` measures against. The two are
        // read from different places on purpose: the pipeline prices MAX over
        // the cells a send would select, which include the change in-flight
        // broadcasts are about to create, while the balance is the on-chain
        // read. The first can therefore be the larger of the two, and MAX
        // filling a number the screen then refuses as "Insufficient balance"
        // is worse than a MAX that is a few shannons conservative.
        guard !Task.isCancelled, draftGeneration.get() == generation, service.fromAddress == source,
              service.walletId == wallet, service.network == network else { return }
        let shannons = Swift.max(0, Swift.min(spendable, availableShannons))
        // Under one minimal cell nothing can be sent: filling it would only be
        // refused as "below the minimum". Say what is actually wrong.
        guard shannons >= SendCopyKt.MIN_CELL_SHANNONS else {
            alert = hasReservedCoins || isWaitingForPendingSend
                ? .validation(SendCopy.waitingForLastSend, title: SendCopy.waitingTitle)
                : .validation(SendCopy.notEnoughToSend, title: SendCopy.checkAmountTitle)
            return
        }
        // Trailing zeros trimmed, no grouping, and the device's decimal
        // separator and digits: the text goes straight back into the field
        // the parser owns, and must parse back to exactly this value.
        acceptAmount(formatCkbForInput(shannons: shannons, locale: amountLocale.current))
    }

    // MARK: - Submit

    /// Validate, price, and open the review sheet. Nothing is signed here.
    func submit() async {
        // Two taps in the same runloop turn each start their own Task, and
        // `canSubmit` only disables the button on the next render, so the
        // guard has to be here. Synchronous, and ahead of every `await`, so
        // the second caller is refused before it can reach the preview.
        guard !isBusy else { return }
        guard let amountShannons = validate() else { return }
        guard let from = service.fromAddress else {
            alert = .validation(SendCopy.walletNotInitialized, title: SendCopy.notReadyTitle)
            return
        }

        invalidateDraft()
        let generation = draftGeneration.get()
        let destination = recipient
        let network = service.network
        guard let walletId = service.walletId else {
            alert = .validation(SendCopy.walletNotInitialized, title: SendCopy.notReadyTitle)
            return
        }
        // Only when there is nothing left being watched. A transaction the
        // user hid stays hidden through the next draft: un-hiding it here
        // would throw its sheet up over the review sheet, and a settled one
        // would do it while claiming to be finished. The form's reopen row is
        // still there for whoever wants it back, and ``confirm()`` clears the
        // flag when a new transaction actually replaces the old one.
        if !hasWatchedTransaction { isStatusSheetHidden = false }
        isPreparing = true
        preparingMessage = SendCopy.preparing
        defer {
            isPreparing = false
            preparingMessage = ""
        }

        do {
            let plan = try await service.preview(
                from: from,
                recipients: [RecipientOutput(address: destination, amountShannons: amountShannons)]
            )
            guard !Task.isCancelled, draftGeneration.get() == generation, service.walletId == walletId,
                  service.fromAddress == from, service.network == network else { return }
            // Change that is neither nothing nor a whole cell cannot be built.
            // Refused here, at Review, so it is never found out after the
            // authentication prompt. The valid choices are named from the
            // same selection the build uses.
            if plan.changeShannons > 0, plan.changeShannons < SendCopyKt.MIN_CELL_SHANNONS {
                // A failed lookup names no figure; so does one that is not
                // below the amount just refused (it would contradict it).
                let found = try? await service.maxAmountKeepingChange(recipientAddress: destination)
                let limit = found.flatMap { $0 < amountShannons ? $0 : nil }
                guard !Task.isCancelled, draftGeneration.get() == generation, service.walletId == walletId,
                      service.fromAddress == from, service.network == network else { return }
                alert = SendAlert(
                    message: SendAlert.changeMessage(limit, amountLocale.current), detail: nil, canRetry: false,
                    tips: [], title: SendCopy.amountNotPossibleTitle,
                    refusal: .changeNotPossible(maxKeepingChangeShannons: limit)
                )
                return
            }
            let intent = try ReviewedTransfer(walletId: walletId, fromAddress: from, network: network,
                recipients: [RecipientOutput(address: destination, amountShannons: amountShannons)],
                feeShannons: plan.feeShannons, generation: generation, isBulk: false)
            // The form's fee line was the one-input guess; the plan is what the
            // send will actually pay, so both surfaces now agree.
            estimatedFeeShannons = plan.feeShannons
            review = SendReview(
                intent: intent,
                recipient: destination,
                amountShannons: amountShannons,
                feeShannons: plan.feeShannons,
                sweep: sweepWarning(
                    balanceShannons: availableShannons,
                    amountShannons: amountShannons,
                    feeShannons: plan.feeShannons
                ).map(SweepNotice.init)
            )
        } catch {
            guard !Task.isCancelled, draftGeneration.get() == generation, service.walletId == walletId,
                  service.fromAddress == from, service.network == network else { return }
            alert = Self.alert(for: error)
        }
    }

    /// Review dismissed without sending. Nothing was built, so there is
    /// nothing to undo.
    func cancelReview() {
        // After Confirm cleared the review, the sheet closing is SwiftUI
        // tearing it down, not the user backing out. Counting it as a change
        // would stop the send that is signing.
        guard review != nil else {
            logger.debug("cancelReview ignored: no review is open")
            return
        }
        invalidateDraft()
    }

    /// The only path to the key.
    func confirm() async {
        guard let review else { return }
        // The sheet disables Confirm until the box is ticked; enforced here too
        // so the warning cannot be skipped by a caller that does not (#447).
        guard review.sweep == nil || sweepAcknowledged else { return }
        guard sourceMatches(review.intent) else {
            invalidateDraft()
            alert = SendAlert(message: SendCopy.sourceChanged, detail: nil, canRetry: false)
            return
        }

        // An older payment's offer must not outlive this attempt: if it fails
        // or is cancelled there is nothing new to offer, and the old offer
        // would be for a recipient that is no longer the one being sent to.
        saveContactPrompt = nil
        saveContactError = nil

        self.review = nil
        sweepAcknowledged = false
        // The new transaction's sheet has to be visible whatever the previous
        // one was left as: from here the poller's status belongs to this send,
        // and a carried-over Hide would swallow its whole lifecycle.
        isStatusSheetHidden = false

        // The send starts here (authentication comes first, inside the
        // service): the draft leaves the store now, so a form rebuilt by a
        // lock before the broadcast returns comes up empty instead of
        // offering the same payment again. While the flag is set nothing
        // writes the form back; how this call ends decides what happens next.
        drafts?.take(owner: self)
        sendInFlight = true

        let generation = draftGeneration
        let expectedGeneration = review.intent.generation
        let result = await service.sendReviewed(review.intent, isCurrent: { generation.get() == expectedGeneration })
        switch result {
        case .success:
            // The form is cleared the moment the broadcast is accepted, so a
            // second tap cannot resend the same draft. The status sheet is
            // what the user is looking at now.
            recipient = ""
            amount = ""
            amountInputError = nil
            dustChangeShannons = nil
            recomputeFee()
            // The slot stays empty: it is emptied if this form still owns it,
            // and a newer form's slot is never touched.
            drafts?.release(owner: self)
            sendInFlight = false
            await afterBroadcastAccepted(recipient: review.recipient)
        case let .failure(error):
            // Decided by how this call ended, never by the service's shared
            // status. The fields go back through the same gate as every other
            // write, so a form that was left, replaced or forgotten meanwhile
            // (an exit, a wallet change, an erase) writes nothing. A form
            // rebuilt by a lock during the send stays empty: a send was
            // confirmed, and an empty form is the safe side.
            sendInFlight = false
            persistDraft()
            // A dismissed Face ID or PIN prompt is an answer, not a failure.
            guard !error.isCancellation else { return }
            journal?.record(tag: "send", message: error.detail ?? error.message)
            // Retry re-broadcasts the ORIGINAL signed bytes, so it is offered
            // only when there is a hash to re-broadcast. A send that failed at
            // authentication, at the key, or during the build never reached a
            // broadcast and has nothing to retry; offering the button there
            // would be a button that does nothing.
            alert = SendAlert(
                message: error.message,
                detail: error.detail,
                canRetry: status.txHash != nil,
                title: error.isStopped ? SendCopy.sendStoppedTitle : SendCopy.failedTitle
            )
        }
    }

    /// Re-broadcast the failed transaction's original signed bytes.
    func retry() async {
        guard let hash = status.txHash else { return }
        // A status that does not say whose it is is never retried as the
        // active wallet's.
        guard let walletId = status.walletId else {
            alert = SendAlert(message: SendError.switchBack.message, detail: nil, canRetry: false)
            return
        }
        alert = nil
        let result = await service.retry(txHash: hash, walletId: walletId)
        if case let .failure(error) = result, !error.isCancellation {
            journal?.record(tag: "send", message: error.detail ?? error.message)
            alert = SendAlert(message: error.message, detail: error.detail, canRetry: false)
        }
    }

    func dismissAlert() {
        alert = nil
    }

    /// "Use maximum" on the change refusal: closes it and fills the field with
    /// everything that can be sent.
    func useMaximumFromAlert() async {
        alert = nil
        await setMaxAmount()
    }

    /// Put the sheet away without touching the transaction.
    ///
    /// What "Hide" does, and the only thing it does: the poll keeps running,
    /// the last ``SendStatus`` is kept, and ``reopenStatus()`` brings the
    /// sheet back. A send the user has walked away from still has to reach a
    /// terminal state, and stopping the poll because a sheet was in the way
    /// would leave it reported as pending forever.
    func hideStatus() {
        isStatusSheetHidden = true
    }

    /// Bring a hidden sheet back, from the row the form shows in its place.
    func reopenStatus() {
        isStatusSheetHidden = false
    }

    /// Finish with this transaction: stop the poll and clear the status.
    ///
    /// What "Done" and "Close" do, and only reachable once there is an outcome
    /// to be done with. A confirmed send also pops the screen, which is what
    /// ``isFinished`` tells the view.
    func dismissStatus() {
        let wasConfirmed = status.phase == .confirmed
        withdrawSaveContactOfferIfFailed()
        service.dismissStatus()
        isStatusSheetHidden = false
        if wasConfirmed { isFinished = true }
    }

    // MARK: - Internals

    /// Android's `validateSingleInputs`, order included: the first failure is
    /// the one the user is shown.
    private func validate() -> Int64? {
        if recipient.isEmpty {
            alert = .validation(SendCopy.enterRecipient, title: SendCopy.checkAddressTitle)
            return nil
        }
        let assessment = DestinationPolicy.shared.assess(address: recipient, network: network)
        guard assessment.canSend else {
            alert = .validation(Self.destinationMessage(assessment, address: recipient, selected: network), title: SendCopy.checkAddressTitle)
            return nil
        }
        let parsed = parseCkbAmount(text: amount, locale: amountLocale.current)
        if parsed is AmountParseEmpty {
            alert = .validation(SendCopy.enterAmount, title: SendCopy.checkAmountTitle)
            return nil
        }
        guard let shannons = parsed.shannonsOrNull()?.int64Value else {
            alert = .validation(SendCopy.invalidAmount, title: SendCopy.checkAmountTitle)
            return nil
        }
        // Reserved coins are why there is nothing to send: say so, rather than
        // reporting the amount as too small or too large.
        if isWaitingForPendingSend {
            alert = .validation(SendCopy.waitingForLastSend, title: SendCopy.waitingTitle)
            return nil
        }
        if shannons < SendCopyKt.MIN_CELL_SHANNONS {
            alert = .validation(SendCopy.minimumTransfer, title: SendCopy.checkAmountTitle, tips: [.minimumOutput])
            return nil
        }
        // The amount is measured only against a live balance: a last known
        // figure can allow what the coins do not, or refuse what they allow.
        // After the checks that need no balance, so a typo is still named
        // while the node catches up.
        guard isBalanceLive else {
            alert = .validation(SendCopy.balanceUpdating, title: SendCopy.notReadyTitle)
            return nil
        }
        if shannons > availableShannons {
            alert = .validation(SendCopy.insufficientBalance, title: SendCopy.checkAmountTitle, tips: [.coverAmountAndFee])
            return nil
        }
        return shannons
    }

    /// The form's fee guess and the dust warning, recomputed per keystroke.
    ///
    /// The output count is the Android heuristic: a send that would leave less
    /// than a minimal cell behind produces no change output, so it is priced
    /// for one output rather than two.
    private func recomputeFee() {
        let shannons = amountShannons ?? 0
        let balance = availableShannons
        let outputCount = (shannons > 0 && balance - shannons < SendCopyKt.MIN_CELL_SHANNONS) ? 1 : 2
        let fee = service.estimateFee(inputCount: 1, recipientAddresses: [recipient], includeChange: outputCount == 2)
        estimatedFeeShannons = fee

        let change = balance - shannons - fee
        dustChangeShannons = (change > 0 && change < SendCopyKt.MIN_CELL_SHANNONS) ? change : nil
    }

    private static func name(of network: NetworkType) -> String {
        network == .mainnet ? ScannerCopy.mainnet : ScannerCopy.testnet
    }

    /// The shared destination verdict for `address`, in the user's words.
    private static func destinationMessage(_ assessment: DestinationAssessment, address: String, selected: NetworkType) -> String {
        let scanned = AddressUtils.shared.getNetwork(address: address).map { name(of: $0) }
        return SendCopy.destination(assessment, scanned: scanned, selected: name(of: selected))
    }

    /// Everything that reaches the dialog goes through the shared mapping, so
    /// iOS and Android say the same thing about the same rejection.
    private static func alert(for error: Error) -> SendAlert {
        if let sendError = error as? SendError {
            if sendError.detail == nil, sendError.message == SendCopy.walletNotInitialized {
                return .validation(sendError.message, title: SendCopy.notReadyTitle)
            }
            return SendAlert(
                message: sendError.message, detail: sendError.detail, canRetry: false,
                title: sendError.detail.map { refusalTitle(for: classifySendError(raw: $0).key) } ?? SendCopy.failedTitle
            )
        }
        let raw = (error as NSError).kotlinMessage ?? error.localizedDescription
        return SendAlert(
            message: SendErrorCopy.message(forRaw: raw),
            detail: raw,
            canRetry: false,
            title: refusalTitle(for: classifySendError(raw: raw).key)
        )
    }

    /// A refusal of the typed amount (too small, too large, change under one
    /// cell, under the recipient's minimum) is the form's, not a failed send.
    private static func refusalTitle(for key: SendErrorKey) -> String {
        switch key {
        case SendErrorKey.dustChange: return SendCopy.amountNotPossibleTitle
        case SendErrorKey.insufficientBalance, SendErrorKey.belowMinimumCell, SendErrorKey.recipientMinimum:
            return SendCopy.checkAmountTitle
        default: return SendCopy.failedTitle
        }
    }
}
