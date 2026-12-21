package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.BuildConfig
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.DatabaseMaintenanceUtil
import com.rjnr.pocketnode.data.database.dao.SyncProgressDao
import com.rjnr.pocketnode.data.database.dao.WalletDao
import com.rjnr.pocketnode.data.database.entity.PendingBroadcastEntity
import com.rjnr.pocketnode.data.database.entity.SyncProgressEntity
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import com.rjnr.pocketnode.data.gateway.models.*
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.storage.toRecord
import com.rjnr.pocketnode.data.sync.state.SyncStateCheckInputs
import com.rjnr.pocketnode.data.sync.contract.SyncServiceCommands
import com.rjnr.pocketnode.data.migration.WalletMigrationHelper
import com.rjnr.pocketnode.data.transaction.PrivateKeySigner
import com.rjnr.pocketnode.data.send.SendContext
import com.rjnr.pocketnode.data.send.SendPipeline
import com.rjnr.pocketnode.data.transaction.RecipientOutput
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.transaction.TransferPlan
import com.rjnr.pocketnode.data.wallet.GapLimitResolution
import com.rjnr.pocketnode.data.wallet.GapLimitStatus
import com.rjnr.pocketnode.data.wallet.GapLimitSweepPreview
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.WalletInfo
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.nervosnetwork.ckblightclient.LightClientNative
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import javax.inject.Inject
import javax.inject.Singleton
import com.rjnr.pocketnode.util.redactAddress

/**
 * A DAO or gap-limit call was dropped because the active wallet or network changed while
 * it was being dispatched (#189). The message is shown to the user as is.
 */
class WalletChangedDuringCallException : Exception("Wallet changed. Try again.")

@Singleton
class GatewayRepository @Inject constructor(
    private val keyManager: KeyManager,
    // Concrete (#461): touches all four preference domains.
    private val walletPreferences: WalletPreferences,
    private val json: Json,
    private val cacheManager: CacheManager,
    private val walletMigrationHelper: WalletMigrationHelper,
    private val walletDao: WalletDao,
    private val appDatabase: AppDatabase,
    private val syncProgressDao: SyncProgressDao,
    // The shared send path: preview, build, reserve, broadcast, retry.
    private val sendPipeline: SendPipeline,
    private val syncCoordinator: SyncCoordinator,
    // The DAO surface (#460): deposits, rescan, deposit/withdraw/unlock.
    private val daoGateway: DaoGateway,
    // Gap-limit recovery (#382): banner, deep scan, sweep.
    private val gapLimitGateway: GapLimitGateway,
    private val lightClient: LightClientReadOnly,
    // The shared read path: balance, cells, history, tx status.
    private val ledgerReader: LedgerReader,
    private val subAccountReconciler: com.rjnr.pocketnode.data.wallet.SubAccountReconciler,
    private val syncServiceCommands: SyncServiceCommands,
    private val nodeLifecycle: NodeLifecycle,
    private val syncEngine: SyncEngine,
    private val startupReconciler: StartupReconciler,
    private val eventPassRunner: com.rjnr.pocketnode.data.events.EventPassRunner,
    private val logger: Logger,
    // No default: a private instance would never see the app singleton's
    // invalidations (VerificationCacheGate, WalletRepository).
    private val recoveryLifetime: DaoRecoveryLifetime,
    // 1.8.7.1: Home's one-time scan offer for funds the 1.8.7 upgrade hid.
    private val upgradeRescan: UpgradeRescanAdvisor? = null,
) : TipSource, SyncPollSource {

    /** Read-only unverified history and durable revalidation state for presentation. */
    val historyRecovery by lazy { com.rjnr.pocketnode.data.storage.HistoryRecoveryReader(
            appDatabase.historyRecovery(),
            // N2: a wallet whose verification is done no longer shows stale DAO hints.
            verificationDone = { walletId, network ->
                runCatching { upgradeRescan?.isDone(walletId, NetworkType.valueOf(network)) == true }.getOrDefault(false)
            },
        )
    }

    /**
     * Sender identity for one send, snapshotted here and handed to
     * [SendPipeline] so nothing inside the send mutex re-reads a field a
     * wallet switch could move underneath it.
     */
    private fun sendContext(): SendContext = SendContext(
        network = currentNetwork,
        walletId = activeWalletId,
        activeScript = _walletInfo.value?.script,
        isSyncing = { syncProgress.value.isSyncing },
        scope = scope,
    )

    // The tip stream and the whole sync-progress poll live on [SyncEngine]
    // (#460, moved to the shared module in M3). These forward so the
    // repository's public surface is unchanged.
    override val tipFlow: StateFlow<Long> get() = syncEngine.tipFlow

    /** @see SyncEngine.publishTip */
    internal fun publishTip(n: Long) = syncEngine.publishTip(n)

    override suspend fun fetchAndPublishTip(): Long {
        val n = currentTipNumberOrZero()
        if (n > 0) publishTip(n)
        return n
    }

    override fun hasWalletInfo(): Boolean = _walletInfo.value != null

    /**
     * Inputs for the sync state shadow check (logs only): the coordinator's
     * args-to-wallet map, as the progress fan-out reads it, and this network's
     * saved progress. Read without the registration lock.
     */
    override suspend fun syncStateCheckInputs(): SyncStateCheckInputs = SyncStateCheckInputs(
        walletIdForArgs = { args ->
            syncCoordinator.getWalletIdForScript(args) ?: syncCoordinator.getWalletIdForScript(args.lowercase())
        },
        progress = syncProgressDao.getAllForNetwork(currentNetwork.name).map { it.toRecord() },
    )

    override fun activeWalletAndNetworkOrNull(): Pair<String, String>? {
        val id = activeWalletId
        if (id.isBlank()) return null
        return id to currentNetwork.name
    }

    private val _walletInfo = MutableStateFlow<WalletInfo?>(null)
    val walletInfo: StateFlow<WalletInfo?> = _walletInfo.asStateFlow()

    // False only after a native store reset (a new generation) until a live
    // read succeeds; an ordinary invalidation keeps the saved balance usable.
    private var balanceCacheUsable = true
    private val _balance = MutableStateFlow<BalanceResponse?>(null)
    val balance: StateFlow<BalanceResponse?> = _balance.asStateFlow()

    /**
     * True once [balance] holds a live read for the active wallet. False while
     * it shows the saved (Room) balance, which Home labels as updating. Display
     * only: sends always select from live cells.
     */
    private val _balanceIsLive = MutableStateFlow(false)
    val balanceIsLive: StateFlow<Boolean> = _balanceIsLive.asStateFlow()

    /** The wallet and network [_balance] belongs to; never shown for another. */
    private var balanceOwner: Pair<String, NetworkType>? = null

    private fun publishBalance(value: BalanceResponse, walletId: String, network: NetworkType, live: Boolean) {
        balanceOwner = walletId to network
        _balance.value = value
        _balanceIsLive.value = live
    }

    private fun clearBalance() {
        balanceOwner = null
        _balance.value = null
        _balanceIsLive.value = false
    }

    private val cellCountReadinessTracker = CellCountReadinessTracker()
    val cellCountReadiness = cellCountReadinessTracker.readiness

    private val _isRegistered = MutableStateFlow(false)
    val isRegistered: StateFlow<Boolean> = _isRegistered.asStateFlow()

    // Node lifecycle (config copy, JNI init/start, status callback, network
    // selection and the restart-based switch) lives on [NodeLifecycle] (#460).
    // These forward so the repository's public surface is unchanged.
    val network: StateFlow<NetworkType> get() = nodeLifecycle.network

    /** @see NodeLifecycle.storeReset */
    val lightClientReset: StateFlow<Boolean> get() = nodeLifecycle.storeReset

    /** @see NodeLifecycle.acknowledgeStoreReset */
    fun acknowledgeLightClientReset() = nodeLifecycle.acknowledgeStoreReset()
    val currentNetwork: NetworkType get() = nodeLifecycle.currentNetwork
    val isSwitchingNetwork: StateFlow<Boolean> get() = nodeLifecycle.isSwitchingNetwork

    // SupervisorJob: one child failure must not cancel siblings or the scope
    // itself. Without this, a thrown exception inside any background coroutine
    // (sync polling JNI calls, DAO header fetches, notification updates) would
    // cancel every other coroutine and propagate to the Thread default handler,
    // which in release builds crashes the process. Samsung devices reach this
    // path readily after long background periods because the OEM memory
    // manager forces the embedded light client into states that throw on
    // re-entry (matt, Telegram, 2026-05).
    //
    // CoroutineExceptionHandler: logs the throwable instead of letting it
    // bubble out of the scope. Pairs with the SupervisorJob — together they
    // turn what used to be a process crash into a single ERROR line in
    // logcat.
    private val coroutineExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        logger.e(TAG, "Uncaught exception in GatewayRepository scope; suppressed to avoid process crash", e)
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + coroutineExceptionHandler)
    @Volatile
    private var activeWalletId: String = walletPreferences.getActiveWalletId() ?: ""
    private var activeWalletType: String = KeyManager.WALLET_TYPE_MNEMONIC

    // BALANCED filter cache + `scriptArgsToWalletId` mapping live on
    // [SyncCoordinator] now (#106). Read through `syncCoordinator.getWalletIdForScript`.

    /** @see SyncEngine.syncProgress */
    val syncProgress: StateFlow<SyncProgress> get() = syncEngine.syncProgress

    init {
        // An ordinary invalidation (launch-time gate close, wallet switch,
        // backgrounding) keeps the saved balance on screen, marked as updating,
        // as 1.8.7.1 did. Only a native store reset clears it (review P2).
        recoveryLifetime.observeInvalidation {
            _balanceIsLive.value = false
            if (balanceOwner != activeWalletId to currentNetwork) clearBalance()
        }
        recoveryLifetime.observeCacheReset { network ->
            if (network == currentNetwork.name) {
                balanceCacheUsable = false
                clearBalance()
            }
        }
        // #638: the moment the handshake completes (right after nativeInit
        // returns and reconcile has read the store's generation through the
        // bridge) the saved balance is safe to show. Home's single early
        // refresh runs before this and cannot see it.
        scope.launch {
            cacheManager.readyNetworks.collect { ready ->
                if (currentNetwork.name in ready) {
                    paintSavedBalance(activeWalletId, currentNetwork)
                }
            }
        }
        // Migrate old flat data/ directory to data/mainnet/ on first run
        nodeLifecycle.migrateDataDirectoryIfNeeded()

        // Initialize the embedded node for the persisted network. Any unhandled
        // failure in the startup sequence must mark node init as failed so
        // awaitNodeReady() can't suspend forever and callers see an error.
        scope.launch {
            try {
                // Migrate single-wallet to multi-wallet schema (idempotent, no-op if already done)
                walletMigrationHelper.migrateIfNeeded()
                // Copy per-wallet lastSyncedBlock from SharedPreferences to Room sync_progress (#105)
                walletMigrationHelper.migrateSyncProgressToRoomIfNeeded()
                // Migrate key material from ESP to Room (one-time, for upgrading users)
                keyManager.migrateEspToRoomIfNeeded(appDatabase)
                // Delete ESP files after successful migration
                keyManager.deleteEspFilesIfSafe()
                reassignActiveWallet(walletPreferences.getActiveWalletId() ?: "")
                // A candidate restored by an older build kept its discovery
                // recovery job, which pins the restored child to genesis
                // recovery. Retire those before the first registration.
                runCatching { appDatabase.subAccountCandidateDao().repairRestored() }
                    .onSuccess { if (it > 0) logger.i(TAG, "Retired $it recovery jobs of restored sub-accounts") }
                    .onFailure { logger.w(TAG, "Restored recovery job repair failed (non-fatal)", it) }

                // Periodic VACUUM (~monthly) to reclaim fragmented space from
                // tombstoned tx/cell rows. Throttled so it doesn't run on
                // every cold start.
                runCatching {
                    if (DatabaseMaintenanceUtil.vacuumIfDue(appDatabase, walletPreferences.getLastVacuumAt())) {
                        walletPreferences.setLastVacuumAt(System.currentTimeMillis())
                        logger.d(TAG, "Periodic VACUUM completed")
                    }
                }.onFailure { logger.w(TAG, "Periodic VACUUM failed (non-fatal)", it) }

                nodeLifecycle.initializeNode(currentNetwork, ::onNodeStarted)
            } catch (e: Exception) {
                logger.e(TAG, "Startup sequence failed before node init", e)
                nodeLifecycle.markInitFailed()
            }
        }
    }

    /**
     * Read the last fully-processed block for a wallet on a given network.
     * Returns 0L when no sync_progress row exists (wallet never synced).
     */
    suspend fun getWalletSyncBlock(walletId: String, network: NetworkType = currentNetwork): Long {
        if (walletId.isEmpty()) return 0L
        return syncProgressDao.get(walletId, network.name)?.localSavedBlockNumber ?: 0L
    }

    /**
     * Persist the last fully-processed block for a wallet on a given network.
     * If no sync_progress row exists, creates one (lightStartBlockNumber seeded to `block`).
     * If a row exists, updates only `localSavedBlockNumber` and `updatedAt`.
     *
     * [onlyIfWalletExists] (the sync poll): never create a row for a wallet
     * that is no longer in the wallets table. Until the set without it lands,
     * the light client still reports a deleted wallet's script, and the poll
     * would bring its progress row back (#563 review F1). Checked only when
     * no row exists, so the usual tick costs no extra query.
     */
    suspend fun setWalletSyncBlock(
        walletId: String,
        block: Long,
        network: NetworkType = currentNetwork,
        onlyIfWalletExists: Boolean = false,
    ) {
        if (walletId.isEmpty()) return
        val now = System.currentTimeMillis()
        // Atomic UPDATE first preserves any concurrently-written lightStartBlockNumber
        // (e.g. setScriptsAndRecord landing between get and upsert).
        val rowsUpdated = syncProgressDao.updateLocalSaved(walletId, network.name, block, now)
        if (rowsUpdated == 0) {
            if (onlyIfWalletExists && walletDao.getById(walletId) == null) return
            syncProgressDao.upsert(
                SyncProgressEntity(
                    walletId = walletId,
                    network = network.name,
                    lightStartBlockNumber = block,
                    localSavedBlockNumber = block,
                    updatedAt = now
                )
            )
        }
    }

    /**
     * Called when the user switches wallets. Updates internal state, derives the new
     * wallet's lock script, and re-registers with the light client according to
     * the configured sync strategy.
     */
    suspend fun onActiveWalletChanged(wallet: WalletEntity) {
        val balanceRevision = recoveryLifetime.currentRevision()
        activeWalletId = wallet.walletId
        activeWalletType = wallet.type
        // Address-only derivation: avoids a BiometricPrompt for V2 wallets
        // on every wallet switch. Lock script + addresses round-trip from
        // the cached WalletEntity, no key material needed (#213 sub-PR 5).
        val info = keyManager.deriveWalletInfoFromEntity(wallet)
        cellCountReadinessTracker.activate(wallet.walletId, currentNetwork, info)
        _walletInfo.value = info
        clearBalance()  // Clear old wallet's balance immediately
        _isRegistered.value = false
        // Drop the previous wallet's sync samples so the new wallet's progress
        // starts from its own baseline. Otherwise ACTIVE_ONLY switches can spuriously
        // report progress / ETA / justReachedTip from the old wallet's syncing window.
        syncEngine.resetTracker()
        // Seed the percentage baseline with the registered light-client start
        // block so the first sample doesn't anchor the math to a transient
        // syncedToBlock=0 reading during peer warm-up (#150). The lower of the
        // light client's sync record and the saved start, when the record is
        // known; the saved start alone otherwise (sync diet step 3a).
        val lightStart = syncProgressDao.get(wallet.walletId, currentNetwork.name)
            ?.lightStartBlockNumber
        val baseline = syncEngine.recordStarts.baselineStart(wallet.walletId, info.script.args, lightStart) ?: 0L
        if (baseline > 0) {
            syncEngine.seedStartHeight(baseline)
        }
        syncEngine.resetProgressState()

        val walletSyncMode = walletPreferences.getSyncMode(walletId = wallet.walletId)
        val walletCustomHeight = if (walletSyncMode == SyncMode.CUSTOM) {
            walletPreferences.getCustomBlockHeight(walletId = wallet.walletId)
        } else null

        var registrationFailure: Exception? = null
        try {
            try {
                when (walletPreferences.getSyncStrategy()) {
                    // BALANCED reads per-wallet syncMode/customBlockHeight inside the loop
                    // (registerAllWalletScripts at L1749), so the locals above are unused here.
                    SyncStrategy.ALL_WALLETS, SyncStrategy.BALANCED -> registerAllWalletsQuietlyIfSuperseded()
                    SyncStrategy.ACTIVE_ONLY -> registerAccount(
                        syncMode = walletSyncMode,
                        customBlockHeight = walletCustomHeight,
                        savePreference = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                registrationFailure = e
            }
        } finally {
            // If this switch's set did not land (superseded by a newer switch,
            // or it failed), whichever wallet is active now must still end up
            // registered. No-op when its set already landed (#539). A caller
            // cancelled mid-switch (the user left the screen) cannot run it
            // itself, so it runs on the repository scope instead. This is the
            // switch path itself: the follow-up never re-adopts a wallet.
            if (currentCoroutineContext().isActive) {
                ensureActiveWalletRegistered(allowAdopt = false)
            } else {
                ensureRegistration = scope.launch { ensureActiveWalletRegistered(allowAdopt = false) }
            }
        }
        registrationFailure?.let { failure ->
            // The retry above landed a set for the wallet we switched to: the
            // switch succeeded, so callers must not report it as failed or
            // skip their post-switch refresh. Otherwise the error stands.
            if (syncCoordinator.registeredActiveWalletId == wallet.walletId) {
                logger.w(TAG, "Switch registration failed, the retry registered the wallet: ${failure.message}")
            } else {
                throw failure
            }
        }

        // Emit cached data immediately
        paintSavedBalance(wallet.walletId, currentNetwork, balanceRevision)
    }

    /**
     * Shows the saved balance for [walletId] on [network] as a non-live value
     * (#638), without waiting for the node or the verification handoff. Never
     * replaces a balance already on screen for that wallet, and is dropped if
     * the wallet or network changed, a cache reset ran, or the verification
     * revision moved while it was read (a handoff may be deleting it).
     */
    private suspend fun paintSavedBalance(
        walletId: String,
        network: NetworkType,
        revision: Long = recoveryLifetime.currentRevision(),
    ) {
        if (walletId.isBlank()) return
        // The read itself is gated on the verification handshake: it answers
        // only once nativeInit has returned and the epoch handoff has run, so
        // a store that was set aside has already had its cache deleted.
        val cached = cacheManager.getCachedBalance(network.name, walletId = walletId) ?: return
        recoveryLifetime.ifCurrent(revision) {
            if (balanceCacheUsable && activeWalletId == walletId && currentNetwork == network &&
                balanceOwner != walletId to network) {
                publishBalance(cached, walletId, network, live = false)
            }
        }
    }

    /**
     * Called after a wallet's rows are gone from Room (#563). The deletion
     * itself only flips the Room active flag, so without this the repository
     * kept the deleted wallet loaded: Home showed its balance, address and
     * catch-up line, and sync-mode reads and writes went to its id.
     *
     * - The deleted wallet was the loaded one, or Room's active wallet is
     *   another one: switch to Room's active wallet through
     *   [onActiveWalletChanged], which registers it once (#539).
     * - Another wallet was deleted under ALL_WALLETS / BALANCED: the active
     *   wallet stays loaded, and the set is registered once so the deleted
     *   wallet's script leaves it.
     * - Another wallet was deleted under ACTIVE_ONLY: its script was never
     *   registered, nothing to do.
     *
     * Must run after the delete commits, so no set includes the deleted wallet.
     * Afterwards the deleted wallet's progress is removed again under the
     * registration lock: a poll tick that read the old set before the new
     * one landed may have written it back (#563 review F1), and no tick can
     * interleave with the lock held.
     */
    suspend fun onWalletDeleted(deletedWalletId: String) {
        try {
            val active = walletDao.getActive() ?: run {
                logger.w(TAG, "No active wallet after deleting $deletedWalletId")
                return
            }
            if (deletedWalletId == activeWalletId || active.walletId != activeWalletId) {
                onActiveWalletChanged(active)
                return
            }
            when (walletPreferences.getSyncStrategy()) {
                SyncStrategy.ALL_WALLETS, SyncStrategy.BALANCED -> registerAllWalletsQuietlyIfSuperseded()
                SyncStrategy.ACTIVE_ONLY -> Unit
            }
        } finally {
            withContext(NonCancellable) {
                syncCoordinator.withRegistrationLock { syncProgressDao.deleteForWallet(deletedWalletId) }
            }
        }
    }

    /**
     * Repository-side work that runs immediately after the embedded node
     * starts, passed to [NodeLifecycle.initializeNode]. The cold-start
     * pending-tx reconciliation itself lives on [StartupReconciler] (#460);
     * this keeps the order: reconcile, poll, background sync.
     */
    private suspend fun onNodeStarted() {
        startupReconciler.reconcile(
            walletId = activeWalletId,
            networkName = currentNetwork.name,
            scope = scope,
            currentContext = { activeWalletId to currentNetwork.name },
            statusSource = { hash -> getTransactionStatus(hash) },
        )

        startSyncPolling()
        startEventTicks()
        startBackgroundSync()
    }

    private var eventTickJob: kotlinx.coroutines.Job? = null

    /**
     * Wallet event passes ride the sync poll: each progress reading offers the runner a tick, and
     * the runner throttles to one pass a minute and claims silently while the app is in front.
     * Idempotent; does nothing while wallet notifications are off.
     */
    private fun startEventTicks() {
        if (eventTickJob?.isActive == true) return
        eventTickJob = scope.launch {
            syncProgress.collect {
                try {
                    eventPassRunner.onSyncTick()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.w(TAG, "Event tick failed (${e::class.simpleName})")
                }
            }
        }
    }

    /** @see NodeLifecycle.awaitNodeReady */
    private suspend fun awaitNodeReady(): Boolean = nodeLifecycle.awaitNodeReady()

    /** @see NodeLifecycle.switchNetwork */
    suspend fun switchNetwork(target: NetworkType): Result<Unit> = nodeLifecycle.switchNetwork(target)

    /**
     * Initialize wallet by loading existing one.
     * Does NOT auto-generate a new one anymore (Onboarding flow handles that).
     */
    suspend fun initializeWallet(): Result<WalletInfo> = runCatching {
        if (keyManager.hasWallet()) {
            // Use wallet-scoped addresses for the active wallet, not global legacy prefs.
            // Address-only derivation here (no key read) so V2 wallets boot without a
            // BiometricPrompt — the sign path will prompt when actually needed (#213).
            val info = if (activeWalletId.isNotEmpty()) {
                val activeWallet = walletDao.getActive()
                    ?: throw Exception("No key for active wallet $activeWalletId")
                activeWalletType = activeWallet.type
                keyManager.deriveWalletInfoFromEntity(activeWallet)
            } else {
                keyManager.getWalletInfo() // fallback for legacy single-wallet (V1 only)
            }
            cellCountReadinessTracker.activate(activeWalletId, currentNetwork, info)
            _walletInfo.value = info
            info
        } else {
            throw Exception("No wallet found")
        }
    }

    /**
     * Checks if a wallet is already configured
     */
    suspend fun hasWallet(): Boolean = keyManager.hasWallet()

    /**
     * Resolve the active wallet type from durable state before making startup
     * routing decisions. During a cold start [activeWalletType] may still hold
     * its constructor default while repository initialization is running in the
     * background, so trusting only the in-memory value can misclassify raw-key
     * wallets as mnemonic wallets.
     */
    private suspend fun resolveActiveWalletType(): String {
        val activeWallet = walletDao.getActive()
            ?: activeWalletId.takeIf { it.isNotBlank() }?.let { walletDao.getById(it) }

        if (activeWallet != null) {
            reassignActiveWallet(activeWallet.walletId)
            activeWalletType = activeWallet.type
            return activeWallet.type
        }

        // Legacy single-wallet fallback for installs that have not been migrated
        // into Room yet. KeyManager defaults unknown legacy wallets to raw-key.
        return keyManager.getWalletType().also { activeWalletType = it }
    }

    /**
     * Returns true if the current wallet is a mnemonic wallet that hasn't completed backup verification.
     * Used by MainActivity to gate access to the dashboard until backup is done.
     */
    suspend fun needsMnemonicBackup(): Boolean {
        // Sub-accounts are derived from the parent's seed and have no
        // independent mnemonic to back up; they inherit the parent's backup
        // status. Never prompt them to back up. Besides being wrong, this used
        // to make the sub-account backup notice the nav START destination,
        // where its "Got it" button (popBackStack) no-oped on an empty back
        // stack and the user was stuck (#372).
        val activeWallet = walletDao.getActive()
            ?: activeWalletId.takeIf { it.isNotBlank() }?.let { walletDao.getById(it) }
        if (activeWallet?.parentWalletId != null) return false

        return resolveActiveWalletType() == KeyManager.WALLET_TYPE_MNEMONIC
            && !hasMnemonicBackupForActiveWallet()
    }

    // Retires together with KeyManager's ESP fallback — that path is still the
    // legacy-key read for un-migrated installs, so its removal needs its own
    // issue, not a warning sweep.
    @Suppress("DEPRECATION")
    fun wasResetDueToCorruption(): Boolean = keyManager.wasResetDueToCorruption()

    fun getWalletType(): String = activeWalletType
    suspend fun getMnemonic(): List<String>? {
        // Use wallet-scoped mnemonic — never fall back to global prefs
        // (raw_key wallets correctly return null here)
        val wId = activeWalletId
        return if (wId.isNotEmpty()) {
            keyManager.getMnemonicForWallet(wId)
        } else {
            keyManager.getMnemonic()
        }
    }
    suspend fun hasMnemonicBackup(): Boolean = hasMnemonicBackupForActiveWallet()

    /**
     * Check backup status for the active wallet specifically, not the global legacy flag.
     */
    suspend fun hasMnemonicBackupForActiveWallet(): Boolean {
        val wId = activeWalletId
        return if (wId.isNotEmpty()) {
            keyManager.hasMnemonicBackupForWallet(wId)
        } else {
            keyManager.hasMnemonicBackup()
        }
    }
    suspend fun setMnemonicBackedUp(backedUp: Boolean) {
        if (activeWalletId.isNotEmpty()) {
            keyManager.setMnemonicBackedUpForWallet(activeWalletId, backedUp)
        } else {
            keyManager.setMnemonicBackedUp(backedUp)
        }
    }

    fun getSavedSyncMode(): SyncMode = walletPreferences.getSyncMode(walletId = activeWalletId.ifEmpty { null })
    fun getSavedCustomBlockHeight(): Long? = walletPreferences.getCustomBlockHeight(walletId = activeWalletId.ifEmpty { null })

    /**
     * Register scripts according to the configured sync strategy.
     * If ALL_WALLETS, registers scripts for all wallets simultaneously.
     * Otherwise delegates to the single-wallet registerAccount().
     */
    suspend fun registerAccountWithStrategy(
        syncMode: SyncMode = SyncMode.RECENT,
        customBlockHeight: Long? = null,
        savePreference: Boolean = true
    ): Result<Unit> = runCatching {
        when (walletPreferences.getSyncStrategy()) {
            SyncStrategy.ALL_WALLETS, SyncStrategy.BALANCED -> {
                // Persist the chosen mode/height BEFORE registering: the
                // SyncCoordinator reads the per-wallet pref to compute each
                // script's start block, so writing it afterwards meant a
                // first-time CUSTOM selection registered from the stale default
                // (RECENT = tip-200k) and only took effect on the next launch
                // (knmo C).
                if (savePreference) {
                    val wId = activeWalletId.ifEmpty { null }
                    walletPreferences.setSyncMode(syncMode, walletId = wId)
                    if (syncMode == SyncMode.CUSTOM) {
                        walletPreferences.setCustomBlockHeight(customBlockHeight, walletId = wId)
                    }
                    walletPreferences.setInitialSyncCompleted(true, walletId = wId)
                }
                registerAllWalletsQuietlyIfSuperseded()
            }
            SyncStrategy.ACTIVE_ONLY -> {
                registerAccount(syncMode, customBlockHeight, savePreference).getOrThrow()
            }
        }
    }

    suspend fun registerAccount(
        syncMode: SyncMode = SyncMode.RECENT,
        customBlockHeight: Long? = null,
        savePreference: Boolean = true,
        forceResync: Boolean = false,
        // The wallet the caller meant to register. When set and the active
        // wallet changed while this call waited for the node, fail instead
        // of registering (and saving the caller's mode onto) another wallet.
        expectedWalletId: String? = null,
        // Runs under the registration lock right before the set (a resync
        // zeroes the wallet's progress here, #539).
        beforeSet: suspend () -> Unit = {},
        // Runs under the registration lock when the set did not land, never
        // after it landed (#539).
        onNotLanded: suspend () -> Unit = {},
        // No-op when the last landed set was already computed for the
        // active wallet (#539 "make sure the active wallet is registered").
        skipIfActiveRegistered: Boolean = false,
        // Explicit resync acquisition only; invoked before post-set bookkeeping.
        onSetLanded: () -> Unit = {},
    ): Result<Unit> = runCatching {
        // Force IO dispatcher — see registerAllWalletScripts above for the same
        // reasoning. ACTIVE_ONLY callers also block Main without this. (#109)
        withContext(Dispatchers.IO) {
        // Wait for node to be ready
        if (!awaitNodeReady()) {
             throw Exception("Node initialization failed")
        }
        if (expectedWalletId != null && activeWalletId != expectedWalletId) {
            throw ActiveWalletChangedException()
        }

        // One tip read, outside the registration lock.
        val tipStr = lightClient.getTipHeader()
        val tipHeight = if (tipStr != null) {
            val tip = json.decodeFromString<JniHeaderView>(tipStr)
            tip.number.removePrefix("0x").toLongOrNull(16) ?: 0L
        } else 0L

        // Everything the set is computed from is read under the lock, so a
        // registration queued behind another never applies a stale set (#539).
        syncCoordinator.withRegistrationLock {
        // Read the wallet id and its script together (no suspension between
        // them) and use this pair for the rest of the call, so a wallet
        // switch mid-registration cannot mix two wallets' state.
        val walletId = activeWalletId
        val info = _walletInfo.value ?: throw Exception("Wallet not initialized")
        val countActivation = cellCountReadiness.value
        if (expectedWalletId != null && walletId != expectedWalletId) {
            throw ActiveWalletChangedException()
        }
        if (skipIfActiveRegistered && registeredActiveWalletId == walletId) {
            logger.d(TAG, "registerAccount: active wallet already registered, skipping")
            return@withRegistrationLock
        }

        // Check for existing sync progress to resume from (per-wallet). A
        // script the light client reports unseeded registers from the
        // wallet's own start, never the tip.
        val unseededCursor = syncCoordinator.unseededScripts()[info.script]
        val unseeded = unseededCursor != null
        val savedBlock = if (unseededCursor != null) {
            val mode = if (syncMode == SyncMode.FULL_HISTORY) 0L
                else historicalStartBlock(syncMode, customBlockHeight, tipHeight, currentNetwork)
            syncCoordinator.unseededOwnStart(walletId, currentNetwork, mode, unseededCursor)
        } else getWalletSyncBlock(walletId)
        val existingScriptBlock = if (unseeded) 0L else getExistingScriptBlock()

        val blockNum: String = when {
            // If force resync requested, recalculate from sync mode
            forceResync -> {
                logger.d(TAG, "Force resync requested, recalculating from sync mode")
                syncMode.toFromBlock(customBlockHeight, tipHeight, currentNetwork)
            }
            // Resume from saved progress if available. Sync diet step 3c: a
            // proven sync record gives the lower of its synced_to and the
            // script's cursor; otherwise the higher of saved and cursor as
            // before. An unseeded script keeps its own start.
            savedBlock > 0 || existingScriptBlock > 0 -> {
                val legacyResume = maxOf(savedBlock, existingScriptBlock)
                val resumeBlock = if (unseeded) legacyResume else syncCoordinator.resumeStartFromRecord(
                    walletId = walletId,
                    scriptArgs = info.script.args,
                    // 0 is "not listed" here (and a transient genesis reading).
                    cursor = existingScriptBlock.takeIf { it > 0L },
                    saved = savedBlock,
                    today = legacyResume,
                )
                logger.d(TAG, "Resuming sync from saved block: $resumeBlock (saved=$savedBlock, existing=$existingScriptBlock)")
                resumeBlock.toString()
            }
            // First time: calculate based on sync mode
            else -> {
                logger.d(TAG, "First time sync, calculating from mode: $syncMode")
                syncMode.toFromBlock(customBlockHeight, tipHeight, currentNetwork)
            }
        }

        // Safety check: if blockNum is in the future, reset to a RECENT block height.
        // Use network-aware checkpoint as a fallback if tip is 0.
        val checkpoint = getCheckpoint(currentNetwork)
        var finalBlockNum = blockNum
        val blockNumLong = blockNum.toLongOrNull() ?: 0L

        if (blockNumLong > tipHeight && tipHeight > 0) {
            val recentBlock = (tipHeight - 200_000).coerceAtLeast(0L)
            logger.w(TAG, "Detected future block number ($blockNumLong > $tipHeight). " +
                    "Resetting to RECENT height: $recentBlock")
            finalBlockNum = recentBlock.toString()
        } else if (blockNumLong == 0L && syncMode != SyncMode.FULL_HISTORY && checkpoint > 0) {
            // If it resolved to 0 but we aren't doing full history, use checkpoint
            logger.d(TAG, "Block resolved to 0 but mode is $syncMode. Using checkpoint $checkpoint")
            finalBlockNum = checkpoint.toString()
        }

        logger.d(TAG, "🔄 Sync mode $syncMode: tip=$tipHeight, targetBlock=$finalBlockNum")

        val blockNumberHex = "0x${finalBlockNum.toLongOrNull()?.toString(16) ?: "0"}"
        val scriptStatuses = listOf(
            JniScriptStatus(
                script = info.script,
                scriptType = "lock",
                blockNumber = blockNumberHex
            )
        )

        // CMD_ALL replaces the entire registered set — carry the active
        // wallet's PENDING discovery candidates or they get silently
        // unregistered. The import flow's immediate resync hit exactly this:
        // candidates registered at import were wiped 40s later and discovery
        // never ran (#82, device-test 2026-07). Empty walletIds keep them out
        // of per-wallet progress, same contract as registerAllWalletScripts.
        // FOUND candidates retain their native cursor; new/discovering
        // candidates register from their own HISTORICAL start, not
        // this wallet's resume height — a tip-synced wallet resuming from
        // ~tip would register candidates where a scan can find nothing.
        val candidateHex = "0x" + candidateScanStart(
            historicalStartBlock(syncMode, customBlockHeight, tipHeight, currentNetwork),
            syncCoordinator.earliestCachedTxBlock(walletId, currentNetwork.name),
            tipHeight,
        ).toString(16)
        val candidateRegistrations = pendingCandidateStatuses(
            walletId, info.script, candidateHex, currentNetwork
        )
        var landed = false
        try {
            // Re-checked right before the set: the reads above suspend, and a
            // switch after the check above must not be overwritten.
            if (expectedWalletId != null && activeWalletId != expectedWalletId) {
                throw ActiveWalletChangedException()
            }
            beforeSet()
            val result = setScriptsLocked(
                scriptStatuses + candidateRegistrations.map { it.status },
                listOf(walletId) + candidateRegistrations.map { "" },
                LightClientNative.CMD_SET_SCRIPTS_ALL,
                currentNetwork,
                forActiveWallet = walletId,
                // An explicit resync is the user's new sync start: the one
                // case its light start may move up (sync diet step 3a).
                exactStartWalletIds = if (forceResync) setOf(walletId) else emptySet(),
                // The moment the light client took the set (non-suspending,
                // before any bookkeeping write that may throw or be
                // cancelled): the prefs must describe what it now runs (#539).
                onLanded = {
                    landed = true
                    _isRegistered.value = true
                    onSetLanded()
                    markCellCountRegistered(countActivation)
                    if (savePreference) {
                        val wId = walletId.ifEmpty { null }
                        walletPreferences.setSyncMode(syncMode, walletId = wId)
                        if (syncMode == SyncMode.CUSTOM) {
                            walletPreferences.setCustomBlockHeight(customBlockHeight, walletId = wId)
                        }
                        walletPreferences.setInitialSyncCompleted(true, walletId = wId)
                    }
                },
            )
            if (!result) throw Exception("Failed to set scripts")
        } finally {
            if (!landed) withContext(NonCancellable) { onNotLanded() }
        }

        // #382: record each candidate's scan-from block — the reconciler's
        // EMPTY coverage gate stays inert while registeredFromBlock is 0.
        syncCoordinator.recordCandidateRegistrations(candidateRegistrations)
        }  // end withRegistrationLock
        }  // end withContext(Dispatchers.IO)
    }

    suspend fun resyncAccount(
        syncMode: SyncMode,
        customBlockHeight: Long? = null
    ): Result<Unit> {
        // The wallet this resync is for, read once: every step below can
        // suspend (registration may wait seconds for the tip), and the user
        // can switch wallets meanwhile (Settings closes its sheet at once).
        // Reading activeWalletId again later would reset, register or roll
        // back whichever wallet happens to be active by then.
        val walletId = activeWalletId
        val countSource = cellCountReadiness.value?.takeIf { it.walletId == walletId && it.network == currentNetwork }
        var countResync: CellCountReadiness? = null
        // Bind after suspending pre-set work, under the registration lock. Two
        // queued intents in the same activation each bind the epoch their own set
        // replaces; a wallet A -> B -> A activation cannot adopt an old intent.
        fun bindCountResync() {
            val current = cellCountReadiness.value
            countResync = current.takeIf {
                countSource != null && it?.activationEpoch == countSource.activationEpoch &&
                    isCurrentCellCountSource(countSource) && isCurrentCellCountSource(it)
            }
        }
        fun countResyncLanded() {
            if (isCurrentCellCountSource(countResync)) cellCountReadinessTracker.resyncLanded(countResync)
        }
        _isRegistered.value = false
        // Snapshot for the rollbacks below, taken under the registration
        // lock right before the progress is zeroed (#539).
        var previousSyncBlock = 0L
        // 1.8.7.1: the upgrade-scan done flag follows the order sets land in.
        // Called from the landing callbacks below, under the registration
        // lock, so two overlapping resyncs cannot record out of order.
        val network = currentNetwork
        fun recordUpgradeResyncLanded() {
            upgradeRescan?.recordResync(walletId, network, syncMode, customBlockHeight)
        }
        // Re-arm the zero-cell rescue rescan: an explicit resync is the user
        // deliberately asking us to look again (knmo).
        walletPreferences.clearZeroCellRescanDone(walletId)
        balanceRescanAttempted.remove(walletId)
        return when (walletPreferences.getSyncStrategy()) {
            // registerAccount issues CMD_SET_SCRIPTS_ALL with only the active
            // wallet's scripts, which under ALL_WALLETS / BALANCED unregistered
            // every other wallet on each sync-mode change (#431). Re-register
            // the whole set instead.
            SyncStrategy.ALL_WALLETS, SyncStrategy.BALANCED -> {
                val wId = walletId.ifEmpty { null }
                val previousMode = walletPreferences.getSyncModeOrNull(walletId = wId)
                val previousHeight = walletPreferences.getCustomBlockHeight(walletId = wId)
                val previousInitialSync = walletPreferences.hasCompletedInitialSync(walletId = wId)
                // Nothing about this wallet is persisted until the set is
                // certain to land: a concurrent registration (a wallet
                // switch) must still see its saved progress and old mode, or
                // it registers the wallet from the new start and a stale
                // abort here leaves the light client rewound while the prefs
                // say otherwise. The new mode reaches the start-block
                // computation through the context instead, and forceResync
                // for this wallet only reads its progress as 0; other
                // wallets resume.
                var persisted = false
                val context = makeSyncContext()
                runCatching {
                    syncCoordinator.registerAllWalletScripts(
                        ctx = context.copy(
                            onScriptsRegistered = {
                                // Supersede the old epoch before its normal registration
                                // callback can emit an intermediate readiness stage.
                                countResyncLanded()
                                recordUpgradeResyncLanded()
                                context.onScriptsRegistered()
                            },
                            getWalletSyncBlock = { id ->
                                if (id == walletId) 0L else getWalletSyncBlock(id)
                            },
                            syncModeOverride = { id ->
                                if (id == walletId) syncMode to customBlockHeight else null
                            },
                            // Under the registration mutex, right before the
                            // set. If the user switched wallets while this
                            // waited, the switch's own registration stands:
                            // abort with nothing written. Otherwise persist
                            // the choice atomically with the set.
                            beforeSetScripts = {
                                if (activeWalletId != walletId) throw ActiveWalletChangedException()
                                // Snapshot, then flag, then write: a write
                                // that throws or is cancelled midway is still
                                // undone (the rollback is idempotent).
                                previousSyncBlock = getWalletSyncBlock(walletId)
                                persisted = true
                                setWalletSyncBlock(walletId, 0L)
                                walletPreferences.setSyncMode(syncMode, walletId = wId)
                                if (syncMode == SyncMode.CUSTOM) {
                                    walletPreferences.setCustomBlockHeight(customBlockHeight, walletId = wId)
                                }
                                walletPreferences.setInitialSyncCompleted(true, walletId = wId)
                                bindCountResync()
                            },
                            // Still under the mutex, and only when the set
                            // did not land: undo the writes above before any
                            // other registration or a sync poll can see them.
                            // A failure after the set landed keeps them, the
                            // light client already runs the new start (#539).
                            onSetScriptsNotLanded = {
                                if (persisted) {
                                    if (previousMode != null) {
                                        walletPreferences.setSyncMode(previousMode, walletId = wId)
                                    } else {
                                        walletPreferences.clearSyncMode(walletId = wId)
                                    }
                                    walletPreferences.setCustomBlockHeight(previousHeight, walletId = wId)
                                    walletPreferences.setInitialSyncCompleted(previousInitialSync, walletId = wId)
                                    setWalletSyncBlock(walletId, previousSyncBlock)
                                }
                            },
                        ),
                    )
                }
            }
            SyncStrategy.ACTIVE_ONLY -> {
                // Clear saved sync progress when explicitly resyncing
                // (per-wallet), under the registration lock right before the
                // set, and put it back there if the set does not land (#539).
                var zeroed = false
                registerAccount(
                    syncMode, customBlockHeight, savePreference = true, forceResync = true,
                    expectedWalletId = walletId,
                    beforeSet = {
                        // Snapshot, then flag, then write (see above).
                        previousSyncBlock = getWalletSyncBlock(walletId)
                        zeroed = true
                        setWalletSyncBlock(walletId, 0L)
                        bindCountResync()
                    },
                    onSetLanded = {
                        countResyncLanded()
                        recordUpgradeResyncLanded()
                    },
                    onNotLanded = {
                        if (zeroed) setWalletSyncBlock(walletId, previousSyncBlock)
                    },
                )
            }
        }
    }

    /**
     * 1.8.7.1: true when Home should offer a full-history scan for the active
     * wallet because the 1.8.6 -> 1.8.7 upgrade left older history out of its
     * scan range. Read-only: the scan only starts from the banner, through
     * [resyncAccount]. See [UpgradeRescanAdvisor].
     */
    suspend fun upgradeRescanOffer(): Boolean {
        val advisor = upgradeRescan ?: return false
        val walletId = activeWalletId
        val network = currentNetwork
        return try {
            withContext(Dispatchers.IO) {
                val tip = lightClient.getTipHeader()?.let { json.decodeFromString<JniHeaderView>(it) }
                    ?: return@withContext false
                val number = tip.number.removePrefix("0x").toLongOrNull(16) ?: return@withContext false
                val timestampMs = tip.timestamp.removePrefix("0x").toLongOrNull(16) ?: return@withContext false
                // Network lookups (part B's proof, shared rows) run on their
                // own, once per launch; the next refresh reads their result.
                scope.launch {
                    try {
                        advisor.runBackgroundChecks(walletId, network, number)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.w(TAG, "upgrade-scan background check failed: ${e.javaClass.simpleName}")
                    }
                }
                advisor.shouldOffer(walletId, network, number, timestampMs)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "upgradeRescanOffer failed", e)
            false
        }
    }

    /**
     * 1.8.7.1: the banner's Scan, step one. Looks up the leftover rows'
     * blocks for the active wallet and returns what to resync from. See
     * [UpgradeRescanAdvisor.planScan].
     */
    suspend fun planUpgradeRescan(): UpgradeScanPlan =
        upgradeRescan?.planScan(activeWalletId, currentNetwork) ?: UpgradeScanPlan.FullHistory

    /** "Not now" on the upgrade-scan banner: hidden for this launch only. */
    fun dismissUpgradeRescan() {
        upgradeRescan?.dismissForLaunch(activeWalletId, currentNetwork)
    }

    /**
     * True when the wallet is already registered at this sync setting, so an
     * Apply tap should be a no-op (knmo B, Option 2). Compares the request
     * against the APPLIED per-wallet preference + actual registration, not the
     * UI's displayed value, which could disagree with what was really applied.
     */
    fun isSyncSettingApplied(syncMode: SyncMode, customBlockHeight: Long?): Boolean {
        val wId = activeWalletId.ifEmpty { null }
        return syncSettingAlreadyApplied(
            requestedMode = syncMode,
            requestedHeight = customBlockHeight,
            appliedMode = walletPreferences.getSyncMode(walletId = wId),
            appliedHeight = walletPreferences.getCustomBlockHeight(walletId = wId),
            isRegistered = _isRegistered.value,
        )
    }

    fun hasCompletedInitialSync(): Boolean = walletPreferences.hasCompletedInitialSync(walletId = activeWalletId.ifEmpty { null })

    // ========================================
    // Gap-limit recovery (delegated to [GapLimitGateway], #382 / #460)
    // ========================================

    /**
     * Runs [block] on IO for a DAO or gap-limit entry point (#189) without letting the
     * dispatcher hop change which wallet it acts on. The active wallet and network are
     * captured here, on the caller's thread, and [block] only runs if they are still the
     * active ones once it has been dispatched; otherwise [onChanged] answers instead.
     */
    internal suspend fun <T> pinnedToActiveWallet(
        onChanged: () -> T,
        context: kotlin.coroutines.CoroutineContext = Dispatchers.IO,
        block: suspend () -> T,
    ): T {
        val walletId = activeWalletId
        val network = currentNetwork
        return withContext(context) {
            if (activeWalletId != walletId || currentNetwork != network) onChanged() else block()
        }
    }

    private fun gapLimitContext(): GapLimitGateway.GapLimitContext = GapLimitGateway.GapLimitContext(
        network = { currentNetwork },
        walletId = { activeWalletId },
        activeScript = { _walletInfo.value?.script },
        savedSyncMode = { getSavedSyncMode() },
        savedCustomBlockHeight = { getSavedCustomBlockHeight() },
        getMnemonic = { getMnemonic() },
        sendContext = { sendContext() },
        registerAccountWithStrategy = { syncMode, customBlockHeight, savePreference ->
            registerAccountWithStrategy(syncMode, customBlockHeight, savePreference)
        },
    )

    /** @see GapLimitGateway.isGapLimitBannerVisible */
    fun isGapLimitBannerVisible(): Boolean =
        gapLimitGateway.isGapLimitBannerVisible(gapLimitContext())

    /** @see GapLimitGateway.dismissGapLimitBanner */
    fun dismissGapLimitBanner() =
        gapLimitGateway.dismissGapLimitBanner(gapLimitContext())

    /** @see GapLimitGateway.getGapLimitStatus */
    suspend fun getGapLimitStatus(): GapLimitStatus =
        pinnedToActiveWallet({ GapLimitStatus(GapLimitResolution.CLEAR, 0, 0L) }) { gapLimitGateway.getGapLimitStatus(gapLimitContext()) }

    /** @see GapLimitGateway.runGapLimitScan */
    suspend fun runGapLimitScan(): Result<Int> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { gapLimitGateway.runGapLimitScan(gapLimitContext()) }

    /** @see GapLimitGateway.runGapLimitScan */
    suspend fun runGapLimitScan(words: List<String>): Result<Int> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { gapLimitGateway.runGapLimitScan(gapLimitContext(), words) }

    /** @see GapLimitGateway.prepareGapLimitSweep */
    suspend fun prepareGapLimitSweep(): Result<GapLimitSweepPreview> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { gapLimitGateway.prepareGapLimitSweep(gapLimitContext()) }

    /** @see GapLimitGateway.sweepGapLimitFunds */
    suspend fun sweepGapLimitFunds(): Result<String> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { gapLimitGateway.sweepGapLimitFunds(gapLimitContext()) }

    /** @see GapLimitGateway.sweepGapLimitFunds */
    suspend fun sweepGapLimitFunds(words: List<String>): Result<String> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { gapLimitGateway.sweepGapLimitFunds(gapLimitContext(), words) }


    private val balanceRefreshMutex = Mutex()

    /** #638: false while the app is backgrounded; balance retries pause then. */
    val appForeground: StateFlow<Boolean> get() = recoveryLifetime.isForeground

    suspend fun refreshBalance(address: String? = null): Result<BalanceResponse> = runCatching { balanceRefreshMutex.withLock {
        val balanceRevision = recoveryLifetime.currentRevision()
        val handoff = cacheManager.handoffTicket()
        val addr = address ?: getCurrentAddress() ?: throw Exception("Wallet not initialized")
        // One snapshot of the mutable wallet state for the whole read, so a
        // wallet switch mid-walk cannot cache the new wallet's id against the
        // old wallet's cells.
        val wId = activeWalletId
        val network = currentNetwork

        val resp = ledgerReader.readBalance(
            address = addr,
            script = _walletInfo.value?.script,
            network = network,
            walletId = wId,
            // Deliberately NOT snapshotted: the rescue rescan is decided after
            // the cursor walks, and the poll flips this every 5 to 10 s.
            isSyncing = { syncProgress.value.isSyncing },
            rescanAttempted = balanceRescanAttempted,
            // The cached balance paints the UI before the walk finishes; the
            // stream itself stays repository-owned.
            emitCached = { cached -> recoveryLifetime.ifCurrent(balanceRevision) {
                // A live value already on screen for this wallet stays live;
                // repainting the saved copy would flash the updating label.
                if (balanceCacheUsable && activeWalletId == wId && currentNetwork == network &&
                    !(_balanceIsLive.value && balanceOwner == wId to network)) {
                    publishBalance(cached, wId, network, live = false)
                }
            } },
            requestPartialRescan = { statuses ->
                setScriptsAndRecord(
                    statuses,
                    listOf(wId),
                    LightClientNative.CMD_SET_SCRIPTS_PARTIAL,
                    allowRewind = true, // rescue rescan IS the intentional rewind
                )
            },
        ).getOrThrow()

        check(recoveryLifetime.currentRevision() == balanceRevision) { "Balance coverage was invalidated" }
        cacheBalanceIfCurrent(resp, network, wId, balanceRevision, handoff)
        recoveryLifetime.ifCurrent(balanceRevision) {
            if (activeWalletId == wId && currentNetwork == network) {
                balanceCacheUsable = true
                publishBalance(resp, wId, network, live = true)
            }
        }

        resp
    } }

    /**
     * #435: recompute and cache the spendable balance for a wallet OTHER than
     * the active one, keyed under [walletId], from its [address].
     *
     * The account switcher renders each account's balance from the balance
     * cache. That cache was only written for a wallet while it was active (via
     * [refreshBalance]), so a confirmed transfer INTO a sub-account left the
     * sub-account's switcher balance stale until the user switched to it. All
     * wallets' lock scripts are registered with the light client
     * (SyncCoordinator), so the cell scan here sees the sub-account's cells
     * even while it is inactive.
     *
     * Unlike [refreshBalance] this deliberately does NOT mutate [_balance]
     * (that stream belongs to the active wallet) and does NOT run the zero-cell
     * rescue rescan (an active-wallet-only recovery that rewinds the script).
     */
    suspend fun refreshBalanceForWallet(walletId: String, address: String): Result<BalanceResponse> = runCatching { balanceRefreshMutex.withLock {
        val balanceRevision = recoveryLifetime.currentRevision()
        val handoff = cacheManager.handoffTicket()
        val network = currentNetwork
        val resp = ledgerReader.readBalanceForWallet(walletId, address, network).getOrThrow()
        check(recoveryLifetime.currentRevision() == balanceRevision) { "Balance coverage was invalidated" }
        cacheBalanceIfCurrent(resp, network, walletId, balanceRevision, handoff)
        resp
    } }

    /**
     * Writes [resp] to the balance cache, then re-checks the coverage revision.
     * The write is a suspending Room call, so an invalidation can land while it
     * runs, after the caller's own check. The read then fails, so nothing is
     * published, and what happens to the row depends on what invalidated it:
     *
     * - A chain-cache handoff (the verification gate closed after [handoff] was
     *   taken): the row may describe coverage the new store does not have, so
     *   it is removed. The gate's reconcile deletes balance_cache itself, but
     *   a write that lands after that delete would otherwise survive it.
     * - A wallet switch or the app leaving the foreground: the chain has not
     *   changed, the row is this wallet's last good balance, and it is kept so
     *   the next start can still paint a number.
     *
     * An invalidation after the re-check is ordered after the write and falls
     * under the same two cases: a handoff's reconcile clears the network's
     * balance_cache when the generation changed, and any other invalidation
     * leaves a valid row. Callers hold [balanceRefreshMutex], so no newer write
     * for the same key can be removed.
     */
    private suspend fun cacheBalanceIfCurrent(resp: BalanceResponse, network: NetworkType, walletId: String, balanceRevision: Long, handoff: Long) {
        cacheManager.cacheBalance(resp, network.name, walletId = walletId)
        if (recoveryLifetime.currentRevision() != balanceRevision) {
            if (cacheManager.handoffTicket() != handoff) {
                val deleted = withContext(NonCancellable) { cacheManager.deleteBalance(network.name, walletId = walletId) }
                if (!deleted) logger.e(TAG, "Balance written across a chain-cache handoff could not be removed for $walletId")
            }
            throw IllegalStateException("Balance coverage was invalidated")
        }
    }

    // Simplified Account Status - JNI doesn't give sync progress easily
    private var scriptRecoveryRegistrationPending = false

    override suspend fun getAccountStatus(): Result<AccountStatusResponse> = runCatching {
        val addr = getCurrentAddress() ?: throw Exception("No wallet")

        // Tip header plus the status of ALL registered scripts, read and
        // decoded by the shared sync engine. Same two bridge calls,
        // same hex parsing, same null-degrades-to-empty contract.

        //
        // Persist progress for EVERY registered wallet, not just the active one.
        // Under BALANCED with 3 wallets registered, the light client advances all
        // their scripts; if we only saved the active wallet's progress, the others'
        // localSavedBlockNumber rows would go stale and applyBalancedFilter would
        // mis-classify them as laggards based on stale data.
        //
        // The node read and the writes run as one step under the
        // registration lock (#539 S-A): a read taken before a resync's set
        // lands must not be written over the progress that resync reset. The
        // poll only tries the lock; while a registration holds it this tick
        // saves nothing (the next one will) and never queues behind it.
        val persisted = syncCoordinator.tryWithRegistrationLock {
            val countActivation = cellCountReadiness.value
            val lockedState = syncEngine.readChainSyncState()
            // Bind this fresh, post-registration observation before any later
            // reconcile can re-register. Never consume the unkeyed SyncProgress.
            if (countActivation != null && isCurrentCellCountSource(countActivation)) {
                // ALL registration can land before walletInfo is adopted. A
                // fresh exact-script observation of the current wallet's landed
                // set can establish registration without replaying an old Boolean.
                val observation = if (countActivation.stage == CellCountStage.WAITING &&
                    syncCoordinator.registeredActiveWalletId == countActivation.walletId &&
                    lockedState.scripts.any { it.script == countActivation.script && it.scriptType == "lock" }) {
                    cellCountReadinessTracker.registered(countActivation)
                    countActivation.copy(stage = CellCountStage.REGISTERED)
                } else countActivation
                cellCountReadinessTracker.observe(observation, lockedState)
            }
            var updated = false
            lockedState.scripts.forEach { script ->
                val walletId = syncCoordinator.getWalletIdForScript(script.script.args) ?: return@forEach
                val block = script.blockNumber.removePrefix("0x").toLongOrNull(16) ?: return@forEach
                if (block > getWalletSyncBlock(walletId)) {
                    setWalletSyncBlock(walletId, block, onlyIfWalletExists = true)
                    updated = true
                    if (walletId == activeWalletId) {
                        logger.d(TAG, "💾 Saved sync progress: block $block (wallet=$walletId)")
                    }
                }
            }
            lockedState to updated
        }
        val state = persisted?.first ?: syncEngine.readChainSyncState().also {
            logger.d(TAG, "Registration in flight: sync progress not saved this poll (#539)")
        }
        val tipNumber = state.tipNumber
        val scripts = state.scripts

        if (persisted != null) {
            // BALANCED: re-evaluate eligible set once after all updates landed.
            // Outside the lock: it may register, which takes the lock itself.
            if (persisted.second && walletPreferences.getSyncStrategy() == SyncStrategy.BALANCED) {
                maybeReregisterBalanced()
            }

            // #82 phase 2: resolve PENDING sub-account discovery candidates.
            // Their scripts ride along in `scripts` (registered with empty
            // walletId, so the wallet loop above skips them). Throttled
            // internally; never allowed to break the status poll. Skipped
            // with the progress writes while a registration is in flight.
            runCatching {
                if (syncCoordinator.refreshScriptRecovery(currentNetwork)) scriptRecoveryRegistrationPending = true
                if (scriptRecoveryRegistrationPending) {
                    registerAccountWithStrategy(walletPreferences.getSyncMode(walletId = activeWalletId),
                        walletPreferences.getCustomBlockHeight(walletId = activeWalletId), savePreference = false).getOrThrow()
                    scriptRecoveryRegistrationPending = false
                }
                subAccountReconciler.reconcile(
                    recoveryByCandidate = syncCoordinator.candidateRecoveryStates(currentNetwork),
                    scannedByArgs = scripts.associate { s ->
                        s.script.args to (s.blockNumber.removePrefix("0x").toLongOrNull(16) ?: 0L)
                    },
                    tipHeight = tipNumber,
                )
            }.onFailure { logger.w(TAG, "Sub-account candidate reconcile failed (non-fatal)", it) }
        }

        // Active wallet's block, its progress percentage and the +-10-block
        // isSynced window, all derived by the shared sync engine. The
        // per-wallet bookkeeping above stays here: it is Android-only.
        val snapshot = syncEngine.computeStatus(state, _walletInfo.value?.script?.args)
        val scriptBlockNumber = snapshot.scriptBlockNumber
        val progress = snapshot.progress
        val isSynced = snapshot.isSynced

        AccountStatusResponse(
            address = addr,
            isRegistered = _isRegistered.value,
            tipNumber = tipNumber.toString(),
            syncedToBlock = scriptBlockNumber.toString(),
            syncProgress = progress.coerceIn(0.0, 1.0),
            isSynced = isSynced
        )
    }

    suspend fun getCells(address: String? = null, limit: Int = 100, cursor: String? = null): Result<CellsResponse> = runCatching {
        // If a caller passes an address, honor it — decode to script. This is what
        // mutex-guarded send paths rely on: the snapshot taken at the top of
        // prepareAndSend is authoritative even if _walletInfo.value mutates while
        // we're holding the mutex (wallet switch). Falls back to active wallet
        // for back-compat callers that don't pass address.
        val script = if (address != null) {
            AddressUtils.parseAddress(address)
                ?: throw Exception("Invalid address: $address")
        } else {
            _walletInfo.value?.script ?: throw Exception("No wallet")
        }
        ledgerReader.getCells(script, limit, cursor).getOrThrow()
    }

    private suspend fun currentTipNumberOrZero(): Long = lightClient.currentTipNumberOrZero()

    // ========================================
    // Send (delegated to the shared [SendPipeline])
    // ========================================
    //
    // The pipeline owns the send mutex, the session-broadcast set, cell
    // reservation, the pre-broadcast rows and the broadcast itself. What stays
    // here is the sender snapshot: the network, the active wallet's id and lock
    // script, the sync flag and the repository scope, bundled by [sendContext].

    /** @see SendPipeline.previewTransfer */
    suspend fun previewTransfer(
        fromAddress: String,
        recipients: List<RecipientOutput>,
    ): TransferPlan = sendPipeline.previewTransfer(sendContext(), fromAddress, recipients)

    /** @see SendPipeline.maxSendable: bounded, shares the cell walk, honours reservations. */
    suspend fun maxSendable(fromAddress: String, recipientAddress: String?): Long =
        sendPipeline.maxSendable(sendContext(), fromAddress, recipientAddress)

    suspend fun previewBatches(fromAddress: String, batches: List<List<RecipientOutput>>): List<Long> =
        sendPipeline.previewBatches(sendContext(), fromAddress, batches)

    suspend fun sendReviewed(
        review: com.rjnr.pocketnode.data.send.ReviewedTransfer,
        privateKey: ByteArray,
        isCurrent: () -> Boolean,
        onSigned: () -> Unit = {},
    ): String = sendPipeline.sendReviewed(sendContext(), review, PrivateKeySigner(privateKey), {
        val current = sendContext()
        isCurrent() && current.walletId == review.walletId && current.network == review.network && current.activeScript == review.sourceScript
    }, onSigned)

    /**
     * Plain secp256k1 transfer. fromAddress is the authoritative sender
     * identity (captured by SendViewModel before this call) and is trusted
     * over live repository globals.
     *
     * The caller retains key ownership; onSigned lets its owner wipe after the last
     * signature, before persistence/broadcast. Owners also wipe in finally on failure.
     */
    suspend fun prepareAndSend(
        fromAddress: String,
        toAddress: String,
        amountShannons: Long,
        privateKey: ByteArray,
        /** Fee the user confirmed on the review sheet; the send aborts if the build no longer matches it (#490). */
        expectedFeeShannons: Long? = null,
        onSigned: () -> Unit = {},
    ): Result<String> = sendPipeline.prepareAndSend(
        ctx = sendContext(),
        fromAddress = fromAddress,
        toAddress = toAddress,
        amountShannons = amountShannons,
        signer = PrivateKeySigner(privateKey),
        onSigned = onSigned,
        expectedFeeShannons = expectedFeeShannons,
    )

    /** @see SendPipeline.prepareAndSendBulk */
    suspend fun prepareAndSendBulk(
        fromAddress: String,
        recipients: List<RecipientOutput>,
        privateKey: ByteArray
    ): Result<String> = sendPipeline.prepareAndSendBulk(
        ctx = sendContext(),
        fromAddress = fromAddress,
        recipients = recipients,
        signer = PrivateKeySigner(privateKey),
    )

    /** Binds this batch to the reviewed source; preserves shared cancellation and borrowed key ownership. */
    internal suspend fun prepareAndSendBulkOrThrow(
        fromAddress: String, recipients: List<RecipientOutput>, privateKey: ByteArray,
        expectedWalletId: String, expectedNetwork: NetworkType,
    ): String {
        val context = sendContext()
        if (context.walletId != expectedWalletId || context.network != expectedNetwork) {
            throw kotlinx.coroutines.CancellationException("Send source changed")
        }
        return sendPipeline.prepareAndSendBulk(context, fromAddress, recipients, PrivateKeySigner(privateKey)).getOrThrow()
    }

    /** @see SendPipeline.retryBroadcast */
    suspend fun retryBroadcast(txHash: String): Result<String> =
        sendPipeline.retryBroadcast(sendContext(), txHash)

    /** @see SendPipeline.sendTransaction */
    suspend fun sendTransaction(
        transaction: Transaction,
        expectedWalletId: String? = null,
        pendingFeeShannons: Long? = null,
        pendingDirection: String = "out",
    ): Result<String> = sendPipeline.sendTransaction(
        ctx = sendContext(),
        transaction = transaction,
        expectedWalletId = expectedWalletId,
        pendingFeeShannons = pendingFeeShannons,
        pendingDirection = pendingDirection,
    )

    /** @see SendPipeline.buildReserveAndSend */
    private suspend fun buildReserveAndSend(
        fromAddress: String,
        pendingDirection: String = "out",
        pendingAmountShannons: Long? = null,
        pendingFeeShannons: Long? = null,
        build: (availableCells: List<Cell>, network: NetworkType) -> Transaction
    ): String = sendPipeline.buildReserveAndSend(
        ctx = sendContext(),
        fromAddress = fromAddress,
        pendingDirection = pendingDirection,
        pendingAmountShannons = pendingAmountShannons,
        pendingFeeShannons = pendingFeeShannons,
        build = build,
    )

    /**
     * One history walk at a time per (wallet, network, page): Home and Activity
     * share an in-flight load instead of each walking (and holding) the whole
     * history. Runs in [scope], so one caller leaving does not cancel it.
     */
    private val transactionsFlight = SingleFlight<HistoryLoadKey, Result<TransactionsResponse>>(scope)

    /** Runs at the start of a history load, after its inputs were captured; a test seam for the dispatch gap. */
    internal var beforeHistoryLoad: suspend () -> Unit = {}

    /** The wallet, its lock script, the network and the page a history load is for. */
    private data class HistoryLoadKey(
        val walletId: String,
        val script: com.rjnr.pocketnode.data.gateway.models.Script?,
        val network: NetworkType,
        val limit: Int,
        val cursor: String?,
    )

    suspend fun getTransactions(limit: Int = 50, cursor: String? = null): Result<TransactionsResponse> {
        // All read in one step, before the load is dispatched: a wallet switch
        // after this point cannot make the load walk another wallet's script
        // and cache it under this wallet's id.
        val walletId = activeWalletId
        val script = _walletInfo.value?.script
        val network = currentNetwork
        return transactionsFlight.run(HistoryLoadKey(walletId, script, network, limit, cursor)) {
            loadTransactions(walletId, script, network, limit, cursor)
        }
    }

    private suspend fun loadTransactions(
        walletId: String,
        script: com.rjnr.pocketnode.data.gateway.models.Script?,
        network: NetworkType,
        limit: Int,
        cursor: String?,
    ): Result<TransactionsResponse> {
        beforeHistoryLoad()
        return ledgerReader.getTransactions(
            activeScript = script,
            activeWalletId = walletId,
            // A load that outlives its wallet (switched away or deleted) does
            // not write that wallet's cache after the fact.
            walletStillCurrent = { activeWalletId == walletId },
            network = network,
            limit = limit,
            cursor = cursor,
            // Public #538: a gap-limit sweep's own hash and fee, recorded at
            // send time (GapLimitGateway), so its confirmed row reads "self"
            // with the fee rather than "Received".
            sweepFeeShannons = { hash -> walletPreferences.sweepFeeShannons(walletId, network.name, hash) },
        )
    }

    /**
     * @see LedgerReader.selfWalletLockArgsFor. Exposed for the wiring test,
     * as public main's GatewayRepository does (#538).
     */
    internal suspend fun selfWalletLockArgsFor(mainScriptArgs: String, walletId: String): Set<String> =
        ledgerReader.selfWalletLockArgsFor(mainScriptArgs, walletId, currentNetwork)

    suspend fun getTransactionStatus(txHash: String): Result<TransactionStatusResponse> =
        ledgerReader.getTransactionStatus(txHash)

    fun getCurrentAddress(): String? {
        val info = _walletInfo.value ?: return null
        return when (currentNetwork) {
            NetworkType.TESTNET -> info.testnetAddress
            NetworkType.MAINNET -> info.mainnetAddress
        }
    }

    suspend fun getPrivateKey(): ByteArray {
        return if (activeWalletId.isNotEmpty()) {
            keyManager.getPrivateKeyForWallet(activeWalletId)
                ?: throw IllegalStateException("No key found for active wallet $activeWalletId")
        } else {
            keyManager.getPrivateKey() // legacy single-wallet only
        }
    }

    /**
     * Get the current block number from the registered script in the light client.
     * This represents how far the light client has synced for our wallet.
     * In multi-wallet mode, matches the active wallet's script by lock args.
     */
    private fun getExistingScriptBlock(): Long =
        ledgerReader.existingScriptBlock(_walletInfo.value?.script?.args)


    // ========================================
    // DAO Operations (delegated to [DaoGateway], #460)
    // ========================================
    //
    // The DAO bodies live on [DaoGateway]; what stays here is the context it
    // reads the repository's mutable state through, plus a forward per public
    // member so the DAO screen's API is unchanged.

    private fun daoContext(): DaoGateway.DaoContext = DaoGateway.DaoContext(
        network = { currentNetwork },
        walletId = { activeWalletId },
        walletInfo = { _walletInfo.value },
        currentAddress = { getCurrentAddress() },
        existingScriptBlock = { getExistingScriptBlock() },
        privateKey = { getPrivateKey() },
        sendContext = { sendContext() },
        transactionStatus = { hash -> getTransactionStatus(hash) },
        setScriptsAndRecord = { statuses, walletIds, cmd, allowRewind ->
            setScriptsAndRecord(statuses, walletIds, cmd, allowRewind)
        },
    )

    /** @see DaoGateway.getDaoDeposits */
    suspend fun getDaoDeposits(): Result<List<DaoDeposit>> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { daoGateway.getDaoDeposits(daoContext()) }

    /** @see DaoGateway.getInFlightWithdrawOutPoints */
    suspend fun getInFlightWithdrawOutPoints(): List<OutPoint> =
        pinnedToActiveWallet({ emptyList() }) { daoGateway.getInFlightWithdrawOutPoints(daoContext()) }

    /** @see DaoGateway.rescanForOlderDaoDeposits */
    suspend fun rescanForOlderDaoDeposits(): Result<Long> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { daoGateway.rescanForOlderDaoDeposits(daoContext()) }

    /** @see DaoGateway.depositToDao */
    suspend fun depositToDao(amountShannons: Long): Result<String> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { daoGateway.depositToDao(daoContext(), amountShannons) }

    /** @see DaoGateway.depositToDao */
    suspend fun depositToDao(amountShannons: Long, privateKey: ByteArray): Result<String> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { daoGateway.depositToDao(daoContext(), amountShannons, privateKey) }

    /** @see DaoGateway.withdrawFromDao */
    suspend fun withdrawFromDao(depositOutPoint: OutPoint): Result<String> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { daoGateway.withdrawFromDao(daoContext(), depositOutPoint) }

    /** @see DaoGateway.withdrawFromDao */
    suspend fun withdrawFromDao(depositOutPoint: OutPoint, privateKey: ByteArray): Result<String> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { daoGateway.withdrawFromDao(daoContext(), depositOutPoint, privateKey) }

    /** @see DaoGateway.unlockPreflight */
    suspend fun unlockPreflight(withdrawingOutPoint: OutPoint): Result<Unit> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { daoGateway.unlockPreflight(daoContext(), withdrawingOutPoint) }

    /** @see DaoGateway.unlockDao */
    suspend fun unlockDao(withdrawingOutPoint: OutPoint, selected: DaoDeposit? = null): Result<String> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { daoGateway.unlockDao(daoContext(), withdrawingOutPoint, selected) }

    /** @see DaoGateway.unlockDao */
    suspend fun unlockDao(withdrawingOutPoint: OutPoint, privateKey: ByteArray, selected: DaoDeposit? = null): Result<String> =
        pinnedToActiveWallet({ Result.failure(WalletChangedDuringCallException()) }) { daoGateway.unlockDao(daoContext(), withdrawingOutPoint, privateKey, selected) }


    // Sync registration + BALANCED filter delegated to [SyncCoordinator] (#106).
    private fun isCurrentCellCountSource(source: CellCountReadiness?): Boolean =
        source != null && source.walletId == activeWalletId && source.network == currentNetwork &&
            source.address == getCurrentAddress() && source.script == _walletInfo.value?.script

    private fun markCellCountRegistered(source: CellCountReadiness?) {
        if (isCurrentCellCountSource(source)) cellCountReadinessTracker.registered(source)
    }

    private fun makeSyncContext(): SyncCoordinator.SyncContext {
        val countActivation = cellCountReadiness.value
        return SyncCoordinator.SyncContext(
            network = currentNetwork,
            activeWalletId = activeWalletId,
            awaitNodeReady = ::awaitNodeReady,
            getWalletSyncBlock = { walletId -> getWalletSyncBlock(walletId) },
            onScriptsRegistered = {
                _isRegistered.value = true
                markCellCountRegistered(countActivation)
            },
            liveActiveWalletId = { activeWalletId },
        )
    }

    private suspend fun setScriptsAndRecord(
        statuses: List<JniScriptStatus>,
        walletIds: List<String>,
        cmd: Int,
        allowRewind: Boolean = false,
    ): Boolean = syncCoordinator.setScriptsAndRecord(statuses, walletIds, cmd, currentNetwork, allowRewind)

    private suspend fun maybeReregisterBalanced() {
        syncCoordinator.maybeReregisterBalanced(makeSyncContext())
    }

    /**
     * [registerAllWalletScripts] for callers that only refresh the set (a
     * wallet switch, strategy registration, the gap-limit scan): if the user
     * switched wallets before this set landed, the switch's own registration
     * supersedes it, so the abort is a quiet no-op, not an error (#431).
     */
    private suspend fun registerAllWalletsQuietlyIfSuperseded(skipIfActiveRegistered: Boolean = false) {
        try {
            registerAllWalletScripts(skipIfActiveRegistered)
        } catch (e: ActiveWalletChangedException) {
            logger.d(TAG, "Registration superseded by a wallet switch: ${e.message}")
        }
    }

    private suspend fun registerAllWalletScripts(skipIfActiveRegistered: Boolean = false) {
        syncCoordinator.registerAllWalletScripts(
            ctx = makeSyncContext().copy(skipIfActiveRegistered = skipIfActiveRegistered),
        )
    }

    /**
     * Make sure the wallet the user is on ends up registered (#539): when the
     * last set that landed was computed for another wallet (a superseded or
     * failed switch registration, or [activeWalletId] reassigned outside a
     * switch), register the active wallet once through the normal strategy
     * path. The registration re-checks under the lock and is a no-op when
     * another registration got there first. Never throws.
     */
    private suspend fun ensureActiveWalletRegistered(allowAdopt: Boolean = true) {
        val active = activeWalletId
        if (active.isEmpty() || syncCoordinator.registeredActiveWalletId == active) return
        if (!currentCoroutineContext().isActive) return
        logger.i(TAG, "Active wallet is not the registered one; registering it (#539)")
        try {
            when (walletPreferences.getSyncStrategy()) {
                SyncStrategy.ALL_WALLETS, SyncStrategy.BALANCED ->
                    registerAllWalletsQuietlyIfSuperseded(skipIfActiveRegistered = true)
                SyncStrategy.ACTIVE_ONLY -> {
                    // registerAccount registers _walletInfo's script under
                    // activeWalletId. After a reassignment outside a switch
                    // (startup, resolveActiveWalletType) _walletInfo may
                    // still hold the previous wallet: registering then would
                    // put that wallet's script under this id. Adopt the
                    // active wallet through the normal switch path instead,
                    // so the displayed wallet and the registered script are
                    // both the active wallet's (#539). That path's own
                    // follow-up passes allowAdopt = false, so this runs at
                    // most once and cannot loop.
                    val entity = walletDao.getById(active)
                    if (entity == null) {
                        logger.w(TAG, "Active wallet $active has no entity; not registering it (#539)")
                        return
                    }
                    val expectedScript = keyManager.deriveWalletInfoFromEntity(entity).script
                    if (_walletInfo.value?.script != expectedScript) {
                        if (!allowAdopt) {
                            logger.w(TAG, "Active wallet's info is not loaded; not registering it here (#539)")
                            return
                        }
                        logger.i(TAG, "Loaded wallet info is not the active wallet's; adopting it (#539)")
                        onActiveWalletChanged(entity)
                        return
                    }
                    val mode = walletPreferences.getSyncMode(walletId = active)
                    registerAccount(
                        syncMode = mode,
                        customBlockHeight = if (mode == SyncMode.CUSTOM) {
                            walletPreferences.getCustomBlockHeight(walletId = active)
                        } else null,
                        savePreference = false,
                        skipIfActiveRegistered = true,
                    ).getOrThrow()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Registering the active wallet failed: ${e.message}")
        }
    }

    /**
     * The last "make sure the active wallet is registered" pass launched on
     * the repository scope ([reassignActiveWallet], or a cancelled
     * [onActiveWalletChanged]), if any. Test seam.
     */
    internal var ensureRegistration: Job? = null
        private set

    /**
     * Reassign [activeWalletId] outside a wallet switch (startup,
     * [resolveActiveWalletType]). When the id really changes after a set
     * has landed (or from one wallet to another), the registered set may
     * be another wallet's, so follow with one registration through the
     * normal path (#539). The cold-start assignment from "" with nothing
     * registered yet triggers none: every registration reads the live id
     * under the lock, and the startup registration covers it.
     */
    private fun reassignActiveWallet(walletId: String) {
        val previous = activeWalletId
        activeWalletId = walletId
        if (walletId != previous) clearBalance()
        if (walletId == previous || walletId.isEmpty()) return
        if (previous.isEmpty() && syncCoordinator.registeredActiveWalletId == null) return
        ensureRegistration = scope.launch { ensureActiveWalletRegistered() }
    }

    // ========================================
    // Sync Progress Polling
    // ========================================

    // One rescue rescan per wallet per process (#332) — the rescan itself
    // takes hours on a long-history wallet; re-firing restarts it.
    private val balanceRescanAttempted =
        java.util.Collections.synchronizedSet(mutableSetOf<String>())

    // The session-broadcast set moved to SendPipeline with the send path.

    /** @see SyncEngine.start */
    fun startSyncPolling() = syncEngine.start(scope, this)

    /** @see SyncEngine.stop */
    fun stopSyncPolling() = syncEngine.stop()

    // ========================================
    // Background Sync Service
    // ========================================

    /**
     * Start the foreground sync service if background sync is enabled.
     */
    fun startBackgroundSync() {
        // Play build ships no foreground service (Google FGS policy rejected the
        // dataSync justification, #338). The flag is false only on `playRelease`;
        // the GitHub/website release keeps the FGS. Guard here, the single call
        // site, so the manifest overlay that strips FOREGROUND_SERVICE_* can never
        // be paired with a startForegroundService() that would then crash.
        if (!BuildConfig.BG_FGS_ENABLED) {
            logger.d(TAG, "FGS compiled out for this build (Play); sync stays foreground-first")
            return
        }
        if (!walletPreferences.isBackgroundSyncEnabled()) {
            logger.d(TAG, "Background sync disabled, not starting service")
            return
        }
        logger.d(TAG, "Starting background sync service")
        syncServiceCommands.start()
    }

    /**
     * Stop the foreground sync service.
     */
    fun stopBackgroundSync() {
        logger.d(TAG, "Stopping background sync service")
        syncServiceCommands.stop()
    }

    companion object {
        private const val TAG = "GatewayRepository"

        // BROADCAST_ERROR_PREFIX moved to SendPipeline with the send path.

        // MAX_CONCURRENT_WALLET_SCRIPTS + BALANCED_LAG_THRESHOLD moved to
        // SyncCoordinator (#106). Tests now import SyncCoordinator.BALANCED_LAG_THRESHOLD
        // directly.
    }
}
