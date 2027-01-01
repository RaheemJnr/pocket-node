import Foundation
@preconcurrency import PocketNodeCore
import UIKit

/// A failed DAO operation, tagged with the wallet it was for so a switch to
/// another wallet never shows it.
struct DaoAlert: Identifiable, Equatable, Error, Sendable {
    let id = UUID()
    let walletId: String
    let message: String
    let detail: String?
    /// Set when the sentence names an amount; it is then worded at draw time.
    var source: DaoRefusalSource? = nil

    /// The sentence in `locale`: worded from ``source`` when there is one,
    /// otherwise ``message``.
    func message(in locale: AmountLocale) -> String {
        source?.message(in: locale) ?? message
    }
}

/// A DAO refusal that names an amount, kept as its raw text and operation so a
/// screen words it in the symbols of the moment it is drawn, not the moment it
/// failed (see ``DaoCopy/amountSource(for:op:)``).
struct DaoRefusalSource: Equatable, Sendable {
    let raw: String
    let op: DaoCopy.Operation

    func message(in locale: AmountLocale) -> String {
        DaoCopy.message(for: raw, op: op, locale: locale)
    }
}

/// What one Deposit, Withdraw or Unlock came to.
enum DaoOpResult: Equatable, Sendable {
    /// Broadcast; the transaction hash.
    case sent(String)
    /// The user dismissed a prompt. Silent.
    case cancelled
    /// Refused before anything was signed; shown inline. `source` is set when
    /// the sentence names an amount, so the screen can word it again on a
    /// locale change.
    case refused(String, source: DaoRefusalSource? = nil)
    /// Failed; also published as ``DaoService/alert``.
    case failed(DaoAlert)
}

/// Why ``DaoServicing/load()`` could not read the light client.
enum DaoLoadError: Error, Equatable {
    case notReady(String)
}

/// What ``DaoService`` reads from the sync layer. `SyncService` conforms as is.
@MainActor
protocol DaoSyncState: AnyObject {
    var activeWalletId: String? { get }
    var mode: SyncMode? { get }
    var isRegistered: Bool { get }
    var balance: BalanceStatus { get }
    func refreshBalance()
}

extension SyncService: DaoSyncState {}

/// Keeps an operation alive for a few seconds after the app is backgrounded,
/// so a broadcast that has started is not frozen halfway.
@MainActor
protocol BackgroundTaskRunning {
    func begin(_ name: String) -> Int
    func end(_ token: Int)
}

struct UIKitBackgroundTasks: BackgroundTaskRunning {
    func begin(_ name: String) -> Int {
        UIApplication.shared.beginBackgroundTask(withName: name, expirationHandler: nil).rawValue
    }

    func end(_ token: Int) {
        UIApplication.shared.endBackgroundTask(UIBackgroundTaskIdentifier(rawValue: token))
    }
}

/// What the DAO screen needs from the DAO layer.
@MainActor
protocol DaoServicing: AnyObject {
    var claims: DaoClaims { get }
    /// An operation is being prepared. A wallet switch must wait for it.
    var isBusy: Bool { get }
    var alert: DaoAlert? { get }
    func dismissAlert()
    var activeWalletId: String? { get }
    var network: NetworkType { get }
    var availableShannons: Int64 { get }
    /// True while `availableShannons` is the last known figure from the cache
    /// and not yet a live reading.
    var availableIsCached: Bool { get }
    /// The balance is a live reading, not the cached one shown at launch.
    var balanceIsLive: Bool { get }
    var syncModeChosen: Bool { get }
    var isRegistered: Bool { get }
    /// The deposit sheet's amount. Here rather than on the screen so it
    /// survives a lock, which tears the screen down.
    var depositDraft: String { get set }
    /// The number symbols ``depositDraft`` was typed or written in, so a
    /// screen opened after a change of locale can re-render it. Nil for a
    /// draft written without one.
    var depositDraftLocale: AmountLocale? { get set }
    func load() async throws -> DaoScreenData
    func loadLocal() async -> [DaoPosition]
    /// This wallet's saved positions, display only, while the network check is
    /// still running. Never a basis for an action.
    func loadSaved() async -> [DaoPosition]
    func reconcileClaims(with data: DaoScreenData) async
    /// Deposit `amount`, keeping at least `keepBack` (plus the fee) in the
    /// wallet, re-checked against the live balance after the prompt.
    func deposit(amount: Int64, keepBack: Int64, from screen: DaoScreenContext) async -> DaoOpResult
    func withdraw(_ position: DaoPosition, from screen: DaoScreenContext) async -> DaoOpResult
    func unlock(_ position: DaoPosition, from screen: DaoScreenContext) async -> DaoOpResult
    func rescan() async -> Result<Int64, DaoAlert>
    func estimateFee(inputs: Int, outputs: Int) -> Int64
    /// The fee the deposit's planned transaction pays, or nil when it cannot
    /// be planned now. Takes no claim and asks for nothing.
    func quoteDepositFee(amount: Int64) async -> Int64?
}

/// The DAO operations on iOS: the claim that makes them one at a time, the
/// app gate and the Secure Enclave step-up in front of them, and the key
/// handling behind them.
///
/// Owned by `AppContainer` rather than by the screen: a lock swaps the wallet
/// stack for the lock screen and tears the screen's view model down, and an
/// operation the user already confirmed must finish regardless. Every
/// operation therefore runs in a task of this object's own, which nothing the
/// view does can cancel.
///
/// ## The order, and why it is that order
///
/// 1. Synchronously, before any suspension: refuse if any DAO operation is
///    being prepared, if there is no wallet, if the wallet is not the active
///    one, or (withdraw, unlock) if the row may not be acted on. Then claim.
/// 2. The prompt-free checks: the deposit dry run of the builder's cell
///    selection, the unlock preflight, and the conflict check against the
///    markers, retired rows and broadcast reservations. A check that cannot
///    answer refuses.
/// 3. The app's own gate, then the Secure Enclave unwrap. The key is decoded
///    at once and the bundle is never held across another suspension.
/// 4. The key moves into a `KotlinByteArray` zeroed in a `defer` registered
///    before anything else can suspend.
/// 5. The wallet is checked again after the prompts, and for withdraw and
///    unlock the conflict check runs again: the prompt can take as long as
///    the user likes.
/// 6. The shared feed signs and broadcasts under its own lock.
///
/// Only the key store ever retires key material, and only on proof; nothing
/// here deletes anything.
@MainActor
@Observable
final class DaoService: DaoServicing {

    private(set) var claims = DaoClaims()
    private(set) var alert: DaoAlert?
    var depositDraft = ""
    var depositDraftLocale: AmountLocale?

    var isBusy: Bool { claims.inFlight != nil }

    @ObservationIgnored private let feed: any DaoFeeding
    @ObservationIgnored private let keys: any WalletKeyLoading
    @ObservationIgnored private let auth: any AuthGating
    @ObservationIgnored private let wallet: @MainActor () -> DaoWalletSnapshot?
    @ObservationIgnored private let networkSupplier: @MainActor () -> NetworkType
    @ObservationIgnored private let sync: any DaoSyncState
    @ObservationIgnored private let background: any BackgroundTaskRunning
    @ObservationIgnored private let now: @MainActor () -> Date
    @ObservationIgnored private let activityGuard: WalletActivityGuard

    /// The activity hold each in-flight claim took, by claim token. Released
    /// in ``finish(_:)``, which every path out of an operation reaches.
    @ObservationIgnored private var holds: [UUID: WalletActivityGuard.Token] = [:]

    /// Told when the key read proves the keys unusable, the same hook
    /// `SendService` takes. Assigned after construction for the same reason.
    @ObservationIgnored var onKeysUnusable: @MainActor () -> Void = {}

    /// The symbols a failure that names an amount (an insufficient balance, a
    /// withdraw's fee shortfall) is written in. The container points it at the
    /// app's ``AmountLocaleStore``; assigned after construction like
    /// ``onKeysUnusable``.
    @ObservationIgnored var messageLocale: @MainActor () -> AmountLocale = { AmountLocale.companion.FALLBACK }

    /// Where refusals and failures are noted for a bug report. Assigned after
    /// construction like ``onKeysUnusable``.
    @ObservationIgnored var journal: ErrorJournal?

    /// Test seam: handed the key array the moment it exists, so a test can
    /// check it is zero on every way out, including the refusals after the
    /// prompt where the feed never sees it. Nil in the app.
    @ObservationIgnored var onKeyIssued: (@MainActor (KotlinByteArray) -> Void)?

    /// How long the deposit dry run may take before it is refused. A test
    /// shortens it.
    @ObservationIgnored var depositPreflightTimeout: Duration = .seconds(15)

    init(
        feed: any DaoFeeding,
        keys: any WalletKeyLoading,
        auth: any AuthGating,
        wallet: @escaping @MainActor () -> DaoWalletSnapshot?,
        network: @escaping @MainActor () -> NetworkType,
        sync: any DaoSyncState,
        background: any BackgroundTaskRunning = UIKitBackgroundTasks(),
        now: @escaping @MainActor () -> Date = { Date() },
        activityGuard: WalletActivityGuard = WalletActivityGuard()
    ) {
        self.feed = feed
        self.keys = keys
        self.auth = auth
        self.wallet = wallet
        self.networkSupplier = network
        self.sync = sync
        self.background = background
        self.now = now
        self.activityGuard = activityGuard
    }

    /// The shared feed behind this service, when it is the real one. Read by
    /// the wiring test only.
    var kotlinFeed: KotlinDaoFeed? { feed as? KotlinDaoFeed }

    // MARK: - State the screen reads

    var activeWalletId: String? { sync.activeWalletId }
    var network: NetworkType { networkSupplier() }
    /// The balance only for the wallet this service would act on: right after
    /// a wallet change the sync layer still holds the previous one's.
    private var syncHoldsActiveWallet: Bool { sync.activeWalletId == wallet()?.walletId }
    var availableShannons: Int64 { syncHoldsActiveWallet ? sync.balance.shannons : 0 }
    var availableIsCached: Bool { syncHoldsActiveWallet && sync.balance.hasValue && sync.balance.isCached }
    var balanceIsLive: Bool { syncHoldsActiveWallet && sync.balance.hasValue && !sync.balance.isCached }
    var syncModeChosen: Bool { syncHoldsActiveWallet && sync.mode != nil }
    var isRegistered: Bool { syncHoldsActiveWallet && sync.isRegistered }

    func dismissAlert() { alert = nil }

    /// Forgets the typed deposit amount. A wallet change calls it: the number
    /// was typed for the wallet that was active.
    func clearDraft() {
        depositDraft = ""
    }

    /// Drops every held claim for `walletId`, and the alert if it is that
    /// wallet's. For a wallet that is gone; a claim tagged for a wallet that
    /// is only inactive is kept, so switching back still finds it.
    func clearClaims(forWallet walletId: String) {
        claims.held = claims.held.filter { $0.value.walletId != walletId }
        if alert?.walletId == walletId { alert = nil }
    }

    func estimateFee(inputs: Int, outputs: Int) -> Int64 {
        feed.estimateFee(inputs: inputs, outputs: outputs)
    }

    // MARK: - Reads

    func load() async throws -> DaoScreenData {
        guard let w = wallet() else { throw DaoLoadError.notReady(DaoCopy.noActiveWallet) }
        guard sync.isRegistered else { throw DaoLoadError.notReady(DaoCopy.waitingForLightClient) }
        return try await feed.snapshot(w)
    }

    func loadLocal() async -> [DaoPosition] {
        guard let w = wallet() else { return [] }
        do {
            return try await feed.localPositions(w)
        } catch {
            return []
        }
    }

    func loadSaved() async -> [DaoPosition] {
        guard let w = wallet() else { return [] }
        do {
            return try await feed.savedPositions(w)
        } catch {
            return []
        }
    }

    /// Settle every held claim of the active wallet against a fresh read.
    func reconcileClaims(with data: DaoScreenData) async {
        guard let walletId = sync.activeWalletId else { return }
        let held = claims.held.filter { $0.value.walletId == walletId }
        for (heldKey, claim) in held {
            guard let key = claim.key else {
                release(heldKey: heldKey, token: claim.token)
                continue
            }
            let position = data.positions.first { $0.outPoint.key == key }
            let guardPresent = position.map { $0.status == .withdrawing || $0.status == .unlocking } ?? false
                || data.reservedKeys.contains(key)
            var status: String?
            if let hash = claim.txHash {
                status = (try? await feed.txStatus(hash)) ?? nil
            }
            let ageMs = Int64(now().timeIntervalSince(claim.startedAt) * 1000)
            let fate = DaoClaimRulesKt.daoClaimFate(
                txStatus: status,
                persistedGuardPresent: guardPresent,
                listCleared: DaoActionRules.listCleared(claim, positions: data.positions),
                ageMs: ageMs
            )
            // Compared against HOLD: `ClaimFate.release` collides with
            // NSObject's `release` in Swift.
            if fate != ClaimFate.hold {
                release(heldKey: heldKey, token: claim.token)
            }
        }
    }

    private func release(heldKey: String, token: UUID) {
        if claims.held[heldKey]?.token == token { claims.held[heldKey] = nil }
    }

    // MARK: - Operations

    func deposit(amount: Int64, keepBack: Int64, from screen: DaoScreenContext) async -> DaoOpResult {
        await perform(kind: .deposit(amount), position: nil, screen: screen, keepBack: keepBack)
    }

    func withdraw(_ position: DaoPosition, from screen: DaoScreenContext) async -> DaoOpResult {
        await perform(kind: .withdraw, position: position, screen: screen, keepBack: 0)
    }

    func unlock(_ position: DaoPosition, from screen: DaoScreenContext) async -> DaoOpResult {
        await perform(kind: .unlock, position: position, screen: screen, keepBack: 0)
    }

    /// A refusal: `reason` (the raw, untranslated one, for a bug report) goes
    /// to the journal, `message` to the screen.
    private func refused(_ reason: String, _ message: String, source: DaoRefusalSource? = nil) -> DaoOpResult {
        journal?.record(tag: "dao", message: reason)
        return .refused(message, source: source)
    }

    /// Whether a deposit of `amount` still keeps `keepBack` plus its fee in
    /// the wallet, against a live balance only: a cached one may be stale.
    private func keepsReserve(_ amount: Int64, keepBack: Int64) -> Bool {
        let balance = sync.balance
        guard balance.hasValue, !balance.isCached else { return false }
        return amount <= balance.shannons - keepBack - feed.estimateFee(inputs: 1, outputs: 2)
    }

    func rescan() async -> Result<Int64, DaoAlert> {
        guard let w = wallet() else {
            // i18n-allow: a raw reason for the error journal, not shown on screen
            journal?.record(tag: "dao", message: "rescan: no active wallet")
            return .failure(DaoAlert(walletId: "", message: DaoCopy.noActiveWallet, detail: nil))
        }
        let feed = self.feed
        // Its own task, like the operations: a screen torn down mid-call must
        // not cancel a registration that is already on its way.
        let journal = self.journal
        return await Task { @MainActor in
            do {
                return .success(try await feed.rescan(w))
            } catch {
                journal?.record(tag: "dao", message: Self.raw(error))
                // The gateway's reason is developer text; the screen says
                // what to do, and the raw reason stays in the detail.
                return .failure(DaoAlert(walletId: w.walletId, message: DaoCopy.deepRescanFailed, detail: Self.raw(error)))
            }
        }.value
    }

    /// Step 1 runs here, synchronously; everything after it runs in a task
    /// this object owns.
    private func perform(
        kind: DaoClaim.Kind,
        position: DaoPosition?,
        screen: DaoScreenContext,
        keepBack: Int64
    ) async -> DaoOpResult {
        if claims.inFlight != nil { return refused("another DAO operation is being prepared", DaoCopy.busy) }
        guard let w = wallet() else { return refused("no active wallet", DaoCopy.noActiveWallet) }
        guard w.walletId == sync.activeWalletId, w.walletId == screen.walletId else {
            return refused("the screen's wallet is not the active one", DaoCopy.walletChanged)
        }
        guard screen.phase == .live else { return refused("the DAO list is not live", DaoCopy.notLive) }
        if let position {
            let allowed = DaoActionRules.canAct(
                position,
                claims: claims,
                activeWalletId: w.walletId,
                reserved: screen.reserved,
                phase: screen.phase
            )
            let expected: DaoPositionStatus = kind == .unlock ? .unlockable : .deposited
            guard allowed, position.status == expected else {
                return refused("the row may not be acted on", DaoCopy.staleRow)
            }
        }
        if case .deposit(let amount) = kind, !keepsReserve(amount, keepBack: keepBack) {
            return refused("the deposit would not keep the reserve", DaoCopy.keepReserve)
        }
        // The activity hold, taken with the claim and released with it. A
        // wallet change in progress refuses the operation outright.
        guard let hold = activityGuard.tryBegin(.dao(walletId: w.walletId)) else {
            return refused("a wallet change is in progress", DaoCopy.walletChanging)
        }
        let claim = DaoClaim(
            token: UUID(),
            walletId: w.walletId,
            kind: kind,
            key: position?.outPoint.key,
            txHash: nil,
            startedAt: now()
        )
        holds[claim.token] = hold
        claims.inFlight = claim
        return await Task { @MainActor in
            await self.run(claim, wallet: w, position: position, keepBack: keepBack)
        }.value
    }

    private func run(
        _ claim: DaoClaim,
        wallet w: DaoWalletSnapshot,
        position: DaoPosition?,
        keepBack: Int64
    ) async -> DaoOpResult {
        let op = Self.operation(claim.kind)
        let outPoint = position?.outPoint

        // Step 2: everything that can refuse without a prompt.
        if case .deposit(let amount) = claim.kind {
            // A dry run of the builder's own cell selection: an amount whose
            // change would fall below one cell is refused here, not after
            // Face ID. A dry run that fails or does not answer in time
            // refuses too, and releases the claim so nothing stays blocked.
            if case .refused(let message, let source, let reason) = await timedDepositPreflight(w, amount: amount) {
                finish(claim)
                return refused(reason, message, source: source)
            }
        }
        if let outPoint {
            if claim.kind == .unlock {
                do {
                    try await feed.unlockPreflight(w, outPoint)
                } catch {
                    finish(claim)
                    let raw = Self.raw(error)
                    return refused(
                        raw,
                        DaoCopy.message(for: raw, op: op, locale: messageLocale()),
                        source: DaoCopy.amountSource(for: raw, op: op)
                    )
                }
            }
            if let conflict = await conflictRefusal(w, outPoint) {
                finish(claim)
                return refused(conflict.reason, conflict.message)
            }
        }

        // Step 3: the app gate, then the key.
        let authContext: EvaluatedAuthContext?
        switch await auth.requireKeyAuthGrant(reason: Self.authReason(op), keyID: w.keyID) {
        case let .granted(evaluated):
            authContext = evaluated
        case .declined:
            finish(claim)
            return .cancelled
        case .interrupted:
            finish(claim)
            // i18n-allow: a raw reason for the error journal, not shown on screen
            return fail(claim, message: AuthCopy.interrupted, detail: nil, reason: "authentication interrupted")
        case .failed:
            finish(claim)
            // i18n-allow: a raw reason for the error journal, not shown on screen
            return fail(claim, message: AuthCopy.verificationFailed, detail: nil, reason: "authentication failed")
        }
        defer { authContext?.invalidate() }
        var decoded: [UInt8]?
        do {
            let bundle = try await keys.load(for: w.keyID, reason: SendService.keyReason, authContext: authContext)
            decoded = WalletCreator.decodePrivateKey(bundle.privateKeyHex)
        } catch WalletKeyStoreError.authenticationInterrupted {
            finish(claim)
            // i18n-allow: a raw reason for the error journal, not shown on screen
            return fail(claim, message: AuthCopy.interrupted, detail: nil, reason: "key authentication interrupted")
        } catch WalletKeyStoreError.authenticationCancelled {
            // The user's own Cancel on the Secure Enclave sheet: quiet.
            finish(claim)
            return .cancelled
        } catch {
            finish(claim)
            let failure = SendService.keyLoadFailure(error, onKeysUnusable: onKeysUnusable)
            return fail(claim, message: failure.message, detail: failure.detail)
        }
        guard var keyBytes = decoded else {
            finish(claim)
            // i18n-allow: the technical detail line under a localized message
            return fail(claim, message: DaoCopy.keysUnreadable, detail: "stored key material is not a 32-byte secp256k1 scalar")
        }
        // Step 4. `decoded` is dropped first so the wipe in `moveKeyBytes`
        // reaches the only copy (see `SendService.send`).
        decoded = nil
        let key = SendService.moveKeyBytes(&keyBytes)
        defer { key.zeroOut() }
        onKeyIssued?(key)

        // Step 5: the prompts can take as long as the user likes.
        let current = wallet()
        guard current?.walletId == w.walletId,
              sync.activeWalletId == w.walletId,
              current?.network == w.network
        else {
            finish(claim)
            return refused("the wallet changed during authentication", DaoCopy.walletChanged)
        }
        if let outPoint, let conflict = await conflictRefusal(w, outPoint) {
            finish(claim)
            return refused(conflict.reason, conflict.message)
        }
        // The balance can have moved while the prompt was up.
        if case .deposit(let amount) = claim.kind, !keepsReserve(amount, keepBack: keepBack) {
            finish(claim)
            return refused("the balance no longer keeps the reserve", DaoCopy.keepReserve)
        }

        // Step 6. Every prompt is answered, the key is loaded and the snapshot
        // is pinned, so the activity hold goes now, as a payment's does at
        // signing (the feed has no signing callback of its own): a broadcast
        // that hangs must not hold wallet changes off. The in-flight claim
        // still refuses a second DAO operation until `finish`.
        releaseHold(claim)
        let token = background.begin("dao")
        defer { background.end(token) }
        do {
            let hash: String
            switch claim.kind {
            case .deposit(let amount):
                hash = try await feed.deposit(w, amount: amount, key: key)
            case .withdraw:
                hash = try await feed.withdraw(w, outPoint!, key: key)
            case .unlock:
                hash = try await feed.unlock(w, outPoint!, key: key)
            }
            finish(claim)
            if let claimKey = claim.key {
                var held = claim
                held.txHash = hash
                claims.held[DaoClaims.heldKey(walletId: w.walletId, key: claimKey)] = held
            }
            // The hold went before the broadcast, so a wallet change can have
            // landed meanwhile. The typed amount and the balance on screen
            // then belong to the other wallet: only the wallet that sent
            // clears its own draft and refreshes its own balance.
            if sync.activeWalletId == w.walletId {
                if claim.key == nil { depositDraft = "" }
                sync.refreshBalance()
            }
            return .sent(hash)
        } catch {
            finish(claim)
            let raw = Self.raw(error)
            return fail(
                claim,
                message: DaoCopy.message(for: raw, op: op, locale: messageLocale()),
                detail: raw,
                source: DaoCopy.amountSource(for: raw, op: op)
            )
        }
    }

    /// What the deposit dry run came to.
    enum PreflightAnswer: Equatable, Sendable {
        /// The builder would take it; the fee its plan pays.
        case planned(fee: Int64)
        case refused(String, source: DaoRefusalSource? = nil, reason: String)
    }

    /// The fee the deposit's plan pays right now, for the review sheet, or
    /// nil when the dry run refuses or does not answer. Takes no claim.
    func quoteDepositFee(amount: Int64) async -> Int64? {
        guard let w = wallet(), w.walletId == sync.activeWalletId else { return nil }
        if case .planned(let fee) = await timedDepositPreflight(w, amount: amount) { return fee }
        return nil
    }

    /// The deposit dry run, bounded by ``depositPreflightTimeout``.
    ///
    /// The feed call runs in a task of its own and is only cancelled when the
    /// time is up: a bridge read that ignores cancellation must not hold the
    /// caller, and with it the claim, past the timeout.
    private func timedDepositPreflight(_ w: DaoWalletSnapshot, amount: Int64) async -> PreflightAnswer {
        let feed = self.feed
        let timeout = depositPreflightTimeout
        let locale = messageLocale()
        let (answers, continuation) = AsyncStream<PreflightAnswer>.makeStream()
        let work = Task { @MainActor in
            do {
                let fee = try await feed.depositPreflight(w, amount: amount)
                continuation.yield(.planned(fee: fee))
            } catch {
                let raw = Self.raw(error)
                let isDust = classifySendError(raw: raw).key == SendErrorKey.dustChange
                continuation.yield(.refused(
                    DaoCopy.depositPreflightMessage(for: raw, locale: locale),
                    source: isDust ? nil : DaoCopy.amountSource(for: raw, op: .deposit),
                    reason: raw
                ))
            }
            continuation.finish()
        }
        let timer = Task { @MainActor in
            try? await Task.sleep(for: timeout)
            guard !Task.isCancelled else { return }
            // i18n-allow: a raw reason for the error journal, not shown on screen
            continuation.yield(.refused(DaoCopy.lightClientNoAnswer, reason: "deposit dry run timed out"))
            continuation.finish()
        }
        // i18n-allow: a raw reason for the error journal, not shown on screen
        var answer = PreflightAnswer.refused(DaoCopy.lightClientNoAnswer, reason: "deposit dry run gave no answer")
        for await first in answers {
            answer = first
            break
        }
        timer.cancel()
        work.cancel()
        return answer
    }

    /// The conflict check's refusal, or nil. A check that cannot answer
    /// refuses: nothing is signed on a guess.
    private func conflictRefusal(
        _ w: DaoWalletSnapshot, _ outPoint: DaoOutPoint
    ) async -> (reason: String, message: String)? {
        do {
            return try await feed.conflict(w, outPoint).map { ($0, DaoCopy.gatewayRefusal($0) ?? $0) }
        } catch {
            return (Self.raw(error), DaoCopy.conflictCheckFailed)
        }
    }

    /// Release this operation's claim, and only this one.
    private func finish(_ claim: DaoClaim) {
        if claims.inFlight?.token == claim.token { claims.inFlight = nil }
        releaseHold(claim)
    }

    /// Lets go of this operation's activity hold. Idempotent.
    private func releaseHold(_ claim: DaoClaim) {
        if let hold = holds.removeValue(forKey: claim.token) { activityGuard.end(hold) }
    }

    private func fail(
        _ claim: DaoClaim, message: String, detail: String?, reason: String? = nil, source: DaoRefusalSource? = nil
    ) -> DaoOpResult {
        journal?.record(tag: "dao", message: reason ?? detail ?? message)
        let alert = DaoAlert(walletId: claim.walletId, message: message, detail: detail, source: source)
        self.alert = alert
        return .failed(alert)
    }

    private static func operation(_ kind: DaoClaim.Kind) -> DaoCopy.Operation {
        switch kind {
        case .deposit: return .deposit
        case .withdraw: return .withdraw
        case .unlock: return .unlock
        }
    }

    private static func authReason(_ op: DaoCopy.Operation) -> String {
        switch op {
        case .deposit: return DaoCopy.depositAuthReason
        case .withdraw: return DaoCopy.withdrawAuthReason
        case .unlock: return DaoCopy.unlockAuthReason
        }
    }

    /// The Kotlin exception message behind a bridged error.
    private static func raw(_ error: Error) -> String {
        (error as NSError).kotlinMessage ?? error.localizedDescription
    }
}
