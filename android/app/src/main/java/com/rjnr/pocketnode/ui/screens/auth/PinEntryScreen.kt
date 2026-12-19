package com.rjnr.pocketnode.ui.screens.auth

import com.rjnr.pocketnode.ui.util.resolve
import androidx.compose.ui.res.pluralStringResource
import com.rjnr.pocketnode.R
import androidx.compose.ui.res.stringResource
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import com.composables.icons.lucide.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.rjnr.pocketnode.data.auth.PinManager
import com.rjnr.pocketnode.ui.util.uaTestTag

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PinEntryScreen(
    mode: PinMode,
    setupPin: String? = null,
    onPinComplete: (enteredPin: String) -> Unit = {},
    onForgotPin: () -> Unit = {},
    onNavigateBack: () -> Unit = {},
    viewModel: PinViewModel = hiltViewModel()
) {
    val uiState by viewModel.uiState.collectAsState()
    val shakeOffset = remember { Animatable(0f) }
    // #304: tactile feedback on every keypad press + on PIN mismatch.
    // performHapticFeedback respects the system "Touch feedback" setting,
    // so no app-level toggle is needed.
    val haptic = LocalHapticFeedback.current

    LaunchedEffect(mode, setupPin) {
        viewModel.setMode(mode)
        if (mode == PinMode.CONFIRM && setupPin != null) {
            viewModel.setSetupPin(setupPin)
        }
    }

    LaunchedEffect(uiState.pinComplete) {
        if (uiState.pinComplete) {
            val pin = viewModel.getEnteredPin()
            viewModel.consumePinComplete()
            onPinComplete(pin)
        }
    }

    LaunchedEffect(uiState.isError) {
        if (uiState.isError) {
            haptic.performHapticFeedback(HapticFeedbackType.Reject)
            for (offset in listOf(10f, -10f, 8f, -8f, 4f, -4f, 0f)) {
                shakeOffset.animateTo(offset, animationSpec = tween(50))
            }
        }
    }

    val showBackArrow = mode == PinMode.SETUP || mode == PinMode.CONFIRM

    // Recovery escape hatch when the user runs out of PIN attempts. Points
    // straight at "reset and restore from seed" so a locked-out user is never
    // stuck on the keypad with no way forward (#373).
    if (uiState.showRecoveryDialog) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissRecoveryDialog() },
            title = {
                Text(
                    if (uiState.isPermanentlyLocked) stringResource(R.string.pin_entry_wallet_locked)
                    else stringResource(R.string.pin_entry_out_of_pin_attempts)
                )
            },
            text = {
                Text(
                    if (uiState.isPermanentlyLocked) {
                        stringResource(R.string.pin_entry_too_many_incorrect_pin_attempts)
                    } else {
                        stringResource(R.string.pin_entry_youve_used_all_your_pin)
                    }
                )
            },
            confirmButton = {
                Button(onClick = {
                    viewModel.dismissRecoveryDialog()
                    onForgotPin()
                }) {
                    Text(stringResource(R.string.pin_entry_reset_restore))
                }
            },
            dismissButton = {
                if (!uiState.isPermanentlyLocked) {
                    TextButton(onClick = { viewModel.dismissRecoveryDialog() }) {
                        Text(stringResource(R.string.pin_entry_wait_and_try_again))
                    }
                }
            }
        )
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        topBar = {
            TopAppBar(
                title = {},
                navigationIcon = {
                    if (showBackArrow) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(Lucide.ArrowLeft, stringResource(R.string.common_back_cd))
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(32.dp))

            Text(
                text = uiState.title.resolve(),
                style = MaterialTheme.typography.headlineMedium
            )

            uiState.subtitle?.let { subtitle ->
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = subtitle.resolve(),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(32.dp))

            // Dot indicators
            Row(
                modifier = Modifier.offset { IntOffset(shakeOffset.value.toInt(), 0) },
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                repeat(PinManager.PIN_LENGTH) { index ->
                    val filled = index < uiState.enteredDigits.length
                    Box(
                        modifier = Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(
                                if (filled) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant
                            )
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            // Error / lockout / verifying messages
            when {
                uiState.isVerifying -> {
                    Row(
                        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        androidx.compose.material3.CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.pin_entry_verifying),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
                uiState.isPermanentlyLocked -> {
                    Text(
                        text = stringResource(R.string.pin_entry_too_many_attempts_reset_and),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                uiState.isLockedOut -> {
                    Text(
                        text = stringResource(R.string.pin_entry_too_many_attempts_try_again, uiState.lockoutRemainingSeconds),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                uiState.errorMessage != null -> {
                    Text(
                        text = uiState.errorMessage?.resolve().orEmpty(),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                mode == PinMode.VERIFY && uiState.remainingAttempts == 0 -> {
                    Text(
                        text = stringResource(R.string.pin_entry_no_attempts_left_right_now),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                mode == PinMode.VERIFY && uiState.remainingAttempts < PinManager.MAX_ATTEMPTS -> {
                    Text(
                        text = pluralStringResource(R.plurals.pin_entry_attempts_remaining, uiState.remainingAttempts, uiState.remainingAttempts),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Number pad — disabled during lockout AND while the KDF is computing.
            val buttonsEnabled = !uiState.isLockedOut && !uiState.isVerifying
            val digits = listOf(
                listOf("1", "2", "3"),
                listOf("4", "5", "6"),
                listOf("7", "8", "9"),
                listOf("", "0", "del")
            )
            digits.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    row.forEach { key ->
                        when (key) {
                            "" -> Spacer(modifier = Modifier.size(72.dp))
                            "del" -> {
                                IconButton(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                        viewModel.onDeleteDigit()
                                    },
                                    modifier = Modifier.size(72.dp),
                                    enabled = buttonsEnabled && uiState.enteredDigits.isNotEmpty()
                                ) {
                                    Icon(
                                        Lucide.Delete,
                                        contentDescription = stringResource(R.string.wallet_settings_delete)
                                    )
                                }
                            }
                            else -> {
                                FilledTonalButton(
                                    onClick = {
                                        haptic.performHapticFeedback(HapticFeedbackType.KeyboardTap)
                                        viewModel.onDigitEntered(key[0])
                                    },
                                    modifier = Modifier.size(72.dp).uaTestTag("pin-keypad-$key"),
                                    shape = CircleShape,
                                    enabled = buttonsEnabled
                                ) {
                                    Text(
                                        text = key,
                                        style = MaterialTheme.typography.headlineSmall
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            // Forgot PIN / recovery. Becomes a prominent button once attempts
            // run low so the escape hatch is obvious under stress (#373);
            // stays a subtle text link otherwise.
            if (mode == PinMode.VERIFY) {
                val recoveryProminent = uiState.isPermanentlyLocked ||
                    uiState.remainingAttempts <= 2
                if (recoveryProminent) {
                    Button(
                        onClick = onForgotPin,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.pin_entry_forgot_pin_reset_restore_from))
                    }
                } else {
                    TextButton(onClick = onForgotPin) {
                        Text(stringResource(R.string.pin_entry_forgot_pin))
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
