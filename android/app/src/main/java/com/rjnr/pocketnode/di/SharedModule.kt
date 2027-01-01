package com.rjnr.pocketnode.di

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.AppStatePreferences
import com.rjnr.pocketnode.core.prefs.NetworkPreferences
import com.rjnr.pocketnode.core.prefs.NetworkServicesPreferences
import com.rjnr.pocketnode.core.prefs.NotificationPreferences
import com.rjnr.pocketnode.core.prefs.SyncPreferences
import com.rjnr.pocketnode.core.prefs.UiPreferences
import com.rjnr.pocketnode.data.contacts.ContactRepository
import com.rjnr.pocketnode.data.contacts.ContactStore
import com.rjnr.pocketnode.data.contacts.RoomContactStore
import com.rjnr.pocketnode.data.database.dao.ContactDao
import com.rjnr.pocketnode.data.diagnostics.ErrorJournal
import com.rjnr.pocketnode.data.diagnostics.FileJournalStorage
import com.rjnr.pocketnode.data.wallet.WalletRepository
import com.rjnr.pocketnode.data.gateway.AndroidLightClientApi
import com.rjnr.pocketnode.data.gateway.DaoDepositReader
import com.rjnr.pocketnode.data.gateway.DaoGateway
import com.rjnr.pocketnode.data.gateway.ChainCacheGate
import com.rjnr.pocketnode.data.gateway.DaoRecoveryView
import com.rjnr.pocketnode.data.gateway.DaoHeaderResolver
import com.rjnr.pocketnode.data.gateway.DaoSyncManager
import com.rjnr.pocketnode.data.gateway.JniLightClient
import com.rjnr.pocketnode.data.gateway.JniScanLimitsApplier
import com.rjnr.pocketnode.data.gateway.ScanLimitsApplier
import com.rjnr.pocketnode.data.gateway.LedgerReader
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.LightClientReadOnly
import com.rjnr.pocketnode.data.gateway.NativeLightClient
import com.rjnr.pocketnode.data.gateway.StartupReconciler
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.TipSource
import com.rjnr.pocketnode.data.send.SendPipeline
import com.rjnr.pocketnode.data.storage.BalanceCache
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.core.time.TimeZoneOffset
import com.rjnr.pocketnode.data.events.ChainEventDetector
import com.rjnr.pocketnode.data.events.ChainEventStore
import com.rjnr.pocketnode.data.events.DefaultWalletEventCleanup
import com.rjnr.pocketnode.data.events.WalletEventCleanup
import com.rjnr.pocketnode.data.sync.CatchUp
import com.rjnr.pocketnode.data.storage.DaoCellStore
import com.rjnr.pocketnode.data.storage.RoomChainEventStore
import com.rjnr.pocketnode.data.storage.HeaderCache
import com.rjnr.pocketnode.data.storage.PendingBroadcastStore
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.RoomBalanceCache
import com.rjnr.pocketnode.data.storage.RoomDaoCellStore
import com.rjnr.pocketnode.data.storage.RoomHeaderCache
import com.rjnr.pocketnode.data.storage.RoomPendingBroadcastStore
import com.rjnr.pocketnode.data.storage.RoomPendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.RoomPendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.RoomSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.RoomKmpSyncStartStore
import com.rjnr.pocketnode.data.storage.RoomTransactionStore
import com.rjnr.pocketnode.data.storage.RoomWalletRegistry
import com.rjnr.pocketnode.data.storage.SubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.SyncStartStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.storage.WalletRegistry
import com.rjnr.pocketnode.data.sync.BroadcastWatchdog
import com.rjnr.pocketnode.data.sync.LightClientInputConflictProbe
import com.rjnr.pocketnode.data.sync.LightClientRebroadcaster
import com.rjnr.pocketnode.data.sync.LifecycleProvider
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.sync.state.SyncRecordStarts
import com.rjnr.pocketnode.data.sync.state.SyncStateCache
import com.rjnr.pocketnode.data.sync.TransactionStatusGateway
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.validation.NetworkValidator
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import com.rjnr.pocketnode.util.AndroidLogger
import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import java.io.File
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json

/**
 * Providers for classes that live in the shared KMP module (D0 in docs/IOS_M1_DESIGN.md):
 * shared classes carry no Hilt annotations; this module wires them for Android.
 */
@Module
@InstallIn(SingletonComponent::class)
object SharedModule {

    @Provides
    @Singleton
    fun provideLogger(): Logger = AndroidLogger()

    @Provides
    @Singleton
    fun provideNetworkValidator(): NetworkValidator = NetworkValidator()

    @Provides
    @Singleton
    fun provideTransactionBuilder(
        networkValidator: NetworkValidator,
        logger: Logger,
    ): TransactionBuilder = TransactionBuilder(networkValidator, logger)

    /**
     * The shared light-client seam. `AndroidLightClientApi` is a pure
     * passthrough to the JNI object, so injecting this changes nothing about
     * how the app talks to the node; it just lets shared code do the same.
     */
    @Provides
    @Singleton
    fun provideLightClientApi(impl: AndroidLightClientApi): LightClientApi = impl

    /** The raw JNI surface behind that seam; see [NativeLightClient]. */
    @Provides
    @Singleton
    fun provideNativeLightClient(impl: JniLightClient): NativeLightClient = impl

    @Provides
    @Singleton
    fun provideScanLimitsApplier(impl: JniScanLimitsApplier): ScanLimitsApplier = impl

    /**
     * The shared sync engine: the poll loop, the progress tracker and
     * the account-status derivation, all in `commonMain`. It constructs its own
     * [com.rjnr.pocketnode.data.gateway.SyncPoller], so nothing else provides
     * one. The clock is left at its `SystemClock` default; only tests inject.
     *
     * `queryContext` is passed explicitly because the engine cannot name
     * `Dispatchers.IO` from `commonMain`. Without it the blocking JNI reads in
     * `readChainSyncState` would land on `Dispatchers.Default`, where they
     * would occupy a CPU-sized pool; every caller on this side (the repository
     * scope and `SyncCatchUpWorker`) ran them on IO before the extraction.
     */
    @Provides
    @Singleton
    fun provideSyncEngine(
        lightClient: LightClientApi,
        syncPreferences: SyncPreferences,
        json: Json,
        logger: Logger,
        startStore: SyncStartStore,
    ): SyncEngine = SyncEngine(
        lightClient,
        syncPreferences,
        json,
        logger,
        queryContext = Dispatchers.IO,
        startStore = startStore,
    )

    /** The engine's own cache of the light client's sync record, for readers outside the engine. */
    @Provides
    @Singleton
    fun provideSyncStateCache(syncEngine: SyncEngine): SyncStateCache = syncEngine.syncStateCache

    /**
     * The progress baseline and restore hint coverage rule over the engine's
     * cached sync record (sync diet step 3a). The engine's own instance, so
     * the cache the poll fills is the one this reads.
     */
    @Provides
    @Singleton
    fun provideSyncRecordStarts(syncEngine: SyncEngine): SyncRecordStarts = syncEngine.recordStarts

    // --- Storage seams ---
    // Four narrow interfaces over the app's Room DAOs, so the shared sync code
    // can read and write the same tables without a Room dependency of its own.
    // iOS binds them in a later M3 issue; nothing in AppContainer.swift
    // implements them yet.

    /** The wallets' start choices, over the app's `sync_start` table (sync diet step 4). */
    @Provides
    @Singleton
    fun provideSyncStartStore(database: com.rjnr.pocketnode.data.database.AppDatabase): SyncStartStore =
        RoomKmpSyncStartStore(database.syncStartDao())

    @Provides
    @Singleton
    fun provideWalletRegistry(impl: RoomWalletRegistry): WalletRegistry = impl

    @Provides
    @Singleton
    fun provideSubAccountCandidateStore(
        impl: RoomSubAccountCandidateStore,
    ): SubAccountCandidateStore = impl

    /**
     * The sub-account discovery reconciler (#82 phase 2), shared since the
     * iOS discovery work. Same wiring as before the move: the candidate store,
     * the logger and the JNI activity probe [AppModule] provides.
     */
    @Provides
    @Singleton
    fun provideSubAccountReconciler(
        candidates: SubAccountCandidateStore,
        logger: com.rjnr.pocketnode.core.log.Logger,
        probe: com.rjnr.pocketnode.data.wallet.SubAccountActivityProbe,
    ): com.rjnr.pocketnode.data.wallet.SubAccountReconciler =
        com.rjnr.pocketnode.data.wallet.SubAccountReconciler(candidates, logger, probe)

    @Provides
    @Singleton
    fun provideTransactionStore(impl: RoomTransactionStore): TransactionStore = impl

    // --- Storage seams, continued ---
    // Three more, for the balance cache, the header cache and the broadcast
    // state the read path and the cold-start reconcile consult.

    @Provides
    @Singleton
    fun provideBalanceCache(impl: RoomBalanceCache): BalanceCache = impl

    @Provides
    @Singleton
    fun provideHeaderCache(impl: RoomHeaderCache): HeaderCache = impl

    @Provides
    @Singleton
    fun providePendingBroadcastStore(
        impl: RoomPendingBroadcastStore,
    ): PendingBroadcastStore = impl

    // --- DAO storage seams ---
    // The three DAO tables the shared DAO read side writes through, over the
    // app's existing Room DAOs. Headers reuse the HeaderCache binding above.

    @Provides
    @Singleton
    fun provideDaoCellStore(impl: RoomDaoCellStore): DaoCellStore = impl

    @Provides
    @Singleton
    fun providePendingDaoUnlockStore(impl: RoomPendingDaoUnlockStore): PendingDaoUnlockStore = impl

    @Provides
    @Singleton
    fun providePendingDaoWithdrawStore(impl: RoomPendingDaoWithdrawStore): PendingDaoWithdrawStore = impl

    // --- Background events ---
    // The detector's store. Bound for the detector to inject once a trigger exists; nothing calls it yet.

    @Provides
    @Singleton
    fun provideChainEventStore(impl: RoomChainEventStore): ChainEventStore = impl

    /**
     * The background event detector. The blocking bridge reads run on IO, as every other
     * shared reader here does.
     */
    @Provides
    @Singleton
    fun provideChainEventDetector(
        store: ChainEventStore,
        lightClient: LightClientApi,
        daoCells: DaoCellStore,
        pendingDaoUnlocks: PendingDaoUnlockStore,
        json: Json,
        logger: Logger,
    ): ChainEventDetector = ChainEventDetector(
        store, lightClient, daoCells, pendingDaoUnlocks, json, logger, SystemClock,
        queryContext = Dispatchers.IO,
    )

    /** The bounded read-only wait the catch-up worker uses, polling every 5 s like the loop it replaced. */
    @Provides
    @Singleton
    fun provideCatchUp(
        lightClient: LightClientApi,
        json: Json,
        logger: Logger,
    ): CatchUp = CatchUp(lightClient, json, logger, SystemClock, pollMs = 5_000, queryContext = Dispatchers.IO)

    @Provides
    @Singleton
    fun provideWalletEventCleanup(impl: DefaultWalletEventCleanup): WalletEventCleanup = impl

    @Provides
    @Singleton
    fun provideClock(): com.rjnr.pocketnode.core.time.Clock = SystemClock

    // --- DAO read side ---
    // Moved to commonMain without their @Singleton/@Inject, so the bindings
    // move here. The clocks stay at their SystemClock defaults.

    /** The DAO caches, over the three DAO stores and the header cache above. */
    @Provides
    @Singleton
    fun provideDaoSyncManager(
        daoCells: DaoCellStore,
        headerCache: HeaderCache,
        pendingDaoUnlocks: PendingDaoUnlockStore,
        pendingDaoWithdraws: PendingDaoWithdrawStore,
        logger: Logger,
        verificationCacheGate: ChainCacheGate,
    ): DaoSyncManager = DaoSyncManager(
        daoCells,
        headerCache,
        pendingDaoUnlocks,
        pendingDaoWithdraws,
        logger,
        verificationCacheGate,
    )

    @Provides
    @Singleton
    fun provideDaoHeaderResolver(
        json: Json,
        daoSyncManager: DaoSyncManager,
        lightClient: LightClientApi,
        logger: Logger,
    ): DaoHeaderResolver = DaoHeaderResolver(json, daoSyncManager, lightClient, logger)

    @Provides
    @Singleton
    fun provideDaoDepositReader(
        json: Json,
        daoHeaderResolver: DaoHeaderResolver,
        lightClient: LightClientApi,
        logger: Logger,
        recovery: DaoRecoveryView,
        ledgerReader: LedgerReader,
    ): DaoDepositReader = DaoDepositReader(json, daoHeaderResolver, lightClient, logger, recovery, ledgerReader)

    // --- Verified chain cache and withdrawal recovery ---
    // The shared DAO classes see the app's VerificationCacheGate and
    // DaoRecoveryCoordinator through these two seams. Same instances, so the
    // behaviour is the gate's and the coordinator's own.

    @Provides
    @Singleton
    fun provideChainCacheGate(
        gate: com.rjnr.pocketnode.data.gateway.VerificationCacheGate,
    ): ChainCacheGate = gate

    @Provides
    @Singleton
    fun provideDaoRecoveryView(
        coordinator: com.rjnr.pocketnode.data.gateway.DaoRecoveryCoordinator,
    ): DaoRecoveryView = com.rjnr.pocketnode.data.gateway.AndroidDaoRecoveryView(coordinator)

    /**
     * `queryContext` is passed explicitly: every read here used to force
     * `Dispatchers.IO`, which `commonMain` cannot name.
     */
    @Provides
    @Singleton
    fun provideLightClientReadOnly(
        lightClient: LightClientApi,
        json: Json,
        logger: Logger,
    ): LightClientReadOnly = LightClientReadOnly(
        lightClient,
        json,
        logger,
        queryContext = Dispatchers.IO,
    )

    /**
     * The shared read path: balance, live cells, history and the
     * status of one transaction, all in `commonMain` over the seams above.
     *
     * `queryContext` is passed explicitly for the same reason
     * [provideSyncEngine] passes it: `commonMain` cannot name `Dispatchers.IO`,
     * and the one read that hops dispatchers here (the readiness probe) went
     * through `LightClientReadOnly`, which forces IO.
     */
    @Provides
    @Singleton
    fun provideLedgerReader(
        lightClient: LightClientApi,
        balanceCache: BalanceCache,
        transactionStore: TransactionStore,
        headerCache: HeaderCache,
        walletRegistry: WalletRegistry,
        candidates: SubAccountCandidateStore,
        syncPreferences: SyncPreferences,
        uiPreferences: UiPreferences,
        json: Json,
        logger: Logger,
    ): LedgerReader = LedgerReader(
        lightClient,
        balanceCache,
        transactionStore,
        headerCache,
        walletRegistry,
        candidates,
        syncPreferences,
        uiPreferences,
        json,
        logger,
        queryContext = Dispatchers.IO,
    )

    /**
     * The shared cold-start reconcile. It used to carry `@Singleton`
     * and `@Inject` itself; in `commonMain` it carries neither, so the binding
     * moves here.
     */
    @Provides
    @Singleton
    fun provideStartupReconciler(
        pendingBroadcasts: PendingBroadcastStore,
        transactions: TransactionStore,
        logger: Logger,
    ): StartupReconciler = StartupReconciler(pendingBroadcasts, transactions, logger)

    /**
     * The shared send path: preview, build, reserve, broadcast, retry.
     *
     * It owns the send mutex and the session-broadcast set, so there must be
     * exactly one of these per process — a second instance would reintroduce
     * the concurrent-selection race the mutex exists to close.
     *
     * `queryContext` is passed explicitly for the same reason
     * [provideSyncEngine] passes it: the one dispatcher hop in the pipeline is
     * the tip read, which went through `LightClientReadOnly` and forced IO.
     */
    @Provides
    @Singleton
    fun provideSendPipeline(
        lightClient: LightClientApi,
        transactionBuilder: TransactionBuilder,
        ledger: LedgerReader,
        pendingBroadcasts: PendingBroadcastStore,
        transactions: TransactionStore,
        syncEngine: SyncEngine,
        syncCoordinator: SyncCoordinator,
        uiPreferences: UiPreferences,
        json: Json,
        logger: Logger,
        recovery: com.rjnr.pocketnode.data.gateway.DaoRecoveryCoordinator,
        inFlight: com.rjnr.pocketnode.data.send.InFlightSends,
    ): SendPipeline = SendPipeline(
        lightClient,
        transactionBuilder,
        ledger,
        pendingBroadcasts,
        transactions,
        syncEngine,
        syncCoordinator,
        uiPreferences,
        json,
        logger,
        inputAuthorizer = recovery,
        queryContext = Dispatchers.IO,
        inFlight = inFlight,
    )

    /** The hashes the send pipeline is still submitting, read by the watchdog; one per process. */
    @Provides
    @Singleton
    fun provideInFlightSends(): com.rjnr.pocketnode.data.send.InFlightSends =
        com.rjnr.pocketnode.data.send.InFlightSends()

    /**
     * The DAO send side: deposit, phase-1 withdraw and phase-2 unlock, plus the
     * deposit list with its pending-marker overlays. The markers and the cached
     * transaction status go through the Room-backed stores above; the clock
     * stays at its SystemClock default.
     */
    @Provides
    @Singleton
    fun provideDaoGateway(
        pendingDaoWithdraws: PendingDaoWithdrawStore,
        pendingDaoUnlocks: PendingDaoUnlockStore,
        transactionStore: TransactionStore,
        daoSyncManager: DaoSyncManager,
        daoDepositReader: DaoDepositReader,
        daoHeaderResolver: DaoHeaderResolver,
        lightClient: LightClientReadOnly,
        lightClientApi: LightClientApi,
        transactionBuilder: TransactionBuilder,
        sendPipeline: SendPipeline,
        logger: Logger,
        daoCells: DaoCellStore,
        headerCache: HeaderCache,
        verificationCacheGate: ChainCacheGate,
        recovery: DaoRecoveryView,
        pendingBroadcasts: PendingBroadcastStore,
    ): DaoGateway = DaoGateway(
        pendingDaoWithdraws,
        pendingDaoUnlocks,
        transactionStore,
        daoSyncManager,
        daoDepositReader,
        daoHeaderResolver,
        lightClient,
        lightClientApi,
        transactionBuilder,
        sendPipeline,
        logger,
        daoCells,
        headerCache,
        verificationCacheGate,
        recovery,
        pendingBroadcasts,
    )

    /**
     * The shared broadcast watchdog. It used to carry `@Singleton` and
     * a second `@Inject` constructor that filled in `Dispatchers.IO`; in
     * `commonMain` it carries neither, so both move here.
     */
    @Provides
    @Singleton
    fun provideBroadcastWatchdog(
        pendingBroadcasts: PendingBroadcastStore,
        statusGateway: TransactionStatusGateway,
        transactions: TransactionStore,
        tipSource: TipSource,
        lifecycleProvider: LifecycleProvider,
        logger: Logger,
        lightClient: LightClientApi,
        inFlight: com.rjnr.pocketnode.data.send.InFlightSends,
    ): BroadcastWatchdog = BroadcastWatchdog(
        pendingBroadcasts,
        statusGateway,
        transactions,
        tipSource,
        lifecycleProvider,
        Dispatchers.IO,
        logger,
        rebroadcaster = LightClientRebroadcaster(lightClient, Dispatchers.IO),
        conflictProbe = LightClientInputConflictProbe(lightClient, Dispatchers.IO, logger),
        inFlight = inFlight,
    )

    /**
     * The shared multi-wallet script registration: the BALANCED
     * filter, the per-wallet start blocks and the gap-limit candidate
     * registration, all in `commonMain` over the four storage seams above.
     *
     * `queryContext` is passed explicitly for the same reason [provideSyncEngine]
     * passes it: `commonMain` cannot name `Dispatchers.IO`, and every blocking
     * light-client call this coordinator makes ran on IO before the extraction.
     */
    @Provides
    @Singleton
    fun provideSyncCoordinator(
        walletRegistry: WalletRegistry,
        syncStartStore: SyncStartStore,
        subAccountCandidateStore: SubAccountCandidateStore,
        transactionStore: TransactionStore,
        lightClient: LightClientApi,
        syncPreferences: SyncPreferences,
        json: Json,
        logger: Logger,
        database: com.rjnr.pocketnode.data.database.AppDatabase,
        syncEngine: SyncEngine,
    ): SyncCoordinator = SyncCoordinator(
        walletRegistry,
        syncStartStore,
        subAccountCandidateStore,
        transactionStore,
        lightClient,
        syncPreferences,
        json,
        logger,
        queryContext = Dispatchers.IO,
        historyRecovery = database.historyRecovery(),
        syncStateCache = syncEngine.syncStateCache,
    )

    /**
     * The one rule for where a wallet resumes syncing (sync diet step 4),
     * the coordinator's own instance so every caller shares it.
     */
    @Provides
    @Singleton
    fun provideSyncPositions(coordinator: SyncCoordinator): com.rjnr.pocketnode.data.sync.state.SyncPositions =
        coordinator.syncPositions

    // --- Preference domains (#461) ---
    // One SharedPreferences-backed object behind six narrow interfaces, so a
    // consumer depends on the settings it actually touches. iOS binds the same
    // four interfaces to a UserDefaults implementation in AppContainer.swift.

    @Provides
    @Singleton
    fun provideSyncPreferences(prefs: WalletPreferences): SyncPreferences = prefs

    @Provides
    @Singleton
    fun provideUiPreferences(prefs: WalletPreferences): UiPreferences = prefs

    @Provides
    @Singleton
    fun provideNetworkPreferences(prefs: WalletPreferences): NetworkPreferences = prefs

    @Provides
    @Singleton
    fun provideAppStatePreferences(prefs: WalletPreferences): AppStatePreferences = prefs

    @Provides
    @Singleton
    fun provideNotificationPreferences(prefs: WalletPreferences): NotificationPreferences = prefs

    @Provides
    @Singleton
    fun provideNetworkServicesPreferences(prefs: WalletPreferences): NetworkServicesPreferences = prefs

    @Provides
    @Singleton
    fun provideContactStore(dao: ContactDao): ContactStore = RoomContactStore(dao)

    @Provides
    @Singleton
    fun provideContactRepository(
        store: ContactStore,
        walletRepository: WalletRepository,
        logger: Logger,
    ): ContactRepository = ContactRepository(
        store = store,
        activeWalletId = walletRepository::activeWalletIdSnapshot,
        logger = logger,
        clock = SystemClock,
        newId = { java.util.UUID.randomUUID().toString() },
    )

    /**
     * Same file the Android-only journal used, so entries recorded before the journal moved to
     * the shared core still show on Node Status.
     */
    @Provides
    @Singleton
    fun provideErrorJournal(
        @ApplicationContext context: Context,
        logger: Logger,
    ): ErrorJournal = ErrorJournal(
        storage = FileJournalStorage(File(context.filesDir, FileJournalStorage.FILE_NAME)),
        clock = SystemClock,
        logger = logger,
        timeZone = TimeZoneOffset { atMs -> java.util.TimeZone.getDefault().getOffset(atMs).toLong() },
    )
}
