package com.rjnr.pocketnode.ui.screens.activity

import com.rjnr.pocketnode.ui.util.UiMessage
import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.AppStatePreferences
import com.rjnr.pocketnode.core.prefs.UiPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import com.rjnr.pocketnode.data.database.dao.PendingBroadcastDao
import com.rjnr.pocketnode.data.database.dao.TransactionDao
import com.rjnr.pocketnode.data.export.toCsv
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.rjnr.pocketnode.ui.transaction.BroadcastInfo
import javax.inject.Inject

private const val TAG = "ActivityViewModel"

data class ActivityUiState(
    val isLoading: Boolean = false,
    val filter: ActivityViewModel.Filter = ActivityViewModel.Filter.ALL,
    /** A failed action (retry, export, save): shown once, as a snackbar, whatever is on screen. */
    val error: com.rjnr.pocketnode.ui.util.UiMessage? = null,
    /** The history load failed: the error screen shows only while there are no rows to show. */
    val loadError: com.rjnr.pocketnode.ui.util.UiMessage? = null,
    val currentNetwork: NetworkType = NetworkType.MAINNET
)

@HiltViewModel
class ActivityViewModel @Inject constructor(
    private val repository: GatewayRepository,
    private val transactionDao: TransactionDao,
    private val pendingBroadcastDao: PendingBroadcastDao,
    private val appStatePreferences: AppStatePreferences,
    private val uiPreferences: UiPreferences,
    private val logger: Logger,
    private val walletRepository: com.rjnr.pocketnode.data.wallet.WalletRepository,
    private val verificationCacheGate: com.rjnr.pocketnode.data.gateway.VerificationCacheGate,
) : ViewModel() {

    enum class Filter { ALL, RECEIVED, SENT }

    private val _uiState = MutableStateFlow(ActivityUiState())
    val uiState: StateFlow<ActivityUiState> = _uiState.asStateFlow()

    private val activeScope = combine(
        repository.network,
        walletRepository.getActiveWallet().map { it?.walletId ?: "" }.distinctUntilChanged(),
    ) { network, walletId -> network to walletId }.distinctUntilChanged()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val recovery = activeScope.flatMapLatest { (network, walletId) ->
        repository.historyRecovery.observePresentation(walletId, network.name)
            .onStart { emit(com.rjnr.pocketnode.data.history.RecoveryPresentation()) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000, replayExpirationMillis = 0), com.rjnr.pocketnode.data.history.RecoveryPresentation())

    // -- CSV export (#562) --

    private val _exportFiles = Channel<String>(Channel.BUFFERED)

    /**
     * The suggested file name of the CSV ready to save; the screen opens the
     * system "save as" picker with it and reports the chosen document to
     * [onExportDocumentChosen].
     */
    val exportEvent: Flow<String> = _exportFiles.receiveAsFlow()

    /**
     * The CSV waiting for its document. Held here, not in the screen: the
     * re-auth gate can take the screen out of composition while the picker is
     * open (and rotation recreates it either way), and a `remember` there
     * came back empty and wrote a 0-byte file.
     */
    private var pendingCsvExport: String? = null

    /** Where the document write runs; a test seam. */
    internal var exportIo: CoroutineDispatcher = Dispatchers.IO


    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val transactionPagingFlow: Flow<PagingData<TransactionRecord>> = combine(
        _uiState.map { it.filter }.distinctUntilChanged(),
        activeScope,
        verificationCacheGate.readyNetworks,
    ) { filter, scope, ready ->
        Triple(filter, scope, scope.first.name in ready)
    }.flatMapLatest { (filter, scope, ready) ->
        val (network, walletId) = scope
        if (!ready) return@flatMapLatest kotlinx.coroutines.flow.flowOf(PagingData.empty<TransactionRecord>())
        Pager(PagingConfig(pageSize = 20, enablePlaceholders = false)) {
            when (filter) {
                Filter.ALL -> transactionDao.getTransactionsPaged(walletId, network.name)
                Filter.RECEIVED -> transactionDao.getReceivedTransactionsPaged(walletId, network.name)
                Filter.SENT -> transactionDao.getSentTransactionsPaged(walletId, network.name)
            }
        }.flow.map { pagingData ->
            pagingData.map {
                it.toTransactionRecord().copy(isBulk = uiPreferences.isBulkTxHash(it.txHash))
            }
        }
    }.cachedIn(viewModelScope)

    /**
     * Broadcast state per tx hash for the active wallet+network (#432), keyed so
     * a row can look itself up in O(1) while the list scrolls.
     *
     * Room-backed and reactive: the watchdog's CAS updates land here with no
     * extra polling and no JNI call, which is what lets a row transition
     * Broadcasting -> Pending -> Confirmed/Failed in place instead of
     * disappearing and coming back as a new row.
     */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val broadcastStates: StateFlow<Map<String, BroadcastInfo>> =
        activeScope
            .flatMapLatest { (network, walletId) ->
                pendingBroadcastDao.observeAll(walletId, network.name).onStart { emit(emptyList()) }.map { rows ->
                    rows.associate { row ->
                        row.txHash to BroadcastInfo(
                            state = row.state,
                            nullCount = row.nullCount,
                            createdAt = row.createdAt,
                        )
                    }
                }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    init {
        viewModelScope.launch {
            repository.network.collect { network ->
                _uiState.update { it.copy(currentNetwork = network) }
                refreshCache()
            }
        }
    }

    /** The snackbar for [ActivityUiState.error] was shown. */
    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }

    fun refreshCache() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, loadError = null) }
            repository.getTransactions()
                .onSuccess {
                    logger.d(TAG, "Cache refreshed")
                    _uiState.update { it.copy(isLoading = false) }
                    // Room cache is now updated, PagingSource auto-invalidates
                }
                .onFailure { error ->
                    logger.e(TAG, "Failed to refresh cache", error)
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            // Fixed text: the exception message (an out-of-memory
                            // error, say) is logged above, never shown.
                            loadError = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                com.rjnr.pocketnode.R.string.vm_error_load_transactions_failed,
                            ),
                        )
                    }
                }
        }
    }

    fun setFilter(filter: Filter) {
        _uiState.update { it.copy(filter = filter) }
    }

    /**
     * Handles a tap on the Failed chip in the activity list. Re-broadcasts the
     * original signed transaction (#316) — reusing its exact inputs so the
     * original and the retry conflict and at most one can ever commit (no
     * double-pay), with no recipient-guessing prefill. Mirrors HomeViewModel.
     */
    fun retryFailedTransaction(txHash: String) {
        viewModelScope.launch {
            repository.retryBroadcast(txHash)
                .onFailure { e ->
                    logger.e(TAG, "retryFailedTransaction failed for $txHash", e)
                    _uiState.update {
                        it.copy(
                            error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                                com.rjnr.pocketnode.R.string.vm_error_retry_failed,
                                listOf(e.message ?: ""),
                            ),
                        )
                    }
                }
        }
    }

    fun exportTransactions() {
        viewModelScope.launch {
            runCatching {
                val walletId = appStatePreferences.getActiveWalletId() ?: ""
                val network = _uiState.value.currentNetwork.name
                val revision = verificationCacheGate.currentRevision()
                check(verificationCacheGate.isReady(network)) { "Chain cache verification is not ready" }
                val entities = transactionDao.getAllByWalletAndNetwork(walletId, network)
                check(verificationCacheGate.isReady(network) && verificationCacheGate.currentRevision() == revision) { "Chain cache verification changed" }
                entities.toCsv()
            }.onSuccess { csv ->
                pendingCsvExport = csv
                _exportFiles.send("transactions.csv")
            }.onFailure { error ->
                logger.e(TAG, "Export failed", error)
                _uiState.update {
                    it.copy(
                        error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                            com.rjnr.pocketnode.R.string.vm_error_export_failed,
                            listOf(error.message ?: ""),
                        ),
                    )
                }
            }
        }
    }

    /**
     * The "save as" picker returned. Null [uri]: the user backed out. A
     * document but nothing pending (the export was lost, e.g. the ViewModel
     * was recreated): delete the empty document, best effort, and say so.
     */
    fun onExportDocumentChosen(uri: Uri?, resolver: ContentResolver) {
        val csv = pendingCsvExport
        pendingCsvExport = null
        if (uri == null) return
        viewModelScope.launch {
            val message = withContext(exportIo) {
                if (csv == null) {
                    runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                    com.rjnr.pocketnode.R.string.activity_export_not_saved
                } else {
                    val written = runCatching {
                        resolver.openOutputStream(uri)?.use { stream ->
                            // UTF-8 BOM so Excel on Windows renders non-ASCII wallet/memo data correctly.
                            stream.write("\uFEFF".toByteArray(Charsets.UTF_8))
                            stream.write(csv.toByteArray(Charsets.UTF_8))
                        } != null
                    }.getOrDefault(false)
                    if (written) {
                        null
                    } else {
                        runCatching { DocumentsContract.deleteDocument(resolver, uri) }
                        com.rjnr.pocketnode.R.string.activity_export_save_failed
                    }
                }
            }
            message?.let { res ->
                _uiState.update {
                    it.copy(error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(res))
                }
            }
        }
    }
}
