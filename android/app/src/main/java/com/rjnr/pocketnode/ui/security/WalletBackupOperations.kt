package com.rjnr.pocketnode.ui.security

import com.rjnr.pocketnode.R
import androidx.fragment.app.FragmentActivity
import com.rjnr.pocketnode.data.vault.messageRes
import androidx.lifecycle.Lifecycle
import com.rjnr.pocketnode.ui.screens.auth.ReauthLockEvents
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import com.rjnr.pocketnode.data.wallet.WalletKeyReader
import com.rjnr.pocketnode.data.wallet.WalletRepository
import javax.inject.Inject

/** Public results only; authentication, native reveal and backup marking share one operation. */
class WalletBackupOperations @Inject constructor(
    private val reader: WalletKeyReader,
    private val wallets: WalletRepository,
    private val dialog: WalletSecretDialog,
) {
    sealed interface Outcome {
        data class Shown(val hasMnemonic: Boolean, val backedUp: Boolean) : Outcome
        data object Cancelled : Outcome
        data class Failed(val message: String) : Outcome
    }
    suspend fun show(activity: FragmentActivity, walletId: String, verify: Boolean): Outcome = com.rjnr.pocketnode.data.vault.VaultOperationSession.run(activity) owned@ {
        val original = wallets.getById(walletId) ?: return@owned Outcome.Failed(activity.getString(R.string.mnemonic_backup_wallet_unavailable))
        val lock = ReauthLockEvents.locks.value
        fun foreground() = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && ReauthLockEvents.locks.value == lock
        if (!foreground()) return@owned Outcome.Cancelled
        return@owned try {
            when (val material = reader.readKeyMaterial(activity, walletId, activity.getString(R.string.wallet_settings_view_recovery_material), activity.getString(R.string.wallet_backup_operations_authenticate_this_wallet))) {
                is WalletKeyReader.MaterialResult.Success -> {
                    if (verify && material.cleanupPending) {
                        // The backup witness needs a finished legacy cleanup, so verification cannot be recorded yet.
                        material.privateKey.fill(0)
                        return@owned Outcome.Failed(activity.getString(R.string.wallet_backup_operations_finish_backup_cleanup_first))
                    }
                    val hasMnemonic = !material.mnemonic.isNullOrBlank()
                    val secret = try {
                        if (hasMnemonic) material.mnemonic!!.toCharArray()
                        else material.privateKey.joinToString("") { "%02x".format(it) }.toCharArray()
                    } finally { material.privateKey.fill(0) }
                    try {
                        coroutineScope {
                            val operation = coroutineContext[Job]!!
                            val lockObserver = launch(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
                                ReauthLockEvents.locks.collect { if (it != lock) operation.cancel() }
                            }
                            try {
                                com.rjnr.pocketnode.data.vault.VaultOperationSession.run(activity) {
                                    if (!foreground() || wallets.getById(walletId) != original) return@run Outcome.Cancelled
                                    val verified = dialog.show(activity, secret, hasMnemonic, verify)
                                    if (!foreground() || wallets.getById(walletId) != original) return@run Outcome.Cancelled
                                    val backedUp = verify && hasMnemonic && verified
                                    if (backedUp && (material.backupWitness == null || !wallets.markVerifiedMnemonicBackup(material.backupWitness)))
                                        return@run Outcome.Failed(activity.getString(R.string.wallet_backup_operations_wallet_protection_changed_authenticate_and))
                                    Outcome.Shown(hasMnemonic, backedUp)
                                }
                            } finally { lockObserver.cancel() }
                        }
                    } finally { secret.fill('\u0000') }
                }
                WalletKeyReader.MaterialResult.Cancelled -> Outcome.Cancelled
                is WalletKeyReader.MaterialResult.NotAvailable -> Outcome.Failed(activity.getString(material.cause.messageRes()))
                else -> Outcome.Failed(activity.getString(R.string.wallet_backup_operations_could_not_authenticate_this_wallet))
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { Outcome.Failed(activity.getString(R.string.wallet_backup_operations_could_not_complete_wallet_backup)) }
    }
}
