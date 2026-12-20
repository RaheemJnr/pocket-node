package com.rjnr.pocketnode.ui.screens.settings

import com.rjnr.pocketnode.ui.util.UiMessage
import com.rjnr.pocketnode.R
import androidx.fragment.app.FragmentActivity
import com.rjnr.pocketnode.data.database.dao.WalletDao
import com.rjnr.pocketnode.data.vault.*
import javax.inject.Inject

data class WalletSecurityStatus(val walletId: String, val name: String, val message: UiMessage? = null)
data class VaultSettingsResult(val message: UiMessage, val wallets: List<WalletSecurityStatus> = emptyList())

/** Converts secret-bearing coordinator results to public outcomes before returning to the ViewModel. */
class SecurityVaultOperations @Inject constructor(
    private val coordinator: WalletVaultCoordinator,
    private val store: WalletVaultStore,
    private val wallets: WalletDao,
) {
    suspend fun walletNames(): List<WalletSecurityStatus> {
        val status = try { store.snapshot() } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { null }
        val unrecovered = status?.unrecoveredWalletIds.orEmpty()
        return wallets.getAll().map { WalletSecurityStatus(it.walletId, it.name,
            if (status == null) UiMessage.Resource(R.string.security_vault_operations_protection_status_unavailable_choose_authentication)
            else if (it.walletId in unrecovered) UiMessage.Resource(R.string.security_vault_operations_previous_passphrase_or_external_recovery) else null) }
    }
    suspend fun change(activity: FragmentActivity): VaultSettingsResult = summarize(coordinator.changePassphrase(activity), reset = false)
    suspend fun reset(activity: FragmentActivity, mode: VaultDevicePromptMode?): VaultSettingsResult = summarize(coordinator.resetPassphrase(activity, mode), reset = true)
    suspend fun enroll(activity: FragmentActivity, id: String, mode: VaultDevicePromptMode?): VaultSettingsResult {
        val message = when (coordinator.enrollDevice(activity, id, mode)) {
            is VaultAccessResult.Success -> UiMessage.Resource(R.string.security_vault_operations_device_authentication_enrolled_wallet_passphrase)
            VaultAccessResult.Cancelled -> UiMessage.Resource(R.string.security_vault_operations_cancelled_previous_protection_is_preserved)
            VaultAccessResult.CleanupRequired -> UiMessage.Resource(R.string.security_vault_operations_legacy_cleanup_must_finish_in)
            else -> UiMessage.Resource(R.string.security_vault_operations_device_enrollment_did_not_complete)
        }
        return VaultSettingsResult(message)
    }
    private suspend fun summarize(result: VaultMaintenanceResult, reset: Boolean): VaultSettingsResult = when (result) {
        VaultMaintenanceResult.Cancelled -> VaultSettingsResult(UiMessage.Resource(R.string.security_vault_operations_cancelled_previous_passphrase_protection_is))
        VaultMaintenanceResult.NoDeviceReset -> VaultSettingsResult(UiMessage.Resource(R.string.security_vault_operations_passphrase_reset_needs_recovery))
        is VaultMaintenanceResult.Unavailable -> VaultSettingsResult(UiMessage.Resource(when {
            reset -> R.string.security_vault_operations_passphrase_reset_did_not_complete
            result.cause == VaultMaintenanceFailure.WRONG_PASSPHRASE -> R.string.security_vault_operations_passphrase_change_wrong_passphrase
            result.cause == VaultMaintenanceFailure.UNRECOVERED_WALLETS -> R.string.security_vault_operations_passphrase_change_unrecovered_wallets
            else -> R.string.security_vault_operations_passphrase_change_did_not_complete
        }))
        is VaultMaintenanceResult.Completed -> VaultSettingsResult(
            UiMessage.Plural(R.plurals.security_vault_operations_updated_wallets, result.completedWalletIds.size, listOf(result.completedWalletIds.size, result.unrecoveredWalletIds.size)),
            wallets.getAll().map { WalletSecurityStatus(it.walletId, it.name, when (it.walletId) {
                in result.completedWalletIds -> UiMessage.Resource(R.string.security_vault_operations_passphrase_updated)
                in result.unrecoveredWalletIds -> UiMessage.Resource(R.string.security_vault_operations_not_reset_previous_protection_preserved)
                else -> UiMessage.Resource(R.string.security_vault_operations_not_changed)
            }) })
    }
}
