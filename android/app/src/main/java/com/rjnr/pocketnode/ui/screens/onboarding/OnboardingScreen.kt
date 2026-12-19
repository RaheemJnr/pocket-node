package com.rjnr.pocketnode.ui.screens.onboarding

import com.rjnr.pocketnode.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.composables.icons.lucide.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.rjnr.pocketnode.ui.util.resolveString
import com.rjnr.pocketnode.ui.util.uaTestTag

@Composable
fun OnboardingScreen(
    onNavigateToHome: () -> Unit,
    onNavigateToBackup: () -> Unit,
    onNavigateToImport: () -> Unit,
    viewModel: OnboardingViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    // MainActivity extends FragmentActivity, so this cast is safe in production.
    // Required so OnboardingViewModel can drive the BiometricPrompt CryptoObject
    // flow for V2 keystore-bound writes (#289).
    val activity = androidx.compose.ui.platform.LocalContext.current
        as androidx.fragment.app.FragmentActivity

    // "Name your wallet" dialog state. Captured before the wallet is
    // actually created so the user-supplied name flows through into
    // WalletRepository.createWallet. The AddWallet flow has always
    // prompted for a name; this matches that surface so the two
    // wallet-creation entry points behave consistently (Telegram bug 3).
    var showNameDialog by remember { mutableStateOf(false) }
    val defaultWalletName = stringResource(R.string.onboarding_my_wallet)
    var pendingWalletName by remember { mutableStateOf(defaultWalletName) }

    // After wallet creation, navigate to backup screen (not Home)
    LaunchedEffect(uiState.isWalletCreated) {
        if (uiState.isWalletCreated) {
            onNavigateToBackup()
        }
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(uiState.error) {
        uiState.error?.let { error ->
            snackbarHostState.showSnackbar(error.resolveString(context))
            viewModel.clearError()
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = com.rjnr.pocketnode.ui.util.screenHorizontalPadding(), vertical = 24.dp)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            // Icon / Logo Placeholder
            Icon(
                imageVector = Lucide.Shield,
                contentDescription = null,
                modifier = Modifier.size(80.dp),
                tint = MaterialTheme.colorScheme.primary
            )

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                text = stringResource(R.string.onboarding_welcome_to_pocket_node),
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(8.dp))

            Text(
                text = stringResource(R.string.onboarding_secure_private_and_localized_ckb),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(48.dp))

            if (uiState.wasCorrupted) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer
                    ),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        stringResource(R.string.onboarding_your_previous_wallet_data_was),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(16.dp)
                    )
                }
                Spacer(modifier = Modifier.height(16.dp))
            }

            // Options
            OnboardingOption(
                title = stringResource(R.string.onboarding_create_new_wallet),
                description = stringResource(R.string.onboarding_generate_a_new_wallet_with),
                icon = Lucide.Plus,
                onClick = { showNameDialog = true },
                isLoading = uiState.isLoading,
                modifier = Modifier.uaTestTag("onboarding-create-new")
            )

            Spacer(modifier = Modifier.height(16.dp))

            OnboardingOption(
                title = stringResource(R.string.onboarding_recover_from_seed_phrase),
                description = stringResource(R.string.onboarding_import_wallet_using_your_12word),
                icon = Lucide.KeyRound,
                onClick = onNavigateToImport,
                isLoading = uiState.isLoading,
                modifier = Modifier.uaTestTag("onboarding-recover")
            )

            Spacer(modifier = Modifier.height(32.dp))

            // Footer
            Text(
                text = stringResource(R.string.onboarding_your_keys_your_crypto_data),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.outline,
                textAlign = TextAlign.Center
            )
        }
    }

    if (showNameDialog) {
        AlertDialog(
            onDismissRequest = { showNameDialog = false },
            title = { Text(stringResource(R.string.onboarding_name_your_wallet)) },
            text = {
                Column {
                    Text(
                        text = stringResource(R.string.onboarding_give_this_wallet_a_label),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = pendingWalletName,
                        onValueChange = { pendingWalletName = it },
                        singleLine = true,
                        label = { Text(stringResource(R.string.wallet_settings_wallet_name)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showNameDialog = false
                    viewModel.createNewWallet(activity, pendingWalletName)
                }) {
                    Text(stringResource(R.string.wallet_settings_create))
                }
            },
            dismissButton = {
                TextButton(onClick = { showNameDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }


}

@Composable
private fun OnboardingOption(
    title: String,
    description: String,
    icon: ImageVector,
    onClick: () -> Unit,
    isLoading: Boolean,
    modifier: Modifier = Modifier
) {
    Card(
        onClick = onClick,
        enabled = !isLoading,
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        ),
        shape = OutlinedCardTokens.ContainerShape
    ) {
        Row(
            modifier = Modifier
                .padding(20.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.primaryContainer,
                modifier = Modifier.size(48.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer
                    )
                }
            }

            Spacer(modifier = Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1.0f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

// Dummy object to satisfy M3 shape tokens if they aren't directly available in this compose version
private object OutlinedCardTokens {
    val ContainerShape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp)
}
