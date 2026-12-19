package com.rjnr.pocketnode.ui.screens.recovery

import com.rjnr.pocketnode.ui.util.UiMessage
import com.rjnr.pocketnode.R
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rjnr.pocketnode.data.vault.VaultReadPreference
import com.rjnr.pocketnode.data.wallet.RecoveredKeyRestorer
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class RecoveryStage { RESTORE_FAILED, RESTORING, SUCCESS }
data class MissingWallet(
    val walletId: String, val name: String, val isRawKey: Boolean,
    val hasBackup: Boolean = false, val cleanupPending: Boolean = false, val hasLegacyArchive: Boolean = false,
)
data class RecoveryUiState(
    val stage: RecoveryStage = RecoveryStage.RESTORE_FAILED,
    val missingWallets: List<MissingWallet> = emptyList(),
    val outcomes: Map<String, UiMessage> = emptyMap(),
    val restoredWalletCount: Int = 0,
    val error: UiMessage? = null,
    val walletsLoaded: Boolean = false,
) {
    val missingWalletNames get() = missingWallets.map { it.name }
}

/** Retains only public wallet metadata and operation outcomes; never input or decrypted material. */
@HiltViewModel
class RecoveryViewModel @Inject constructor(private val operations: RecoveryOperations) : ViewModel() {
    private val _uiState = MutableStateFlow(RecoveryUiState())
    val uiState: StateFlow<RecoveryUiState> = _uiState
    private val restored = mutableSetOf<String>()
    private var operation: Job? = null
    init { viewModelScope.launch {
        try { refresh() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { _uiState.update { it.copy(error = UiMessage.Resource(R.string.recovery_could_not_check_wallet_recovery)) } }
    } }

    private suspend fun refresh() {
        val wallets = operations.wallets()
        if (wallets.isNotEmpty()) operations.markIncomplete()
        _uiState.update { it.copy(missingWallets = wallets, restoredWalletCount = restored.size, walletsLoaded = true) }
    }
    fun requestMissingRestore() { if (operation?.isActive != true) viewModelScope.launch { refresh() } }
    fun restoreBackup(activity: FragmentActivity, id: String) = run(id) { operations.backup(activity, id) }
    fun resumeCleanup(activity: FragmentActivity, id: String) = run(id) { operations.cleanup(activity, id) }
    fun unlock(activity: FragmentActivity, id: String, preference: VaultReadPreference) = run(id) { operations.unlock(activity, id, preference) }
    fun recoverExternal(activity: FragmentActivity, id: String, privateKey: Boolean) {
        run(id) {
            when (val result = operations.external(activity, id, privateKey)) {
                RecoveredKeyRestorer.RekeyResult.InvalidInput -> RecoveredKeyRestorer.Outcome.Failed(activity.getString(R.string.recovery_invalid_recovery_secret_check_the))
                RecoveredKeyRestorer.RekeyResult.NotThisWallet -> RecoveredKeyRestorer.Outcome.AddressMismatch
                RecoveredKeyRestorer.RekeyResult.NotMissing -> RecoveredKeyRestorer.Outcome.Failed(activity.getString(R.string.recovery_wallet_state_changed_refresh_and))
                is RecoveredKeyRestorer.RekeyResult.Done -> {
                    result.outcomes.forEach { (wallet, outcome) -> record(wallet, outcome) }
                    result.outcomes[id] ?: RecoveredKeyRestorer.Outcome.Cancelled
                }
            }
        }
    }
    fun cancelOperation() { operation?.cancel() }
    private fun run(id: String, action: suspend () -> RecoveredKeyRestorer.Outcome) {
        if (operation?.isActive == true || _uiState.value.missingWallets.none { it.walletId == id }) return
        _uiState.update { it.copy(stage = RecoveryStage.RESTORING, error = null) }
        operation = viewModelScope.launch {
            try {
                record(id, action())
                refresh()
                val complete = operations.complete()
                _uiState.update { it.copy(stage = if (complete) RecoveryStage.SUCCESS else RecoveryStage.RESTORE_FAILED) }
            } catch (e: CancellationException) {
                record(id, RecoveredKeyRestorer.Outcome.Cancelled)
                _uiState.update { it.copy(stage = RecoveryStage.RESTORE_FAILED) }
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(stage = RecoveryStage.RESTORE_FAILED, error = UiMessage.Resource(R.string.recovery_recovery_did_not_complete_saved)) }
            }
        }
    }
    private fun record(id: String, outcome: RecoveredKeyRestorer.Outcome) {
        if (outcome == RecoveredKeyRestorer.Outcome.Restored) restored += id
        val message = when (outcome) {
            RecoveredKeyRestorer.Outcome.Restored -> UiMessage.Resource(R.string.recovery_access_restored_and_verified)
            RecoveredKeyRestorer.Outcome.Cancelled -> UiMessage.Resource(R.string.recovery_cancelled_saved_recovery_data_is)
            RecoveredKeyRestorer.Outcome.CleanupRequired -> UiMessage.Resource(R.string.recovery_wallet_protection_is_saved_but)
            RecoveredKeyRestorer.Outcome.AddressMismatch -> UiMessage.Resource(R.string.recovery_this_recovery_secret_does_not)
            RecoveredKeyRestorer.Outcome.NoBackup -> UiMessage.Resource(R.string.recovery_no_usable_backup_keep_this)
            RecoveredKeyRestorer.Outcome.NoWalletRow -> UiMessage.Resource(R.string.recovery_wallet_no_longer_exists)
            RecoveredKeyRestorer.Outcome.NeedsNoLockConsent -> UiMessage.Resource(R.string.recovery_wallet_passphrase_protection_is_required)
            is RecoveredKeyRestorer.Outcome.Failed -> UiMessage.Raw(outcome.reason)
        }
        _uiState.update { state -> state.copy(outcomes = state.outcomes + (id to message),
            missingWallets = if (outcome == RecoveredKeyRestorer.Outcome.CleanupRequired)
                state.missingWallets.map { if (it.walletId == id) it.copy(cleanupPending = true) else it }
            else state.missingWallets) }
    }
}
