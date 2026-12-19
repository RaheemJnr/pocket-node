package com.rjnr.pocketnode.ui.screens.settings

import com.rjnr.pocketnode.ui.util.resolve
import androidx.annotation.StringRes
import com.rjnr.pocketnode.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.rjnr.pocketnode.data.vault.VaultDevicePromptMode
import com.rjnr.pocketnode.data.vault.VaultReadPreference
import com.rjnr.pocketnode.ui.security.ProtectionNotice
import com.rjnr.pocketnode.ui.security.WalletProtectionEducation

internal enum class ProtectionSection(@StringRes val titleRes: Int) {
    OVERVIEW(R.string.security_settings_title), APP_LOCK(R.string.wallet_protection_settings_app_lock), RECOVERY(R.string.wallet_protection_settings_recovery_backup), GUIDE(R.string.wallet_protection_settings_how_protection_works)
}
private enum class ProtectionSheet { PASSPHRASE, RESET, UNLOCK, BACKUPS, DEVICES }

/** Public choices only. Secret entry stays in the existing native secure prompts. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WalletProtectionSettings(
    state: SecuritySettingsUiState,
    selectPreference: (VaultReadPreference) -> Unit,
    change: () -> Unit,
    reset: (VaultDevicePromptMode?) -> Unit,
    enroll: (String, VaultDevicePromptMode?) -> Unit,
    cancel: () -> Unit,
    section: ProtectionSection = ProtectionSection.OVERVIEW,
    navigate: (ProtectionSection) -> Unit = {},
    backup: (String) -> Unit = {},
    recover: () -> Unit = {},
) {
    var sheet by remember { mutableStateOf<ProtectionSheet?>(null) }
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    // Run after composition has removed the informational sheet's window.
    LaunchedEffect(pendingAction) { pendingAction?.let { action -> pendingAction = null; action() } }
    fun perform(action: () -> Unit) { sheet = null; pendingAction = action }
    val enabled = !state.vaultBusy && pendingAction == null
    val preferenceLabel = when (state.unlockPreference) {
        VaultReadPreference.DEFAULT -> stringResource(R.string.wallet_protection_settings_biometrics_when_available)
        VaultReadPreference.BIOMETRIC_ONLY -> stringResource(R.string.wallet_protection_settings_biometrics_only)
        VaultReadPreference.PASSPHRASE -> stringResource(R.string.wallet_protection_settings_wallet_passphrase)
        VaultReadPreference.CREDENTIAL_ONLY -> stringResource(R.string.wallet_protection_settings_android_screen_lock)
    }
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        when (section) {
            ProtectionSection.OVERVIEW -> {
                Card(shape = RoundedCornerShape(16.dp)) {
                    ProtectionAction(stringResource(R.string.wallet_protection_settings_wallet_passphrase), stringResource(R.string.wallet_protection_settings_manage_your_independent_protection), enabled) { sheet = ProtectionSheet.PASSPHRASE }
                    HorizontalDivider()
                    ProtectionAction(stringResource(R.string.wallet_protection_settings_unlock_wallet_with), preferenceLabel, enabled) { sheet = ProtectionSheet.UNLOCK }
                    HorizontalDivider()
                    ProtectionAction(stringResource(R.string.wallet_protection_settings_app_lock), if (state.hasPin) stringResource(R.string.wallet_protection_settings_pin_enabled) else stringResource(R.string.wallet_protection_settings_no_pin_set), enabled) { navigate(ProtectionSection.APP_LOCK) }
                    HorizontalDivider()
                    ProtectionAction(stringResource(R.string.wallet_protection_settings_recovery_backup), stringResource(R.string.wallet_protection_settings_backup_and_recovery_options), enabled) { navigate(ProtectionSection.RECOVERY) }
                }
                ProtectionNotice(stringResource(R.string.wallet_protection_settings_keep_a_recovery_backup), stringResource(R.string.wallet_settings_your_wallet_passphrase_protects_this))
                com.rjnr.pocketnode.ui.security.ScreenLockWarning(com.rjnr.pocketnode.ui.security.ScreenLockWarningKind.SETTINGS)
                TextButton(onClick = { sheet = ProtectionSheet.BACKUPS }, enabled = enabled) { Text(stringResource(R.string.wallet_protection_settings_review_backups)) }
                TextButton(onClick = { navigate(ProtectionSection.GUIDE) }, enabled = enabled) { Text(stringResource(R.string.wallet_protection_settings_how_protection_works)) }
            }
            ProtectionSection.RECOVERY -> {
                Text(stringResource(R.string.wallet_protection_settings_keep_a_way_back_into), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Card(shape = RoundedCornerShape(16.dp)) {
                    ProtectionAction(stringResource(R.string.wallet_protection_settings_review_wallet_backups), stringResource(R.string.wallet_protection_settings_check_your_external_recovery_backup), enabled) { sheet = ProtectionSheet.BACKUPS }
                    HorizontalDivider()
                    ProtectionAction(stringResource(R.string.wallet_protection_settings_recover_access), stringResource(R.string.wallet_protection_settings_explore_available_recovery_methods), enabled, recover)
                    HorizontalDivider()
                    ProtectionAction(stringResource(R.string.wallet_protection_settings_device_access), stringResource(R.string.wallet_protection_settings_manage_optional_unlock_for_each), enabled) { sheet = ProtectionSheet.DEVICES }
                }
                ProtectionNotice(stringResource(R.string.wallet_protection_settings_before_changing_device_security), stringResource(R.string.wallet_protection_settings_finish_passphrase_setup_and_verify))
                TextButton(onClick = { navigate(ProtectionSection.GUIDE) }, enabled = enabled) { Text(stringResource(R.string.wallet_protection_settings_how_protection_works)) }
            }
            ProtectionSection.GUIDE -> WalletProtectionEducation()
            ProtectionSection.APP_LOCK -> Unit
        }
        state.vaultMessage?.let { ProtectionNotice(stringResource(R.string.security_settings_title), it.resolve()) }
        // Preserve per-wallet outcomes even when the device-access sheet is closed.
        state.vaultWallets.filter { it.message != null }.forEach { ProtectionNotice(com.rjnr.pocketnode.ui.util.walletDisplayName(it.name), it.message!!.resolve()) }
        if (state.vaultBusy) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            TextButton(onClick = cancel) { Text(stringResource(R.string.common_cancel)) }
        }
    }
    sheet?.let { current ->
        ModalBottomSheet(onDismissRequest = { sheet = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when (current) {
                    ProtectionSheet.PASSPHRASE -> {
                        Text(stringResource(R.string.wallet_protection_settings_wallet_passphrase), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.wallet_protection_settings_manage_the_passphrase_that_protects))
                        Button(onClick = { perform(change) }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.wallet_protection_settings_change_passphrase)) }
                        TextButton(onClick = { sheet = ProtectionSheet.RESET }, enabled = enabled) { Text(stringResource(R.string.wallet_protection_settings_forgot_passphrase)) }
                    }
                    ProtectionSheet.RESET -> {
                        Text(stringResource(R.string.wallet_protection_settings_reset_your_passphrase), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.wallet_protection_settings_first_verify_access_using_this))
                        ProtectionNotice(stringResource(R.string.wallet_protection_settings_some_wallets_may_need_separate), stringResource(R.string.wallet_protection_settings_only_wallets_you_can_authenticate))
                        Button(onClick = { perform { reset(null) } }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.wallet_protection_settings_verify_with_device_authentication)) }
                        OutlinedButton(onClick = { perform { reset(VaultDevicePromptMode.CREDENTIAL_ONLY) } }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.wallet_protection_settings_use_android_screen_lock)) }
                    }
                    ProtectionSheet.UNLOCK -> {
                        Text(stringResource(R.string.wallet_protection_settings_unlock_wallet_with), style = MaterialTheme.typography.headlineSmall)
                        Text(stringResource(R.string.wallet_protection_settings_choose_your_everyday_method_your))
                        Column(Modifier.selectableGroup()) {
                            listOf(VaultReadPreference.DEFAULT to stringResource(R.string.wallet_protection_settings_biometrics_when_available), VaultReadPreference.BIOMETRIC_ONLY to stringResource(R.string.wallet_protection_settings_biometrics_only), VaultReadPreference.PASSPHRASE to stringResource(R.string.wallet_protection_settings_wallet_passphrase), VaultReadPreference.CREDENTIAL_ONLY to stringResource(R.string.wallet_protection_settings_android_screen_lock)).forEach { (preference, label) ->
                                Row(Modifier.fillMaxWidth().selectable(state.unlockPreference == preference, enabled = enabled, role = Role.RadioButton, onClick = { selectPreference(preference) }).padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(label, Modifier.weight(1f))
                                    RadioButton(selected = state.unlockPreference == preference, onClick = null, enabled = enabled)
                                }
                            }
                        }
                    }
                    ProtectionSheet.BACKUPS, ProtectionSheet.DEVICES -> {
                        Text(if (current == ProtectionSheet.BACKUPS) stringResource(R.string.wallet_protection_settings_review_backups) else stringResource(R.string.wallet_protection_settings_device_access), style = MaterialTheme.typography.headlineSmall)
                        Text(if (current == ProtectionSheet.BACKUPS) stringResource(R.string.wallet_protection_settings_choose_a_wallet_to_review) else stringResource(R.string.wallet_protection_settings_enable_optional_device_authentication_for))
                        if (state.vaultWallets.isEmpty()) Text(stringResource(R.string.wallet_protection_settings_no_wallets_available_return_to))
                        state.vaultWallets.forEach { wallet ->
                            if (current == ProtectionSheet.BACKUPS) ProtectionAction(com.rjnr.pocketnode.ui.util.walletDisplayName(wallet.name), stringResource(R.string.wallet_protection_settings_review_recovery_backup), enabled) { perform { backup(wallet.walletId) } }
                            else {
                                Text(com.rjnr.pocketnode.ui.util.walletDisplayName(wallet.name), style = MaterialTheme.typography.titleMedium)
                                wallet.message?.let { Text(it.resolve()) }
                                OutlinedButton(onClick = { perform { enroll(wallet.walletId, null) } }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.wallet_protection_settings_enrol_device_authentication)) }
                                OutlinedButton(onClick = { perform { enroll(wallet.walletId, VaultDevicePromptMode.CREDENTIAL_ONLY) } }, enabled = enabled, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.wallet_protection_settings_enrol_android_screen_lock)) }
                                HorizontalDivider()
                            }
                        }
                    }
                }
                TextButton(onClick = { sheet = null }) { Text(stringResource(R.string.wallet_protection_settings_done)) }
            }
        }
    }
}

@Composable
private fun ProtectionAction(title: String, detail: String, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurface.copy(alpha = .38f))
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text("›", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 12.dp))
    }
}
