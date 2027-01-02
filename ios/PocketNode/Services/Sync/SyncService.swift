import Foundation
import os
@preconcurrency import PocketNodeCore

/// The sync numbers the UI draws, as a Swift value.
///
/// A mirror of the Kotlin `SyncProgress` rather than a reference to it: the
/// Kotlin object is not `Sendable` and SwiftUI wants something it can compare.
/// `justReachedTip` is the edge the Android home screen animates on; nothing
/// draws it yet, and it is carried so the next screen does not have to widen
/// this type.
struct SyncStatus: Equatable {
    var isSyncing: Bool = false
    var syncedToBlock: Int64 = 0
    var tipBlockNumber: Int64 = 0
    var percentage: Double = 0
    /// The shared core's English estimate, for logs. Home words it from
    /// ``etaSeconds`` through ``HomeCopy/eta(_:)``.
    var etaDisplay: String = ""
    /// Seconds left, nil while the rate is still being measured.
    var etaSeconds: Int64?
    var justReachedTip: Bool = false

    init(
        isSyncing: Bool = false,
        syncedToBlock: Int64 = 0,
        tipBlockNumber: Int64 = 0,
        percentage: Double = 0,
        etaDisplay: String = "",
        etaSeconds: Int64? = nil,
        justReachedTip: Bool = false
    ) {
        self.isSyncing = isSyncing
        self.syncedToBlock = syncedToBlock
        self.tipBlockNumber = tipBlockNumber
        self.percentage = percentage
        self.etaDisplay = etaDisplay
        self.etaSeconds = etaSeconds
        self.justReachedTip = justReachedTip
    }

    init(_ progress: SyncProgress) {
        self.init(
            isSyncing: progress.isSyncing,
            syncedToBlock: progress.syncedToBlock,
            tipBlockNumber: progress.tipBlockNumber,
            percentage: progress.percentage,
            etaDisplay: progress.etaDisplay,
            etaSeconds: progress.etaSeconds?.int64Value,
            justReachedTip: progress.justReachedTip
        )
    }

    /// 0 to 1, for `ProgressView(value:)`. The Kotlin side reports 0 to 100.
    var fraction: Double { min(max(percentage / 100, 0), 1) }
}

/// The wallet's spendable balance, as the UI draws it.
///
/// `shannons` rather than a `Double` of CKB all the way to the text: 21 billion
/// CKB is 2.1e18 shannons, far past where a `Double` stops representing a
/// shannon exactly, and a balance that is off by a shannon is a balance a user
/// cannot reconcile. The string comes from the shared `formatCkbBalance`, floored to the hundredth first so it never reads higher than the wallet holds.
///
/// `isCached` marks the value the balance cache answered with before the cell
/// walk finished. It is a real balance, only possibly a few blocks old, so the
/// screen shows it rather than a spinner and says where it came from.
struct BalanceStatus: Equatable {
    var shannons: Int64 = 0
    var isCached: Bool = false

    /// False until the first read of any kind lands, which is what lets Home
    /// tell "nothing yet" from "zero".
    var hasValue: Bool = false

    /// The block this number is complete to, which the sync position can be
    /// ahead of. Nil when the read did not name one.
    var asOfBlock: Int64?

    static func block(of response: BalanceResponse) -> Int64? {
        Hex.parse(response.asOfBlock).flatMap { $0 > 0 ? Int64($0) : nil }
    }

    /// `"12,345.60"` in en_US, `"12.345,60"` in es_ES: formatted by the shared
    /// core in `locale`. No `CKB` suffix: the view decides how the unit is set.
    func formatted(_ locale: AmountLocale) -> String {
        formatCkbBalanceNeverUp(shannons: shannons, locale: locale)
    }
}

/// What a Home view model needs from the sync layer.
///
/// `SyncService` owns Kotlin objects and a live database, so a test that only
/// wants to check which card is on screen goes through this instead. The same
/// reason `WalletRecordStoring` exists for the backup flow.
@MainActor
protocol SyncStatusProviding: AnyObject {
    var recovery: RecoveryPresentation? { get }
    /// One-time notice that the light client set its unreadable store aside.
    var storeResetNotice: String? { get }
    var status: SyncStatus { get }
    var mode: SyncMode? { get }
    var isRegistered: Bool { get }
    var lastError: String? { get }

    /// The wallet this state belongs to, nil before the first activation.
    var activeWalletId: String? { get }

    /// The wallet's spendable balance, cached-first.
    var balance: BalanceStatus { get }

    func choose(mode: SyncMode, customBlockHeight: Int64?) async -> Bool

    /// Run activation again for the wallet already handed over. What the sync
    /// card's Retry does after the node failed to start.
    func retry()

    /// Re-read the balance. Home calls it on appear; the poll loop calls it
    /// after every reading that moved.
    func refreshBalance()

    /// Re-read the balance and return once the read has finished. What
    /// pull-to-refresh awaits, so its spinner lasts as long as the read does.
    /// A read already running is joined, never started a second time.
    func refreshBalanceAndWait() async
}

extension SyncStatusProviding {
    /// A provider that does not track which wallet it holds state for.
    var activeWalletId: String? { nil }

    /// A provider whose read cannot be awaited returns as soon as it started.
    func refreshBalanceAndWait() async { refreshBalance() }
}

extension SyncStatusProviding {
    var storeResetNotice: String? { nil }
}

/// Node lifecycle reads used by the sync handoff and restore-hint export.
@MainActor
protocol SyncNodeLifecycle: AnyObject {
    var status: NodeStatus { get }
    var controls: NodeControls { get }
    var tipNumber: Int { get }
    var tipHash: String { get }
    func start() async
    func refresh() async
}

extension LightClientService: SyncNodeLifecycle {}

/// Owns the shared chain-sync stack and the database behind it.
///
/// The iOS half of `GatewayRepository`'s sync surface. Everything Kotlin lives
/// inside this object: `SyncCoordinator`, `SyncEngine` and
/// `SingleWalletSyncService` are not `Sendable`, the class is `@MainActor`, and
/// the Kotlin service does its own dispatching (its poll loop runs on
/// `Dispatchers.Default`, and the blocking bridge reads hop off the caller's
/// thread), so nothing here has to hand them to a background queue itself.
///
/// One instance for the life of the app, built by `AppContainer`.
@MainActor
@Observable
final class SyncService: SyncStatusProviding {
    private(set) var recovery: RecoveryPresentation?
    /// Set once, for this launch, when the light client left a reset notice.
    private(set) var storeResetNotice: String?
    private(set) var status = SyncStatus()
    private(set) var isRegistered = false
    private(set) var mode: SyncMode?
    private(set) var lastError: String?
    private(set) var balance = BalanceStatus()

    /// A failed registration, in the user's words. The light client's own
    /// text (English, technical) follows only as a detail in brackets.
    static func syncFailure(_ error: Error) -> String {
        let detail = (error as NSError).kotlinMessage ?? error.localizedDescription
        return String(localized: "sync.error.register_failed", defaultValue: "Could not start syncing this wallet. Try again. (\(detail))", comment: "Home sync card error. The argument is the light client's technical reason, in English")
    }

    private let lightClient: any SyncNodeLifecycle
    /// Where the data directory is when a test supplies one: it holds the database, the
    /// verified-chain marker and the reset notice. Nil (the app) means `AppDirectories`.
    private let storageDirectory: URL?

    /// The blocking bridge, shared with the send path for the same reason the
    /// stores are: one `LightClientApi` per process, held by whichever object
    /// was handed it.
    let api: any LightClientApi

    private let preferences: UserDefaultsPreferences
    let network: NetworkType
    /// Where the per-network database folders live: nil for the app
    /// (`AppDirectories`), a throwaway folder in tests.
    private let databaseDirectory: URL?
    private let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "SyncService")

    /// Held for its lifetime, not for its API: the Kotlin store reads through
    /// the DAO, and letting the database go would close the file under it.
    private let database: PocketNodeCoreDatabase
    let historyRecovery: HistoryRecoveryReader
    private var isShutdown = false
    private var verificationReady = false
    private var verificationScope: UInt64 = 0
    @ObservationIgnored private var verificationTask: Task<Bool, Never>?

    /// The shared DAO code's view of ``verificationReady``: opened for this
    /// network once the epoch handoff finished, closed on shutdown and on the
    /// Forgot-PIN erase, so a DAO refresh read before either can neither show
    /// nor write what it read.
    let chainCacheGate: RoomKmpChainCacheGate

    /// All cached UI reads and registrations share this one awaited handoff.
    /// Marks this network's cache verified without a node, for tests that
    /// drive the balance path directly. Never called by the app: production
    /// reaches the same state only through ``reconcileVerificationCache()``.
    func markCacheVerifiedForTesting() async {
        let accepted = await markGateVerified(
            GateBox(gate: chainCacheGate), network: network.name, token: chainCacheGate.handoffToken())
        verificationReady = accepted
    }

    func ensureVerifiedCache() async throws {
        guard await waitForNode() else {
            throw NSError(domain: "PocketNode.Verification", code: 1,
                          userInfo: [NSLocalizedDescriptionKey: String(localized: "sync.error.verification_not_ready", defaultValue: "Chain cache verification is not ready.", comment: "Sync error: the light client's chain check has not run yet")])
        }
    }

    /// Called when the handoff has just removed the cache rows: whatever is on
    /// screen as the last known balance belongs to another chain, and a read
    /// that started before the removal must not put it back.
    func discardCachedBalances() {
        cacheEpoch += 1
        knownBalances.removeAll()
        if balance.isCached {
            balance = BalanceStatus()
            balanceBox.set(BalanceReading())
        }
    }

    private func reconcileVerificationCache() async -> Bool {
        guard !isShutdown else { return false }
        if verificationReady { return true }
        if let task = verificationTask { return await task.value }
        let scope = verificationScope
        let wallet = activeWallet
        let task = Task { @MainActor [weak self] () -> Bool in
            guard let self else { return false }
            // Read when the handoff starts: a close requested after this
            // refuses the handoff instead of being undone by it.
            let token = self.chainCacheGate.handoffToken()
            do {
                let generation = try VerificationEpoch.shared.requireGeneration(
                    envelope: self.api.callRpc(method: "get_verification_epoch"))
                let directory = try self.storageDirectory ?? AppDirectories.dataDirectory(network: self.network.name.lowercased())
                let marker = directory.appendingPathComponent("verified-chain-generation")
                // The light client set an unreadable store aside and started fresh:
                // say so once. The file is the native RESET_NOTICE_SUFFIX marker.
                let resetNotice = directory.appendingPathComponent("store.db.reset-notice")
                if FileManager.default.fileExists(atPath: resetNotice.path) {
                    self.storeResetNotice = String(localized: "sync.store_reset_notice", defaultValue: "Light client data was reset because it could not be read. Your history is being rebuilt.", comment: "Home notice: the light client's local data was unreadable and has been set aside, so history is rebuilding")
                    try? FileManager.default.removeItem(at: resetNotice)
                }
                let previous = try? String(contentsOf: marker, encoding: .utf8)
                let recovery = HistoryRecoveryBookkeeping(dao: self.database.historyRecovery())
                let recoveryGeneration = try await recovery.generation(network: self.network.name)
                guard !Task.isCancelled && self.verificationScope == scope && !self.isShutdown else { return false }
                if previous != generation {
                    // A real handoff: the store's evidence changed (a set-aside
                    // store, or a wiped older one). A balance read in flight
                    // described the old store: it must not be cached, nor survive
                    // the cleanup below. Each wallet keeps its position: progress is
                    // rebased to its own start, never the tip, never genesis.
                    self.activity.revokeCachedBalances()
                    // A Full history wallet's own start is genesis (0); other
                    // wallets' own starts come from their history and progress.
                    // Every wallet on the device is asked for its own mode, so a
                    // Full history wallet that is not the active one keeps genesis
                    // too instead of being rebased to a later start.
                    var modeStarts: [String: KotlinLong] = [:]
                    var known = self.lastList?.records ?? []
                    if let wallet, !known.contains(where: { $0.id == wallet.id }) { known.append(wallet) }
                    for record in known
                    where self.preferences.getSyncModeOrNull(network: self.network, walletId: record.id) == .fullHistory {
                        modeStarts[record.id] = KotlinLong(longLong: 0)
                    }
                    try await VerificationCacheCleanup(dao: self.database.verificationCache())
                        .invalidate(network: self.network.name, generation: generation, modeStarts: modeStarts)
                    guard !Task.isCancelled && self.verificationScope == scope && !self.isShutdown else { return false }
                    self.discardCachedBalances()
                    // A failed write leaves the gate closed. Repeating cleanup is safe.
                    try Data(generation.utf8).write(to: marker, options: .atomic)
                } else if recoveryGeneration != generation {
                    // Same store, first launch after the database upgrade: only the
                    // epoch row is new. Record it; nothing is wiped or rescanned.
                    try await recovery.recordEpoch(network: self.network.name, generation: generation)
                }
                guard !Task.isCancelled && self.verificationScope == scope && !self.isShutdown else { return false }
                if let wallet {
                    let provenance = FreshSyncConfiguration(directory: directory, network: self.network.name)
                    if self.preferences.getSyncModeOrNull(network: self.network, walletId: wallet.id) == nil {
                        // Persist before opening the gate: mode persistence happens in
                        // shared registration, so writing after choose would leave a crash gap.
                        try provenance.recordUnconfigured(wallet: wallet, generation: generation)
                    }
                    // No recovery job is queued for a configured wallet: an upgrade
                    // keeps its sync point, and a handoff rebased its progress above.
                }
                guard !Task.isCancelled && self.verificationScope == scope && !self.isShutdown else { return false }
                let accepted = await markGateVerified(
                    GateBox(gate: self.chainCacheGate), network: self.network.name, token: token)
                // Refused: a close landed meanwhile. Nothing is ready, and the
                // flag must say so, so the next read starts a fresh handoff.
                guard accepted, !Task.isCancelled, self.verificationScope == scope, !self.isShutdown else { return false }
                self.verificationReady = true
                return true
            } catch {
                self.lastError = String(localized: "sync.error.verification_failed", defaultValue: "Chain cache verification could not finish. Try again.", comment: "Sync error shown on Home")
                return false
            }
        }
        verificationTask = task
        let ready = await task.value
        if !ready && verificationScope == scope { verificationTask = nil }
        return ready
    }
    private let service: SingleWalletSyncService

    /// Each wallet's start choice (`sync_start`), the store the coordinator
    /// writes. Kept so the restore hint export can read the wallet's
    /// light-client start (#559) and a discovered account can be seeded.
    private let startStore: RoomKmpSyncStartStore

    /// The open network's discovery candidates (see ``recordCandidates(parentId:candidates:)``).
    private let candidateStore: RoomKmpSubAccountCandidateStore

    /// The pieces of the shared stack the send path has to share rather than
    /// rebuild.
    ///
    /// `SendPipeline` takes all five, and every one of them has to be the
    /// instance this object already owns. A second `LedgerReader` would open a
    /// second read path over the same file; a second `SyncCoordinator` would
    /// keep its own idea of which scripts are registered, so the post-send
    /// partial re-register would race this one's; a second `SyncEngine` would
    /// publish tips nothing reads. `SyncService` owns the database, so it owns
    /// these.
    let ledger: LedgerReader
    let transactions: RoomKmpTransactionStore
    let pendingBroadcasts: RoomKmpPendingBroadcastStore
    let coordinator: SyncCoordinator
    let engine: SyncEngine
    /// Hashes the send pipeline is still submitting. Shared with the watchdog so it never resends them.
    let inFlightSends = InFlightSends()

    /// The activity list's and the balance's read path. Owned here because it
    /// shares this object's database, coordinator and engine: a second copy
    /// would open a second connection and run a second rescue-rescan ledger.
    let activity: ActivityFeed

    /// The balance cache, read directly (not through the activity feed, whose
    /// prime call also publishes on a shared flow that a stale read could
    /// leak through).
    private let balanceCacheStore: RoomKmpBalanceCache

    /// Bumped whenever the verification handoff discards the cache. A cache
    /// read that started before the bump finished against a chain the handoff
    /// has since thrown away, and is dropped.
    @ObservationIgnored private(set) var cacheEpoch = 0

    /// Each wallet's last known balance this launch, so a swap between two
    /// wallets with a cache puts the new one up in the same turn. Keyed by
    /// wallet id; emptied with the cache.
    @ObservationIgnored private var knownBalances: [String: BalanceStatus] = [:]

    /// Test seam: runs after a cache read returns and before it is applied.
    @ObservationIgnored var cacheLoadHold: (@MainActor () async -> Void)?

    /// The DAO tables, over this object's one database connection: the
    /// header cache the ledger already uses, the cached `dao_cells` rows and
    /// the two pending-marker tables. The network is fixed for the process
    /// (a switch relaunches it), so one set per process is the right number.
    let headerCache: RoomKmpHeaderCache
    let daoCells: RoomKmpDaoCellStore
    let pendingDaoWithdraws: RoomKmpPendingDaoWithdrawStore
    let pendingDaoUnlocks: RoomKmpPendingDaoUnlockStore

    /// The background event detector over this network's database: which
    /// wallets are watched, how far each was scanned, which events were already
    /// claimed. One per process, like the stores above; the pass runner and the
    /// background handlers share it.
    let eventDetector: KotlinEventDetector

    /// The bounded catch-up the background handlers wait on. Reads only.
    let readyCatchUp: ReadyNodeCatchUp

    /// Cold-start reconciliation of pending transactions, and the launcher that
    /// runs it from activation with the catch-up as its ready gate.
    let startupReconciler: StartupReconciler
    private let reconcileLauncher: StartupReconcileLauncher

    /// Which wallet the sync layer is on, in a box a Kotlin thread may read:
    /// the reconciler asks it from its own coroutine, never `self`.
    @ObservationIgnored private let reconcileContext: ReconcileContextBox

    /// Called when a poll reading moved the synced block, so the foreground
    /// event pass can run (the runner throttles it to once a minute). Set by
    /// the container. Nil in tests that do not care.
    @ObservationIgnored var onEventTick: (@MainActor () -> Void)?

    /// The watch-row seeding the last ``activate(list:force:)`` started. Read
    /// by tests only: it is how they wait for the rows to land.
    @ObservationIgnored private(set) var eventSeeding: Task<Void, Never>?

    /// The active wallet of the list last handed to ``activate(list:force:)``.
    /// A derived copy of `wallet.json`'s `activeWalletId`, never written back.
    /// A change of it is what makes an activation a switch.
    private(set) var activeWalletId: String?

    /// The record behind ``activeWalletId``. The epoch handoff reads it to record a wallet that
    /// has not chosen a sync mode yet (see `FreshSyncConfiguration`).
    private var activeWallet: WalletRecord?

    /// How many activations have been started. Read by tests only: it is how
    /// they tell "the list was pushed" from "the wallet was activated again".
    @ObservationIgnored private(set) var activationCount = 0

    /// The list last handed to ``activate(list:force:)``, so ``retry()`` knows
    /// what to activate, and its fingerprint, so a repeat of the same list is
    /// a no-op rather than a second registration.
    private var lastList: WalletList?
    private var lastFingerprint: String?

    // `@ObservationIgnored` because no view reads them, and because it is what
    // keeps them real stored properties: without it the `@Observable` macro
    // rewrites them as computed, and `nonisolated(unsafe)` on a computed
    // property means nothing. `nonisolated(unsafe)` so `deinit`, which is never
    // actor-isolated, can cancel them; `Task` is `Sendable` and these are only
    // ever written from the main actor, so the unchecked part is a formality.
    @ObservationIgnored private nonisolated(unsafe) var recoveryObservation: Task<Void, Never>?
    @ObservationIgnored private nonisolated(unsafe) var observation: Task<Void, Never>?
    @ObservationIgnored private nonisolated(unsafe) var registrationObservation: Task<Void, Never>?
    @ObservationIgnored private nonisolated(unsafe) var activation: Task<Void, Never>?

    /// The registration a changed wallet set asked for (see
    /// ``activate(list:force:)``), and how many were asked for. Read by tests
    /// only: it is how they tell "registered again" from "pushed the list".
    @ObservationIgnored private nonisolated(unsafe) var membershipReregistration: Task<Void, Never>?
    @ObservationIgnored private(set) var membershipReregisterRequests = 0

    /// Whether a membership registration is waiting or running. Read by tests.
    var hasMembershipReregistration: Bool { membershipReregistration != nil }
    @ObservationIgnored private nonisolated(unsafe) var cachedBalanceObservation: Task<Void, Never>?

    /// The one balance read in flight, if any. One at a time: the read walks
    /// every cell page and takes seconds on a wallet with history, and a
    /// second concurrent walk would duplicate that work for the same answer.
    @ObservationIgnored private nonisolated(unsafe) var balanceRead: Task<Void, Never>?

    /// Which read ``balanceRead`` holds. A read clears the handle only while it
    /// is still its own: a swap cancels the previous wallet's read and may
    /// start the new wallet's before the cancelled one finishes, and that one
    /// must not then clear the new handle and let a second walk start.
    @ObservationIgnored private var balanceReadToken = 0

    /// Drives `pending_broadcasts` rows to a terminal state.
    ///
    /// Built here rather than in `SendService` because it needs the same
    /// stores and the same tip stream, and because it has to run whether or
    /// not the Send screen has ever been opened: its whole job is finishing
    /// transactions the user has already walked away from.
    @ObservationIgnored private let watchdog: BroadcastWatchdog

    /// Whether the watchdog is running, so ``startWatchdog()`` is idempotent
    /// and a stop before a start is a no-op.
    @ObservationIgnored private var isWatchdogRunning = false

    /// The live `isSyncing` reading, in a box a Kotlin thread may read.
    ///
    /// `SendContext.isSyncing` is deliberately a supplier rather than a value:
    /// the post-broadcast re-register consults it five seconds after the
    /// broadcast and has to see the flag as it is then, because a re-register
    /// on a still-catching-up wallet jumps its filter script forward over
    /// unscanned history (#332). A Swift closure capturing `self.status` would
    /// be a main-actor read from a Kotlin thread, which Swift 6 refuses and
    /// which would be a real race anyway, so the flag is mirrored into this
    /// lock-guarded box on every progress tick.
    @ObservationIgnored let syncingFlag = SyncingFlag(false)
    /// How many progress emissions the observation has applied. Lets a test
    /// wait for the flow's replayed first value instead of sleeping.
    @ObservationIgnored private(set) var progressEmissionCount = 0

    /// The last published balance, in the same kind of box and for the same
    /// reason: the send status poller asks whether it has moved, from a Kotlin
    /// thread, once every three seconds. Carries `isCached` alongside the
    /// number so that boundary is visible on the other side of the box too.
    @ObservationIgnored let balanceBox = BalanceBox(BalanceReading())

    /// The active wallet's address and lock script on the selected network,
    /// resolved once in ``activate(list:force:)``. The balance read needs
    /// both, and `ActiveWallet` carries only the script args.
    @ObservationIgnored private var activeAddress: String?
    @ObservationIgnored private var activeScript: Script?

    /// - Parameter api: the shared `LightClientApi` seam, taken separately from
    ///   `lightClient` because that one publishes UI state on the main actor
    ///   while this one is the blocking bridge the Kotlin engine calls into.
    /// - Parameter databaseDirectory: where the per-network database folders
    ///   go. Nil (the app) means `AppDirectories`; tests pass a throwaway
    ///   folder so nothing touches the simulator's real database.
    init(
        lightClient: any SyncNodeLifecycle,
        api: any LightClientApi,
        preferences: UserDefaultsPreferences,
        databaseDirectory: URL? = nil,
        storageDirectory: URL? = nil
    ) {
        self.storageDirectory = storageDirectory
        self.lightClient = lightClient
        self.api = api
        self.preferences = preferences
        self.network = preferences.getSelectedNetwork()
        self.databaseDirectory = databaseDirectory

        let runtime = SharedRuntime.shared
        let io = IosRuntime.shared
        let log = NSLogLogger()

        // One database file per network, inside the same per-network folder
        // the light client keeps its `store.db` in. Android isolates its
        // `data/mainnet` and `data/testnet` stores the same way, and a shared
        // file would carry one network's checkpoints into the other.
        self.database = createIosPocketNodeCoreDatabase(
            path: storageDirectory?.appendingPathComponent("pocket_node.db").path
                ?? Self.databasePath(network: network, in: databaseDirectory),
            queryContext: runtime.defaultContext
        )
        self.historyRecovery = HistoryRecoveryReader(dao: database.historyRecovery())
        self.chainCacheGate = RoomKmpChainCacheGate.companion.forDatabase(database: database)
        let startStore = RoomKmpSyncStartStore(dao: database.syncStart())
        self.startStore = startStore
        // The wallet list, pushed in from `wallet.json` on every activation.
        // One instance for the coordinator, the ledger and the service, so all
        // three see the same wallets.
        let directory = SyncWalletDirectory()
        // Sub-account discovery candidates, per network like the rest of this
        // database: their found/empty state is an observation of one chain.
        // Written at import (``recordCandidates(parentId:candidates:)``) and
        // resolved by the reconciler below as the poll sees the scripts scan.
        let candidates = RoomKmpSubAccountCandidateStore(dao: database.subAccountCandidates())
        self.candidateStore = candidates
        // The three tables the activity read path added. `transactionStore` is what used to be
        // `EmptyTransactionStore`: the coordinator reads cached block numbers
        // from it to anchor a candidate scan, and now there are some.
        let transactionStore = RoomKmpTransactionStore(
            dao: database.transactions(),
            logger: log,
            clock: SystemClock.shared
        )
        let broadcastStore = RoomKmpPendingBroadcastStore(dao: database.pendingBroadcasts())
        let balanceStore = RoomKmpBalanceCache(
            dao: database.balanceCache(),
            logger: log,
            clock: SystemClock.shared
        )
        self.balanceCacheStore = balanceStore

        // Built first: the coordinator drops the engine's cached sync record
        // when a registration sets a wallet's start exactly.
        let engine = SyncEngine(
            lightClient: api,
            syncPreferences: preferences,
            json: runtime.json,
            logger: log,
            clock: SystemClock.shared,
            queryContext: io.ioContext,
            startStore: startStore
        )
        let coordinator = SyncCoordinator(
            walletRegistry: directory,
            syncStartStore: startStore,
            subAccountCandidateStore: candidates,
            transactionStore: transactionStore,
            lightClient: api,
            syncPreferences: preferences,
            json: runtime.json,
            logger: log,
            clock: SystemClock.shared,
            queryContext: io.ioContext,
            historyRecovery: database.historyRecovery(),
            syncStateCache: engine.syncStateCache
        )
        self.coordinator = coordinator
        self.engine = engine
        self.transactions = transactionStore
        self.pendingBroadcasts = broadcastStore
        self.service = SingleWalletSyncService(
            coordinator: coordinator,
            engine: engine,
            startStore: startStore,
            directory: directory,
            syncPreferences: preferences,
            logger: log,
            clock: SystemClock.shared,
            scopeContext: runtime.defaultContext,
            // PENDING candidates become FOUND (the banner) or EMPTY as their
            // scripts are scanned, at most once per 30 seconds.
            reconciler: SubAccountReconciler(
                candidates: candidates,
                logger: log,
                probe: LightClientActivityProbe(api: api, queryContext: runtime.defaultContext),
                clock: SystemClock.shared
            )
        )

        // The read path. Headers persist in the shared database's
        // `header_cache` table, the one the DAO read side also uses, so a
        // relaunch does not pay a `get_header` round trip per transaction
        // again. The candidates are the coordinator's, so the gap-limit
        // signature check knows the same scripts registration does.
        let headerCache = RoomKmpHeaderCache(dao: database.headerCache(), clock: SystemClock.shared)
        self.headerCache = headerCache
        self.daoCells = RoomKmpDaoCellStore(dao: database.daoCells())
        self.pendingDaoWithdraws = RoomKmpPendingDaoWithdrawStore(dao: database.pendingDaoWithdraws())
        self.pendingDaoUnlocks = RoomKmpPendingDaoUnlockStore(dao: database.pendingDaoUnlocks())

        // Background event detection and catch-up. Nothing here runs until the
        // user turns wallet notifications on, apart from the reconciler below.
        let chainEventStore = RoomKmpChainEventStore(dao: database.chainEvents())
        self.eventDetector = KotlinEventDetector(
            detector: ChainEventDetector(
                store: chainEventStore,
                lightClient: api,
                daoCells: self.daoCells,
                pendingUnlocks: self.pendingDaoUnlocks,
                json: runtime.json,
                logger: log,
                clock: SystemClock.shared,
                queryContext: runtime.defaultContext
            ),
            store: chainEventStore
        )
        let catchUp = CatchUp(
            lightClient: api,
            json: runtime.json,
            logger: log,
            clock: SystemClock.shared,
            pollMs: 1_000,
            queryContext: runtime.defaultContext
        )
        self.readyCatchUp = ReadyNodeCatchUp(catchUp: catchUp)
        let reconciler = StartupReconciler(
            pendingBroadcasts: broadcastStore,
            transactions: transactionStore,
            logger: log,
            clock: SystemClock.shared
        )
        self.startupReconciler = reconciler
        // The network the node is on, not a fresh read of the preference: they can differ (H7).
        self.reconcileContext = ReconcileContextBox(network: network.name)
        // The reconciler's ready gate polls slowly: it only has to know when the node has caught
        // up, and a 1 s poll per activation would be a cost for no reason.
        let gateCatchUp = CatchUp(
            lightClient: api,
            json: runtime.json,
            logger: log,
            clock: SystemClock.shared,
            pollMs: 5_000,
            queryContext: runtime.defaultContext
        )
        let ledger = LedgerReader(
            lightClient: api,
            balanceCache: balanceStore,
            transactionStore: transactionStore,
            headerCache: headerCache,
            walletRegistry: directory,
            candidates: candidates,
            syncPreferences: preferences,
            uiPreferences: preferences,
            json: runtime.json,
            logger: log,
            queryContext: io.ioContext
        )
        self.ledger = ledger
        self.reconcileLauncher = StartupReconcileLauncher(
            reconciler: reconciler,
            transactions: transactionStore,
            statusSource: LedgerStatusSource(ledger: ledger),
            catchUp: gateCatchUp,
            clock: SystemClock.shared,
            scopeContext: runtime.defaultContext
        )
        self.activity = ActivityFeed(
            ledger: ledger,
            transactions: transactionStore,
            pendingBroadcasts: broadcastStore,
            balanceCache: balanceStore,
            coordinator: coordinator,
            engine: engine,
            uiPreferences: preferences,
            clock: SystemClock.shared,
            scopeContext: runtime.defaultContext
        )

        // `AlwaysStartedLifecycleProvider` because the gate here is start/stop
        // from the scene phase rather than a per-check predicate: Android's
        // watchdog runs for the life of the process and asks
        // `ProcessLifecycleOwner` on every check, iOS stops the whole thing on
        // background. Two gates would mean the stop path had to agree with a
        // predicate as well, which is one more thing to get out of step.
        self.watchdog = BroadcastWatchdog(
            pendingBroadcasts: broadcastStore,
            statusGateway: LedgerTransactionStatusGateway(ledger: ledger),
            transactions: transactionStore,
            tipSource: SingleWalletTipSource(service: self.service),
            lifecycleProvider: AlwaysStartedLifecycleProvider.shared,
            dispatcher: io.ioDispatcher,
            logger: log,
            clock: SystemClock.shared,
            rebroadcaster: LightClientRebroadcaster(lightClient: api, queryContext: io.ioContext, json: runtime.json),
            conflictProbe: LightClientInputConflictProbe(lightClient: api, queryContext: io.ioContext, logger: log, json: runtime.json),
            inFlight: self.inFlightSends
        )

        observe()
    }

    // MARK: - Broadcast watchdog

    /// Start sweeping `pending_broadcasts` rows. Idempotent.
    ///
    /// Called when the scene becomes active and again once a wallet has been
    /// activated, so a launch that sits behind the lock screen still finishes
    /// whatever the last session left in flight.
    func startWatchdog() {
        // Also the cheap moment to finish an erase's script clear on a node
        // that has come up since (a no-op unless one is pending).
        Task { [weak self] in await self?.settleScriptClearIfPending() }
        guard !isWatchdogRunning else { return }
        isWatchdogRunning = true
        watchdog.start()
    }

    /// Stop sweeping. Called when the scene goes to the background, where the
    /// 15-second fallback timer would be suspended by the system anyway.
    func stopWatchdog() {
        guard isWatchdogRunning else { return }
        isWatchdogRunning = false
        watchdog.stop()
    }

    deinit {
        membershipReregistration?.cancel()
        recoveryObservation?.cancel()
        observation?.cancel()
        registrationObservation?.cancel()
        cachedBalanceObservation?.cancel()
        activation?.cancel()
        balanceRead?.cancel()
    }

    // MARK: - Observation

    /// Mirrors the two Kotlin `StateFlow`s onto this object's published state.
    ///
    /// SKIE bridges a `StateFlow<T>` to an `AsyncSequence` of `T`, so the loop
    /// below is the whole of it. The service is created before any wallet is,
    /// and the flows replay their current value to a new collector, so starting
    /// here rather than on activation costs one emission and no correctness.
    private func observe() {
        // The flows are read out here, before the tasks, and `self` is only
        // ever touched weakly inside the loops. A `guard let self` at the top
        // would hold a strong reference for as long as the flow runs, which is
        // forever: the task would keep this object alive and `deinit` would
        // never be reached.
        let progressFlow = service.syncProgress
        let registrationFlow = service.isRegistered

        observation = Task { @MainActor [weak self] in
            for await progress in progressFlow {
                guard self != nil else { return }
                let next = SyncStatus(progress)
                let previous = self?.status ?? SyncStatus()
                self?.status = next
                // The send path's `isSyncing` supplier reads this from a
                // Kotlin thread; see `syncingFlag`.
                self?.syncingFlag.set(next.isSyncing)
                self?.progressEmissionCount += 1
                // A poll tick that moved the chain is the cheapest trigger
                // there is for a re-read: the balance can only have changed if
                // a block the wallet is registered for was processed. A tick
                // that reports the same numbers reads nothing, which is what
                // keeps an idle wallet from walking its cells every 5 seconds.
                if next.syncedToBlock != previous.syncedToBlock
                    || next.tipBlockNumber != previous.tipBlockNumber {
                    self?.refreshBalance()
                }
                // The same moved block is what the wallet event pass waits for.
                // The runner throttles to once a minute and does nothing while
                // wallet notifications are off.
                if next.syncedToBlock != previous.syncedToBlock {
                    self?.onEventTick?()
                }
            }
        }
        registrationObservation = Task { @MainActor [weak self] in
            for await registered in registrationFlow {
                guard self != nil else { return }
                self?.isRegistered = registered.boolValue
            }
        }
        // The cache-first half of the balance read. The shared feed publishes
        // here before it walks a single cell, which is the whole point: the
        // number on screen is the last one computed, not a spinner.
        let cachedFlow = activity.cachedBalance
        cachedBalanceObservation = Task { @MainActor [weak self] in
            for await cached in cachedFlow {
                guard let self, let cached else { continue }
                // A live read that has already landed wins. The cached value is
                // by definition the older of the two.
                guard !self.balance.hasValue || self.balance.isCached else { continue }
                self.publish(cached, isCached: true)
            }
        }
    }

    /// Stop everything this object owns and close the database.
    ///
    /// `deinit` cancels the tasks, but it cannot reach the Kotlin service or
    /// the database, both of which are main-actor isolated. In practice this
    /// object lives for the whole launch and iOS reclaims the process rather
    /// than unwinding it, so nothing calls this today; it exists so that
    /// whatever does own a shutdown hook later (a scene-phase handler, or the
    /// M4 network switch, which has to close one network's database before
    /// opening the other's) has one call to make rather than three.
    ///
    /// Idempotent: a second call returns at once, even while the first is still
    /// waiting, so only the first call's return means the database is settled. That
    /// call returns once the database is closed, or, when an observer (the activity
    /// feed's scope included) would not end within the bound, left open on purpose
    /// (see ``didCloseDatabase``).
    func shutdown() async {
        guard !isShutdown else { return }
        isShutdown = true
        verificationReady = false
        verificationTask?.cancel()
        verificationTask = nil
        // Waits for a cache commit already inside its transaction, so the
        // database below is never closed under one.
        await closeChainCacheGate(GateBox(gate: chainCacheGate))
        verificationReady = false
        stopWatchdog()
        let tasks = [recoveryObservation, observation, registrationObservation,
                     cachedBalanceObservation, activation, membershipReregistration, balanceRead]
        for task in tasks { task?.cancel() }
        // The Kotlin owners of the other database observers (the activity feed's pending-broadcast
        // flow, the reconcile launcher) are cancelled now, not after the waits, so they wind down
        // while this waits. The activity feed's whole scope (the broadcast observer and any history
        // walk) is joined under the same bound as the tasks: a query already running there must
        // finish before the database goes away. The reconcile launcher's is not, see the log below.
        reconcileLauncher.close()
        let feedOutcome = FeedJoinOutcome()
        let feedJoin = Task { @MainActor in
            do {
                if let override = self.activityCloseOverride {
                    try await override()
                } else {
                    try await self.activity.closeAndJoin()
                }
                feedOutcome.joined = true
            } catch {
                self.logger.error("shutdown: the activity feed did not join: \(String(describing: error), privacy: .public)")
            }
        }
        // Cancelling is not stopping: a task iterating a Kotlin flow can still be inside a Room
        // query on the query context, and closing the database under a running query is a native
        // crash (SIGSEGV in sqlite3VdbeExec). So wait for every task to end, together under one
        // bound, then for the history-recovery collections themselves, within what is left of it.
        let clock = ContinuousClock()
        let deadline = clock.now.advanced(by: shutdownBound)
        let tasksEnded = await Self.waitBounded(forAll: tasks + [feedJoin], timeout: shutdownBound)
        let remaining = clock.now.duration(to: deadline)
        let remainingMs = max(1, Int64(remaining.components.seconds) * 1_000
            + remaining.components.attoseconds / 1_000_000_000_000_000)
        let idle: Bool
        if let idleWait = observationsIdleWait {
            idle = await idleWait(remainingMs)
        } else {
            nonisolated(unsafe) let reader = historyRecovery
            idle = (try? await reader.awaitObservationsIdle(timeoutMs: remainingMs)).map { $0.boolValue } ?? false
        }
        service.close()
        // A query still running means closing the database could crash the process. Leaving the
        // file open is the safe side: the process ends or the next launch reopens it.
        guard tasksEnded, idle, feedOutcome.joined else {
            logger.error("shutdown: observers still running after the wait (tasks ended: \(tasksEnded, privacy: .public), idle: \(idle, privacy: .public), activity joined: \(feedOutcome.joined, privacy: .public)); database left open")
            return
        }
        database.close()
        didCloseDatabase = true
    }

    /// How long ``shutdown()`` waits, in all, for its observers to end.
    @ObservationIgnored var shutdownBound: Duration = .seconds(5)

    /// Test seam: stands in for the history-recovery idle wait (takes the milliseconds left).
    @ObservationIgnored var observationsIdleWait: (@Sendable (Int64) async -> Bool)?
    /// Test seam: stands in for the activity feed's join.
    @ObservationIgnored var activityCloseOverride: (@MainActor () async throws -> Void)?
    /// True once ``shutdown()`` closed the database.
    @ObservationIgnored private(set) var didCloseDatabase = false

    // MARK: - Activation

    /// Point the sync layer at this device's wallet list and get the active
    /// wallet running.
    ///
    /// Idempotent per list: `RootView` calls it (through
    /// `AppContainer.activateSync`) whenever it lands in or stays in the
    /// wallet phase and `LaunchGate.maySync` allows it, with whatever
    /// `wallet.json` holds right then.
    ///
    /// - The same list again: nothing.
    /// - The same active wallet, something else changed (a rename, another
    ///   wallet's record): the new list goes to the sync engine and that is
    ///   all. No re-registration, nothing cancelled.
    /// - The same active wallet, but wallets added or removed: the list goes
    ///   to the engine and, when the active wallet has a sync mode, the
    ///   scripts are registered again once, so the node watches the new set.
    /// - A different active wallet, or the first activation: the one swap
    ///   path. The previous wallet's activation and balance read are
    ///   cancelled and its balance cleared, the new wallet is set, and a new
    ///   activation prepares its progress tracker, waits for the node,
    ///   re-registers (when it has a sync mode) and starts the poll.
    ///
    /// The order is Android's. The wallet is set first so the poll loop knows
    /// whose numbers it is reporting. Registration waits for the node, because
    /// `setScripts` on a node that has not started is refused. A wallet with a
    /// stored sync mode has registered before and resumes from what it already
    /// processed; one without is waiting for the user to choose, and only the
    /// poll starts.
    /// - Parameter force: run activation again even for the list already
    ///   activated. Only ``retry()`` passes true; an ordinary appearance must
    ///   not re-register.
    func activate(list: WalletList, force: Bool = false) {
        let wallet = list.active
        let address = network == .mainnet ? wallet.mainnetAddress : wallet.testnetAddress
        guard let script = AddressUtils.shared.parseAddress(address: address) else {
            lastError = String(localized: "sync.error.address_unreadable", defaultValue: "This wallet's address could not be read.", comment: "Sync error shown on Home")
            logger.error("activate: address does not decode to a lock script")
            // Deliberately before anything is claimed, so the Retry on the
            // sync card can run this again. Claiming it first would make the
            // failure permanent for the launch.
            return
        }
        let fingerprint = Self.fingerprint(of: list)
        guard force || fingerprint != lastFingerprint else { return }

        let wallets = list.records.map {
            SharedWalletRecord(
                walletId: $0.id,
                mainnetAddress: $0.mainnetAddress,
                testnetAddress: $0.testnetAddress,
                lastActiveAt: $0.lastActiveAt
            )
        }
        let active = ActiveWallet(address: address, scriptArgs: script.args)

        // The shared engine takes the list first. One it refuses (a blank or
        // duplicate id, which `WalletList` should already have kept out)
        // changes nothing on either side: this object stays on its previous
        // wallet and list, and claims neither the wallet nor the fingerprint,
        // so the next good list is not mistaken for a repeat.
        let pushed = service.setWallets(wallets: wallets, activeWallet: active, activeWalletId: wallet.id, network: network)
        guard pushed != .refused else {
            lastError = String(localized: "sync.error.list_unreadable", defaultValue: "This wallet list could not be read.", comment: "Sync error shown on Home")
            logger.error("activate: the sync engine refused the wallet list")
            return
        }
        lastFingerprint = fingerprint
        let previousIds = Set(lastList?.records.map(\.id) ?? [])
        lastList = list
        seedEventWatches(list)

        if !force, activeWalletId == wallet.id {
            // The active wallet is unchanged: only the list moved. A wallet
            // added or removed changes what the node must watch, though, so a
            // changed set of ids registers the scripts again, once. A rename
            // or another wallet's activity stamp does not.
            if previousIds != Set(list.records.map(\.id)), mode != nil {
                membershipReregisterRequests += 1
                membershipReregistration?.cancel()
                membershipReregistration = Task { [weak self] in
                    guard let self else { return }
                    let ready = await self.waitForNode()
                    guard ready, !Task.isCancelled else { return }
                    await self.reregister()
                }
            }
            return
        }
        membershipReregistration?.cancel()
        membershipReregistration = nil

        // A retry, or a wallet swap, must not leave the previous attempt
        // racing this one to set `lastError` and start the poll, nor a balance
        // read for the previous wallet landing on this one.
        let isSwap = activeWalletId != wallet.id
        activation?.cancel()
        if isSwap {
            balanceRead?.cancel()
            balanceRead = nil
            // The new wallet's last known balance goes up in the same turn when
            // it is already known, so a swap between two wallets with a cache
            // never passes through the placeholder. The old wallet's figure is
            // never kept: it is replaced by this wallet's or by nothing.
            if let known = knownBalances[wallet.id] {
                balance = known
                balanceBox.set(BalanceReading(shannons: known.shannons, isCached: true))
            } else {
                balance = BalanceStatus()
                balanceBox.set(BalanceReading())
            }
        }
        lastError = nil
        activeWalletId = wallet.id
        activeWallet = wallet
        reconcileContext.set(walletId: wallet.id)
        recoveryObservation?.cancel()
        recovery = nil
        let walletId = wallet.id
        let recoveryFlow = historyRecovery.observePresentation(walletId: walletId, network: network.name)
        recoveryObservation = Task { @MainActor [weak self] in
            for await snapshot in recoveryFlow {
                guard !Task.isCancelled, let self, !self.isShutdown,
                      self.activeWalletId == walletId else { return }
                self.recovery = snapshot
            }
        }
        activeAddress = address
        activeScript = script
        // Points the feed's broadcast flow at this wallet. Safe before the node
        // is up: it is a database subscription, not a bridge call.
        activity.observeBroadcasts(walletId: wallet.id, network: network)
        // The last balance this wallet computed goes on screen now, before
        // the node is up and before the epoch handoff: a cached reading is
        // labelled as such, and waiting for the node left Home on the
        // placeholder for as long as a slow network took to start it.
        loadCachedBalance(walletId: wallet.id)
        preloadCachedBalances(of: list)

        mode = preferences.getSyncModeOrNull(network: network, walletId: wallet.id)

        activationCount += 1
        activation = Task { [weak self] in
            guard let self else { return }
            do {
                // The tracker measures from this wallet's start, not the
                // previous one's.
                try await self.service.prepareActiveWallet()
            } catch {
                self.logger.error("prepareActiveWallet failed: \(error.localizedDescription, privacy: .public)")
            }
            guard !Task.isCancelled else { return }
            let ready = await self.waitForNode()
            guard !Task.isCancelled else { return }
            guard ready else {
                self.lastError = String(localized: "sync.error.not_started", defaultValue: "The light client did not start.", comment: "Sync error shown on Home")
                return
            }
            if self.mode != nil {
                await self.reregister()
            }
            guard !Task.isCancelled else { return }
            await self.settleScriptClearIfPending()
            guard !Task.isCancelled else { return }
            self.service.startPolling()
            await self.launchStartupReconcile(walletId: wallet.id)
        }
    }

    /// Recovers pending transactions the last launch left in flight: read-only,
    /// four bounded passes, the first as soon as the node has caught up. The
    /// node is up by now (the activation waited for it), so the gate only has
    /// to see the scripts reach the tip.
    private func launchStartupReconcile(walletId: String) async {
        do {
            try await reconcileLauncher.launch(
                walletId: walletId,
                networkName: network.name,
                context: reconcileContext
            )
        } catch is CancellationError {
            return
        } catch {
            logger.error("startup reconcile did not start: \(error.localizedDescription, privacy: .public)")
        }
    }

    /// Makes sure every listed wallet has a watch row, and retires the rows of
    /// wallets that are gone. Does nothing, not even a read, while wallet
    /// notifications are off. Seeding never gives a row a baseline: that waits
    /// for a fresh tip in the first detector pass.
    private func seedEventWatches(_ list: WalletList) {
        guard preferences.isEventNotificationsEnabled() else { return }
        let detector = eventDetector
        let network = network
        eventSeeding = Task { @MainActor in
            await WatchSeeding.apply(list: list, network: network, to: detector)
        }
    }

    /// What `walletId` holds on the network this process does not run, for
    /// the removal's warnings, which cover both: ``purgeWallet(_:)`` erases
    /// both. Nil when that database is there and cannot be read. A database
    /// file that is not there holds nothing.
    func otherNetworkHoldings(_ walletId: String) async -> OtherNetworkHoldings? {
        let other: NetworkType = network == .mainnet ? .testnet : .mainnet
        let path = Self.databasePath(network: other, in: databaseDirectory)
        guard FileManager.default.fileExists(atPath: path) else { return OtherNetworkHoldings() }
        do {
            let holdings = try await readRemovalHoldings(
                path: path, walletId: walletId, network: other.name,
                queryContext: SharedRuntime.shared.defaultContext
            )
            return OtherNetworkHoldings(
                daoShannons: holdings.daoShannons, confirmingTxCount: Int(holdings.confirmingCount)
            )
        } catch {
            logger.error("removal: the other network's records could not be read: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    /// ``otherNetworkHoldings(_:)`` for the network this process runs. Nil
    /// when the records cannot be read.
    func runningNetworkHoldings(_ walletId: String) async -> OtherNetworkHoldings? {
        do {
            let holdings = try await readRemovalHoldings(database: database, walletId: walletId, network: network.name)
            return OtherNetworkHoldings(
                daoShannons: holdings.daoShannons, confirmingTxCount: Int(holdings.confirmingCount)
            )
        } catch {
            logger.error("removal: this network's records could not be read: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    /// Whether `walletId` has a broadcast or DAO step still waiting on the
    /// network this process runs. Throws when the database cannot be read.
    func hasUnfinishedWork(walletId: String) async throws -> Bool {
        try await readUnfinishedWork(database: database, walletId: walletId, network: network.name).isWaiting
    }

    /// Retires `walletId`'s watch rows on both networks, so it never notifies
    /// again. Called by a removal right after the record is gone and before
    /// anything waits on the re-registration: a pass that runs in between would
    /// otherwise still see the removed wallet. This network's database is open;
    /// the other's is opened, written and closed (the `purgeWallet` pattern). A
    /// database file that is not there has nothing to retire.
    func retireEventWatch(_ walletId: String) async {
        await eventDetector.retire(walletId: walletId)
        let other: NetworkType = network == .mainnet ? .testnet : .mainnet
        let path = Self.databasePath(network: other, in: databaseDirectory)
        guard FileManager.default.fileExists(atPath: path) else { return }
        let otherDatabase = createIosPocketNodeCoreDatabase(path: path, queryContext: SharedRuntime.shared.defaultContext)
        do {
            try await RoomKmpChainEventStore(dao: otherDatabase.chainEvents())
                .retire(walletId: walletId, nowMs: Int64((Date().timeIntervalSince1970 * 1000).rounded()))
        } catch {
            logger.error("retire: the other network's watch row could not be retired: \(error.localizedDescription, privacy: .public)")
        }
        otherDatabase.close()
    }

    /// What decides whether a list is new to ``activate(list:force:)``: the
    /// active id, and for every record the fields the sync engine reads.
    static func fingerprint(of list: WalletList) -> String {
        list.activeWalletId + "|" + list.records
            .map { "\($0.id),\($0.mainnetAddress),\($0.testnetAddress),\($0.lastActiveAt)" }
            .joined(separator: ";")
    }

    /// Apply a sync mode the user picked. The first registration for a wallet
    /// that has never had one, and a fresh start for one that has.
    func choose(mode: SyncMode, customBlockHeight: Int64?) async -> Bool {
        lastError = nil
        // The wallet this choice is for. A switch while it is in flight must
        // not have the old wallet's answer land as the new one's mode.
        let walletId = activeWalletId
        guard let walletId else { return false }
        // The sheet can be confirmed seconds after launch, before the node has
        // finished coming up. `setScripts` on a node that is not running is
        // refused, and reporting that as "the light client refused" would send
        // the user looking for a problem with their choice.
        guard await waitForNode() else {
            lastError = String(localized: "sync.error.not_started_yet", defaultValue: "The light client has not started yet.", comment: "Sync error shown on Home")
            return false
        }
        // A switch while the node came up: the choice was for the previous
        // wallet and must not be registered for this one. The shared engine
        // checks again under its lock, since a switch can still land later.
        guard activeWalletId == walletId else { return false }
        let height = customBlockHeight.map { KotlinLong(longLong: $0) }
        do {
            let accepted = try await service.registerWallet(
                mode: mode,
                customBlockHeight: height,
                expectedWalletId: walletId,
                nodeReady: nodeReadySnapshot()
            )
            guard accepted.boolValue else {
                // Refused because the wallet changed: not the light client's
                // doing, and nothing for the new wallet's card to say.
                guard activeWalletId == walletId else { return false }
                lastError = String(localized: "sync.error.refused", defaultValue: "The light client refused to start syncing. Try again in a moment.", comment: "Sync error shown on Home")
                return false
            }
            guard adoptChosenMode(mode, chosenFor: walletId) else { return false }
            service.startPolling()
            return true
        } catch {
            lastError = Self.syncFailure(error)
            logger.error("registerWallet failed: \(error.localizedDescription, privacy: .public)")
            return false
        }
    }

    /// Takes `mode` as the active wallet's only if the active wallet is still
    /// the one it was chosen for. A switch while the registration was in
    /// flight leaves the new wallet's own mode in place.
    func adoptChosenMode(_ mode: SyncMode, chosenFor walletId: String?) -> Bool {
        guard activeWalletId == walletId else { return false }
        self.mode = mode
        return true
    }

    /// Re-run activation for the list already on this object.
    func retry() {
        guard let lastList else { return }
        activate(list: lastList, force: true)
    }

    // MARK: - Balance

    /// Re-read the wallet's spendable balance.
    ///
    /// The shared `ActivityFeed.refreshBalance` is Android's `refreshBalance`
    /// with the repository's own two side effects moved out to the caller: the
    /// cached value arrives through the `onCached` closure and is published
    /// here, and the freshly computed one is published here too. The feed does
    /// the caching write, the rescue-rescan bookkeeping and the partial
    /// re-registration itself.
    ///
    /// A failure is deliberately quiet. The balance is a read that the next
    /// poll tick will run again in seconds, and a wallet whose node has not
    /// found peers yet would otherwise put an error under the sync card that
    /// says nothing the card is not already saying.
    func refreshBalance() {
        guard verificationReady else { return }
        guard let walletId = activeWalletId, let address = activeAddress else { return }
        // One at a time: a cell walk takes seconds, and the poll ticks faster
        // than that on a catching-up wallet.
        guard balanceRead == nil else { return }
        let feed = activity
        let script = activeScript
        let net = network
        balanceReadToken &+= 1
        let token = balanceReadToken
        balanceRead = Task { @MainActor [weak self] in
            defer {
                if self?.balanceReadToken == token { self?.balanceRead = nil }
            }
            do {
                let response = try await feed.refreshBalance(
                    address: address,
                    script: script,
                    network: net,
                    walletId: walletId
                )
                guard !Task.isCancelled else { return }
                // A read for a wallet that is no longer active is dropped.
                guard self?.activeWalletId == walletId else { return }
                self?.publish(response, isCached: false)
            } catch {
                self?.logger.error(
                    "balance read failed: \(error.localizedDescription, privacy: .public)"
                )
            }
        }
    }

    func refreshBalanceAndWait() async {
        refreshBalance()
        await balanceRead?.value
    }

    /// The last balance written to the cache, published without touching the
    /// node. What Home draws between launch and the first live read.
    ///
    /// A live read that has already landed is not overwritten by an older
    /// cached one, and a read that was out when the handoff discarded the
    /// cache (``cacheEpoch``) is dropped.
    func loadCachedBalance(walletId: String) {
        let box = CacheBox(store: balanceCacheStore)
        let net = network
        let epoch = cacheEpoch
        Task { @MainActor [weak self] in
            let read = await readCachedBalance(box, network: net.name, walletId: walletId).response
            await self?.cacheLoadHold?()
            guard let cached = read else { return }
            guard let self, self.activeWalletId == walletId else { return }
            // The handoff threw this cache away while the read was out.
            guard self.cacheEpoch == epoch else { return }
            // A live read that has already landed wins, as in the flow mirror.
            guard !self.balance.hasValue || self.balance.isCached else { return }
            self.publish(cached, isCached: true)
        }
    }

    /// Reads every listed wallet's cached balance into ``knownBalances``, so a
    /// later swap to one of them needs no read.
    private func preloadCachedBalances(of list: WalletList) {
        let box = CacheBox(store: balanceCacheStore)
        let net = network
        let epoch = cacheEpoch
        for record in list.records where knownBalances[record.id] == nil {
            let id = record.id
            let address = net == .mainnet ? record.mainnetAddress : record.testnetAddress
            Task { @MainActor [weak self] in
                guard let cached = await readCachedBalance(box, network: net.name, walletId: id).response else { return }
                guard let self, self.cacheEpoch == epoch, cached.address == address,
                      self.knownBalances[id] == nil else { return }
                self.knownBalances[id] = BalanceStatus(
                    shannons: cached.capacityAsLong(), isCached: true, hasValue: true,
                    asOfBlock: BalanceStatus.block(of: cached)
                )
            }
        }
    }

    /// Internal rather than private so the tests can hand it a late reading.
    func publish(_ response: BalanceResponse, isCached: Bool) {
        // A live reading is a chain claim and waits for the epoch handoff. A
        // cached one is shown as "last known" and is dropped by the handoff
        // if it finds the cache belongs to another chain.
        guard isCached || verificationReady else { return }
        // Live and cached readings both come through here, and the cached
        // flow carries no wallet id, so the address is the check: a reading
        // for the wallet that was active before a switch is not this one's.
        guard response.address == activeAddress else { return }
        balance = BalanceStatus(
            shannons: response.capacityAsLong(),
            isCached: isCached,
            hasValue: true,
            asOfBlock: BalanceStatus.block(of: response)
        )
        // The send status poller reads this from a Kotlin thread; see
        // `balanceBox`.
        balanceBox.set(BalanceReading(shannons: balance.shannons, isCached: isCached))
        if let id = activeWalletId {
            knownBalances[id] = BalanceStatus(
                shannons: balance.shannons, isCached: true, hasValue: true, asOfBlock: balance.asOfBlock
            )
        }
    }

    private func reregister() async {
        do {
            try await service.reregisterFromSavedProgress(nodeReady: nodeReadySnapshot())
            // And if the set that landed was not the active wallet's (a switch
            // superseded it), register the active one once more.
            try await service.ensureActiveRegistered(nodeReady: nodeReadySnapshot())
        } catch {
            // A swap cancels the previous activation; its cancellation is not
            // an error for the wallet that replaced it.
            if error is CancellationError || Task.isCancelled { return }
            lastError = Self.syncFailure(error)
            logger.error("re-registration failed: \(error.localizedDescription, privacy: .public)")
        }
    }

    // MARK: - Node readiness

    /// `nodeReady` for the Kotlin side: read on the main actor, where
    /// `LightClientService` publishes it.
    private var isNodeRunning: Bool { lightClient.status == .running }

    /// The `nodeReady` predicate the shared service takes.
    ///
    /// It closes over the node state as it is right now rather than reading it
    /// live. Not laziness: the closure runs on a Kotlin thread, and reading
    /// `lightClient.status` there would be a main-actor property accessed off
    /// the main actor, which Swift 6 rightly refuses. Both callers have just
    /// established that the node is up, and the Kotlin side calls this once at
    /// the top of the registration, so the snapshot is microseconds old.
    private func nodeReadySnapshot() -> @Sendable () -> KotlinBoolean {
        let ready = isNodeRunning
        return { KotlinBoolean(bool: ready) }
    }

    /// Brings the node up if it is waiting to be started, then waits for it to
    /// reach `.running`, up to ``nodeWaitSeconds``.
    ///
    /// `LightClientService.bootstrap` initialises the node but does not start
    /// it: until M3 the only caller that wanted a running node was the Node
    /// Status screen's Start button. Sync cannot ask a user to go and find that
    /// button, so this starts it, under the same rule the button uses
    /// (`NodeControls.canStart`, which is false once the node has been stopped,
    /// because the Rust globals make that terminal). Android does the same
    /// thing in one step in `NodeLifecycle.initializeNode`.
    ///
    /// It polls rather than subscribes because `LightClientService` publishes
    /// the transition only on its own refreshes. The Kotlin coordinator has its
    /// own bounded wait for the tip after this one.
    private func waitForNode() async -> Bool {
        guard !isShutdown else { return false }
        for _ in 0..<(Self.nodeWaitSeconds * 2) {
            if isNodeRunning { return await reconcileVerificationCache() }
            if Task.isCancelled { return false }
            if lightClient.controls.canStart {
                await lightClient.start()
            } else {
                await lightClient.refresh()
            }
            if isNodeRunning { return await reconcileVerificationCache() }
            try? await Task.sleep(for: .milliseconds(500))
            if Task.isCancelled { return false }
        }
        return isNodeRunning ? await reconcileVerificationCache() : false
    }

    static let nodeWaitSeconds = 30

    // MARK: - Address book

    /// The shared address book repository, over this network's database file.
    /// The network is fixed for the process (a switch relaunches it), so the
    /// book a screen reads is always the active network's. `activeWalletId` is
    /// read on every call, never captured.
    func makeContactRepository(activeWalletId: @escaping () -> String?) -> ContactRepository {
        ContactRepository(
            store: RoomKmpContactStore(dao: database.contacts()),
            activeWalletId: activeWalletId,
            logger: NSLogLogger(),
            clock: SystemClock.shared,
            newId: ContactWiring.newId
        )
    }

    #if DEBUG
    /// Deletes every contact of every wallet. For the UI tests' launch reset
    /// only: contacts outlive a wallet reset and are scoped to the wallet that
    /// added them, so no wallet's own view of the book can empty it.
    func removeAllContactsForTesting() async {
        // The DAO is Kotlin and not Sendable; it is used here once, for one call.
        let box = UncheckedContactDao(dao: database.contacts())
        await Self.deleteAllContacts(box)
    }

    private struct UncheckedContactDao: @unchecked Sendable {
        let dao: any ContactRoomDao
    }

    private nonisolated static func deleteAllContacts(_ box: UncheckedContactDao) async {
        try? await box.dao.deleteAllForTesting()
    }
    #endif

    // MARK: - Storage

    /// `Application Support/PocketNode/<network>/pocket_node.db`, in the same
    /// per-network folder the light client keeps its `store.db` in.
    ///
    /// Through `AppDirectories` rather than spelled out here, which is the
    /// whole point of the fix: this used to say `pocketnode`, `WalletStore` said
    /// `PocketNode`, and on the Mac's case-insensitive volume the second
    /// `mkdir` collided with the first and answered `ENOTDIR`. One spelling,
    /// one owner.
    ///
    /// A failure is reported and the intended path returned anyway, never a
    /// different directory. Room then fails on its first query, which is the
    /// loud outcome; what this adds is a line naming the directory, and
    /// `LightClientService` reports the same failure to the user. `static`
    /// because it runs before the instance exists, hence its own logger.
    static func databasePath(network: NetworkType, in base: URL? = nil) -> String {
        let name = network.name.lowercased()
        if let base {
            let folder = base.appendingPathComponent(name, isDirectory: true)
            try? FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
            return folder.appendingPathComponent("pocket_node.db").path
        }
        let directory: URL
        do {
            directory = try AppDirectories.dataDirectory(network: name)
        } catch {
            // `String(describing:)` rather than `localizedDescription`: the
            // underlying POSIX error is the part worth having, and the
            // localized string drops it.
            Logger(subsystem: "com.rjnr.pocketnode", category: "SyncService").error(
                "could not open the data directory for \(name, privacy: .public): \(String(describing: error), privacy: .public)"
            )
            directory = AppDirectories.url()
                .appendingPathComponent(AppDirectories.folderName(network: name), isDirectory: true)
        }
        return directory.appendingPathComponent("pocket_node.db").path
    }
}

// MARK: - Forgot PIN

extension SyncService: LocalWalletDataErasing {
    /// Stops everything that could still read or write about the wallets:
    /// the watchdog, the activation and the balance read; forgets the active
    /// wallet, the last list and the balance; then has the shared service
    /// drop its slot, its directory and the light client's registered
    /// scripts. The next ``activate(list:force:)`` is a first activation.
    func quiesceForErase() async {
        // Recorded first, for both networks: the light client keeps its
        // registered scripts in its own store, which the erase keeps. This
        // network's flag goes as soon as the empty set lands; the other
        // network's on its node's next ready (`settleScriptClearIfPending`).
        preferences.setScriptClearPending(true, network: .mainnet)
        preferences.setScriptClearPending(true, network: .testnet)
        stopWatchdog()
        activation?.cancel()
        activation = nil
        membershipReregistration?.cancel()
        membershipReregistration = nil
        balanceRead?.cancel()
        balanceRead = nil
        balanceReadToken += 1
        activeWalletId = nil
        reconcileContext.set(walletId: nil)
        activeAddress = nil
        activeScript = nil
        lastList = nil
        lastFingerprint = nil
        lastError = nil
        mode = nil
        isRegistered = false
        balance = BalanceStatus()
        balanceBox.set(BalanceReading())
        cacheEpoch += 1
        knownBalances.removeAll()
        // The erase empties the cache the handoff verified: nothing cached may
        // be read as verified again until a fresh handoff runs.
        await resetVerification()
        do {
            let landed = try await service.clearWallets(nodeReady: nodeReadySnapshot())
            if landed.boolValue { preferences.setScriptClearPending(false, network: network) }
        } catch {
            logger.error("erase: clearing the sync wallets failed: \(error.localizedDescription, privacy: .public)")
        }
    }

    /// Closes the verified-cache handoff without shutting anything down: the
    /// next ``waitForNode()`` runs the epoch check and cleanup again.
    private func resetVerification() async {
        verificationTask?.cancel()
        verificationTask = nil
        verificationReady = false
        await closeChainCacheGate(GateBox(gate: chainCacheGate))
        // A read while the close waited may have started a handoff that the
        // close then emptied: the flag follows the gate, never the other way.
        verificationReady = chainCacheGate.isReady(network: network.name)
    }

    /// Finishes an erase's script clear on this network once its node is
    /// running: a wallet's registration replaces the set, or, with nothing
    /// to register, an empty set is sent. The flag goes only on a clean
    /// answer (``ScriptClearOutcome/cleared``).
    func settleScriptClearIfPending() async {
        guard preferences.isScriptClearPending(network: network), isNodeRunning else { return }
        do {
            let outcome = try await service.settleScriptClear(nodeReady: nodeReadySnapshot())
            if outcome == .cleared { preferences.setScriptClearPending(false, network: network) }
        } catch {
            logger.error("erase: the pending script clear failed: \(error.localizedDescription, privacy: .public)")
        }
    }

    /// Deletes the wallets' rows from this network's database, then from the
    /// other network's, which is never open in this process (a network switch
    /// restarts it), so it is opened, erased the same way and closed.
    /// Contacts are kept in both. A database that is not there is not
    /// created; one that cannot be opened is left as it is (never deleted),
    /// and its network's script clear stays pending. Best effort, logged.
    func eraseLocalData() async {
        await resetVerification()
        do {
            try await LocalWalletDataEraser(database: database).eraseAll()
        } catch {
            logger.error("erase: the local wallet data could not be deleted: \(error.localizedDescription, privacy: .public)")
        }
        // The verified generation described the rows just deleted. Forgetting
        // it makes the next handoff run its cleanup again, on both networks.
        for net in [NetworkType.mainnet, NetworkType.testnet] {
            if let directory = try? AppDirectories.dataDirectory(network: net.name.lowercased()) {
                try? FileManager.default.removeItem(at: directory.appendingPathComponent("verified-chain-generation"))
            }
        }
        let other: NetworkType = network == .mainnet ? .testnet : .mainnet
        let path = Self.databasePath(network: other, in: databaseDirectory)
        guard FileManager.default.fileExists(atPath: path) else { return }
        let otherDatabase = createIosPocketNodeCoreDatabase(path: path, queryContext: SharedRuntime.shared.defaultContext)
        do {
            try await LocalWalletDataEraser(database: otherDatabase).eraseAll()
        } catch {
            preferences.setScriptClearPending(true, network: other)
            logger.error("erase: the other network's wallet data could not be deleted: \(error.localizedDescription, privacy: .public)")
        }
        otherDatabase.close()
    }
}

// MARK: - Removing a wallet

/// Resumes a continuation exactly once, from either of two racing tasks.
/// Main-actor only, so there is no lock.
@MainActor
private final class ResumeOnce {
    private var continuation: CheckedContinuation<Bool, Never>?
    private var tasks: [Task<Void, Never>] = []

    init(_ continuation: CheckedContinuation<Bool, Never>) { self.continuation = continuation }

    /// The two racing tasks, so the loser can be cancelled.
    func track(_ tasks: [Task<Void, Never>]) { self.tasks = tasks }

    func resume(_ finished: Bool) {
        continuation?.resume(returning: finished)
        continuation = nil
        for task in tasks { task.cancel() }
        tasks = []
    }
}

extension SyncService {
    /// The wallet set changed under an unchanged active wallet (one removed,
    /// or one added): pushes the list to the sync engine and WAITS for the
    /// re-registration it asks for, so the node no longer watches a removed
    /// wallet's script by the time this returns. A removal purges the
    /// wallet's rows only after this: a registration still running could
    /// otherwise write rows back after the purge.
    ///
    /// A list the engine already has, or an active wallet with no sync mode
    /// (nothing registered), returns at once.
    ///
    /// Never starts sync: with no active wallet yet (sync was not activated
    /// this launch, so nothing is registered) it does nothing and returns
    /// true. The caller decides whether sync may run (`LaunchGate.maySync`).
    ///
    /// - Returns: true when the registration finished (or there was none),
    ///   false when `timeout` ran out first; the registration carries on.
    @discardableResult
    func applyMembershipChange(_ list: WalletList, timeout: Duration = .seconds(30)) async -> Bool {
        guard activeWalletId != nil else { return true }
        activate(list: list)
        return await Self.waitBounded(for: membershipReregistration, timeout: timeout)
    }

    /// Waits for the activation a wallet swap started, at most `timeout`:
    /// the swap's registration and poll start. Returns true at once when none
    /// is running. A timeout (false) is not an error; the activation carries
    /// on.
    @discardableResult
    func awaitActivation(timeout: Duration = .seconds(30)) async -> Bool {
        await Self.waitBounded(for: activation, timeout: timeout)
    }

    /// Whether the sync layer is off `removedId` and so will not write its
    /// rows again: the activation wait finished, and the wallet it is on is
    /// another one. Sync has no deactivate, so a reroute that never started
    /// it for the new wallet (it may not run) leaves it on the removed one.
    func hasMovedOff(_ removedId: String, activationFinished: Bool) -> Bool {
        activationFinished && activeWalletId != removedId
    }

    /// True when every task finished within one `timeout` for all of them
    /// (tasks that are nil count as finished).
    static func waitBounded(forAll tasks: [Task<Void, Never>?], timeout: Duration) async -> Bool {
        let present = tasks.compactMap { $0 }
        guard !present.isEmpty else { return true }
        let all = Task { @MainActor in
            for task in present { await task.value }
        }
        let ended = await waitBounded(for: all, timeout: timeout)
        if !ended { all.cancel() }
        return ended
    }

    /// True when `task` finished within `timeout` (or there was none).
    private static func waitBounded(for task: Task<Void, Never>?, timeout: Duration) async -> Bool {
        guard let task else { return true }
        return await withCheckedContinuation { (continuation: CheckedContinuation<Bool, Never>) in
            let once = ResumeOnce(continuation)
            let waiter = Task { @MainActor in
                await task.value
                once.resume(true)
            }
            let sleeper = Task { @MainActor in
                try? await Task.sleep(for: timeout)
                guard !Task.isCancelled else { return }
                once.resume(false)
            }
            // The loser is cancelled once the race is decided (the waiter only
            // ends when the awaited task does; the sleeper ends at once).
            once.track([waiter, sleeper])
        }
    }

    /// Seeds `childId`'s start choice (`sync_start`) on the open network for an
    /// account found by discovery, at the LOWER of its parent's start choice,
    /// its parent's sync position (see `SyncPositions.syncPosition`: record,
    /// then cursor) and where
    /// the account's own script scan got to (the light client's live cursor
    /// for the candidate script, else the block it was registered from).
    /// Copying the parent's height outright would skip the blocks between the
    /// two: a candidate is found on its first matching transaction while its
    /// scan can still be far behind the parent's. See ``DiscoveredProgress``.
    ///
    /// A parent with no sync position is measured by its start choice.
    /// Nothing is seeded when the parent has no start, or when neither the
    /// cursor nor the registration start is known: the account then registers
    /// from its copied mode's start. An existing start of the account is only
    /// ever lowered (seeded, then lowered). A manually added account does not
    /// use this. Best effort, logged; the other network's start is not copied
    /// (its database is not open in this process).
    func copyProgress(from parentId: String, to childId: String, accountIndex: Int) async {
        do {
            guard let parentStart = try await startStore.get(walletId: parentId, network: network.name)?.int64Value else { return }
            let slot = try await candidateStore.slotsOf(parentId: parentId).first { Int($0.accountIndex) == accountIndex }
            var cursor: KotlinLong?
            if let slot {
                cursor = try? await service.scriptCursor(scriptArgs: slot.scriptArgs)
            }
            // The parent's position by the one resume rule (the proven sync
            // record, else its cursor).
            // Best effort: with no parent in the wallet list or no readable
            // lock, nothing is copied and the account registers from its
            // copied mode's start, as when the parent has no start.
            guard let parent = lastList?.records.first(where: { $0.id == parentId }) else {
                logger.info("sub-account: the parent is not in the wallet list; the account's progress was not copied")
                return
            }
            guard let parentLock = AddressUtils.shared.parseAddress(
                address: network == .mainnet ? parent.mainnetAddress : parent.testnetAddress
            ) else {
                logger.info("sub-account: the parent's address does not decode; the account's progress was not copied")
                return
            }
            let parentPosition = try await coordinator.syncPositions.syncPosition(
                walletId: parentId, network: network, script: parentLock
            )
            // With no record and no cursor the parent's start choice stands
            // in: the migration folded the old saved point into it, so it is
            // never above it.
            guard let start = DiscoveredProgress.shared.childStart(
                parentPosition: KotlinLong(longLong: parentPosition?.block ?? parentStart),
                cursor: cursor,
                registeredFromBlock: slot?.registeredFromBlock ?? 0
            )?.int64Value else { return }
            let childStart = min(parentStart, start)
            let now = Int64((Date().timeIntervalSince1970 * 1000).rounded())
            try await startStore.seed(walletId: childId, network: network.name, block: childStart, ts: now)
            _ = try await startStore.lower(walletId: childId, network: network.name, block: childStart, ts: now)
        } catch {
            logger.error("sub-account: the account's progress could not be copied: \(error.localizedDescription, privacy: .public)")
        }
    }

    private static func scanNotNeededKey(_ walletId: String) -> String { "pocketnode.discovery.noScan.\(walletId)" }

    /// Remembers that a created wallet needs no "Scan for accounts".
    func markScanNotNeeded(_ walletId: String) {
        UserDefaults.standard.set(true, forKey: Self.scanNotNeededKey(walletId))
    }

    /// Whether ``markScanNotNeeded(_:)`` was called for `walletId`.
    func isScanNotNeeded(_ walletId: String) -> Bool {
        UserDefaults.standard.bool(forKey: Self.scanNotNeededKey(walletId))
    }

    /// Deletes one removed wallet's rows from this network's database and
    /// from the other network's (never open in this process, so it is
    /// opened, erased and closed). `header_cache` and contacts are kept.
    ///
    /// - Returns: the networks (`"mainnet"`, `"testnet"`) now clean. The
    ///   other network's database not being there counts as clean (it is
    ///   not created for this); one that cannot be opened or erased is left
    ///   as it is and not reported, so the caller tries again later.
    func purgeWallet(_ walletId: String) async -> Set<String> {
        // The remembered "last known" figure goes with the rows: if this id
        // ever returns to the list, the deleted wallet's number must not be
        // shown for it. Dropped again after the erase, because a preload that
        // read the row before it was deleted can land while the erase runs.
        knownBalances[walletId] = nil
        defer { knownBalances[walletId] = nil }
        var clean: Set<String> = []
        do {
            try await LocalWalletDataEraser(database: database).eraseWallet(walletId: walletId)
            clean.insert(network.name.lowercased())
        } catch {
            logger.error("purge: the wallet's rows could not be deleted: \(error.localizedDescription, privacy: .public)")
        }
        let other: NetworkType = network == .mainnet ? .testnet : .mainnet
        let path = Self.databasePath(network: other, in: databaseDirectory)
        guard FileManager.default.fileExists(atPath: path) else {
            clean.insert(other.name.lowercased())
            return clean
        }
        let otherDatabase = createIosPocketNodeCoreDatabase(path: path, queryContext: SharedRuntime.shared.defaultContext)
        do {
            try await LocalWalletDataEraser(database: otherDatabase).eraseWallet(walletId: walletId)
            clean.insert(other.name.lowercased())
        } catch {
            logger.error("purge: the other network's rows could not be deleted: \(error.localizedDescription, privacy: .public)")
        }
        otherDatabase.close()
        return clean
    }
}

// MARK: - Sub-account discovery

extension SyncService {
    /// Records `parentId`'s discovery candidates (state pending) in the open
    /// network's database and in the other network's, so either network finds
    /// the accounts once its wallet has synced. Insert-ignore: a repeat never
    /// resets a found or restored slot. Best effort and logged: a failure on
    /// either database leaves that network to "Scan for accounts".
    ///
    /// Account-axis slots only. Nothing here, or anywhere on iOS, writes
    /// chain-axis (gap-limit) slots, which keeps the registered candidate
    /// scripts at five per parent.
    func recordCandidates(parentId: String, candidates: [DiscoveryCandidate]) async {
        guard !candidates.isEmpty else { return }
        let pending = SubAccountCandidateRecord.companion.STATE_PENDING
        let records = candidates.map {
            SubAccountCandidateRecord(
                parentWalletId: parentId,
                derivationPath: $0.derivationPath,
                accountIndex: Int32($0.accountIndex),
                scriptArgs: $0.scriptArgs,
                state: pending,
                registeredFromBlock: 0
            )
        }
        let now = Int64((Date().timeIntervalSince1970 * 1000).rounded())
        await onBothCandidateStores(creatingTheOther: true, doing: "record") { store in
            try await store.recordSlots(candidates: records, createdAt: now)
        }
    }

    /// Marks `parentId`'s candidate at `accountIndex` restored on both
    /// networks (the account is a wallet now). Best effort.
    func markCandidateRestored(parentId: String, accountIndex: Int) async {
        await setCandidateState(
            parentId: parentId, accountIndex: accountIndex,
            state: SubAccountCandidateRecord.companion.STATE_RESTORED, doing: "mark restored"
        )
    }

    /// Puts `parentId`'s candidate at `accountIndex` back to pending on both
    /// networks, for a removed account that discovery can find again. Best
    /// effort.
    func resetCandidate(parentId: String, accountIndex: Int) async {
        await setCandidateState(
            parentId: parentId, accountIndex: accountIndex,
            state: SubAccountCandidateRecord.companion.STATE_PENDING, doing: "reset"
        )
    }

    /// Every candidate found to have activity on the open network. Only the
    /// open network: the other one's database is not read, so its stale state
    /// can never leave a banner here.
    func foundCandidates() async -> [FoundCandidate] {
        do {
            return try await candidateStore.slotsIn(state: SubAccountCandidateRecord.companion.STATE_FOUND)
                .map { FoundCandidate(parentId: $0.parentWalletId, accountIndex: Int($0.accountIndex)) }
        } catch {
            logger.error("discovery: found candidates unreadable: \(error.localizedDescription, privacy: .public)")
            return []
        }
    }

    #if DEBUG
    /// `POCKETNODE_UITEST_FOUND_CANDIDATES=1,2` makes the pending slots at
    /// those account indices FOUND on the open network, standing in for the
    /// light client scanning real history, which an offline UI test has not
    /// got. Debug-only, and a no-op on every other launch.
    func promoteCandidatesForTestingIfRequested() async {
        guard let raw = ProcessInfo.processInfo.environment["POCKETNODE_UITEST_FOUND_CANDIDATES"] else { return }
        let indices = Set(raw.split(separator: ",").compactMap { Int($0) })
        let pending = SubAccountCandidateRecord.companion.STATE_PENDING
        let foundState = SubAccountCandidateRecord.companion.STATE_FOUND
        guard let slots = try? await candidateStore.slotsIn(state: pending) else { return }
        for slot in slots where indices.contains(Int(slot.accountIndex)) {
            try? await candidateStore.moveSlot(parentId: slot.parentWalletId, derivationPath: slot.derivationPath, state: foundState)
        }
    }
    #endif

    /// Whether any candidate is recorded for `parentId` on the open network.
    /// True when the read fails, so a broken read never offers a scan.
    func hasCandidates(parentId: String) async -> Bool {
        do {
            return !(try await candidateStore.slotsOf(parentId: parentId)).isEmpty
        } catch {
            logger.error("discovery: candidates unreadable: \(error.localizedDescription, privacy: .public)")
            return true
        }
    }

    private func setCandidateState(parentId: String, accountIndex: Int, state: String, doing label: String) async {
        let path = "m/44'/309'/\(accountIndex)'/0/0"
        await onBothCandidateStores(creatingTheOther: false, doing: label) { store in
            try await store.moveSlot(parentId: parentId, derivationPath: path, state: state)
        }
    }

    /// Runs `body` against the open network's candidate store and the other
    /// network's (never open in this process, so it is opened, used and
    /// closed, as ``purgeWallet(_:)`` does). A database that cannot be
    /// reached is logged and skipped, never thrown. The other network's file
    /// is created only when `creatingTheOther` says a write needs it.
    private func onBothCandidateStores(
        creatingTheOther: Bool,
        doing label: String,
        _ body: (RoomKmpSubAccountCandidateStore) async throws -> Void
    ) async {
        do {
            try await body(candidateStore)
        } catch {
            logger.error("discovery: \(label, privacy: .public) failed on this network: \(error.localizedDescription, privacy: .public)")
        }
        let other: NetworkType = network == .mainnet ? .testnet : .mainnet
        let path = Self.databasePath(network: other, in: databaseDirectory)
        guard creatingTheOther || FileManager.default.fileExists(atPath: path) else { return }
        let otherDatabase = createIosPocketNodeCoreDatabase(path: path, queryContext: SharedRuntime.shared.defaultContext)
        do {
            try await body(RoomKmpSubAccountCandidateStore(dao: otherDatabase.subAccountCandidates()))
        } catch {
            logger.error("discovery: \(label, privacy: .public) failed on the other network: \(error.localizedDescription, privacy: .public)")
        }
        otherDatabase.close()
    }
}

/// Room dispatches and serializes its transaction on its own query context.
/// This immutable adapter carries only that thread-safe DAO across SKIE's
/// nonisolated async boundary; it owns no mutable Swift state.
private final class VerificationCacheCleanup: @unchecked Sendable {
    private let dao: any VerificationCacheRoomDao

    init(dao: any VerificationCacheRoomDao) { self.dao = dao }

    func invalidate(network: String, generation: String, modeStarts: [String: KotlinLong]) async throws {
        try await dao.invalidate(network: network, generation: generation, modeStarts: modeStarts)
    }
}

/// Room queries run on its own query context and the DAO is thread-safe.
/// The immutable adapter bridges SKIE's nonisolated async methods without
/// sharing mutable Swift state or declaring every DAO implementation Sendable.
private final class HistoryRecoveryBookkeeping: @unchecked Sendable {
    private let dao: any HistoryRecoveryRoomDao

    init(dao: any HistoryRecoveryRoomDao) { self.dao = dao }

    func generation(network: String) async throws -> String? {
        try await dao.generation(network: network)
    }

    func recordEpoch(network: String, generation: String) async throws {
        try await dao.recordEpoch(network: network, generation: generation)
    }
}

// MARK: - Restore hint inputs (#559)

extension SyncService: RestoreHintSources {
    var restoreHintNetwork: NetworkType { network }

    /// The node's tip after a fresh read, or nil while it has none.
    func restoreHintTip() async -> RestoreHintTip? {
        guard verificationReady else { return nil }
        if lightClient.status == .running {
            await lightClient.refresh()
        }
        guard verificationReady else { return nil }
        let height = Int64(lightClient.tipNumber)
        let hash = lightClient.tipHash
        guard height > 0, !hash.isEmpty else { return nil }
        return RestoreHintTip(height: height, hash: hash)
    }

    /// The saved light start, lowered to the light client's sync record when
    /// the shared core has one for this wallet (sync diet step 3a).
    func restoreHintLightStart(walletId: String) async -> Int64? {
        guard verificationReady else { return nil }
        do {
            let lightStart = try await startStore.get(walletId: walletId, network: network.name)
            guard verificationReady else { return nil }
            return service.coverageStartFor(
                walletId: walletId,
                network: network,
                lightStart: lightStart
            )?.int64Value
        } catch {
            logger.error("restore hint: sync progress unreadable: \(error.localizedDescription, privacy: .public)")
            return nil
        }
    }

    func restoreHintBlockNumbers(walletId: String) async -> [String] {
        guard verificationReady else { return [] }
        do {
            let numbers = try await transactions.getBlockNumbers(walletId: walletId, network: network.name)
            guard verificationReady else { return [] }
            return numbers
        } catch {
            logger.error("restore hint: block numbers unreadable: \(error.localizedDescription, privacy: .public)")
            return []
        }
    }
}

/// The Kotlin gate crosses from the main actor to the suspend `close()`, which
/// runs off it. The gate keeps its state in one immutable snapshot and a mutex,
/// so it is safe to hand over; this box says so to the compiler, as
/// `SharedSendable.swift` does for the other shared objects.
/// The balance cache and a read out of it, for the same reason as ``GateBox``:
/// the read runs off the main actor and its answer comes back to it.
private struct CacheBox: @unchecked Sendable {
    let store: RoomKmpBalanceCache
}

private struct CachedReading: @unchecked Sendable {
    let response: BalanceResponse?
}

private func readCachedBalance(_ box: CacheBox, network: String, walletId: String) async -> CachedReading {
    CachedReading(response: try? await box.store.getCachedBalance(network: network, walletId: walletId))
}

private struct GateBox: @unchecked Sendable {
    let gate: RoomKmpChainCacheGate
}

/// Marks the network verified under the gate's lock. False when a close was
/// requested after the handoff's token was read.
private func markGateVerified(_ box: GateBox, network: String, token: Int64) async -> Bool {
    (try? await box.gate.markVerified(network: network, token: token))?.boolValue ?? false
}

/// Waits for a cache commit already inside its transaction, then closes the gate.
private func closeChainCacheGate(_ box: GateBox) async {
    try? await box.gate.close()
}

/// Whether the activity feed's join finished without error; written by the join task, read once it ended.
private final class FeedJoinOutcome: @unchecked Sendable {
    var joined = false
}
