package com.rjnr.pocketnode.ui.screens.settings

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.core.prefs.ThemeMode
import com.rjnr.pocketnode.BuildConfig
import com.rjnr.pocketnode.data.auth.PinManager
import com.rjnr.pocketnode.data.database.dao.KeyMaterialDao
import com.rjnr.pocketnode.data.events.EventNotifier
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.update.UpdateRepository
import com.rjnr.pocketnode.data.update.UpdateServiceDisabledException
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import com.rjnr.pocketnode.data.wallet.WalletRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.restorehint.RestoreHintExporter
import com.rjnr.pocketnode.ui.util.UiMessage
import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val repository: GatewayRepository,
    // Concrete (#461): the Settings screen is the one surface that edits all
    // three of SyncPreferences, UiPreferences and AppStatePreferences.
    private val walletPrefs: WalletPreferences,
    private val pinManager: PinManager,
    private val walletRepository: WalletRepository,
    private val updateRepository: UpdateRepository,
    private val seedPhraseAuthorizer: SeedPhraseAuthorizer,
    private val keyMaterialDao: KeyMaterialDao,
    private val restoreHintExporter: RestoreHintExporter,
    private val eventNotifier: EventNotifier,
) : ViewModel() {

    // Founder-only easter egg: tap the Version row 7 times (dev-options style)
    // to unlock the hidden bulk-airdrop send mode. Persisted, so it stays on.
    private var versionTapCount = 0
    private var lastVersionTapAt = 0L

    fun onVersionRowTap() {
        if (walletPrefs.isBulkSendUnlocked()) return
        val now = android.os.SystemClock.elapsedRealtime()
        versionTapCount = if (now - lastVersionTapAt <= SECRET_TAP_WINDOW_MS) versionTapCount + 1 else 1
        lastVersionTapAt = now
        if (versionTapCount >= SECRET_UNLOCK_TAPS) {
            versionTapCount = 0
            walletPrefs.setBulkSendUnlocked(true)
            _uiState.update {
                it.copy(error = UiMessage.Resource(R.string.settings_bulk_airdrop_unlocked))
            }
        }
    }

    /** Update-availability state for the About > Version row (#369). */
    sealed interface UpdateStatus {
        data object Idle : UpdateStatus
        data object Checking : UpdateStatus
        data object UpToDate : UpdateStatus
        data class Available(val version: String, val url: String) : UpdateStatus
        data object Failed : UpdateStatus
        /** The user turned "Update checks" off in Settings (#531); no request was made. */
        data object Disabled : UpdateStatus
    }

    data class UiState(
        val isPinEnabled: Boolean = false,
        val syncMode: SyncMode = SyncMode.RECENT,
        val savedCustomBlockHeight: Long? = null,
        val syncStrategy: SyncStrategy = SyncStrategy.ALL_WALLETS,
        val currentNetwork: NetworkType = NetworkType.MAINNET,
        val themeMode: ThemeMode = ThemeMode.SYSTEM,
        val isBackgroundSyncEnabled: Boolean = true,
        val isFasterSyncEnabled: Boolean = false,
        val showFasterSyncDialog: Boolean = false,
        // Wallet event notifications: the user's switch, and what (if anything) keeps
        // the system from showing them, so the row can point at Android settings.
        val eventNotificationsEnabled: Boolean = false,
        val eventNotificationsSystemBlock: EventNotifier.SystemBlock = EventNotifier.SystemBlock.NONE,
        // Network services (#531): user-controlled switches for the two
        // outbound HTTP calls the app makes on its own.
        val isPriceServiceEnabled: Boolean = true,
        val isUpdateServiceEnabled: Boolean = true,
        val showSyncDialog: Boolean = false,
        val showSyncStrategyDialog: Boolean = false,
        val showNetworkSwitchDialog: Boolean = false,
        val showThemeDialog: Boolean = false,
        val pendingNetworkSwitch: NetworkType? = null,
        val tipBlockNumber: Long = 0L,
        // Active wallet address — used by SyncOptionsDialog's "look up on explorer"
        // helper for the CUSTOM mode (#85). Null until the wallet is initialized.
        val address: String? = null,
        val updateStatus: UpdateStatus = UpdateStatus.Idle,
        val error: com.rjnr.pocketnode.ui.util.UiMessage? = null,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    init {
        loadState()
        // Play builds ship no updater; skip the GitHub release check entirely.
        if (BuildConfig.UPDATER_ENABLED) checkForUpdate()

        // Keep network in sync with repository's live StateFlow
        viewModelScope.launch {
            repository.network.collect { network ->
                _uiState.update {
                    it.copy(
                        currentNetwork = network,
                        // Address derives from network — keep it fresh on switch.
                        address = repository.getCurrentAddress()
                    )
                }
            }
        }

        // Track wallet info changes so address updates when the active wallet flips.
        viewModelScope.launch {
            repository.walletInfo.collect { _ ->
                _uiState.update { it.copy(address = repository.getCurrentAddress()) }
            }
        }

        // Track tip block number so the sync options dialog can validate custom heights
        viewModelScope.launch {
            repository.syncProgress.collect { progress ->
                _uiState.update { it.copy(tipBlockNumber = progress.tipBlockNumber) }
            }
        }

        // Reload sync preferences when active wallet changes
        viewModelScope.launch {
            walletRepository.getActiveWallet().collect { wallet ->
                val walletId = wallet?.walletId
                _uiState.update {
                    it.copy(
                        syncMode = walletPrefs.getSyncMode(walletId = walletId),
                        savedCustomBlockHeight = walletPrefs.getCustomBlockHeight(walletId = walletId),
                        syncStrategy = walletPrefs.getSyncStrategy()
                    )
                }
            }
        }
    }

    private fun loadState() {
        val walletId = walletPrefs.getActiveWalletId()
        _uiState.update {
            it.copy(
                isPinEnabled = pinManager.hasPin(),
                syncMode = walletPrefs.getSyncMode(walletId = walletId),
                savedCustomBlockHeight = walletPrefs.getCustomBlockHeight(walletId = walletId),
                syncStrategy = walletPrefs.getSyncStrategy(),
                currentNetwork = repository.currentNetwork,
                themeMode = walletPrefs.getThemeMode(),
                isBackgroundSyncEnabled = walletPrefs.isBackgroundSyncEnabled(),
                isFasterSyncEnabled = walletPrefs.isFasterSyncEnabled(),
                eventNotificationsEnabled = walletPrefs.isEventNotificationsEnabled(),
                eventNotificationsSystemBlock = if (walletPrefs.isEventNotificationsEnabled()) {
                    eventNotifier.systemBlock()
                } else {
                    EventNotifier.SystemBlock.NONE
                },
                isPriceServiceEnabled = walletPrefs.isPriceServiceEnabled(),
                isUpdateServiceEnabled = walletPrefs.isUpdateServiceEnabled()
            )
        }
    }

    fun showSyncDialog() {
        _uiState.update { it.copy(showSyncDialog = true) }
    }

    fun hideSyncDialog() {
        _uiState.update { it.copy(showSyncDialog = false) }
    }

    fun showSyncStrategyDialog() {
        _uiState.update { it.copy(showSyncStrategyDialog = true) }
    }

    fun hideSyncStrategyDialog() {
        _uiState.update { it.copy(showSyncStrategyDialog = false) }
    }

    fun setSyncStrategy(strategy: SyncStrategy) {
        walletPrefs.setSyncStrategy(strategy)
        _uiState.update { it.copy(syncStrategy = strategy, showSyncStrategyDialog = false) }
    }

    fun setSyncMode(mode: SyncMode, customBlockHeight: Long? = null) {
        val previousMode = _uiState.value.syncMode
        val previousCustom = _uiState.value.savedCustomBlockHeight
        // No-op when the user re-selects the currently-active mode (no change to
        // resync against). Without this guard, re-selecting RECENT after a full
        // sync would wipe progress and re-sync the last 200k blocks. (#108)
        if (mode == previousMode && customBlockHeight == previousCustom) {
            _uiState.update { it.copy(showSyncDialog = false) }
            return
        }
        _uiState.update { it.copy(syncMode = mode, showSyncDialog = false) }
        viewModelScope.launch {
            repository.resyncAccount(mode, customBlockHeight)
                .onFailure { e ->
                    _uiState.update {
                        it.copy(
                            syncMode = previousMode,
                            error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                com.rjnr.pocketnode.R.string.vm_error_sync_mode_change_failed,
                                listOf(e.message ?: ""),
                            ),
                        )
                    }
                }
        }
    }

    /**
     * #382 Tier 2: explicit gap-limit scan from Settings — the recovery path
     * when the Home banner was dismissed, and the window-extension entry.
     * Feedback rides the same snackbar channel as other Settings actions.
     */
    fun runGapLimitScan(activity: FragmentActivity) {
        viewModelScope.launch {
            com.rjnr.pocketnode.data.vault.VaultOperationSession.run(activity) owned@ {
                val walletId = walletRepository.activeWalletIdSnapshot()?.takeIf { it.isNotEmpty() }
                    ?: run { emitScanFailed(activity.getString(R.string.settings_no_wallet_selected)); return@owned }
                val result: Result<Int> =
                    when (val seed = seedPhraseAuthorizer.authorize(
                        activity,
                        walletId,
                        activity.getString(R.string.settings_authenticate_to_scan),
                        activity.getString(R.string.settings_verify_your_identity_to_scan),
                    )) {
                        is SeedPhraseAuthorizer.SeedResult.Words -> {
                            if (walletRepository.activeWalletIdSnapshot() != walletId) {
                                emitScanFailed(activity.getString(R.string.settings_active_wallet_changed_try_again))
                                return@owned
                            }
                            repository.runGapLimitScan(seed.words)
                        }
                        SeedPhraseAuthorizer.SeedResult.Cancelled -> return@owned
                        SeedPhraseAuthorizer.SeedResult.KeyInvalidated -> {
                            emitScanFailed(activity.getString(R.string.settings_biometric_changed_reimport_this_wallet))
                            return@owned
                        }
                        is SeedPhraseAuthorizer.SeedResult.Failed -> {
                            emitScanFailed(seed.reason)
                            return@owned
                        }
                    }
                result
                    .onSuccess {
                        _uiState.update {
                            it.copy(
                                error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                    com.rjnr.pocketnode.R.string.gap_limit_scan_started,
                                ),
                            )
                        }
                    }
                    .onFailure { e -> emitScanFailed(e.message ?: "") }

            }
        }
    }

    // -- Restore hint (#559) --

    private val _restoreHintFiles = Channel<String>(Channel.BUFFERED)

    /**
     * The suggested file name of each export ready to save; the screen opens
     * the system "save as" picker with it and reports the chosen document to
     * [onRestoreHintDocumentChosen].
     */
    val restoreHintFiles: Flow<String> = _restoreHintFiles.receiveAsFlow()

    /**
     * The export waiting for its document. Held here, not in the screen: the
     * re-auth gate can take the screen out of composition while the picker is
     * open, and a `remember` there came back empty and wrote a 0-byte file.
     */
    private var pendingRestoreHint: String? = null

    private var restoreHintExportJob: Job? = null

    /** Where the document write runs; a test seam. */
    internal var restoreHintIo: CoroutineDispatcher = Dispatchers.IO

    /**
     * Builds the active wallet's restore hint behind the same authentication
     * as revealing its recovery phrase, then hands it to the screen to save.
     */
    fun exportRestoreHint(activity: FragmentActivity) {
        if (restoreHintExportJob?.isActive == true) return
        restoreHintExportJob = viewModelScope.launch {
            val message = when (val result = restoreHintExporter.export(activity, repository.currentNetwork)) {
                is RestoreHintExporter.ExportResult.Ready -> {
                    pendingRestoreHint = result.text
                    _restoreHintFiles.send(result.fileName)
                    null
                }
                RestoreHintExporter.ExportResult.Cancelled -> null
                RestoreHintExporter.ExportResult.NeedsScreenLock ->
                    UiMessage.Resource(R.string.restore_hint_export_needs_lock)
                RestoreHintExporter.ExportResult.NoTip ->
                    UiMessage.Resource(R.string.restore_hint_export_no_tip)
                RestoreHintExporter.ExportResult.KeyInvalidated ->
                    UiMessage.Resource(R.string.vm_error_biometric_changed_self)
                // Generic on purpose: the reason is internal text.
                is RestoreHintExporter.ExportResult.Failed ->
                    UiMessage.Resource(R.string.restore_hint_export_failed)
            }
            message?.let { msg -> _uiState.update { it.copy(error = msg) } }
        }
    }

    /**
     * The "save as" picker returned. Null [uri]: the user backed out. A
     * document but nothing pending (the export was lost, e.g. the ViewModel
     * was recreated): delete the empty document, best effort, and say so.
     */
    fun onRestoreHintDocumentChosen(uri: Uri?, resolver: ContentResolver) {
        val text = pendingRestoreHint
        pendingRestoreHint = null
        if (uri == null) return
        viewModelScope.launch {
            val message = withContext(restoreHintIo) {
                if (text == null) {
                    runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                    R.string.restore_hint_export_not_saved
                } else {
                    val written = runCatching {
                        resolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) } != null
                    }.getOrDefault(false)
                    if (written) {
                        R.string.restore_hint_export_saved
                    } else {
                        runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                        R.string.restore_hint_export_save_failed
                    }
                }
            }
            _uiState.update { it.copy(error = UiMessage.Resource(message)) }
        }
    }

    private fun emitScanFailed(reason: String) {
        _uiState.update {
            it.copy(
                error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                    com.rjnr.pocketnode.R.string.gap_limit_scan_failed,
                    listOf(reason),
                ),
            )
        }
    }

    fun requestNetworkSwitch(target: NetworkType) {
        if (target == _uiState.value.currentNetwork) return
        _uiState.update {
            it.copy(showNetworkSwitchDialog = true, pendingNetworkSwitch = target)
        }
    }

    fun cancelNetworkSwitch() {
        _uiState.update { it.copy(showNetworkSwitchDialog = false, pendingNetworkSwitch = null) }
    }

    fun confirmNetworkSwitch() {
        val target = _uiState.value.pendingNetworkSwitch ?: return
        _uiState.update { it.copy(showNetworkSwitchDialog = false, pendingNetworkSwitch = null) }
        viewModelScope.launch {
            repository.switchNetwork(target)
                .onFailure { e ->
                    _uiState.update {
                        it.copy(
                            error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                com.rjnr.pocketnode.R.string.vm_error_network_switch_failed,
                                listOf(e.message ?: ""),
                            ),
                        )
                    }
                }
        }
    }

    fun showThemeDialog() {
        _uiState.update { it.copy(showThemeDialog = true) }
    }

    fun hideThemeDialog() {
        _uiState.update { it.copy(showThemeDialog = false) }
    }

    fun setThemeMode(mode: ThemeMode) {
        walletPrefs.setThemeMode(mode)
        _uiState.update { it.copy(themeMode = mode, showThemeDialog = false) }
    }

    fun toggleBackgroundSync(enabled: Boolean) {
        walletPrefs.setBackgroundSyncEnabled(enabled)
        _uiState.update { it.copy(isBackgroundSyncEnabled = enabled) }
        if (enabled) {
            repository.startBackgroundSync()
        } else {
            repository.stopBackgroundSync()
        }
    }

    /** The "Faster sync" switch. On asks first ([confirmFasterSync]); off takes effect at once. */
    fun onFasterSyncSwitch(on: Boolean) {
        if (on) {
            _uiState.update { it.copy(showFasterSyncDialog = true) }
        } else {
            setFasterSync(false)
        }
    }

    fun confirmFasterSync() = setFasterSync(true)

    fun cancelFasterSync() {
        _uiState.update { it.copy(showFasterSyncDialog = false) }
    }

    private fun setFasterSync(enabled: Boolean) {
        walletPrefs.setFasterSyncEnabled(enabled)
        _uiState.update { it.copy(isFasterSyncEnabled = enabled, showFasterSyncDialog = false) }
        viewModelScope.launch { repository.applyScanSpeed() }
    }

    /**
     * The "Wallet notifications" switch. Turning it off clears what is shown and answers false.
     * Turning it on answers true when the screen must first ask for POST_NOTIFICATIONS (Android
     * 13+); nothing is saved until [onEventNotificationsPermissionResult] reports a grant. It
     * never touches Background Sync: with that off, the screen only says the checks need it.
     */
    fun onEventNotificationsSwitch(on: Boolean): Boolean {
        if (!on) {
            walletPrefs.setEventNotificationsEnabled(false)
            eventNotifier.cancelAll()
            _uiState.update {
                it.copy(
                    eventNotificationsEnabled = false,
                    eventNotificationsSystemBlock = EventNotifier.SystemBlock.NONE,
                )
            }
            return false
        }
        if (eventNotifier.needsPostPermission()) return true
        enableEventNotifications()
        return false
    }

    /**
     * The answer to the POST_NOTIFICATIONS request. [canAskAgain] is false when the system will
     * not show the dialog again. That only means "denied for good" when the user had been asked
     * before: a first dialog dismissed without a choice also reads as "cannot ask again", and the
     * dialog will still show next time. A denial writes nothing: the saved choice stays as it was.
     */
    fun onEventNotificationsPermissionResult(granted: Boolean, canAskAgain: Boolean) {
        if (granted) {
            enableEventNotifications()
            return
        }
        val askedBefore = walletPrefs.hasAskedEventNotifications()
        walletPrefs.markEventNotificationsAsked()
        _uiState.update {
            it.copy(
                eventNotificationsEnabled = walletPrefs.isEventNotificationsEnabled(),
                eventNotificationsSystemBlock = if (!canAskAgain && askedBefore) {
                    EventNotifier.SystemBlock.APP_OFF
                } else {
                    EventNotifier.SystemBlock.NONE
                },
                error = UiMessage.Resource(R.string.event_notifications_denied),
            )
        }
    }

    private fun enableEventNotifications() {
        walletPrefs.setEventNotificationsEnabled(true)
        walletPrefs.markEventNotificationsAsked()
        _uiState.update {
            it.copy(
                eventNotificationsEnabled = true,
                eventNotificationsSystemBlock = eventNotifier.systemBlock(),
            )
        }
    }

    /** Re-read the system state, for the return from Android's notification settings. */
    fun refreshEventNotifications() {
        _uiState.update {
            val enabled = walletPrefs.isEventNotificationsEnabled()
            it.copy(
                eventNotificationsEnabled = enabled,
                eventNotificationsSystemBlock = if (enabled || it.eventNotificationsSystemBlock != EventNotifier.SystemBlock.NONE) {
                    eventNotifier.systemBlock()
                } else {
                    EventNotifier.SystemBlock.NONE
                },
            )
        }
    }

    /**
     * Network services (#531). Home observes [WalletPreferences.priceServiceEnabledFlow]
     * directly so the fiat line hides/refetches live; this just persists the
     * choice and keeps this screen's own switch in sync.
     */
    fun togglePriceService(enabled: Boolean) {
        walletPrefs.setPriceServiceEnabled(enabled)
        _uiState.update { it.copy(isPriceServiceEnabled = enabled) }
    }

    fun toggleUpdateService(enabled: Boolean) {
        walletPrefs.setUpdateServiceEnabled(enabled)
        _uiState.update { it.copy(isUpdateServiceEnabled = enabled) }
        if (enabled) {
            checkForUpdate()
        } else {
            // A check started earlier (on launch) must not land after the
            // switch is off and replace "Update checks are off" with its result.
            updateCheckJob?.cancel()
            _uiState.update { it.copy(updateStatus = UpdateStatus.Disabled) }
        }
    }

    /**
     * Check GitHub for a newer release and surface it on the About > Version
     * row. Runs on init and on the manual "Check for updates" tap (#369). The
     * Home screen already shows an update dialog; this puts the same signal
     * where users look for it. Non-fatal: failures show a retry-able state.
     */
    private var updateCheckJob: Job? = null

    fun checkForUpdate() {
        // Defensive: the "Check for updates" row is hidden on Play builds, but
        // guard the entry point too so the updater can never run there.
        if (!BuildConfig.UPDATER_ENABLED) return
        _uiState.update { it.copy(updateStatus = UpdateStatus.Checking) }
        updateCheckJob?.cancel()
        updateCheckJob = viewModelScope.launch {
            val result = updateRepository.checkForUpdate(BuildConfig.VERSION_NAME)
            // The repository turns a cancellation into Result.failure; a check
            // cancelled because the switch went off must not write any status.
            ensureActive()
            result
                .onSuccess { info ->
                    _uiState.update {
                        it.copy(
                            updateStatus = if (info != null) {
                                UpdateStatus.Available(
                                    version = info.latestVersion,
                                    url = info.downloadUrl,
                                )
                            } else {
                                UpdateStatus.UpToDate
                            }
                        )
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(
                            updateStatus = if (error is UpdateServiceDisabledException) {
                                UpdateStatus.Disabled
                            } else {
                                UpdateStatus.Failed
                            }
                        )
                    }
                }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    companion object {
        private const val SECRET_UNLOCK_TAPS = 7
        private const val SECRET_TAP_WINDOW_MS = 2000L
    }
}
