package com.rjnr.pocketnode.ui.screens.security

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.auth.SecurityCheck
import com.rjnr.pocketnode.data.auth.SecurityChecklist

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SecurityChecklistScreen(
    hasPinOrBiometrics: Boolean,
    hasMnemonicBackup: Boolean,
    isMnemonicWallet: Boolean,
    onSetupPin: () -> Unit,
    onBackupMnemonic: () -> Unit,
    onBack: () -> Unit
) {
    // Shared rules: raw-key wallets only list the PIN (no mnemonic to back up).
    val checklist = SecurityChecklist(
        pinPresent = hasPinOrBiometrics,
        isMnemonicWallet = isMnemonicWallet,
        mnemonicBackedUp = hasMnemonicBackup,
    )
    val totalItems = checklist.totalCount
    val completedCount = checklist.completedCount

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.security_checklist_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back_cd),
                        )
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(
                    horizontal = com.rjnr.pocketnode.ui.util.responsiveDp(16.dp, 24.dp, 32.dp),
                    vertical = 24.dp
                ),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(
                text = pluralStringResource(R.plurals.security_checklist_of_complete, totalItems, completedCount, totalItems),
                style = MaterialTheme.typography.titleMedium,
                color = if (completedCount == totalItems) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant
            )

            LinearProgressIndicator(
                progress = { completedCount.toFloat() / totalItems },
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(modifier = Modifier.height(8.dp))

            checklist.items.forEach { item ->
                when (item.check) {
                    SecurityCheck.APP_PIN -> SecurityChecklistItem(
                        title = stringResource(R.string.security_checklist_pin_or_biometrics),
                        description = stringResource(R.string.security_checklist_protects_your_wallet_and_enables),
                        isComplete = item.complete,
                        onAction = onSetupPin,
                        actionLabel = if (item.complete) stringResource(R.string.security_checklist_done) else stringResource(R.string.security_checklist_set_up)
                    )
                    SecurityCheck.RECOVERY_PHRASE -> SecurityChecklistItem(
                        title = stringResource(R.string.security_checklist_recovery_phrase),
                        description = stringResource(R.string.security_checklist_write_down_your_12_words),
                        isComplete = item.complete,
                        onAction = onBackupMnemonic,
                        actionLabel = if (item.complete) stringResource(R.string.security_checklist_done) else stringResource(R.string.security_checklist_back_up)
                    )
                }
            }
        }
    }
}

@Composable
private fun SecurityChecklistItem(
    title: String,
    description: String,
    isComplete: Boolean,
    onAction: () -> Unit,
    actionLabel: String
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = if (isComplete) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                contentDescription = null,
                tint = if (isComplete) MaterialTheme.colorScheme.primary
                       else MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!isComplete) {
                FilledTonalButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
        }
    }
}
