package com.rjnr.pocketnode.ui.screens.wallet

import com.rjnr.pocketnode.ui.util.UiMessage
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.log.Logger
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.wallet.WalletRepository
import com.rjnr.pocketnode.ui.components.WalletGroup
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

private const val TAG = "WalletManagerVM"

@HiltViewModel
class WalletManagerViewModel @Inject constructor(
    private val walletRepository: WalletRepository,
    private val gatewayRepository: GatewayRepository,
    private val subAccountCandidateDao: com.rjnr.pocketnode.data.database.dao.SubAccountCandidateDao,
    private val walletKeyReader: com.rjnr.pocketnode.data.wallet.WalletKeyReader,
    private val walletKeyWriter: com.rjnr.pocketnode.data.wallet.WalletKeyWriter,
    private val authManager: com.rjnr.pocketnode.data.auth.AuthManager,
    private val logger: Logger,
) : ViewModel() {

    private val _uiState = MutableStateFlow(WalletManagerUiState())
    val uiState: StateFlow<WalletManagerUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch {
            walletRepository.walletsFlow.collect { wallets ->
                val parents = wallets.filter { it.parentWalletId == null }
                val groups = parents.map { parent ->
                    WalletGroup(
                        wallet = parent,
                        subAccounts = wallets.filter { it.parentWalletId == parent.walletId }
                    )
                }
                _uiState.update { it.copy(walletGroups = groups) }
            }
        }
        // Discovery restore banner (#82 phase 2): sub-account slots whose
        // scripts showed on-chain history after a parent seed import.
        // Account-axis only — chain-axis gap-limit slots (#382, accountIndex
        // 0) are never restorable as wallets; they surface via the Tier 2
        // found-funds flow instead.
        viewModelScope.launch {
            subAccountCandidateDao
                .observeByState(
                    com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity.STATE_FOUND
                )
                .collect { found ->
                    _uiState.update { st -> st.copy(foundCandidates = found.filter { it.accountIndex >= 1 }) }
                }
        }
    }

    /**
     * One-tap restore of discovered sub-accounts (#82 / #371). Per parent:
     * one auth prompt to read the parent mnemonic, then one persist prompt
     * per restored account — the same two-prompt contract as manual
     * sub-account creation, just batched and user-initiated from the banner.
     */
    fun restoreFoundSubAccounts(
        activity: androidx.fragment.app.FragmentActivity,
    ) {
        val found = _uiState.value.foundCandidates
        if (found.isEmpty() || _uiState.value.isRestoring) return
        _uiState.update { it.copy(isRestoring = true) }
        viewModelScope.launch {
            com.rjnr.pocketnode.data.vault.VaultOperationSession.run(activity) owned@ {
                try {
                    var restored = 0
                    // Read every candidate's cursor now: activating the first
                    // restored child replaces the light client's script set and
                    // drops the other candidates' cursors.
                    val cursors = walletRepository.snapshotCandidateCursors(found.map { it.scriptArgs })
                    found.groupBy { it.parentWalletId }.forEach { (parentId, candidates) ->
                        val expectedParent = walletRepository.getById(parentId) ?: return@forEach
                        val lock = com.rjnr.pocketnode.ui.screens.auth.ReauthLockEvents.locks.value
                        val readResult = walletKeyReader.readKeyMaterial(
                            activity = activity,
                            walletId = parentId,
                            promptTitle = activity.getString(R.string.wallet_manager_authenticate_to_restore),
                            promptSubtitle = activity.getString(R.string.wallet_manager_verify_to_restore_subaccounts),
                        )
                        if (readResult !is com.rjnr.pocketnode.data.wallet.WalletKeyReader.MaterialResult.Success) {
                            return@forEach
                        }
                        readResult.privateKey.fill(0)
                        val words = readResult.mnemonic?.split(" ")
                        if (words.isNullOrEmpty()) return@forEach

                        if (walletRepository.getById(parentId) != expectedParent) return@forEach
                        com.rjnr.pocketnode.ui.security.WalletDerivationSession.run(activity, lock) { session ->
                        candidates.sortedBy { it.accountIndex }.forEach { candidate ->
                            walletRepository.createSubAccount(
                                parentWalletId = parentId,
                                name = com.rjnr.pocketnode.data.wallet.SubAccountNames.auto(candidate.accountIndex),
                                parentMnemonic = words,
                                explicitIndex = candidate.accountIndex,
                                expectedParent = expectedParent,
                                cursorSnapshot = cursors,
                                persistKeys = { newWalletId, bundle ->
                                    session.persist {

                                        walletKeyWriter.persistCreatedWallet(
                                            activity = activity,
                                            walletId = newWalletId,
                                            bundle = bundle,
                                            walletType = com.rjnr.pocketnode.data.wallet.KeyManager.WALLET_TYPE_MNEMONIC,
                                            mnemonicBackedUp = false,
                                            promptTitle = activity.getString(R.string.wallet_manager_secure_restored_subaccount),
                                            promptSubtitle = activity.getString(R.string.wallet_manager_encrypt_subaccount_s_keys, candidate.accountIndex),
                                        )
                                    }
                                },
                            ).onSuccess { wallet ->
                                restored++
                                gatewayRepository.onActiveWalletChanged(wallet)
                            }.onFailure { e ->
                                logger.e(TAG, "Restore failed for $parentId index ${candidate.accountIndex}", e)
                            }
                        }
                        }
                    }
                    if (restored == 0) {
                        _uiState.update {
                            it.copy(
                                error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(R.string.wallet_manager_could_not_restore_subaccounts)
                            )
                        }
                    }
                } finally {
                    _uiState.update { it.copy(isRestoring = false) }
                }

            }
        }
    }

    fun switchWallet(walletId: String) {
        viewModelScope.launch {
            try {
                walletRepository.switchActiveWallet(walletId)
                val wallet = walletRepository.getById(walletId) ?: return@launch
                gatewayRepository.onActiveWalletChanged(wallet)
            } catch (e: Exception) {
                logger.e(TAG, "Failed to switch wallet", e)
                _uiState.update {
                    it.copy(
                        error = com.rjnr.pocketnode.ui.util.UiMessage.Resource(
                            com.rjnr.pocketnode.R.string.vm_error_switch_wallet_failed,
                            listOf(e.message ?: ""),
                        ),
                    )
                }
            }
        }
    }

    fun clearError() {
        _uiState.update { it.copy(error = null) }
    }
}

data class WalletManagerUiState(
    val walletGroups: List<WalletGroup> = emptyList(),
    /** Discovered-but-unrestored sub-account slots with on-chain history (#82). */
    val foundCandidates: List<com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity> = emptyList(),
    val isRestoring: Boolean = false,
    val error: com.rjnr.pocketnode.ui.util.UiMessage? = null,
)
