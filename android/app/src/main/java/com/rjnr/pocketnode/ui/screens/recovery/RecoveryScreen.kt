package com.rjnr.pocketnode.ui.screens.recovery

import com.rjnr.pocketnode.ui.util.resolve
import androidx.compose.ui.res.pluralStringResource
import com.rjnr.pocketnode.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.rjnr.pocketnode.data.vault.VaultReadPreference
import com.rjnr.pocketnode.ui.security.ProtectionNotice

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecoveryScreen(onRecoveryComplete: () -> Unit, onContinueReadOnly: () -> Unit,
    viewModel: RecoveryViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsState()
    val activity = LocalContext.current as FragmentActivity
    var explainRecovery by remember { mutableStateOf(false) }
    DisposableEffect(viewModel) { onDispose { viewModel.cancelOperation() } }
    LaunchedEffect(state.stage) { if (state.stage == RecoveryStage.SUCCESS) onRecoveryComplete() }
    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.recovery_recover_wallet_access)) }) }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!state.walletsLoaded) {
                if (state.error != null) ProtectionNotice(stringResource(R.string.recovery_recovery_check_unavailable), state.error!!.resolve(), error = true)
                else { LinearProgressIndicator(Modifier.fillMaxWidth()); Text(stringResource(R.string.recovery_checking_wallet_recovery)) }
                TextButton(onClick = onContinueReadOnly) { Text(stringResource(R.string.recovery_done)) }
            } else if (state.missingWallets.isEmpty() && state.stage == RecoveryStage.RESTORE_FAILED) {
                ProtectionNotice(stringResource(R.string.recovery_no_wallets_currently_need_recovery), stringResource(R.string.recovery_keep_your_external_recovery_backups))
                state.error?.let { ProtectionNotice(stringResource(R.string.recovery_recovery_did_not_complete), it.resolve(), error = true) }
                TextButton(onClick = onContinueReadOnly) { Text(stringResource(R.string.recovery_done)) }
            } else {
                Text(stringResource(R.string.recovery_lets_get_you_back_in), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.recovery_your_balances_and_sync_remain), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (state.restoredWalletCount > 0) Text(pluralStringResource(R.plurals.recovery_wallets_restored_and_verified, state.restoredWalletCount, state.restoredWalletCount))
                state.error?.let { ProtectionNotice(stringResource(R.string.recovery_recovery_did_not_complete), it.resolve(), error = true) }
                state.outcomes.forEach { (id, message) -> ProtectionNotice(state.missingWallets.firstOrNull { it.walletId == id }?.name ?: id, message.resolve()) }
                if (state.stage == RecoveryStage.RESTORING) {
                    Text(stringResource(R.string.recovery_restoring_wallet_access), style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(onClick = viewModel::cancelOperation) { Text(stringResource(R.string.common_cancel)) }
                } else state.missingWallets.forEach { wallet ->
                  key(wallet.walletId) {
                    var alternatives by remember { mutableStateOf(false) }
                    Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                      Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(com.rjnr.pocketnode.ui.util.walletDisplayName(wallet.name), style = MaterialTheme.typography.titleMedium)
                    Text(if (wallet.cleanupPending) stringResource(R.string.recovery_backup_cleanup_pending) else stringResource(R.string.recovery_recovery_required), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (wallet.cleanupPending) {
                        ProtectionNotice(stringResource(R.string.recovery_keep_your_old_backups), stringResource(R.string.recovery_every_retained_backup_must_authenticate))
                        if (wallet.hasBackup) Button(onClick = { viewModel.restoreBackup(activity, wallet.walletId) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.recovery_authenticate_old_backup_pin)) }
                        if (!wallet.hasBackup && wallet.hasLegacyArchive) Button(onClick = { viewModel.resumeCleanup(activity, wallet.walletId) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.recovery_resume_legacy_cleanup)) }
                    }
                    Button(onClick = { viewModel.unlock(activity, wallet.walletId, VaultReadPreference.PASSPHRASE) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.recovery_use_wallet_passphrase)) }
                    OutlinedButton(onClick = { viewModel.unlock(activity, wallet.walletId, VaultReadPreference.DEFAULT) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.recovery_use_device_authentication)) }
                    TextButton(onClick = { alternatives = !alternatives }) { Text(if (alternatives) stringResource(R.string.recovery_hide_other_recovery_methods) else stringResource(R.string.recovery_other_recovery_methods)) }
                    if (alternatives) {
                        if (wallet.hasBackup && !wallet.cleanupPending) OutlinedButton(onClick = { viewModel.restoreBackup(activity, wallet.walletId) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.recovery_authenticate_old_backup_pin)) }
                        OutlinedButton(onClick = { viewModel.recoverExternal(activity, wallet.walletId, false) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.recovery_use_recovery_phrase)) }
                        OutlinedButton(onClick = { viewModel.recoverExternal(activity, wallet.walletId, true) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.recovery_use_private_key_spending_only)) }
                        Text(stringResource(R.string.recovery_a_private_key_restores_spending), style = MaterialTheme.typography.bodySmall)
                    }
                      }
                    }
                  }
                }
                TextButton(onClick = onContinueReadOnly, enabled = state.stage != RecoveryStage.RESTORING) { Text(stringResource(R.string.recovery_keep_wallets_readonly_and_continue)) }
                TextButton(onClick = { explainRecovery = !explainRecovery }) { Text(if (explainRecovery) stringResource(R.string.recovery_hide_recovery_guide) else stringResource(R.string.recovery_why_keep_a_recovery_backup)) }
                if (explainRecovery) ProtectionNotice(stringResource(R.string.recovery_keep_the_app_and_its), stringResource(R.string.recovery_your_app_pin_opens_the))
            }
        }
    }
}
