package com.rjnr.pocketnode.ui.screens.home

import com.rjnr.pocketnode.ui.util.UiMessage
import com.rjnr.pocketnode.R
import androidx.fragment.app.FragmentActivity
import com.rjnr.pocketnode.core.log.Logger
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import com.rjnr.pocketnode.data.gateway.CacheManager
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.SyncProgress
import com.rjnr.pocketnode.data.sync.SyncStallDetector
import com.rjnr.pocketnode.data.wallet.GapLimitResolution
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.gateway.UpgradeScanPlan
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import com.rjnr.pocketnode.BuildConfig
import com.rjnr.pocketnode.data.auth.AuthManager
import com.rjnr.pocketnode.data.auth.PinManager
import com.rjnr.pocketnode.data.price.PricePolicy
import com.rjnr.pocketnode.data.price.PriceRepository
import com.rjnr.pocketnode.data.price.PriceServiceDisabledException
import com.rjnr.pocketnode.data.price.fiatCentsFor
import com.rjnr.pocketnode.data.price.isFiatShown
import com.rjnr.pocketnode.data.update.UpdateDownloader
import com.rjnr.pocketnode.data.update.UpdateInfo
import com.rjnr.pocketnode.data.update.UpdateRepository
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.WalletInfo
import com.rjnr.pocketnode.data.wallet.WalletRepository
import com.rjnr.pocketnode.ui.components.WalletGroup
import com.rjnr.pocketnode.ui.util.addressFor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import javax.inject.Inject
import com.rjnr.pocketnode.util.redactAddress

private const val TAG = "HomeViewModel"

// Price refresh tunables (#117 deferred items), shared with iOS in PricePolicy.
//   PRICE_REFRESH_INTERVAL_MS: how often the periodic ticker fires.
//   PRICE_STALENESS_THRESHOLD_MS: minimum age before refreshPriceIfStale
//     actually re-fetches. Lower than the interval so a foreground tap can
//     bypass the timer and refresh immediately if the cached price is old.
private const val PRICE_REFRESH_INTERVAL_MS: Long = PricePolicy.REFRESH_INTERVAL_MS
private const val BALANCE_RETRY_TICK_MS: Long = 15_000L

/** How often the peers are read until the first one is found or the phone counts as offline (#657). */
private const val FIRST_PEER_TICK_MS: Long = 5_000L
private const val PRICE_STALENESS_THRESHOLD_MS: Long = PricePolicy.STALENESS_THRESHOLD_MS

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repository: GatewayRepository,
    private val priceRepository: PriceRepository,
    private val walletRepository: WalletRepository,
    private val updateRepository: UpdateRepository,
    private val updateDownloader: UpdateDownloader,
    private val pinManager: PinManager,
    private val authManager: AuthManager,
    private val cacheManager: CacheManager,
    private val lightClient: com.rjnr.pocketnode.data.gateway.LightClientReadOnly,
    // Concrete (#461): spans SyncPreferences, UiPreferences and
    // AppStatePreferences, and observes the Android-only coachmark StateFlow.
    private val walletPreferences: com.rjnr.pocketnode.data.wallet.WalletPreferences,
    private val seedPhraseAuthorizer: com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer,
    private val keyMaterialDao: com.rjnr.pocketnode.data.database.dao.KeyMaterialDao,
    private val pendingBroadcastDao: com.rjnr.pocketnode.data.database.dao.PendingBroadcastDao,
    private val savedStateHandle: androidx.lifecycle.SavedStateHandle,
    private val logger: Logger,
    private val eventNotifier: com.rjnr.pocketnode.data.events.EventNotifier,
) : ViewModel() {

    /**
     * Survives process death so the sync-options bottom sheet re-opens after
     * the user taps the explorer-lookup link, gets briefly killed by the OEM
     * memory manager / auth gate, and returns. Without this the dialog closes
     * silently and the user lands on Home instead of where they were. (#90)
     *
     * Both flows go through `SyncOptionsSheet` and both expose the explorer
     * lookup, so both must be restored: the settings/runtime change flow
     * (`showSyncOptionsDialog`) AND the post-import flow that asks the user
     * to choose a sync start point right after wallet creation/import
     * (`showPostImportSyncDialog`).
     */
    private val SAVED_KEY_SHOW_SYNC_OPTIONS = "showSyncOptionsDialog"
    private val SAVED_KEY_SHOW_POST_IMPORT_SYNC = "showPostImportSyncDialog"

    /** Monotonic clock for the history throttle and the read backoffs; a test seam. */
    internal var elapsedRealtime: () -> Long = { android.os.SystemClock.elapsedRealtime() }

    // Skip-overlapping guard for refreshTransactionsOnly. The fn is called from
    // refresh(), the syncProgress observer (silent), and wallet switches; under
    // load these can fire within milliseconds. tryLock means we never queue a
    // duplicate JNI/Room round-trip — the second caller bails immediately.
    private val txRefreshMutex = Mutex()

    // #189: while the node reports syncing, the poll ticks every 5 s and each
    // tick used to re-read the whole history. Since 1.8.8 a wallet spends long
    // stretches "syncing" (history recovery rescans from block 0), which
    // doubled the refresh rate against the 10 s synced cadence. Cap the
    // syncing-branch refresh at the synced cadence. Monotonic clock, and a
    // trigger that lands inside the window is applied when it ends.
    private val syncingTxRefresh = TrailingThrottle(
        intervalMs = SYNCING_TX_REFRESH_MIN_MS,
        now = { elapsedRealtime() },
        scope = viewModelScope,
        // Rechecked here: a trailing run scheduled before a load failed must not
        // fire inside the wait that failure started (treated as handled).
        action = { !historyBackoff.canAttempt() || refreshTransactionsOnly(silent = true) != TxLoad.SKIPPED },
    )

    // Tracks whether the user has dismissed the stall banner this session.
    // Reset on sync mode change, wallet switch, network switch (each clears
    // the detector and re-opens the banner if the new sync also stalls).
    private var stallBannerDismissed: Boolean = false
    private val syncStallDetector = SyncStallDetector()

    private val _uiState = MutableStateFlow(
        // Restore the sync-options dialog visibility across process death so
        // the explorer-lookup → Chrome → return flow doesn't drop the user
        // back on Home instead of the dialog they were filling out (#90).
        HomeUiState(
            showSyncOptionsDialog = savedStateHandle.get<Boolean>(SAVED_KEY_SHOW_SYNC_OPTIONS) ?: false,
            showPostImportSyncDialog = savedStateHandle.get<Boolean>(SAVED_KEY_SHOW_POST_IMPORT_SYNC) ?: false,
            isPriceServiceEnabled = walletPreferences.isPriceServiceEnabled(),
            // Seeded so the first frame on testnet never shows the fiat placeholder.
            currentNetwork = repository.currentNetwork,
            // Nothing is known about the peers yet, so the chip must not start at "Synced".
            isFindingPeers = true,
        )
    )
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    // Captures a pending APK download URL + size when the user is sent to
    // Android settings to grant install-from-unknown-sources. On ON_RESUME
    // we check `canInstallPackages()` and start the download automatically
    // so the user does not have to wait for the next launch / re-tap Update.
    private var pendingUpdateApkUrl: String? = null
    private var pendingUpdateApkSize: Long = 0L

    // Tracks the last successful CKB/USD fetch so we can throttle
    // refresh-on-foreground and the 5-min ticker (#117 deferred items).
    private var lastPriceFetchAt: Long = 0L

    /**
     * Broadcast lifecycle for the home rows (#432). Re-subscribes on network
     * switch; the watchdog's CAS updates arrive through Room, so a row moves
     * Broadcasting -> Pending -> Confirmed/Failed in place with no extra polling
     * and no JNI round-trip of our own.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeBroadcastStates() {
        viewModelScope.launch {
            // Keyed on the network AND the active wallet (Codex P2 on #565):
            // a wallet change (Home's switch, Wallet Manager, a delete or a
            // cancelled add) re-subscribes to the new wallet's rows, and the
            // previous wallet's are cleared at once rather than left showing
            // until Room answers.
            combine(
                _uiState.map { it.currentNetwork }.distinctUntilChanged(),
                walletRepository.getActiveWallet().map { it?.walletId ?: "" }.distinctUntilChanged(),
            ) { network, walletId -> network to walletId }
                .distinctUntilChanged()
                .flatMapLatest { (network, walletId) ->
                    pendingBroadcastDao.observeAll(walletId, network.name)
                        .onStart { emit(emptyList()) }
                }
                .catch { e -> logger.w(TAG, "broadcast state stream failed: ${e.message}") }
                .collect { rows ->
                    val states = rows.associate { row ->
                        row.txHash to com.rjnr.pocketnode.ui.transaction.BroadcastInfo(
                            state = row.state,
                            nullCount = row.nullCount,
                            createdAt = row.createdAt,
                        )
                    }
                    _uiState.update { it.copy(broadcastStates = states) }
                }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun observeRecovery() {
        viewModelScope.launch {
            combine(
                repository.network,
                walletRepository.getActiveWallet().map { it?.walletId ?: "" }.distinctUntilChanged(),
            ) { network, walletId -> network to walletId }
                .distinctUntilChanged()
                .flatMapLatest { (network, walletId) ->
                    repository.historyRecovery.observeRecords(walletId, network.name)
                        .onStart { emit(com.rjnr.pocketnode.data.history.RecoveryRecords()) }
                        .map { records -> Triple(network, walletId, records) }
                }
                .catch { e -> logger.w(TAG, "History display unavailable", e) }
                .collect { (network, walletId, records) ->
                    val hidden = walletId.isNotEmpty() && walletPreferences.isOlderRecordsHiddenOnHome(walletId, network)
                    _uiState.update {
                        it.copy(
                            recovery = records, recoveryNetwork = network, recoveryWalletId = walletId,
                            olderRecordsHiddenOnHome = hidden,
                        )
                    }
                }
        }
    }

    /**
     * "Don't show here" on the older records card: hides the card on Home for the wallet and
     * network that card was drawn for, across launches. Nothing is deleted and Activity keeps the
     * list.
     *
     * The card passes its own wallet and network: a tap that lands in the frame after a wallet
     * switch still belongs to the card the user saw, never to the wallet that just became active.
     */
    fun onOlderRecordsRemovedFromHome(network: NetworkType, walletId: String) {
        if (walletId.isEmpty()) return
        walletPreferences.hideOlderRecordsOnHome(walletId, network)
        _uiState.update {
            if (it.recoveryNetwork == network && it.recoveryWalletId == walletId) it.copy(olderRecordsHiddenOnHome = true) else it
        }
    }

    // 1-second clock tick used by the sync coachmark combine. Cancelled with
    // viewModelScope. Kept as a class-level Flow (rather than a suspend loop) so
    // we can compose it into `combine` cleanly. Declared before `init` because
    // the init block references it.
    private val coachmarkClockTick = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(1_000)
        }
    }

    init {
        loadWalletType()
        refreshSecurityState()
        // No self-update on Play builds (updater compiled out, permission stripped).
        if (BuildConfig.UPDATER_ENABLED) checkForUpdate()

        viewModelScope.launch {
            initializeWallet()
        }

        // Periodic price refresh — fetches every 5 min while the VM is alive
        // (i.e. while HomeScreen is in the back stack). Kept simple: a delay
        // loop, no separate Job lifecycle. Cancelled automatically when
        // viewModelScope tears down.
        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(PRICE_REFRESH_INTERVAL_MS)
                refreshPriceIfStale()
            }
        }

        // A missing or saved-only balance keeps being retried on a timer too, not
        // only from sync-poll emissions (a stalled poll emits nothing).
        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(BALANCE_RETRY_TICK_MS)
                retryLiveBalanceIfNeeded()
                // With no peers the tip stops moving, so the sync flow has nothing new
                // to emit and would never report the peers going away (#657).
                refreshPeerCountIfIdle()
            }
        }

        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(FIRST_PEER_TICK_MS)
                if (_uiState.value.isFindingPeers) refreshPeerCountIfIdle()
            }
        }

        // React live to the "Fiat price" network-services switch (#531),
        // wherever it's flipped from (only Settings today). `drop(1)` skips
        // the flow's initial replay: startup fetch is already handled by
        // initializeWallet() -> fetchPrice(). Off: hide the fiat line rather
        // than leave a stale value. On: fetch immediately, no waiting for the
        // 5-min ticker.
        viewModelScope.launch {
            walletPreferences.priceServiceEnabledFlow.collect { enabled ->
                _uiState.update { it.copy(isPriceServiceEnabled = enabled) }
            }
        }
        viewModelScope.launch {
            repository.lightClientReset.collect { reset ->
                _uiState.update { it.copy(lightClientReset = reset) }
            }
        }
        viewModelScope.launch {
            walletPreferences.priceServiceEnabledFlow.drop(1).collect { enabled ->
                if (enabled) {
                    fetchPrice()
                } else {
                    _uiState.update { it.copy(fiatCents = null, ckbUsdPrice = null) }
                }
            }
        }

        viewModelScope.launch {
            var previousWalletInfo: WalletInfo? = null
            repository.walletInfo.collect { info ->
                val walletChanged = previousWalletInfo != null && info != null && previousWalletInfo != info
                previousWalletInfo = info
                _uiState.update {
                    it.copy(
                        walletInfo = info,
                        address = repository.getCurrentAddress() ?: ""
                    )
                }
                // When wallet changes externally (e.g. from WalletManager, or a
                // delete in Wallet Settings, #563), drop the previous wallet's
                // per-wallet UI state the way switchWallet does, then refresh.
                // Home's own switch does that itself, so its change is skipped
                // here whether it arrives during the switch or after it
                // (#563 review F5: one refresh per switch).
                if (walletChanged && !ownSwitchInFlight && info !== ownSwitchWalletInfo) {
                    onWalletChangedExternally()
                }
            }
        }

        viewModelScope.launch {
            repository.balance.collect { balance ->
                val shannons = balance?.capacityAsLong() ?: 0L
                _uiState.update { current ->
                    val price = current.ckbUsdPrice
                    val fiat = fiatCentsFor(current.currentNetwork, shannons, price)
                    current.copy(
                        balanceShannons = shannons,
                        hasBalance = balance != null,
                        balanceAsOfBlock = balance?.asOfBlock?.removePrefix("0x")?.toLongOrNull(16)?.takeIf { it > 0 },
                        fiatCents = fiat ?: current.fiatCents
                    )
                }
            }
        }

        viewModelScope.launch {
            repository.balanceIsLive.collect { live ->
                _uiState.update { it.copy(isBalanceLive = live) }
            }
        }

        viewModelScope.launch {
            repository.network.collect { network ->
                _uiState.update { it.copy(currentNetwork = network) }
            }
        }

        observeBroadcastStates()
        observeRecovery()

        viewModelScope.launch {
            repository.isSwitchingNetwork.collect { switching ->
                _uiState.update { it.copy(isSwitchingNetwork = switching) }
            }
        }

        viewModelScope.launch {
            walletRepository.walletsFlow.collect { wallets ->
                val parentWallets = wallets.filter { it.parentWalletId == null }
                val groups = parentWallets.map { parent ->
                    WalletGroup(
                        wallet = parent,
                        subAccounts = wallets.filter { it.parentWalletId == parent.walletId }
                    )
                }
                _uiState.update { it.copy(wallets = wallets, walletGroups = groups) }
                // Fetch cached balances for all wallets
                refreshWalletBalances(wallets)
            }
        }

        // #286 staleness pill, latched at VM creation (= app open). Fires for
        // BOTH directions of the failure: bg sync off and the wallet went
        // stale, AND bg sync ON but the service silently died (OEM kill, 6h
        // dataSync budget, notification revocation) — the copy differs, the
        // staleness test doesn't.
        run {
            val staleAtOpen = isBgSyncStale(
                lastSyncedAtMs = walletPreferences.getLastSyncedAt().takeIf { it > 0 },
                nowMs = System.currentTimeMillis(),
            )
            if (shouldShowBgSyncStaleNotice(
                    staleAtOpen = staleAtOpen,
                    dismissed = walletPreferences.isBgSyncPillDismissed(),
                    canRunBackgroundSync = BuildConfig.BG_FGS_ENABLED,
                )
            ) {
                _uiState.update {
                    it.copy(
                        showBgSyncStalePill = true,
                        bgSyncEnabledAtOpen = walletPreferences.isBackgroundSyncEnabled(),
                    )
                }
            }
        }

        refreshEventNotificationsCard()

        // Sync coachmark visibility (#90): show first-run education when sync has
        // been catching up for at least the grace period. Combines the prefs flag,
        // the repository SyncProgress, and a 1-second clock tick so the UI updates
        // as soon as the elapsed-time threshold is crossed without waiting for the
        // next progress emission.
        combine(
            walletPreferences.hasSeenSyncCoachmarkFlow,
            repository.syncProgress,
            coachmarkClockTick,
        ) { seen, progress, nowMs ->
            val catching = progress.isSyncing && progress.percentage < 100
            val show = shouldShowSyncCoachmark(
                seen = seen,
                isCatchingUp = catching,
                firstCatchingUpAtMs = progress.firstCatchingUpAtMs,
                nowMs = nowMs,
            )
            // Settings changes the sync mode without telling this screen, and the tip
            // picks its text from the mode: while the tip is up, follow the saved one.
            show to if (show) repository.getSavedSyncMode() to repository.getSavedCustomBlockHeight() else null
        }
            .distinctUntilChanged()
            .onEach { (show, saved) ->
                _uiState.update {
                    if (saved == null) it.copy(showSyncCoachmark = show)
                    else it.copy(showSyncCoachmark = show, currentSyncMode = saved.first, savedCustomBlockHeight = saved.second)
                }
            }
            .launchIn(viewModelScope)
    }

    private suspend fun initializeWallet() {
        _uiState.update { it.copy(isLoading = true) }

        repository.initializeWallet()
            .onSuccess { info ->
                logger.d(TAG, "Wallet initialized: ${info.testnetAddress.redactAddress()}")
                _uiState.update { it.copy(walletInfo = info, isLoading = false) }
                fetchPrice()
                registerAndRefresh()
            }
            .onFailure { error ->
                logger.e(TAG, "Wallet initialization failed", error)
                _uiState.update {
                    it.copy(error = error.message?.let(com.rjnr.pocketnode.ui.util.UiMessage::Raw), isLoading = false)
                }
            }
    }

    /**
     * Fetches the CKB/USD spot price and computes the fiat equivalent of the current balance.
     * Failures are silent — the UI falls back to "≈ — USD".
     */
    private suspend fun fetchPrice() {
        // Mainnet only, and only while the service is on: testnet shows no fiat value, so the
        // providers are not asked at all there (shared PricePolicy.shouldFetch).
        if (!PricePolicy.shouldFetch(repository.currentNetwork, walletPreferences.isPriceServiceEnabled())) {
            _uiState.update { it.copy(fiatCents = null, ckbUsdPrice = null) }
            return
        }
        priceRepository.getCkbUsdPrice()
            .onSuccess { price ->
                val cents = fiatCentsFor(_uiState.value.currentNetwork, _uiState.value.balanceShannons, price)
                _uiState.update { it.copy(fiatCents = cents, ckbUsdPrice = price) }
                lastPriceFetchAt = System.currentTimeMillis()
                logger.d(TAG, "CKB price: $$price, fiat balance cents: $cents")
            }
            .onFailure { error ->
                if (error is PriceServiceDisabledException) {
                    // #531: hide the fiat line rather than show a stale value.
                    _uiState.update { it.copy(fiatCents = null, ckbUsdPrice = null) }
                } else {
                    logger.w(TAG, "Price fetch failed (non-critical): ${error.message}")
                    // Leave fiatCents as-is; UI shows "≈ — USD" when null
                }
            }
    }

    /**
     * Refresh the CKB/USD price if the last successful fetch is older than
     * the staleness threshold. Called from the periodic ticker and from
     * HomeScreen on ON_RESUME (#117 deferred items). Throttled to avoid
     * hammering CoinGecko/Binance on rapid foreground/background cycles.
     */
    fun refreshPriceIfStale() {
        if (!PricePolicy.shouldFetch(repository.currentNetwork, walletPreferences.isPriceServiceEnabled())) return
        val now = System.currentTimeMillis()
        if (now - lastPriceFetchAt < PRICE_STALENESS_THRESHOLD_MS) return
        viewModelScope.launch { fetchPrice() }
    }

    private suspend fun registerAndRefresh() {
        // Always refresh saved sync preferences for UI display
        val savedSyncModeForUi = repository.getSavedSyncMode()
        val savedCustomBlockHeightForUi = repository.getSavedCustomBlockHeight()
        _uiState.update { it.copy(currentSyncMode = savedSyncModeForUi, savedCustomBlockHeight = savedCustomBlockHeightForUi) }

        // If already registered (e.g., ViewModel recreated by tab navigation),
        // skip re-registration to avoid resetting sync progress
        if (repository.isRegistered.value) {
            logger.d(TAG, "Already registered, skipping re-registration")
            checkSyncStatusAndRefresh()
            return
        }

        // Load saved sync preferences
        val savedSyncMode = repository.getSavedSyncMode()
        val savedCustomBlockHeight = repository.getSavedCustomBlockHeight()
        val hasCompletedInitialSync = repository.hasCompletedInitialSync()

        logger.d(TAG, "Loading saved sync preferences: mode=$savedSyncMode, customBlock=$savedCustomBlockHeight, completedSync=$hasCompletedInitialSync")

        _uiState.update { it.copy(currentSyncMode = savedSyncMode, savedCustomBlockHeight = savedCustomBlockHeight) }

        // First-registration sync-mode resolution:
        // 1. If the user has completed an initial sync before, respect their
        //    last choice (savedSyncMode).
        // 2. Otherwise, if a per-wallet sync mode has been EXPLICITLY written
        //    (e.g. by WalletRepository.markFreshWalletSyncMode on createWallet,
        //    or by the post-import sheet on importWallet), use that. This is
        //    the path that was being silently overwritten in earlier releases:
        //    a fresh wallet would get NEW_WALLET written, then a network-default
        //    heuristic would replace it with RECENT in registerAccount.
        // 3. Only when neither (1) nor (2) applies (legacy single-wallet
        //    upgraders, etc.) do we fall back to the network-default heuristic.
        val activeWid = walletPreferences.getActiveWalletId()?.takeIf { it.isNotBlank() }
        val explicitSyncMode = walletPreferences.getSyncModeOrNull(walletId = activeWid)
        val networkDefault = if (repository.currentNetwork == NetworkType.TESTNET)
            SyncMode.NEW_WALLET else SyncMode.RECENT
        val syncMode = when {
            hasCompletedInitialSync -> savedSyncMode
            explicitSyncMode != null -> explicitSyncMode
            else -> networkDefault
        }
        val customBlockHeight = if (syncMode == SyncMode.CUSTOM) savedCustomBlockHeight else null

        logger.d(TAG, "Registering account with sync mode: $syncMode")

        repository.registerAccountWithStrategy(
            syncMode = syncMode,
            customBlockHeight = customBlockHeight,
            savePreference = !hasCompletedInitialSync // Only save if first time
        )
            .onSuccess {
                logger.d(TAG, "Account registered successfully with sync mode: $syncMode")
                // Check sync status before fetching transactions
                checkSyncStatusAndRefresh()
            }
            .onFailure { error ->
                logger.e(TAG, "Registration failed", error)
                _uiState.update { it.copy(error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(com.rjnr.pocketnode.R.string.vm_error_registration_failed, listOf(error.message ?: ""))) }
            }
    }

    private suspend fun checkSyncStatusAndRefresh() {
        observeSyncProgress()
        // Refresh data regardless of sync status
        refresh()
    }

    // One sync-progress collector at a time: checkSyncStatusAndRefresh runs on every
    // registration or sync-mode change, and each call used to add another collector,
    // multiplying the refreshes per poll (#189).
    private val syncProgressJob = ReplaceableJob()
    @Volatile private var balanceRetryInFlight = false
    @Volatile private var peerReadInFlight = false
    private val peerReadLock = Mutex()
    private val refreshRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    // A refresh asked for while one was running (a wallet switch, a sweep, the
    // sync reaching the tip): run one more when the current one ends, so the
    // request is coalesced rather than lost.
    @Volatile private var refreshPending = false

    // After a failed balance read and after a failed history load (an
    // out-of-memory one included): 15 s, doubling to 2 min, before the next
    // automatic try. Kept apart so one succeeding cannot hide the other failing.
    private val balanceBackoff = RetryBackoff(now = { elapsedRealtime() })
    private val historyBackoff = RetryBackoff(now = { elapsedRealtime() })

    /** A different wallet is a fresh start: the old wallet's failures must not hold its reads back. */
    private fun resetReadBackoffs() {
        readGeneration++
        balanceBackoff.onSuccess()
        historyBackoff.onSuccess()
    }

    // Bumped on every wallet change. A read records its outcome in the backoffs
    // only if the generation is still the one it started under, so a superseded
    // wallet's late failure cannot hold the new wallet back. Main thread only.
    private var readGeneration = 0

    private enum class TxLoad { OK, FAILED, SKIPPED }

    /**
     * #638: with no figure at all (no saved balance, the early read ran before
     * the node was ready), or only a saved one, keep asking for a live read.
     * Foreground only, one read in flight, not while a refresh (which reads the
     * balance itself) is running, and after a failed read (an out-of-memory one
     * included) wait 15 s, doubling to 2 min. A history walk in flight does not
     * hold it back: a balance read is not a history walk, and on a large wallet
     * the walk is nearly always running.
     *
     * Called from the sync poll while catching up and from a timer, so "Loading
     * balance..." is never a dead end when the poll stops emitting.
     */
    private fun retryLiveBalanceIfNeeded() {
        val needsLive = !_uiState.value.hasBalance || !_uiState.value.isBalanceLive
        if (needsLive && repository.appForeground.value && !balanceRetryInFlight &&
            !refreshRunning.get() && balanceBackoff.canAttempt()
        ) {
            balanceRetryInFlight = true
            val readGen = readGeneration
            viewModelScope.launch {
                try {
                    repository.refreshBalance()
                        .onSuccess { if (readGen == readGeneration) balanceBackoff.onSuccess() }
                        .onFailure { if (readGen == readGeneration) balanceBackoff.onFailure() }
                } finally { balanceRetryInFlight = false }
            }
        }
    }

    private fun observeSyncProgress() {
        syncProgressJob.launch(viewModelScope) {
            repository.syncProgress.collect { progress ->
                val stallInfo = syncStallDetector.evaluate(
                    syncedBlock = progress.syncedToBlock,
                    tipBlock = progress.tipBlockNumber,
                    nowMs = System.currentTimeMillis(),
                )
                val showStallBanner = stallInfo.isStalled
                    && progress.isSyncing
                    && !stallBannerDismissed
                _uiState.update {
                    it.copy(
                        syncProgress = progress.percentage / 100.0,
                        isSyncing = progress.isSyncing,
                        syncedToBlock = progress.syncedToBlock.toString(),
                        tipBlockNumber = progress.tipBlockNumber.toString(),
                        showSyncStallBanner = showStallBanner,
                        syncStallMinutes = stallInfo.stalledForMinutes,
                    )
                }

                if (progress.justReachedTip) {
                    logger.d(TAG, "Sync just reached tip -- refreshing all data")
                    refresh()
                } else if (!progress.isSyncing && progress.tipBlockNumber > 0) {
                    // Periodically refresh when synced (the flow emits on each poll)
                    refreshFromPoll()
                } else if (progress.isSyncing) {
                    retryLiveBalanceIfNeeded()
                    // The history refresh follows the same rule after a failed load.
                    if (historyBackoff.canAttempt()) syncingTxRefresh.trigger()
                    // No full refresh runs during a scan, so the count read at start
                    // (often 0, before any peer connected) stayed on screen for hours.
                    refreshPeerCountIfIdle()
                }
            }
        }
    }

    /**
     * Best-effort: the size of the peers JSON array. A failed read keeps the last count.
     * The lock covers the read and the write: a refresh and a poll can both be here, and
     * without it an older answer could land after a newer one.
     */
    private suspend fun readPeerCount() = peerReadLock.withLock {
        try {
            val peersJson = lightClient.getPeers()
            if (peersJson != null) {
                val count = Json.parseToJsonElement(peersJson).jsonArray.size
                val offline = repository.isOffline(count)
                _uiState.update {
                    it.copy(peerCount = count, isOffline = offline, isFindingPeers = count == 0 && !offline)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to refresh peer count", e)
        }
    }

    /**
     * No second poll read while one runs, and foreground only. A refresh does not hold it back: that
     * can spend a long time on the history, and the peers can go away meanwhile (#657).
     */
    private fun refreshPeerCountIfIdle() {
        if (peerReadInFlight || !repository.appForeground.value) return
        peerReadInFlight = true
        viewModelScope.launch {
            try { readPeerCount() } finally { peerReadInFlight = false }
        }
    }

    fun refresh() {
        // One at a time: a poll every 10 s used to queue refreshes behind a slow
        // one, each walking the whole history (out-of-memory). A call that
        // arrives meanwhile is remembered and runs once when this one ends.
        if (!refreshRunning.compareAndSet(false, true)) {
            logger.d(TAG, "refresh already in flight, one more will follow")
            refreshPending = true
            return
        }
        viewModelScope.launch {
          try {
            val readGen = readGeneration
            _uiState.update { it.copy(isRefreshing = true, error = null) }
            var balanceFailed = false

            logger.d(TAG, "Refreshing balance...")
            repository.refreshBalance()
                .onSuccess { balance ->
                    logger.d(TAG, "Balance: ${balance.capacityCkb} CKB")
                    // Recompute fiat with the cached price if available
                    val price = _uiState.value.ckbUsdPrice
                    if (price != null) {
                        _uiState.update { it.copy(fiatCents = fiatCentsFor(it.currentNetwork, balance.capacityAsLong(), price)) }
                    }
                }
                .onFailure { error ->
                    logger.e(TAG, "Failed to refresh balance", error)
                    balanceFailed = true
                }

            readPeerCount()

            refreshTransactionsOnly()

            // #435: keep the account switcher's per-account balances current,
            // not just the active wallet's headline balance.
            refreshWalletBalances(_uiState.value.wallets)

            if (readGen == readGeneration) {
                if (balanceFailed) balanceBackoff.onFailure() else balanceBackoff.onSuccess()
            }
          } finally {
            _uiState.update { it.copy(isRefreshing = false) }
            refreshRunning.set(false)
            if (refreshPending) {
                refreshPending = false
                refresh()
            }
          }
        }
    }

    /**
     * Poll-driven refresh: skipped while one is running and held back after a
     * failed read. Explicit callers (pull, wallet switch, sweep) use [refresh].
     */
    private fun refreshFromPoll() {
        if (refreshRunning.get()) return
        if (!balanceBackoff.canAttempt() || !historyBackoff.canAttempt()) {
            logger.d(TAG, "poll refresh held back after a failed read")
            return
        }
        refresh()
    }

    private suspend fun refreshWalletBalances(wallets: List<WalletEntity>) {
        val network = _uiState.value.currentNetwork
        val networkName = network.name
        val activeWalletId = walletPreferences.getActiveWalletId()?.takeIf { it.isNotBlank() }

        // #435: recompute non-active wallets' balances from the light client so
        // the account switcher isn't stale after a confirmed transfer into
        // another account. The active wallet's cache is kept fresh by
        // refreshBalance(), so skip it here to avoid duplicate cell walks.
        for (wallet in wallets) {
            if (wallet.walletId == activeWalletId) continue
            val address = wallet.addressFor(network)
            if (address.isBlank()) continue
            runCatching { repository.refreshBalanceForWallet(wallet.walletId, address) }
                .onFailure { logger.w(TAG, "Failed to refresh balance for ${wallet.walletId}", it) }
        }

        val balanceMap = mutableMapOf<String, Long>()
        for (wallet in wallets) {
            try {
                val cached = cacheManager.getCachedBalance(networkName, walletId = wallet.walletId)
                if (cached != null) {
                    balanceMap[wallet.walletId] = cached.capacityAsLong()
                }
            } catch (e: Exception) {
                logger.w(TAG, "Failed to get cached balance for ${wallet.walletId}", e)
            }
        }
        _uiState.update { it.copy(walletBalanceShannons = balanceMap) }
    }

    /** [TxLoad.SKIPPED] when a load was already in flight, else whether this load worked. */
    private suspend fun refreshTransactionsOnly(silent: Boolean = false): TxLoad {
        if (!txRefreshMutex.tryLock()) {
            logger.d(TAG, "refreshTransactionsOnly skipped — already in flight")
            return TxLoad.SKIPPED
        }
        try {
            logger.d(TAG, "Fetching transactions (limit=50)...")
            var failed = false
            val readGen = readGeneration
            repository.getTransactions(limit = 50)
                .onSuccess { response ->
                    // A wallet switch while this load ran: these rows belong to the old wallet.
                    if (readGen != readGeneration) return@onSuccess
                    logger.d(TAG, "Fetched ${response.items.size} transactions")
                    response.items.forEachIndexed { index, tx ->
                        logger.d(TAG, "  [$index] ${tx.txHash.take(16)}... dir=${tx.direction} amount=${tx.balanceChange} conf=${tx.confirmations}")
                    }
                    // #382: detection runs inside getTransactions (the only
                    // place output scripts exist); here we read the flag and
                    // resolve what the chain-axis scan concluded. The status
                    // call also retires the Tier 1 signal after a clean scan.
                    val gapStatus = repository.getGapLimitStatus()
                    val showGapLimit = repository.isGapLimitBannerVisible() &&
                        (gapStatus.resolution == GapLimitResolution.NOT_SCANNED ||
                            gapStatus.resolution == GapLimitResolution.SCANNING)
                    _uiState.update {
                        it.copy(
                            transactions = response.items,
                            showGapLimitBanner = showGapLimit,
                            gapLimitScanAvailable = gapStatus.resolution == GapLimitResolution.NOT_SCANNED,
                            gapLimitScanning = gapStatus.resolution == GapLimitResolution.SCANNING,
                            foundFundsAddressCount = if (gapStatus.resolution == GapLimitResolution.FOUND)
                                gapStatus.foundAddressCount else 0,
                            foundFundsShannons = if (gapStatus.resolution == GapLimitResolution.FOUND)
                                gapStatus.foundShannons else 0L,
                        )
                    }
                }
                .onFailure { error ->
                    logger.e(TAG, "Failed to fetch transactions", error)
                    failed = true
                    // A fixed message, never the exception text (an out-of-memory
                    // error used to reach the snackbar verbatim), and none when
                    // rows are already on screen.
                    if (readGen == readGeneration && !silent && _uiState.value.transactions.isEmpty()) {
                        _uiState.update {
                            it.copy(error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(com.rjnr.pocketnode.R.string.vm_error_load_transactions_failed))
                        }
                    }
                }
            // 1.8.7.1: older history the 1.8.6 -> 1.8.7 upgrade left outside
            // this wallet's scan range. An offer only, never an automatic scan.
            // A wallet switch, "Not now" or "Scan" while the lookup runs
            // supersedes it: its result belongs to the old state (#631 review).
            val generation = upgradeRescanGeneration
            val wallet = _uiState.value.walletInfo
            val offer = repository.upgradeRescanOffer()
            if (generation == upgradeRescanGeneration && wallet == _uiState.value.walletInfo) {
                _uiState.update { it.copy(showUpgradeRescanBanner = offer) }
            }
            if (readGen == readGeneration) {
                if (failed) historyBackoff.onFailure() else historyBackoff.onSuccess()
            }
            return if (failed) TxLoad.FAILED else TxLoad.OK
        } finally {
            txRefreshMutex.unlock()
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    /** The one-time light client reset notice was shown. */
    fun acknowledgeLightClientReset() {
        repository.acknowledgeLightClientReset()
    }

    /**
     * Handles a tap on the Failed chip in the activity list. Re-broadcasts the
     * original signed transaction (#316) — reusing its exact inputs so the
     * original and the retry conflict and at most one can ever commit (no
     * double-pay), with no recipient-guessing prefill. On success the row flips
     * back to a pending broadcast, which the activity flow surfaces reactively.
     */
    fun retryFailedTransaction(txHash: String) {
        viewModelScope.launch {
            // Drop the Failed chip immediately; the rebroadcast re-inserts a
            // pending row that the activity flow will resurface.
            _uiState.update { state ->
                state.copy(transactions = state.transactions.filter { it.txHash != txHash })
            }
            repository.retryBroadcast(txHash)
                .onFailure { e ->
                    logger.e(TAG, "retryFailedTransaction failed for $txHash", e)
                    _uiState.update { it.copy(error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(com.rjnr.pocketnode.R.string.vm_error_retry_failed, listOf(e.message ?: ""))) }
                }
        }
    }

    /**
     * Change sync mode and resync the account.
     * This will re-register with the light client using the new sync settings.
     */
    fun changeSyncMode(syncMode: SyncMode, customBlockHeight: Long? = null) {
        // No-op only when the wallet is ACTUALLY registered at this setting, not
        // merely when the displayed value matches (knmo B, Option 2). The old
        // guard compared against UI state, which could disagree with what was
        // really applied (issue C wrote the pref but registered RECENT), so a
        // re-tap silently no-opped and the restore point needed an app restart.
        // Original purpose stands: re-selecting an already-applied mode must not
        // wipe progress and re-sync (#108).
        if (repository.isSyncSettingApplied(syncMode, customBlockHeight)) {
            logger.d(TAG, "changeSyncMode: already registered at this setting — no-op")
            return
        }
        viewModelScope.launch {
            logger.d(TAG, "Changing sync mode to: $syncMode, customBlock: $customBlockHeight")

            repository.stopSyncPolling()
            syncStallDetector.reset()
            stallBannerDismissed = false

            _uiState.update {
                it.copy(
                    isLoading = true,
                    isSyncing = true,
                    syncProgress = 0.0,
                    transactions = emptyList(),
                    currentSyncMode = syncMode,
                    savedCustomBlockHeight = customBlockHeight,
                    showSyncStallBanner = false,
                    syncStallMinutes = 0L,
                )
            }

            val resync = repository.resyncAccount(syncMode, customBlockHeight)
            // Polling was stopped above so the old registration's progress cannot
            // leak into the new one. Restart it whatever the outcome, or Home
            // keeps showing the last status ("Synced") until the app restarts.
            repository.startSyncPolling()
            resync
                .onSuccess {
                    logger.d(TAG, "Resync initiated successfully")
                    // A landed resync may have set the upgrade-scan done flag;
                    // an offer looked up before it is stale (#631 review).
                    upgradeRescanGeneration++
                    _uiState.update { it.copy(isLoading = false, showUpgradeRescanBanner = false, upgradeRescanLookingUp = false) }
                    checkSyncStatusAndRefresh()
                }
                .onFailure { error ->
                    logger.e(TAG, "Resync failed", error)
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            isSyncing = false,
                            error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(com.rjnr.pocketnode.R.string.vm_error_sync_mode_change_failed_home, listOf(error.message ?: ""))
                        )
                    }
                }
        }
    }

    /**
     * Show the sync options dialog
     */
    fun showSyncOptions() {
        _uiState.update { it.copy(showSyncOptionsDialog = true) }
        savedStateHandle[SAVED_KEY_SHOW_SYNC_OPTIONS] = true
    }

    /**
     * Hide the sync options dialog
     */
    fun hideSyncOptions() {
        _uiState.update { it.copy(showSyncOptionsDialog = false) }
        savedStateHandle[SAVED_KEY_SHOW_SYNC_OPTIONS] = false
    }

    private fun loadWalletType() {
        viewModelScope.launch {
            val type = repository.getWalletType()
            _uiState.update { it.copy(walletType = type) }
        }
    }

    fun refreshSecurityState() {
        viewModelScope.launch {
            val hasPin = pinManager.hasPin()
            val hasBiometrics = authManager.isBiometricEnabled()
            // Sub-accounts inherit parent's backup status — treat as backed up.
            // Room query, not _uiState.value.wallets: that list loads late, so a
            // sub-account opened before it arrived was asked to back up.
            val activeWallet = walletRepository.getActive()
            val isSubAccount = activeWallet?.parentWalletId != null
            // A wallet imported from a private key has no recovery phrase: nothing to back up.
            // Its saved flag is false and nothing ever sets it, so the banner would never leave.
            val hasNoPhrase = activeWallet?.type == KeyManager.WALLET_TYPE_RAW_KEY
            val hasMnemonicBackup = isSubAccount || hasNoPhrase || repository.hasMnemonicBackupForActiveWallet()
            _uiState.update {
                it.copy(
                    hasPinOrBiometrics = hasPin || hasBiometrics,
                    hasMnemonicBackup = hasMnemonicBackup
                )
            }
        }
    }

    fun toggleBalanceVisibility() {
        _uiState.update { it.copy(isBalanceHidden = !it.isBalanceHidden) }
    }

    fun isMnemonicWallet(): Boolean = _uiState.value.walletType == KeyManager.WALLET_TYPE_MNEMONIC

    /**
     * Hide the post-import sync mode dialog
     */
    fun hidePostImportSyncDialog() {
        _uiState.update { it.copy(showPostImportSyncDialog = false) }
        savedStateHandle[SAVED_KEY_SHOW_POST_IMPORT_SYNC] = false
    }

    /** Open the post-import sync mode dialog (used by Education close-and-reopen). */
    fun showPostImportSyncDialog() {
        _uiState.update { it.copy(showPostImportSyncDialog = true) }
        savedStateHandle[SAVED_KEY_SHOW_POST_IMPORT_SYNC] = true
    }

    /**
     * #563: the loaded wallet changed outside [switchWallet]. Its backup
     * banner, sync mode, stall banner and rows belong to the previous
     * wallet; recompute them for the new one, as [switchWallet] does.
     */
    private fun onWalletChangedExternally() {
        upgradeRescanGeneration++
        syncStallDetector.reset()
        stallBannerDismissed = false
        _uiState.update {
            it.copy(
                showSyncStallBanner = false,
                syncStallMinutes = 0L,
                showGapLimitBanner = false,
                showUpgradeRescanBanner = false,
                upgradeRescanLookingUp = false,
                transactions = emptyList(),
                currentSyncMode = repository.getSavedSyncMode(),
                savedCustomBlockHeight = repository.getSavedCustomBlockHeight(),
            )
        }
        loadWalletType()
        refreshSecurityState()
        resetReadBackoffs()
        refresh()
    }

    // #563 review F5: Home's own switch in flight, and the wallet info it
    // produced, so the walletInfo collector does not handle it a second time.
    // Main-thread only (viewModelScope).
    private var ownSwitchInFlight = false
    private var ownSwitchWalletInfo: WalletInfo? = null

    fun switchWallet(walletId: String) {
        viewModelScope.launch {
            ownSwitchInFlight = true
            upgradeRescanGeneration++
            try {
                syncStallDetector.reset()
                stallBannerDismissed = false
                _uiState.update { it.copy(isSwitchingWallet = true, showSyncStallBanner = false, syncStallMinutes = 0L, showGapLimitBanner = false, showUpgradeRescanBanner = false, upgradeRescanLookingUp = false) }
                walletRepository.switchActiveWallet(walletId)
                val wallet = walletRepository.getById(walletId) ?: return@launch
                repository.onActiveWalletChanged(wallet)
                // The handoff is the generation boundary: a read that starts after
                // this point is the new wallet's and must be kept, even if it starts
                // before the switch finishes its own suspending work below.
                resetReadBackoffs()
                ownSwitchWalletInfo = repository.walletInfo.value
                // Refresh per-wallet sync preferences for UI
                val newSyncMode = repository.getSavedSyncMode()
                val newCustomHeight = repository.getSavedCustomBlockHeight()
                // Published before the awaits below: the sync tip picks its text from this mode.
                _uiState.update { it.copy(currentSyncMode = newSyncMode, savedCustomBlockHeight = newCustomHeight) }
                loadWalletType()
                refreshSecurityState()
                refreshWalletBalances(_uiState.value.wallets)
                // Clear stale transactions and refresh from new wallet. The sync mode is not
                // written again here: a newer saved mode may have been published meanwhile.
                _uiState.update { it.copy(isSwitchingWallet = false, transactions = emptyList()) }
                refresh()
            } catch (e: Exception) {
                logger.e(TAG, "Failed to switch wallet", e)
                _uiState.update { it.copy(isSwitchingWallet = false, error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(com.rjnr.pocketnode.R.string.vm_error_switch_wallet_failed, listOf(e.message ?: ""))) }
            } finally {
                ownSwitchInFlight = false
            }
        }
    }

    fun requestNetworkSwitch(target: NetworkType) {
        _uiState.update { it.copy(showNetworkSwitchDialog = true, pendingNetworkSwitch = target) }
    }

    fun cancelNetworkSwitch() {
        _uiState.update { it.copy(showNetworkSwitchDialog = false, pendingNetworkSwitch = null) }
    }

    fun confirmNetworkSwitch() {
        val target = _uiState.value.pendingNetworkSwitch ?: return
        _uiState.update { it.copy(showNetworkSwitchDialog = false, pendingNetworkSwitch = null) }

        viewModelScope.launch {
            // Cancel active polling before switching
            repository.stopSyncPolling()
            syncStallDetector.reset()
            stallBannerDismissed = false

            // Clear UI state for fresh network
            _uiState.update {
                it.copy(
                    balanceShannons = 0L,
                    hasBalance = false,
                    balanceAsOfBlock = null,
                    fiatCents = null,
                    ckbUsdPrice = null,
                    transactions = emptyList(),
                    syncProgress = 0.0,
                    syncedToBlock = null,
                    tipBlockNumber = "",
                    peerCount = 0,
                    isOffline = false,
                    isFindingPeers = true,
                    isSyncing = true,
                    error = null,
                    showSyncStallBanner = false,
                    syncStallMinutes = 0L,
                )
            }

            repository.switchNetwork(target)
                .onSuccess {
                    logger.d(TAG, "Network switched to ${target.name}")
                    _uiState.update {
                        it.copy(address = repository.getCurrentAddress() ?: "")
                    }
                    fetchPrice()
                    checkSyncStatusAndRefresh()
                }
                .onFailure { error ->
                    logger.e(TAG, "Network switch failed", error)
                    _uiState.update {
                        it.copy(
                            isSyncing = false,
                            error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(com.rjnr.pocketnode.R.string.vm_error_network_switch_failed, listOf(error.message ?: ""))
                        )
                    }
                }
        }
    }

    private fun checkForUpdate() {
        viewModelScope.launch {
            updateRepository.checkForUpdate(BuildConfig.VERSION_NAME)
                .onSuccess { info ->
                    if (info != null) {
                        logger.d(TAG, "Update available: ${info.latestVersion}")
                        _uiState.update { it.copy(updateInfo = info, showUpdateDialog = true) }
                    }
                }
                .onFailure { error ->
                    logger.w(TAG, "Update check failed (non-critical): ${error.message}")
                }
        }
    }

    fun dismissUpdate() {
        _uiState.update { it.copy(showUpdateDialog = false) }
    }

    fun startUpdate() {
        val info = _uiState.value.updateInfo ?: return

        if (info.apkDownloadUrl == null) {
            // No APK asset attached to this release. Nothing safe to do
            // without surprising the user with a browser jump; just close.
            _uiState.update { it.copy(showUpdateDialog = false) }
            return
        }

        if (!updateDownloader.canInstallPackages()) {
            // Cannot proceed until the user grants "install from unknown
            // sources" for this app. Hide the update dialog and show the
            // permission prompt instead. Previously this flag was set but
            // never rendered, so tapping Update did nothing.
            _uiState.update {
                it.copy(
                    showUpdateDialog = false,
                    showInstallPermissionNeeded = true,
                )
            }
            return
        }

        // Close the dialog. The UpdateProgressBanner at MainScreen scope
        // takes over and surfaces progress + install CTA.
        _uiState.update { it.copy(showUpdateDialog = false) }
        updateDownloader.downloadAndInstall(
            apkUrl = info.apkDownloadUrl,
            totalBytesHint = info.fileSize,
        )
    }

    /**
     * Dismiss the install-from-unknown-sources prompt without opening
     * settings. The user can re-trigger the update flow from the dialog
     * later when they are ready.
     */
    fun dismissInstallPermission() {
        _uiState.update { it.copy(showInstallPermissionNeeded = false) }
        pendingUpdateApkUrl = null
        pendingUpdateApkSize = 0L
    }

    /**
     * Open the system settings screen that lets the user grant install
     * permission for this app. Captures the pending download details so
     * [retryPendingUpdateIfPermissionGranted] can resume automatically on
     * ON_RESUME once the user returns with permission granted.
     */
    fun openInstallPermissionSettings(launch: (android.content.Intent) -> Unit) {
        val info = _uiState.value.updateInfo
        pendingUpdateApkUrl = info?.apkDownloadUrl
        pendingUpdateApkSize = info?.fileSize ?: 0L
        _uiState.update { it.copy(showInstallPermissionNeeded = false) }
        launch(updateDownloader.getInstallPermissionIntent())
    }

    /**
     * Called from the HomeScreen lifecycle observer when the activity
     * resumes. If we previously sent the user to Android settings to grant
     * "install from unknown sources" and they returned with the permission
     * now granted, kick off the download automatically instead of forcing
     * them to re-tap Update.
     */
    fun retryPendingUpdateIfPermissionGranted() {
        val url = pendingUpdateApkUrl ?: return
        if (!updateDownloader.canInstallPackages()) return
        val size = pendingUpdateApkSize
        pendingUpdateApkUrl = null
        pendingUpdateApkSize = 0L
        updateDownloader.downloadAndInstall(apkUrl = url, totalBytesHint = size)
    }

    /**
     * Called by the UI when the user dismisses the sync coachmark (e.g. taps
     * "Got it"). Persists the seen flag; the combined flow re-emits `false` on
     * the next clock tick and the UI clears.
     *
     * Note: [com.rjnr.pocketnode.data.wallet.WalletPreferences.markSyncCoachmarkSeen]
     * is non-suspend (writes via SharedPreferences.edit().apply()), so no
     * coroutine wrapper is needed.
     */
    fun onCoachmarkDismissed() {
        walletPreferences.markSyncCoachmarkSeen()
    }

    /**
     * Hide the sync-stall banner without changing sync mode. Stays hidden
     * until the user changes sync mode / wallet / network. The detector
     * itself keeps running and would re-flag if the next reset matches.
     */
    fun dismissSyncStallBanner() {
        stallBannerDismissed = true
        _uiState.update { it.copy(showSyncStallBanner = false) }
    }

    // 1.8.7.1: bumped whenever an in-flight upgrade-scan lookup goes stale
    // (wallet switch, "Not now", "Scan"). Main-thread only (viewModelScope).
    private var upgradeRescanGeneration = 0L

    /** 1.8.7.1 upgrade-scan banner, "Not now": hidden until the next launch. */
    fun dismissUpgradeRescan() {
        upgradeRescanGeneration++
        repository.dismissUpgradeRescan()
        _uiState.update { it.copy(showUpgradeRescanBanner = false) }
    }

    /**
     * 1.8.7.1 upgrade-scan banner, "Scan". Looks up the leftover rows'
     * blocks first (the banner shows "Looking up your transactions..."),
     * then runs the same resync the sync options sheet runs: CUSTOM from just
     * below the oldest proven block, or full history when anything could not
     * be proven. The repository writes the done flag once the resync lands.
     */
    fun startUpgradeRescan() {
        val state = _uiState.value
        if (!state.showUpgradeRescanBanner || state.upgradeRescanLookingUp) return
        val generation = ++upgradeRescanGeneration
        val wallet = state.walletInfo
        val network = repository.currentNetwork
        _uiState.update { it.copy(upgradeRescanLookingUp = true) }
        viewModelScope.launch {
            val plan = try {
                repository.planUpgradeRescan()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Leave the banner actionable so the user can try again.
                logger.w(TAG, "Upgrade scan lookup failed: ${e.javaClass.simpleName}")
                if (generation == upgradeRescanGeneration) {
                    _uiState.update { it.copy(upgradeRescanLookingUp = false) }
                }
                return@launch
            }
            // Superseded (wallet switch, landed resync): the plan is stale. Leave
            // the looking-up state to whoever superseded it, which resets it.
            if (generation != upgradeRescanGeneration || wallet != _uiState.value.walletInfo) return@launch
            // A network switch while looking up: the plan's heights belong to
            // the other chain (#631 review). The switch restarts the app.
            if (repository.currentNetwork != network || repository.isSwitchingNetwork.value) {
                _uiState.update { it.copy(upgradeRescanLookingUp = false) }
                return@launch
            }
            _uiState.update { it.copy(showUpgradeRescanBanner = false, upgradeRescanLookingUp = false) }
            when (plan) {
                is UpgradeScanPlan.FromBlock -> changeSyncMode(SyncMode.CUSTOM, plan.start)
                UpgradeScanPlan.FullHistory -> changeSyncMode(SyncMode.FULL_HISTORY)
            }
        }
    }

    /** #382 banner: per-wallet permanent dismissal; the Tier 2 deep scan will re-surface via its own flow. */
    fun dismissGapLimitBanner() {
        repository.dismissGapLimitBanner()
        _uiState.update { it.copy(showGapLimitBanner = false) }
    }

    /** Every scan/sweep requires a protected mnemonic from the central reader. */
    private sealed interface SeedAcquire {
        data class Words(val words: List<String>) : SeedAcquire
        object Cancelled : SeedAcquire
        object KeyInvalidated : SeedAcquire
        data class Failed(val reason: String) : SeedAcquire
    }

    private suspend fun acquireSeed(
        activity: FragmentActivity,
        promptTitle: String,
        promptSubtitle: String,
    ): SeedAcquire {
        val walletId = walletRepository.activeWalletIdSnapshot()?.takeIf { it.isNotEmpty() }
            ?: return SeedAcquire.Failed(activity.getString(R.string.vm_error_no_active_wallet_dao))
        return when (val r = seedPhraseAuthorizer.authorize(activity, walletId, promptTitle, promptSubtitle)) {
            is com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer.SeedResult.Words ->
                if (walletRepository.activeWalletIdSnapshot() == walletId) SeedAcquire.Words(r.words)
                else SeedAcquire.Failed(activity.getString(R.string.settings_active_wallet_changed_try_again))
            com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer.SeedResult.Cancelled -> SeedAcquire.Cancelled
            com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer.SeedResult.KeyInvalidated -> SeedAcquire.KeyInvalidated
            is com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer.SeedResult.Failed -> SeedAcquire.Failed(r.reason)
        }
    }

    /**
     * #382 Tier 2: explicit deep scan from the banner (wallets imported
     * before auto-scan shipped, or window extension). V2 wallets are prompted
     * for biometric auth to unlock the seed (#408).
     */
    fun runGapLimitScan(activity: FragmentActivity) {
        viewModelScope.launch {
            try {
                com.rjnr.pocketnode.data.vault.VaultOperationSession.run(activity) owned@ {
                    _uiState.update { it.copy(gapLimitScanning = true, gapLimitScanAvailable = false) }
                    val result: Result<Int> = when (val seed = acquireSeed(
                        activity,
                        activity.getString(R.string.settings_authenticate_to_scan),
                        activity.getString(R.string.settings_verify_your_identity_to_scan),
                    )) {
                        is SeedAcquire.Words -> repository.runGapLimitScan(seed.words)
                        SeedAcquire.Cancelled -> {
                            _uiState.update { it.copy(gapLimitScanning = false, gapLimitScanAvailable = true) }
                            return@owned
                        }
                        SeedAcquire.KeyInvalidated -> {
                            _uiState.update {
                                it.copy(
                                    gapLimitScanning = false, gapLimitScanAvailable = true,
                                    error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                        com.rjnr.pocketnode.R.string.gap_limit_scan_failed,
                                        listOf(activity.getString(R.string.settings_biometric_changed_reimport_this_wallet)),
                                    ),
                                )
                            }
                            return@owned
                        }
                        is SeedAcquire.Failed -> {
                            _uiState.update {
                                it.copy(
                                    gapLimitScanning = false, gapLimitScanAvailable = true,
                                    error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                        com.rjnr.pocketnode.R.string.gap_limit_scan_failed, listOf(seed.reason),
                                    ),
                                )
                            }
                            return@owned
                        }
                    }
                    result
                        .onSuccess {
                            logger.i(TAG, "gap-limit scan started (window $it)")
                            refreshTransactionsOnly(silent = true)
                        }
                        .onFailure { e ->
                            logger.e(TAG, "gap-limit scan failed", e)
                            _uiState.update {
                                it.copy(
                                    gapLimitScanning = false,
                                    gapLimitScanAvailable = true,
                                    error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                        com.rjnr.pocketnode.R.string.gap_limit_scan_failed,
                                        listOf(e.message ?: "")
                                    ),
                                )
                            }
                        }

                }

            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                _uiState.update { it.copy(gapLimitScanning = false, gapLimitScanAvailable = true) }
                throw cancelled
            }
        }
    }

    /**
     * #382 Tier 3: open the sweep confirm dialog. Preview is key-free —
     * cells gathered and the exact fee computed without touching the
     * mnemonic; only [confirmGapLimitSweep] needs it.
     */
    fun requestGapLimitSweep() {
        viewModelScope.launch {
            repository.prepareGapLimitSweep()
                .onSuccess { preview -> _uiState.update { it.copy(sweepPreview = preview) } }
                .onFailure { e ->
                    _uiState.update {
                        it.copy(
                            error = com.rjnr.pocketnode.ui.util.sweepFailureMessage(e.message),
                        )
                    }
                }
        }
    }

    fun dismissGapLimitSweep() {
        _uiState.update { it.copy(sweepPreview = null) }
    }

    fun confirmGapLimitSweep(activity: FragmentActivity) {
        viewModelScope.launch {
            try {
                com.rjnr.pocketnode.data.vault.VaultOperationSession.run(activity) owned@ {
                    _uiState.update { it.copy(sweepPreview = null, sweepInProgress = true) }
                    val result: Result<String> = when (val seed = acquireSeed(
                        activity,
                        activity.getString(R.string.home_authenticate_to_move_funds),
                        activity.getString(R.string.home_verify_your_identity_to_move),
                    )) {
                        is SeedAcquire.Words -> repository.sweepGapLimitFunds(seed.words)
                        SeedAcquire.Cancelled -> {
                            _uiState.update { it.copy(sweepInProgress = false) }
                            return@owned
                        }
                        SeedAcquire.KeyInvalidated -> {
                            _uiState.update {
                                it.copy(
                                    sweepInProgress = false,
                                    error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                        com.rjnr.pocketnode.R.string.sweep_failed,
                                        listOf(activity.getString(R.string.settings_biometric_changed_reimport_this_wallet)),
                                    ),
                                )
                            }
                            return@owned
                        }
                        is SeedAcquire.Failed -> {
                            _uiState.update {
                                it.copy(
                                    sweepInProgress = false,
                                    error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                        com.rjnr.pocketnode.R.string.sweep_failed, listOf(seed.reason),
                                    ),
                                )
                            }
                            return@owned
                        }
                    }
                    result
                        .onSuccess { txHash ->
                            logger.i(TAG, "sweep broadcast: ${txHash.take(16)}...")
                            _uiState.update {
                                it.copy(
                                    sweepInProgress = false,
                                    error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                        com.rjnr.pocketnode.R.string.sweep_broadcast
                                    ),
                                )
                            }
                            refresh()
                        }
                        .onFailure { e ->
                            logger.e(TAG, "sweep failed", e)
                            _uiState.update {
                                it.copy(
                                    sweepInProgress = false,
                                    error = com.rjnr.pocketnode.ui.util.sweepFailureMessage(e.message),
                                )
                            }
                        }

                }

            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                _uiState.update { it.copy(sweepInProgress = false) }
                throw cancelled
            }
        }
    }

    /**
     * One-time wallet notifications offer: eligible until the user turns notifications on, answers
     * the permission question anywhere, or taps either card button. Read again on resume so a
     * switch flipped in Settings hides the card.
     */
    fun refreshEventNotificationsCard() {
        val eligible = eventNotificationsCardEligible(
            enabled = walletPreferences.isEventNotificationsEnabled(),
            asked = walletPreferences.hasAskedEventNotifications(),
            dismissed = walletPreferences.isEventNotificationsCardDismissed(),
        )
        _uiState.update { it.copy(eventNotificationsCardEligible = eligible) }
    }

    /**
     * The card's "Turn on" answer, after the screen ran the permission flow ([granted] is true on
     * Android before 13 and after a grant). Either way the card is gone for good. Notifications
     * turn on only when permission is there and Android would also show them (app and channel
     * notifications on); answers whether they were turned on, so the screen can say when not.
     */
    fun onEventNotificationsCardTurnOn(granted: Boolean): Boolean {
        val enable = granted && eventNotifier.systemBlock() == com.rjnr.pocketnode.data.events.EventNotifier.SystemBlock.NONE
        if (enable) walletPreferences.setEventNotificationsEnabled(true)
        walletPreferences.markEventNotificationsAsked()
        dismissEventNotificationsCard()
        return enable
    }

    /** "No thanks" (and the end of "Turn on"): the card never comes back. */
    fun dismissEventNotificationsCard() {
        walletPreferences.dismissEventNotificationsCard()
        _uiState.update { it.copy(eventNotificationsCardEligible = false) }
    }

    /** #286 pill: permanent dismissal — informational, not a nag surface. */
    fun dismissBgSyncStalePill() {
        walletPreferences.setBgSyncPillDismissed()
        _uiState.update { it.copy(showBgSyncStalePill = false) }
    }

    /**
     * #286 pill enable action (caller has already handled the
     * POST_NOTIFICATIONS grant). Session-hide only: if the service dies
     * again later, the enabled-but-stale variant should still be able to
     * show on a future open.
     */
    fun enableBackgroundSyncFromPill() {
        walletPreferences.setBackgroundSyncEnabled(true)
        repository.startBackgroundSync()
        _uiState.update { it.copy(showBgSyncStalePill = false) }
    }

    override fun onCleared() {
        super.onCleared()
        // Do NOT call updateDownloader.cleanup() here. The downloader is a
        // @Singleton owned at app scope; the banner above the bottom nav
        // (driven by UpdateBannerViewModel in MainScreen) is what surfaces
        // its state. Cancelling here would kill an in-flight update the
        // moment HomeScreen unmounts (e.g. configuration change, swap to
        // Activity tab). The downloader cleans itself up on init for stale
        // APKs and on cancel/resetState for in-flight ones.
    }

    companion object {
        /** Minimum gap between syncing-branch history refreshes (the synced poll cadence). */
        private const val SYNCING_TX_REFRESH_MIN_MS = 10_000L

        private const val COACHMARK_GRACE_MS = 2_000L

        /** True while the one-time wallet notifications card may still be offered. */
        fun eventNotificationsCardEligible(enabled: Boolean, asked: Boolean, dismissed: Boolean): Boolean =
            !enabled && !asked && !dismissed

        /**
         * True when the user has not seen the sync coachmark yet AND sync has been
         * actively catching up for at least [COACHMARK_GRACE_MS]. The grace prevents
         * the coachmark from flashing for NEW_WALLET sync mode that completes in
         * milliseconds.
         *
         * Defensive: returns false when [firstCatchingUpAtMs] is null even if
         * [isCatchingUp] is true. Negative deltas (clock skew / frozen test clocks)
         * are coerced to 0 and treated as "still in grace".
         */
        fun shouldShowSyncCoachmark(
            seen: Boolean,
            isCatchingUp: Boolean,
            firstCatchingUpAtMs: Long?,
            nowMs: Long,
        ): Boolean {
            if (seen) return false
            if (!isCatchingUp) return false
            val firstAt = firstCatchingUpAtMs ?: return false
            val elapsed = (nowMs - firstAt).coerceAtLeast(0)
            return elapsed >= COACHMARK_GRACE_MS
        }
    }
}

internal enum class HomeSyncChip { OFFLINE, SYNCING, SYNCED }

/**
 * Offline comes first: [HomeUiState.isSyncing] is read from block progress, so it stays true when
 * the peers are lost in the middle of a scan, and nothing is syncing then (#657).
 */
internal fun homeSyncChip(state: HomeUiState): HomeSyncChip = when {
    state.isOffline -> HomeSyncChip.OFFLINE
    state.isSyncing || state.isFindingPeers -> HomeSyncChip.SYNCING
    else -> HomeSyncChip.SYNCED
}

data class HomeUiState(
    // The light client set its unreadable store aside and started fresh; shown once.
    val lightClientReset: Boolean = false,
    val recovery: com.rjnr.pocketnode.data.history.RecoveryRecords = com.rjnr.pocketnode.data.history.RecoveryRecords(),
    // The wallet and network [recovery] was read for; the Home card hands them back when closed.
    val recoveryNetwork: NetworkType? = null,
    val recoveryWalletId: String = "",
    // The user chose "Don't show here" on the older records card for that wallet and network.
    val olderRecordsHiddenOnHome: Boolean = false,
    val hasBalance: Boolean = false,
    /** The block the balance on screen was read at. The sync position can be ahead of it. */
    val balanceAsOfBlock: Long? = null,
    // False while Home shows the saved balance before a live read lands.
    val isBalanceLive: Boolean = false,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val isSyncing: Boolean = false,
    val syncProgress: Double = 0.0,
    val syncedToBlock: String? = null,
    val tipBlockNumber: String = "",
    val walletInfo: WalletInfo? = null,
    val address: String = "",
    /** The active wallet's balance in shannons; composables format it in the device locale. */
    val balanceShannons: Long = 0L,
    /** Its fiat value in cents from [fiatCents], or null while there is no price. */
    val fiatCents: Long? = null,
    val ckbUsdPrice: Double? = null,
    // #531: mirrors WalletPreferences.priceServiceEnabledFlow so the balance
    // card can hide the fiat line entirely when off, rather than fall back
    // to a placeholder.
    val isPriceServiceEnabled: Boolean = true,
    val peerCount: Int = 0,
    /** No peers: the balance is the last known one and a send cannot reach the network (#657). */
    val isOffline: Boolean = false,
    /** Just started and no peer yet, too early to call it offline: the chip must not say "Synced" either. */
    val isFindingPeers: Boolean = false,
    val transactions: List<TransactionRecord> = emptyList(),
    /**
     * Broadcast state per tx hash for the active wallet+network (#432), so a
     * home row can show Broadcasting vs Pending and the detail sheet can
     * explain a failure. Room-backed; no extra polling or network calls.
     */
    val broadcastStates: Map<String, com.rjnr.pocketnode.ui.transaction.BroadcastInfo> = emptyMap(),
    val error: com.rjnr.pocketnode.ui.util.UiMessage? = null,
    val currentSyncMode: SyncMode = SyncMode.RECENT,
    val showSyncOptionsDialog: Boolean = false,
    val showPostImportSyncDialog: Boolean = false,
    val walletType: String = KeyManager.WALLET_TYPE_RAW_KEY,
    val currentNetwork: NetworkType = NetworkType.MAINNET,
    val isSwitchingNetwork: Boolean = false,
    val showNetworkSwitchDialog: Boolean = false,
    val pendingNetworkSwitch: NetworkType? = null,
    val isBalanceHidden: Boolean = false,
    val wallets: List<WalletEntity> = emptyList(),
    val walletGroups: List<WalletGroup> = emptyList(),
    val updateInfo: UpdateInfo? = null,
    val showUpdateDialog: Boolean = false,
    val showInstallPermissionNeeded: Boolean = false,
    val hasPinOrBiometrics: Boolean = false,
    val hasMnemonicBackup: Boolean = false,
    val isSwitchingWallet: Boolean = false,
    val savedCustomBlockHeight: Long? = null,
    /** Cached balance per wallet id in shannons, for the account switcher. */
    val walletBalanceShannons: Map<String, Long> = emptyMap(),
    val showSyncCoachmark: Boolean = false,
    val showSyncStallBanner: Boolean = false,
    val syncStallMinutes: Long = 0L,
    // #286 staleness pill: latched at app open (foreground sync freshens
    // lastSyncedAt within a minute, so a live check would self-hide).
    val showBgSyncStalePill: Boolean = false,
    // #382: history shows change that left to addresses this app never derived
    val showGapLimitBanner: Boolean = false,
    /** 1.8.7.1: offer a scan for history the 1.8.7 upgrade hid. */
    val showUpgradeRescanBanner: Boolean = false,
    /** 1.8.7.1: Scan is looking up the hidden rows' blocks. */
    val upgradeRescanLookingUp: Boolean = false,
    // #382 Tier 2: chain-axis scan state for the active wallet
    val gapLimitScanAvailable: Boolean = false,
    val gapLimitScanning: Boolean = false,
    val foundFundsAddressCount: Int = 0,
    val foundFundsShannons: Long = 0L,
    // #382 Tier 3: non-null while the sweep confirm dialog is open
    val sweepPreview: com.rjnr.pocketnode.data.wallet.GapLimitSweepPreview? = null,
    val sweepInProgress: Boolean = false,
    val bgSyncEnabledAtOpen: Boolean = false,
    // One-time wallet notifications offer (see HomeViewModel.refreshEventNotificationsCard)
    val eventNotificationsCardEligible: Boolean = false,
) {
    // One clear action: while the Scan banner is up, the older records card waits.
    val showRecoveryPanel: Boolean get() = recovery.isVisible && !showUpgradeRescanBanner && !olderRecordsHiddenOnHome

    /**
     * The one-time sync tip promises "about 2 minutes" only when that can hold: a new wallet or
     * recent activity. Full history or a chosen start block can take far longer, so no time is named.
     */
    val syncCoachmarkLongScan: Boolean
        get() = currentSyncMode == SyncMode.FULL_HISTORY || currentSyncMode == SyncMode.CUSTOM

    /**
     * The card yields to every other card Home can show: the PIN and backup security banner,
     * stalled sync, gap-limit and found-funds notices, the stale background sync
     * notice and the sync coachmark. Never during onboarding: Home is not reached until
     * onboarding is done.
     */
    val showEventNotificationsCard: Boolean
        get() = eventNotificationsCardEligible &&
            hasPinOrBiometrics && hasMnemonicBackup &&
            !showSyncCoachmark &&
            !showSyncStallBanner &&
            !showGapLimitBanner &&
            foundFundsAddressCount == 0 &&
            !showBgSyncStalePill

    /**
     * Whether the balance card shows the fiat line: only on mainnet, and only while the
     * price service is on. Testnet CKB has no market price, so it is never shown in USD.
     */
    val isFiatShown: Boolean
        get() = isFiatShown(currentNetwork, isPriceServiceEnabled)
}
