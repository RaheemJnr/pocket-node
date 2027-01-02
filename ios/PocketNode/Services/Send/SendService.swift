import Foundation
import os
@preconcurrency import PocketNodeCore

/// Where a send has got to, as a Swift value.
///
/// A mirror of the Kotlin `SendProgress` for the same reason `SyncStatus`
/// mirrors `SyncProgress`: the Kotlin object is not `Sendable` and SwiftUI
/// wants something it can compare.
struct SendStatus: Equatable {
    var phase: SendPhase = .idle
    /// The shared core's English line, for logs. The screen shows
    /// ``displayMessage``.
    var message: String = ""
    /// Which line ``message`` is, so it can be worded from the catalog.
    var line: SendStatusLine = .unset
    var confirmations: Int = 0
    var txHash: String?
    /// The wallet this status belongs to, nil while nothing has been sent.
    /// Home and Send show a status only for the active wallet, so a payment
    /// made from one wallet never appears as another's.
    var walletId: String?

    init(
        phase: SendPhase = .idle,
        message: String = "",
        confirmations: Int = 0,
        txHash: String? = nil,
        walletId: String? = nil,
        line: SendStatusLine = .unset
    ) {
        self.phase = phase
        self.message = message
        self.line = line
        self.confirmations = confirmations
        self.txHash = txHash
        self.walletId = walletId
    }

    init(_ progress: SendProgress) {
        self.init(
            phase: SendPhase(progress.state),
            message: progress.statusMessage,
            confirmations: Int(progress.confirmations),
            txHash: progress.txHash,
            line: SendStatusLine(progress.statusKey)
        )
    }

    /// The status line in the user's language. A status built by hand with
    /// no line (tests) reads as its message.
    var displayMessage: String {
        SendCopy.statusLine(line, confirmations: confirmations) ?? message
    }

    /// The status sheet is up for everything but ``SendPhase/idle``.
    var isActive: Bool { phase != .idle }

    /// Only a finished send may be finished with: while a transaction is in
    /// flight the sheet offers "Hide", which puts the sheet away and leaves
    /// the poll running. A poll that ran out of time is finished too: nothing
    /// is watching it any more, and Activity is where it goes on being tracked.
    var isSettled: Bool { phase == .confirmed || phase == .failed || phase == .timedOut }
}

/// The Swift half of the shared `SendStatusKey`.
enum SendStatusLine: Equatable {
    case unset, building, broadcasting, failed, submitted, rejected, timedOut
    case awaitingNetwork, pending, proposed, confirming, fullyConfirmed, processing

    init(_ key: SendStatusKey) {
        switch key {
        case SendStatusKey.building: self = .building
        case SendStatusKey.broadcasting: self = .broadcasting
        case SendStatusKey.failed: self = .failed
        case SendStatusKey.submitted: self = .submitted
        case SendStatusKey.rejected: self = .rejected
        case SendStatusKey.timedOut: self = .timedOut
        case SendStatusKey.awaitingNetwork: self = .awaitingNetwork
        case SendStatusKey.pending: self = .pending
        case SendStatusKey.proposed: self = .proposed
        case SendStatusKey.confirming: self = .confirming
        case SendStatusKey.fullyConfirmed: self = .fullyConfirmed
        case SendStatusKey.processing: self = .processing
        default: self = .unset
        }
    }
}

/// The Swift half of the shared `SendState`.
enum SendPhase: Equatable {
    case idle
    case sending
    case pending
    case proposed
    case confirmed
    case failed
    /// The poll ended without an answer either way. Settled for the sheet,
    /// not for the transaction, which Activity keeps tracking.
    case timedOut

    init(_ state: SendState) {
        switch state {
        case SendState.sending: self = .sending
        case SendState.pending: self = .pending
        case SendState.proposed: self = .proposed
        case SendState.confirmed: self = .confirmed
        case SendState.failed: self = .failed
        case SendState.timedOut: self = .timedOut
        default: self = .idle
        }
    }
}

/// Why a send did not happen.
///
/// ``isCancellation`` is the case the UI must stay silent about: the user
/// dismissed a Face ID or PIN prompt, which is an answer rather than a
/// failure. Everything else carries the mapped, user-facing ``message`` plus
/// the ``detail`` the raw reason came in as, which the failure alert shows in
/// monospace so a bug report can quote it.
struct SendError: Error, Equatable {
    let message: String
    let detail: String?
    let isCancellation: Bool
    /// The send stopped before anything was built or broadcast because the
    /// wallet, network or draft moved. Not a failed transaction, so the alert
    /// does not say "Transaction Failed".
    let isStopped: Bool
    /// Untranslated, fixed words for the error journal when there is no
    /// ``detail``: ``message`` is in the user's language.
    let reason: String?

    init(
        message: String,
        detail: String? = nil,
        isCancellation: Bool = false,
        isStopped: Bool = false,
        reason: String? = nil
    ) {
        self.message = message
        self.detail = detail
        self.isCancellation = isCancellation
        self.isStopped = isStopped
        self.reason = reason
    }

    /// What the error journal records. Never ``message``.
    var journalReason: String { detail ?? reason ?? "send failed with no detail" }

    /// The user dismissed an authentication prompt.
    static let cancelled = SendError(message: "", detail: nil, isCancellation: true)

    /// Face ID or the PIN did not complete and the user did not cancel it
    /// (the system or app cancelled the prompt, or the app locked). Never
    /// silent: the user is told to try again.
    static var interrupted: SendError {
        // i18n-allow: a raw reason for the error journal, not shown on screen
        SendError(message: AuthCopy.interrupted, reason: "authentication interrupted")
    }

    /// The system prompt was shown and then failed (face not recognised,
    /// locked out). Never silent, and not worded as an interruption.
    static var verificationFailed: SendError {
        // i18n-allow: a raw reason for the error journal, not shown on screen
        SendError(message: AuthCopy.verificationFailed, reason: "authentication failed")
    }

    /// The wallet, network or draft moved while the send was starting or
    /// waiting on authentication. Nothing was sent.
    static var changedWhileSending: SendError {
        // i18n-allow: a raw reason for the error journal, not shown on screen
        SendError(message: SendCopy.changedWhileSending, isStopped: true, reason: "wallet, network or draft changed while sending")
    }

    /// `wallet.json` could not be read, so the send could not be confirmed to
    /// still be for the wallet that was reviewed. Nothing was sent.
    static var walletUnreadable: SendError {
        // i18n-allow: a raw reason for the error journal, not shown on screen
        SendError(message: SendCopy.walletUnreadable, isStopped: true, reason: "wallet file could not be read")
    }

    /// A wallet change is under way, so no payment starts.
    static var walletChanging: SendError {
        // i18n-allow: a raw reason for the error journal, not shown on screen
        SendError(message: SendCopy.walletChanging, isStopped: true, reason: "a wallet change is under way")
    }

    /// A retry for a wallet that is not the active one.
    static var switchBack: SendError {
        // i18n-allow: a raw reason for the error journal, not shown on screen
        SendError(message: SendCopy.switchBack, reason: "retry for a wallet that is not active")
    }

    /// No wallet, or no context to build from.
    static var notInitialized: SendError {
        // i18n-allow: a raw reason for the error journal, not shown on screen
        SendError(message: SendCopy.walletNotInitialized, reason: "wallet not initialized")
    }

    /// The payment asked for does not make a valid one.
    static var invalidPayment: SendError {
        // i18n-allow: a raw reason for the error journal, not shown on screen
        SendError(message: SendCopy.invalidPayment, reason: "invalid payment")
    }
}

/// What the Send screen needs from the send layer.
///
/// `SendService` owns a live pipeline, a database and the Secure Enclave, so a
/// test that only wants to check which alert is on screen goes through this
/// instead. The same reason `SyncStatusProviding` and `WalletRecordStoring`
/// exist.
/// What a send could spend, and whether an unconfirmed broadcast is holding
/// coins back.
struct SpendableAmount: Equatable {
    let shannons: Int64
    let hasPending: Bool
}

@MainActor
protocol SendServicing: AnyObject {
    /// The status sheet's contents.
    var status: SendStatus { get }

    /// The wallet's address on the selected network, nil with no wallet.
    var fromAddress: String? { get }
    var walletId: String? { get }

    /// The network the wallet is on, which the address indicator compares
    /// against.
    var network: NetworkType { get }

    /// Spendable balance in shannons, as the sync layer last read it. Can be
    /// the last known figure: see ``balanceIsLive``.
    var availableShannons: Int64 { get }

    /// True only when ``availableShannons`` is a verified read for this
    /// wallet, not the cached figure shown while the cell walk catches up.
    /// Validation, MAX and Send wait for it; the figure is shown either way.
    var balanceIsLive: Bool { get }

    /// True while ``availableShannons`` is the cached, last known figure.
    var availableIsCached: Bool { get }

    /// The form's fee line: a guess at 1 input, before a plan exists.
    func estimateFee(inputCount: Int, recipientAddresses: [String], includeChange: Bool) -> Int64

    /// The MAX pill: the largest amount a single transfer can carry right now.
    func maxSendableShannons(recipientAddress: String?) async throws -> Int64

    /// What a send could spend right now: the wallet's cells minus the ones an
    /// in-flight broadcast has reserved. The same set the cell selection
    /// draws from, so "Available" never advertises a reserved coin.
    func spendable() async throws -> SpendableAmount

    /// The largest amount to `recipientAddress` that still leaves change of at
    /// least one minimal cell; 0 when only sending everything is possible.
    func maxAmountKeepingChange(recipientAddress: String) async throws -> Int64

    /// Price the transfer the review sheet is about to show. Throws whatever
    /// selection throws, which the caller surfaces instead of opening the
    /// sheet.
    func preview(from: String, recipients: [RecipientOutput]) async throws -> TransferPlan

    /// Authenticate, sign and broadcast. Nothing is built before this is
    /// called.
    func send(from: String, to: String, amount: Int64, expectedFee: Int64) async -> Result<String, SendError>
    func sendReviewed(_ review: ReviewedTransfer, isCurrent: @escaping @Sendable () -> Bool) async -> Result<String, SendError>

    /// Re-broadcast a FAILED row's original signed bytes. Refused unless
    /// `walletId`, the wallet the row belongs to, is the active one.
    func retry(txHash: String, walletId: String) async -> Result<String, SendError>

    /// Dismiss the status sheet.
    func dismissStatus()
}

/// The send path on iOS: the shared `SendPipeline`, the key step-up in front
/// of it, and the status poll behind it.
///
/// ## The order, and why it is that order
///
/// Nothing is built, priced against a key, or signed before the user has
/// confirmed the review sheet. On confirm the sequence is fixed:
///
/// 1. ``AuthGating/requireAuth(reason:)``, the app's own gate (PIN, or Face
///    ID when the user opted in). A refusal ends it here.
/// 2. `WalletKeyStore.load(for:reason:)`, the Secure Enclave unwrap, which is the
///    prompt the user actually sees over a send. It is second because the
///    first gate is the one the user configured and this one is the one the
///    system enforces; asking the system first would let a caller that failed
///    the app gate still raise a Face ID prompt.
/// 3. The private key is decoded into a Swift `[UInt8]`, copied into a
///    `KotlinByteArray`, and both are wiped in `defer`s that are registered
///    before the signer is ever used.
/// 4. `PrivateKeySigner` wraps the Kotlin array and is `close()`d in its own
///    `defer`, so the key is zeroed even if the broadcast throws.
///
/// The bundle's `privateKeyHex` is a Swift `String` and cannot be wiped:
/// `String` storage is copy-on-write and owned by the standard library. It is
/// therefore never stored on this object, only passed through the one
/// function below and dropped.
@MainActor
@Observable
final class SendService: SendServicing {

    private(set) var status = SendStatus()

    /// A send or a retry is being carried out. It outlasts the activity hold,
    /// which goes at signing, so a network switch asks this as well.
    var isBusy: Bool { sendsInFlight > 0 }
    @ObservationIgnored private var sendsInFlight = 0

    #if DEBUG
    /// Debug-only screenshot hook: shows a status sheet with no send behind
    /// it. Called only for the seeded keyless wallet (`SendView`).
    func showStatusForScreenshots(_ fixture: SendStatus) { status = fixture }
    #endif

    /// Internal, not private, for the one other caller that must share it:
    /// the DAO gateway. `sendMutex` lives on this instance, so a second
    /// pipeline would let a deposit and a transfer select the same cells.
    let pipeline: SendPipeline
    private let poller: SendStatusPoller
    let builder: TransactionBuilder
    private let sync: SyncService
    private let walletStore: WalletStore
    private let walletKeyStore: any WalletKeyLoading
    private let auth: any AuthGating
    private let preferences: UserDefaultsPreferences
    private let activityGuard: WalletActivityGuard

    /// The wallet each watched transaction belongs to, written before the
    /// poller is told about the hash and read on every status it publishes.
    /// One global stamp would give a late broadcast of wallet A's payment the
    /// id of the wallet whose send started after it.
    @ObservationIgnored private var txWallets: [String: String] = [:]

    /// The wallet of the send that last started, for the statuses that carry
    /// no hash yet (building, broadcasting).
    @ObservationIgnored private var sendingWalletId: String?

    /// The send that owns the poller. One poller serves every send, so only
    /// the send whose turn this is may reset it, fail it or start it: a late
    /// failure of an older send (the wallet's hold is released at signing, so
    /// the user can have switched and started another) would otherwise
    /// overwrite the current send's status and clear its busy state.
    @ObservationIgnored private var currentTurn: UUID?

    /// The last failure of a send that no longer owned the poller, by wallet.
    /// Kept so the failure is not lost; shown nowhere yet.
    @ObservationIgnored private(set) var lateFailures: [String: SendError] = [:]

    #if DEBUG
    /// Test seam: stands in for the pipeline's broadcast, so a test can hang
    /// one and prove what is held while it runs. Compiled out of release.
    @ObservationIgnored var broadcastOverride: (@MainActor (SendContext, ReviewedTransfer, PrivateKeySigner, @escaping @Sendable () -> Void) async throws -> String)?
    #endif

    /// The scope the pipeline's post-broadcast re-register runs in. Owned for
    /// the life of this object, never one per send. The DAO path's
    /// `SendContext`s carry the same one.
    let scope: SharedScope

    /// The coroutine scope inside ``scope``, the one ``shutdown()`` closes.
    var pipelineScope: any Kotlinx_coroutines_coreCoroutineScope { scope.scope }

    private let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "SendService")

    /// The balance as it was when the current send started, so the poller's
    /// "has it moved yet" question has something to compare against.
    ///
    /// In a box rather than a plain property because the comparison happens on
    /// a Kotlin thread. `SyncService.balanceBox` holds the other half, the
    /// latest published reading; the check is two lock-guarded loads and no
    /// actor hop at all. Carries `isCached` alongside the number: `send()` and
    /// `retry()` read `availableShannons` whenever they are called, which can
    /// land before the first live balance of a launch or a wallet switch, and
    /// a cached baseline compared against the first live reading would report
    /// "changed" purely because the cache was stale, not because this send
    /// landed. See `balanceChangedSupplier`.
    ///
    /// Android polls `refreshBalance` itself inside that loop. iOS does not
    /// need to: `SyncService` already re-reads the balance on every sync tick
    /// that moved the chain, and the change output only becomes visible when a
    /// block is synced, so there is nothing a second poke would find earlier.
    @ObservationIgnored let balanceAtSend = BalanceBox(BalanceReading())

    /// Takes the poller's starting balance from the very box it compares
    /// against, so the two can never disagree about whether a reading is the
    /// cached one.
    func recordBalanceAtSend() {
        balanceAtSend.set(sync.balanceBox.get())
    }

    @ObservationIgnored private nonisolated(unsafe) var observation: Task<Void, Never>?

    /// Re-reads the balance on the poller's own cadence while a broadcast is
    /// being watched.
    ///
    /// Android does this inside its poll loop, between the status reads. iOS
    /// cannot: that loop runs on a Kotlin thread and `SyncService.refreshBalance`
    /// is main-actor isolated, so the tick lives beside the loop instead of
    /// inside it. Without it the poller's balance question could only ever be
    /// answered by whatever the sync poll happened to have read, which is the
    /// slower of the two cadences on a wallet that is already caught up.
    @ObservationIgnored private nonisolated(unsafe) var balanceTicker: Task<Void, Never>?

    /// Told when the key read proves the keys unusable on this device
    /// (``WalletKeyStoreError/provesKeysUnusable``), so the root can route to
    /// the restore now rather than at the next reroute. The same hook
    /// `BackupViewModel` takes.
    ///
    /// Assigned after construction rather than passed to `init` because its
    /// owner, `AppContainer`, holds this object in a `let` and cannot capture
    /// itself until every one of its stored properties, this one included,
    /// is set.
    @ObservationIgnored var onKeysUnusable: @MainActor () -> Void = {}

    init(
        sync: SyncService,
        walletStore: WalletStore,
        walletKeyStore: any WalletKeyLoading,
        auth: any AuthGating,
        preferences: UserDefaultsPreferences,
        activityGuard: WalletActivityGuard = WalletActivityGuard()
    ) {
        self.sync = sync
        self.walletStore = walletStore
        self.walletKeyStore = walletKeyStore
        self.auth = auth
        self.preferences = preferences
        self.activityGuard = activityGuard

        let runtime = SharedRuntime.shared
        let log = NSLogLogger()
        self.scope = SharedScope(context: runtime.defaultContext)
        self.builder = TransactionBuilder(networkValidator: NetworkValidator(), logger: log)
        // Every collaborator comes off `SyncService`: one database, one read
        // path, one coordinator. See its `ledger` declaration.
        self.pipeline = SendPipeline(
            lightClient: sync.api,
            transactionBuilder: builder,
            ledger: sync.ledger,
            pendingBroadcasts: sync.pendingBroadcasts,
            transactions: sync.transactions,
            syncEngine: sync.engine,
            syncCoordinator: sync.coordinator,
            uiPreferences: preferences,
            json: runtime.json,
            logger: log,
            inputAuthorizer: NoDaoRecoveryAdoption.shared,
            clock: SystemClock.shared,
            queryContext: IosRuntime.shared.ioContext,
            inFlight: sync.inFlightSends
        )

        // Two lock-guarded loads, run on the Kotlin poll thread: the balance
        // the sync layer last published against the one this send started
        // from. `Sendable` because both boxes are. It only reports; the
        // re-reading is ``balanceTicker``'s job, because `refreshBalance` is
        // main-actor isolated and this closure is not. "Is not" is what
        // ``balanceChangedSupplier`` below enforces, rather than assumes.
        let latest = sync.balanceBox
        let baseline = balanceAtSend
        self.poller = SendStatusPoller(
            ledger: sync.ledger,
            balanceChangedSinceStart: Self.balanceChangedSupplier(latest: latest, baseline: baseline),
            logger: log,
            clock: SystemClock.shared,
            scopeContext: runtime.defaultContext
        )

        observe()
    }

    deinit {
        observation?.cancel()
        balanceTicker?.cancel()
    }

    // MARK: - Wallet identity

    var network: NetworkType { preferences.getSelectedNetwork() }
    var walletId: String? { walletStore.load()?.id }

    var fromAddress: String? {
        guard let record = walletStore.load() else { return nil }
        return network == NetworkType.mainnet ? record.mainnetAddress : record.testnetAddress
    }

    /// Zero until sync has been pointed at the wallet this object would send
    /// from: right after a wallet change the sync layer still holds the
    /// previous wallet's reading.
    var availableShannons: Int64 {
        syncHoldsActiveWallet ? sync.balance.shannons : 0
    }

    var balanceIsLive: Bool { syncHoldsActiveWallet && sync.balance.hasValue && !sync.balance.isCached }
    var availableIsCached: Bool { syncHoldsActiveWallet && sync.balance.hasValue && sync.balance.isCached }

    private var syncHoldsActiveWallet: Bool {
        if let active = sync.activeWalletId, active != walletStore.load()?.id { return false }
        return true
    }

    // MARK: - Pricing

    func estimateFee(inputCount: Int, recipientAddresses: [String], includeChange: Bool) -> Int64 {
        builder.estimateTransferFeeForDraft(inputCount: Int32(inputCount), recipientAddresses: recipientAddresses, changeAddress: fromAddress, includeChange: includeChange)
    }

    func maxSendableShannons(recipientAddress: String?) async throws -> Int64 {
        guard let from = fromAddress, let context = makeContext() else {
            throw SendError.notInitialized
        }
        let largest = try await pipeline.maxSendable(ctx: context, fromAddress: from, recipientAddress: recipientAddress)
        return largest.int64Value
    }

    func spendable() async throws -> SpendableAmount {
        guard let from = fromAddress, let context = makeContext() else {
            throw SendError.notInitialized
        }
        let summary = try await pipeline.spendableSummary(ctx: context, fromAddress: from)
        return SpendableAmount(shannons: summary.shannons, hasPending: summary.hasPending)
    }

    func maxAmountKeepingChange(recipientAddress: String) async throws -> Int64 {
        guard let from = fromAddress, let context = makeContext() else {
            throw SendError.notInitialized
        }
        return try await pipeline.maxAmountKeepingChange(ctx: context, fromAddress: from, recipientAddress: recipientAddress).int64Value
    }

    func preview(from: String, recipients: [RecipientOutput]) async throws -> TransferPlan {
        guard let context = makeContext() else { throw SendError.notInitialized }
        return try await pipeline.previewTransfer(
            ctx: context,
            fromAddress: from,
            recipients: recipients
        )
    }

    // MARK: - Send

    func send(
        from: String,
        to: String,
        amount: Int64,
        expectedFee: Int64
    ) async -> Result<String, SendError> {
        guard let walletId else { return .failure(.notInitialized) }
        guard let review = try? ReviewedTransfer(walletId: walletId, fromAddress: from, network: network,
            recipients: [RecipientOutput(address: to, amountShannons: amount)], feeShannons: expectedFee,
            generation: 0, isBulk: false) else { return .failure(.invalidPayment) }
        return await sendReviewed(review, isCurrent: { true })
    }

    func sendReviewed(_ review: ReviewedTransfer, isCurrent: @escaping @Sendable () -> Bool) async -> Result<String, SendError> {
        // The activity hold comes first: before the validator and before the
        // auth prompt, so a wallet change cannot begin while the user is
        // looking at Face ID for this payment. Released when the key has
        // signed (a hung broadcast must not block switching forever; the
        // context is pinned and the poller and the broadcast rows are
        // wallet-scoped) or on any exit, whichever comes first.
        guard let hold = activityGuard.tryBegin(.send(walletId: review.walletId)) else {
            return .failure(.walletChanging)
        }
        defer { activityGuard.end(hold) }
        sendsInFlight += 1
        defer { sendsInFlight -= 1 }
        let stillCurrent = Self.reviewValidator(walletURL: walletStore.fileURL, networkReader: preferences.selectedNetworkReader(), review: review, isCurrent: isCurrent)
        // Nothing here is the user saying no, so nothing here ends quietly: an
        // unreadable wallet file and a wallet, network or draft that moved
        // each get a message.
        guard Self.walletFileIsReadable(walletStore.fileURL) else { return .failure(.walletUnreadable) }
        guard stillCurrent().boolValue, !Task.isCancelled else { return .failure(.changedWhileSending) }
        // The wallet this send is pinned to: the one that was reviewed, which
        // the validator has just confirmed is the active one. Its address on
        // the reviewed network must be the one the review names, and the key
        // below is loaded for this record, not for whatever is active later.
        guard let snap = walletStore.record(id: review.walletId),
              walletStore.load()?.id == snap.id,
              Self.address(of: snap, on: review.network) == review.fromAddress
        else {
            return .failure(.changedWhileSending)
        }
        guard let context = makeContext(for: snap) else {
            return .failure(.notInitialized)
        }
        // No `lockGeneration` check around this, unlike the phrase reveal: the
        // user approved this send, so it finishes even if the app locks while
        // it runs, and nothing it shows is a secret (see `AuthGating`).
        let authContext: EvaluatedAuthContext?
        switch await auth.requireKeyAuthGrant(reason: Self.authReason, keyID: snap.keyID) {
        case let .granted(evaluated):
            authContext = evaluated
        case .declined:
            SendAuthLog.logger.debug("send: auth declined by the user")
            return .failure(.cancelled)
        case .interrupted:
            SendAuthLog.logger.debug("send: auth interrupted")
            return .failure(.interrupted)
        case .failed:
            SendAuthLog.logger.debug("send: the system prompt failed after it was shown")
            return .failure(.verificationFailed)
        }
        // Every exit ends the evaluation (the key unwrap does too, and
        // invalidating twice is harmless), so it never outlives the send.
        defer { authContext?.invalidate() }

        guard stillCurrent().boolValue, !Task.isCancelled else {
            SendAuthLog.logger.debug("send: no longer current after auth")
            return .failure(Self.walletFileIsReadable(walletStore.fileURL) ? .changedWhileSending : .walletUnreadable)
        }
        let turn = UUID()
        currentTurn = turn
        sendingWalletId = snap.id
        poller.markBuilding()
        republish()
        recordBalanceAtSend()

        // The bundle is confined to this scope on purpose. It carries the
        // private key hex AND the mnemonic, both Swift `String`s, whose
        // copy-on-write storage the standard library owns and nothing here can
        // wipe. Holding it across the broadcast would keep the seed phrase of
        // the wallet alive on the stack for as long as a network call takes,
        // for no reason: the decoded bytes are the only part the send needs.
        var decoded: [UInt8]?
        do {
            // The wallet being sent from. A record whose id names no key
            // slot fails the way a key read does.
            guard let walletID = snap.keyID else { throw WalletKeyStoreError.notFound }
            let bundle = try await walletKeyStore.load(for: walletID, reason: Self.keyReason, authContext: authContext)
            decoded = WalletCreator.decodePrivateKey(bundle.privateKeyHex)
        } catch WalletKeyStoreError.authenticationInterrupted {
            // The key prompt was cancelled by the system or app after our own
            // gate passed. Said out loud, with the state cleared so Send is
            // tappable again.
            SendAuthLog.logger.debug("send: key unwrap interrupted after a granted gate")
            resetPoller(turn)
            return .failure(.interrupted)
        } catch WalletKeyStoreError.authenticationCancelled {
            // On the PIN path the Secure Enclave raises its own sheet, and the
            // user can tap Cancel on it: that is their own no, so it is quiet.
            // (With an evaluated context there is no sheet, so a cancel can
            // only be the user's.)
            SendAuthLog.logger.debug("send: key unwrap cancelled by the user")
            resetPoller(turn)
            return .failure(.cancelled)
        } catch {
            SendAuthLog.logger.debug("send: key load failed: \(String(describing: error), privacy: .public)")
            return failed(turn, wallet: snap.id, Self.keyLoadFailure(error, onKeysUnusable: onKeysUnusable))
        }

        guard var keyBytes = decoded else {
            return failed(turn, wallet: snap.id, SendError(
                message: SendCopy.keysUnreadable,
                // i18n-allow: the technical detail line under a localized message
                detail: "stored key material is not a 32-byte secp256k1 scalar"
            ))
        }
        // `decoded` is released FIRST, and that is the whole point. It and
        // `keyBytes` are two references to one buffer, and a buffer with two
        // references is not uniquely referenced, so `wipe()`'s
        // `withUnsafeMutableBytes` would copy it, zero the copy, and leave the
        // real key sitting in `decoded` until the function returned. Dropping
        // this reference restores uniqueness so the wipe reaches the bytes
        // that matter. ``moveKeyBytes(_:)`` then copies into the Kotlin array
        // and zeroes the Swift side in one step.
        decoded = nil
        let privateKey = Self.moveKeyBytes(&keyBytes)
        let signer = PrivateKeySigner(privateKey: privateKey)
        // Registered before the key is used, so an error, a cancellation or a
        // throw out of the bridge all still wipe it. `close()` zeroes the
        // Kotlin array; `zeroOut()` is belt and braces for the case where the
        // signer is ever changed to copy.
        defer {
            signer.close()
            privateKey.zeroOut()
        }

        if ownsPoller(turn) { poller.markBroadcasting(); republish() }
        do {
            guard stillCurrent().boolValue, !Task.isCancelled else {
                resetPoller(turn)
                return .failure(Self.walletFileIsReadable(walletStore.fileURL) ? .changedWhileSending : .walletUnreadable)
            }
            let release = Self.releaseHook(activityGuard, token: hold)
            let onSigned = Self.lastUse(signer: signer, then: release)
            let hash = try await broadcast(context, review, signer, onSigned, isCurrent)
            txWallets[hash] = snap.id
            if ownsPoller(turn) { poller.start(txHash: hash); republish() }
            return .success(hash)
        } catch {
            return failed(turn, wallet: snap.id, Self.sendFailure(error))
        }
    }

    /// How many transactions have an owner entry. Read by tests.
    var watchedTransactionCount: Int { txWallets.count }

    /// A finished transaction needs no owner entry any more.
    func forgetIfSettled(_ status: SendStatus) {
        if status.isSettled, let hash = status.txHash { txWallets[hash] = nil }
    }

    private func ownsPoller(_ turn: UUID) -> Bool { currentTurn == turn }

    private func resetPoller(_ turn: UUID) {
        if ownsPoller(turn) { poller.reset(); republish() }
    }

    /// Fails the poller if this send still owns it; otherwise records the
    /// failure for its own wallet and leaves the current send's status alone.
    private func failed(_ turn: UUID, wallet: String, _ error: SendError) -> Result<String, SendError> {
        if ownsPoller(turn) {
            poller.markFailed()
            republish()
        } else {
            lateFailures[wallet] = error
        }
        return .failure(error)
    }

    /// Whether `wallet.json` is there and decodes. The validator below answers
    /// false for both an unreadable file and a moved wallet, and the user
    /// needs to be told which.
    nonisolated static func walletFileIsReadable(_ url: URL) -> Bool {
        guard let data = try? Data(contentsOf: url), case .loaded = WalletStore.decodeState(data) else { return false }
        return true
    }

    // Created outside actor isolation. Only immutable metadata location and a live,
    // read-only defaults handle cross into Kotlin; missing/replaced metadata rejects.
    nonisolated static func reviewValidator(walletURL: URL, networkReader: NetworkSelectionReader,
        review: ReviewedTransfer, isCurrent: @escaping @Sendable () -> Bool) -> @Sendable () -> KotlinBoolean {
        {
            // `wallet.json` is the multi-wallet list: the reviewed wallet must
            // still be the active one. A newer build's read-only list still
            // names its active record; anything unreadable is not current.
            guard let data = try? Data(contentsOf: walletURL),
                  case .loaded(let list, _) = WalletStore.decodeState(data) else {
                return KotlinBoolean(bool: false)
            }
            let record = list.active
            let network = networkReader.read()
            let address = network == "MAINNET" ? record.mainnetAddress : record.testnetAddress
            return KotlinBoolean(bool: isCurrent() && record.id == review.walletId &&
                network == review.network.name && address == review.fromAddress)
        }
    }

    /// Closes the signer, then lets go of the activity hold. Runs on a Kotlin
    /// thread, so it is non-isolated; the hold is released on the main actor.
    nonisolated private static func lastUse(signer: PrivateKeySigner, then release: @escaping @Sendable () -> Void) -> @Sendable () -> Void {
        {
            signer.close()
            release()
        }
    }

    /// Releases `token` on the main actor. Safe to call more than once and
    /// after the send's own exit: ``WalletActivityGuard/end(_:)`` ignores a
    /// token it no longer holds.
    nonisolated private static func releaseHook(_ activityGuard: WalletActivityGuard, token: WalletActivityGuard.Token) -> @Sendable () -> Void {
        {
            Task { @MainActor in activityGuard.end(token) }
        }
    }

    /// The broadcast: the pipeline's, except in a debug build where a test
    /// may have put its own in.
    private func broadcast(
        _ context: SendContext,
        _ review: ReviewedTransfer,
        _ signer: PrivateKeySigner,
        _ onSigned: @escaping @Sendable () -> Void,
        _ isCurrent: @escaping @Sendable () -> Bool
    ) async throws -> String {
        #if DEBUG
        if let broadcastOverride {
            return try await broadcastOverride(context, review, signer, onSigned)
        }
        #endif
        return try await pipeline.sendReviewed(ctx: context, review: review, signer: signer,
            isCurrent: Self.reviewValidator(walletURL: walletStore.fileURL, networkReader: preferences.selectedNetworkReader(), review: review, isCurrent: isCurrent),
            onSigned: onSigned)
    }

    nonisolated static func address(of record: WalletRecord, on network: NetworkType) -> String {
        network == NetworkType.mainnet ? record.mainnetAddress : record.testnetAddress
    }

    func retry(txHash: String, walletId: String) async -> Result<String, SendError> {
        // The row's own wallet, or nothing: a retry rebuilds its context from
        // the active record, so it is offered only while that record is the
        // row's. UX, not fund safety: the original bytes are signed already.
        guard let snap = walletStore.record(id: walletId), walletStore.load()?.id == walletId else {
            return .failure(.switchBack)
        }
        guard let hold = activityGuard.tryBegin(.send(walletId: walletId)) else {
            return .failure(.walletChanging)
        }
        defer { activityGuard.end(hold) }
        sendsInFlight += 1
        defer { sendsInFlight -= 1 }
        guard let context = makeContext(for: snap) else {
            return .failure(.notInitialized)
        }
        let turn = UUID()
        currentTurn = turn
        sendingWalletId = snap.id
        txWallets[txHash] = snap.id
        poller.markBroadcasting()
        republish()
        recordBalanceAtSend()
        do {
            let hash = try await pipeline.retryBroadcastOrThrow(ctx: context, txHash: txHash)
            txWallets[hash] = snap.id
            if ownsPoller(turn) { poller.start(txHash: hash); republish() }
            return .success(hash)
        } catch {
            return failed(turn, wallet: snap.id, Self.sendFailure(error))
        }
    }

    func dismissStatus() {
        poller.reset()
        republish()
    }

    /// Hides a status that belongs to another wallet. The poll keeps running:
    /// the transaction still has to reach a terminal state.
    func dismissStatusIfNot(_ activeId: String) {
        status = Self.visibleStatus(status, activeId: activeId)
    }

    /// `status` as the wallet `activeId` may see it: another wallet's status
    /// is blank.
    nonisolated static func visibleStatus(_ status: SendStatus, activeId: String?) -> SendStatus {
        guard let owner = status.walletId, owner != activeId else { return status }
        return SendStatus()
    }

    /// Release the poll and the scope the pipeline launches into.
    ///
    /// Nothing calls it today for the same reason `SyncService.shutdown()` is
    /// unused: iOS reclaims the process rather than unwinding it. It exists so
    /// that whatever owns a shutdown hook later has one call to make.
    func shutdown() {
        observation?.cancel()
        stopBalanceTicker(finalRead: false)
        poller.close()
        scope.close()
    }

    // MARK: - Internals

    /// Mirrors the Kotlin poller's flow onto this object's published status,
    /// and keeps ``balanceTicker`` running for exactly as long as there is a
    /// transaction being watched.
    private func observe() {
        let flow = poller.state
        observation = Task { @MainActor [weak self] in
            for await progress in flow {
                guard let self else { return }
                self.mirror(progress)
            }
        }
    }

    /// Publishes the poller's current progress now, in the same main-actor
    /// turn that changed it.
    ///
    /// The poller's flow is a StateFlow: it drops a value equal to the last
    /// one a collector saw, and a collector that is slow to wake sees only the
    /// newest value. Wallet A's send leaves the poller at "broadcasting"; the
    /// user switches to B, ``dismissStatusIfNot(_:)`` blanks `status`, and B's
    /// send goes "building" then "broadcasting" with only a key load between.
    /// If the collector has not run in between, the flow's value is equal to
    /// the one it already delivered for A, so B's status is never delivered
    /// and the screen shows idle while B's send is in flight. Reading the
    /// value here does not depend on the collector.
    private func republish() {
        mirror(poller.state.value)
    }

    private func mirror(_ progress: SendProgress) {
        var next = SendStatus(progress)
        next.walletId = next.txHash.flatMap { txWallets[$0] } ?? sendingWalletId
        status = Self.visibleStatus(next, activeId: walletStore.load()?.id)
        forgetIfSettled(next)
        if next.txHash != nil, !next.isSettled {
            startBalanceTicker()
        } else {
            stopBalanceTicker(finalRead: next.isSettled)
        }
    }

    private func startBalanceTicker() {
        guard balanceTicker == nil else { return }
        balanceTicker = Task { @MainActor [weak self] in
            while !Task.isCancelled {
                self?.sync.refreshBalance()
                try? await Task.sleep(for: .seconds(Self.balanceTickSeconds))
            }
        }
    }

    /// - Parameter finalRead: ask for one more balance after stopping, which
    ///   is what Android does when its poll loop ends. The block carrying the
    ///   change output is usually the one that just confirmed the send, so the
    ///   read right after the outcome is the one most likely to move it.
    private func stopBalanceTicker(finalRead: Bool) {
        balanceTicker?.cancel()
        balanceTicker = nil
        if finalRead { sync.refreshBalance() }
    }

    /// The poller's own cadence, so the two stay in step.
    private static let balanceTickSeconds = 3

    /// The wallet state one send is pinned to.
    ///
    /// Built per call rather than cached: the wallet and the network can
    /// change between two sends, and the whole point of `SendContext` is that
    /// one send never reads either of them live.
    private func makeContext() -> SendContext? {
        guard let record = walletStore.load() else { return nil }
        return makeContext(for: record)
    }

    /// The same, for a record the caller has already pinned.
    private func makeContext(for record: WalletRecord) -> SendContext? {
        let net = network
        let address = Self.address(of: record, on: net)
        guard let script = AddressUtils.shared.parseAddress(address: address) else { return nil }
        let flag = sync.syncingFlag
        return SendContext(
            network: net,
            walletId: record.id,
            activeScript: script,
            isSyncing: Self.syncingSupplier(flag),
            scope: scope.scope
        )
    }

    // MARK: - Callbacks the shared core invokes from a Kotlin thread

    // Both of these read nothing but a lock-guarded `SharedValueBox`, so they
    // are safe on any thread. What is NOT safe is writing them as closure
    // literals inside this type: `SendService` is `@MainActor`, the Kotlin
    // parameter they satisfy is a plain Objective-C block rather than a
    // `@Sendable` function type, and a closure formed in an isolated context
    // therefore inherits that isolation. Swift then checks the isolation when
    // the closure runs.
    //
    // `SendPipeline.sendTransaction` calls `isSyncing` from
    // `Dispatchers.Default` five seconds after the broadcast (#332's guard
    // against re-registering a still-catching-up wallet). With the isolation
    // inherited, that check fails on a background queue and traps the WHOLE
    // PROCESS: `EXC_BREAKPOINT` in `_dispatch_assert_queue_fail`, reached via
    // `swift_task_checkIsolatedSwift`. It is not a Kotlin exception, so the
    // pipeline's own `try`/`catch` around that block cannot see it, and it
    // leaves no Swift error behind: the app simply vanishes five seconds after
    // a send, with the transaction already broadcast and the status sheet
    // still on screen. Verified on an iPhone 14 Pro, iOS 26.5.2.
    //
    // The `@Sendable` return type is what strips the isolation (see below),
    // and the `SharedValueBox` lock is what makes that correct rather than
    // merely quiet.

    // Both are `internal` rather than `private` so
    // `SendServiceIsolationTests` can call them off the main actor, which is
    // the only way to prove the isolation is gone. The same reason
    // `decodePrivateKey` below is.

    // `@Sendable` on the return type is the half that carries the meaning: a
    // `@Sendable` closure is non-isolated by definition, which is precisely
    // what the inherited `@MainActor` was. It still satisfies the Kotlin
    // block parameter, because `@Sendable` is a subtype of the plain function
    // type. `SyncService.nodeReadySnapshot()` is written the same way, for the
    // same reason.

    nonisolated static func syncingSupplier(_ flag: SyncingFlag) -> @Sendable () -> KotlinBoolean {
        { KotlinBoolean(bool: flag.get()) }
    }

    nonisolated static func balanceChangedSupplier(
        latest: BalanceBox,
        baseline: BalanceBox
    ) -> @Sendable () -> KotlinBoolean {
        {
            let current = latest.get()
            // The baseline was set from a cached reading, and this is the
            // first live one since: adopt it as the new baseline instead of
            // comparing against it, so the cache-to-live transition itself
            // never counts as the balance moving. The compare and the adopt
            // happen under one lock so a concurrent `send()` or `retry()`
            // resetting the baseline cannot interleave. No actor hop.
            let changed: Bool = baseline.update { start in
                if start.isCached, !current.isCached {
                    start = current
                    return false
                }
                return current.shannons != start.shannons
            }
            return KotlinBoolean(bool: changed)
        }
    }

    /// The prompt above the app's own gate.
    static var authReason: String { SendCopy.authReason }

    /// The prompt the Secure Enclave shows when it unwraps the wallet key.
    static var keyReason: String { SendCopy.keyReason }

    /// Copies `bytes` into a `KotlinByteArray` and zeroes the Swift buffer.
    ///
    /// The zeroing only reaches the real bytes when `bytes` is uniquely
    /// referenced: `Array.withUnsafeMutableBytes` triggers copy-on-write
    /// otherwise, so `memset_s` would scrub a fresh copy while the key lived
    /// on wherever the other reference was. That is a caller's obligation, not
    /// something this function can check, which is why the one call site drops
    /// its other reference immediately before calling in. `internal` so
    /// `SendServiceKeyHandlingTests` can exercise both halves without a
    /// Keychain, and `nonisolated` because it touches nothing on this object,
    /// the same reason `WalletCreator`'s derivation helpers are.
    nonisolated static func moveKeyBytes(_ bytes: inout [UInt8]) -> KotlinByteArray {
        let copied = KotlinByteArray.from(bytes)
        bytes.wipe()
        return copied
    }

    /// A failed key read in `send`, reported and mapped.
    ///
    /// A failure that proves the keys unusable has already retired the
    /// envelope inside the key store, so the root is told at once (the same
    /// way `BackupViewModel` tells it) and routes to the restore, instead of
    /// the user meeting it only at the next reroute. Everything else is only
    /// mapped: an auth failure or a Keychain hiccup is worth another try.
    ///
    /// Static, like ``moveKeyBytes(_:)``, so it can be tested without the
    /// Keychain and the live pipeline `send` needs.
    static func keyLoadFailure(_ error: Error, onKeysUnusable: @MainActor () -> Void) -> SendError {
        if let keyError = error as? WalletKeyStoreError, keyError.provesKeysUnusable {
            onKeysUnusable()
        }
        return keyFailure(error)
    }

    /// A key-store failure, in words that say what the user can do.
    private static func keyFailure(_ error: Error) -> SendError {
        let detail = String(describing: error)
        switch error {
        case WalletKeyStoreError.authenticationFailed:
            return SendError(message: SendCopy.authenticationFailed, detail: detail)
        case WalletKeyStoreError.notFound:
            return SendError(message: SendCopy.keysUnreadable, detail: detail)
        case WalletKeyStoreError.keyInvalidated:
            return SendError(
                message: SendCopy.keysInvalidated,
                detail: detail
            )
        default:
            return SendError(message: SendCopy.keysUnreadable, detail: detail)
        }
    }

    /// A pipeline failure, through the shared mapping so both platforms say
    /// the same thing about the same rejection.
    private static func sendFailure(_ error: Error) -> SendError {
        let raw = (error as NSError).kotlinMessage ?? error.localizedDescription
        return SendError(message: SendErrorCopy.message(forRaw: raw), detail: raw)
    }
}

extension NSError {
    /// The Kotlin exception message behind a bridged `NSError`.
    ///
    /// Kotlin/Native wraps a thrown `Throwable` in an `NSError` whose
    /// `KotlinException` user-info value is the original. `localizedDescription`
    /// on one of these reads "The operation couldn't be completed", which is
    /// exactly the string the shared error mapping cannot do anything with.
    var kotlinMessage: String? {
        guard let throwable = userInfo["KotlinException"] as? KotlinThrowable else { return nil }
        return throwable.message
    }
}
