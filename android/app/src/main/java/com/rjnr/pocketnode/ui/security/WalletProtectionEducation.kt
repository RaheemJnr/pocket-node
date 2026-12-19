package com.rjnr.pocketnode.ui.security

import com.rjnr.pocketnode.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.rjnr.pocketnode.R
import androidx.compose.ui.unit.dp

/** Guidance is not a migration flag or proof of a verified backup. */
@Composable
fun WalletProtectionEducation(onOpenBackup: (() -> Unit)? = null) {
    var expanded by remember { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primary.copy(alpha = .08f)),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.wallet_protection_education_protect_your_wallet_before_changing), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.wallet_protection_education_finish_wallet_passphrase_setup_and), style = MaterialTheme.typography.bodySmall)
            Text(stringResource(R.string.wallet_protection_education_existing_wallets_are_checked_before), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) stringResource(R.string.wallet_protection_education_hide_protection_guide) else stringResource(R.string.wallet_protection_education_understand_your_pin_passphrase_and)) }
            if (expanded) {
                Text(stringResource(R.string.wallet_protection_education_app_pin_opens_the_dashboardnandroid), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.wallet_protection_education_keep_your_wallet_passphrase_safely), style = MaterialTheme.typography.bodySmall)
                Text(stringResource(R.string.wallet_protection_education_if_access_already_fails_keep), style = MaterialTheme.typography.bodySmall)
            }
            if (onOpenBackup != null) Button(onClick = onOpenBackup, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.wallet_protection_education_review_wallet_backup)) }
            else Text(stringResource(R.string.wallet_protection_education_next_open_each_wallets_settings), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun ProtectionNotice(title: String, message: String, error: Boolean = false) {
    Card(colors = CardDefaults.cardColors(containerColor = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant),
        shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(message, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** Which copy to show. Passphrase-protected wallets keep their key; only device unlock stops. */
enum class ScreenLockWarningKind(@androidx.annotation.StringRes val res: Int) {
    PHRASE(R.string.screen_lock_warning_phrase),
    PRIVATE_KEY(R.string.screen_lock_warning_key),
    EITHER(R.string.screen_lock_warning_either),
    /** Security settings: covers passphrase wallets and older device-only wallets. */
    SETTINGS(R.string.screen_lock_warning_settings),
}

/** Calm note: removing the screen lock turns off device unlock; only older device-only wallets lose their key. */
@Composable
fun ScreenLockWarning(kind: ScreenLockWarningKind, modifier: Modifier = Modifier) {
    Text(
        stringResource(kind.res),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier,
    )
}
