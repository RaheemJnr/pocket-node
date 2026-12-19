package com.rjnr.pocketnode.ui.screens.onboarding

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.ui.util.UiMessage
import com.rjnr.pocketnode.ui.util.resolve
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.fragment.app.FragmentActivity
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rjnr.pocketnode.data.wallet.WalletRepository
import com.rjnr.pocketnode.ui.security.WalletBackupOperations
import com.rjnr.pocketnode.ui.security.ProtectionNotice
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** Only public progress crosses the native backup boundary. */
data class MnemonicBackupUiState(
    val isLoading: Boolean = false,
    val currentStep: Int = 1,
    val hasMnemonic: Boolean? = null,
    val error: UiMessage? = null,
)

@HiltViewModel
class MnemonicBackupViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val walletRepository: WalletRepository,
    private val operations: WalletBackupOperations,
) : ViewModel() {
    private val walletIdArg = savedStateHandle.get<String>("walletId")?.takeIf { it.isNotBlank() }
    private val _uiState = MutableStateFlow(MnemonicBackupUiState())
    val uiState = _uiState.asStateFlow()
    private var operation: Job? = null

    fun backup(activity: FragmentActivity) {
        if (operation?.isActive == true) return
        operation = viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            try {
                val id = walletIdArg ?: walletRepository.getActive()?.walletId
                if (id == null) {
                    _uiState.update { it.copy(error = UiMessage.Resource(R.string.mnemonic_backup_wallet_unavailable)) }
                    return@launch
                }
                when (val result = operations.show(activity, id, verify = true)) {
                    is WalletBackupOperations.Outcome.Shown -> _uiState.update {
                        it.copy(hasMnemonic = result.hasMnemonic, currentStep = if (result.backedUp) 3 else 1)
                    }
                    is WalletBackupOperations.Outcome.Failed -> _uiState.update { it.copy(error = UiMessage.Raw(result.message)) }
                    WalletBackupOperations.Outcome.Cancelled -> Unit
                }
            } catch (e: CancellationException) { throw e }
            finally { _uiState.update { it.copy(isLoading = false) } }
        }
    }
    fun cancel() { operation?.cancel() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MnemonicBackupScreen(
    onNavigateToHome: () -> Unit,
    onNavigateBack: () -> Unit,
    onNavigateToPinVerify: () -> Unit = {},
    pinVerifiedFlow: SavedStateHandle? = null,
    simplified: Boolean = false,
    viewModel: MnemonicBackupViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val activity = LocalContext.current as FragmentActivity
    DisposableEffect(viewModel) { onDispose { viewModel.cancel() } }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (state.currentStep == 3) stringResource(R.string.mnemonic_backup_backup_complete) else stringResource(R.string.mnemonic_backup_back_up_your_wallet)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back_cd))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)
                .verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            if (state.currentStep == 3) {
                Text(stringResource(R.string.mnemonic_backup_keep_your_backup_safe), style = MaterialTheme.typography.headlineSmall)
                Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        when (state.hasMnemonic) {
                            true -> stringResource(R.string.mnemonic_backup_your_recovery_phrase_backup_was)
                            false -> stringResource(R.string.mnemonic_backup_keep_your_private_key_safe)
                            null -> stringResource(R.string.mnemonic_backup_keep_your_recovery_material_private)
                        },
                        modifier = Modifier.padding(20.dp),
                    )
                }
                Button(onClick = onNavigateToHome, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.recovery_phrase_pin_continue)) }
            } else {
                Text(stringResource(R.string.mnemonic_backup_keep_a_way_back_in), style = MaterialTheme.typography.headlineSmall)
                Text(stringResource(R.string.mnemonic_backup_create_an_external_backup_in), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        BackupStep(stringResource(R.string.mnemonic_backup_1_authenticate), stringResource(R.string.mnemonic_backup_authenticate_to_view_your_recovery))
                        HorizontalDivider()
                        BackupStep(stringResource(R.string.mnemonic_backup_2_record_your_recovery_material), if (state.hasMnemonic == false)
                            stringResource(R.string.mnemonic_backup_save_your_private_key_somewhere)
                        else stringResource(R.string.mnemonic_backup_write_down_your_phrase_or))
                        HorizontalDivider()
                        BackupStep(stringResource(R.string.mnemonic_backup_3_check_your_backup), when (state.hasMnemonic) {
                            true -> stringResource(R.string.mnemonic_backup_confirm_three_randomly_selected_words)
                            false -> stringResource(R.string.mnemonic_backup_keep_a_readable_copy_of)
                            null -> stringResource(R.string.mnemonic_backup_for_a_recovery_phrase_confirm)
                        })
                    }
                }
                com.rjnr.pocketnode.ui.security.ScreenLockWarning(when (state.hasMnemonic) {
                    true -> com.rjnr.pocketnode.ui.security.ScreenLockWarningKind.PHRASE
                    false -> com.rjnr.pocketnode.ui.security.ScreenLockWarningKind.PRIVATE_KEY
                    null -> com.rjnr.pocketnode.ui.security.ScreenLockWarningKind.EITHER
                })
                ProtectionNotice(stringResource(R.string.mnemonic_backup_keep_it_private), stringResource(R.string.mnemonic_backup_anyone_with_your_recovery_phrase))
                state.error?.let { ProtectionNotice(stringResource(R.string.mnemonic_backup_backup_did_not_complete), it.resolve(), error = true) }
                if (state.isLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                Button(
                    onClick = { viewModel.backup(activity) },
                    enabled = !state.isLoading,
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(if (state.isLoading) stringResource(R.string.mnemonic_backup_working) else stringResource(R.string.mnemonic_backup_authenticate_and_back_up)) }
                if (state.isLoading) TextButton(onClick = viewModel::cancel, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.common_cancel)) }
            }
        }
    }
}

@Composable
private fun BackupStep(title: String, detail: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
