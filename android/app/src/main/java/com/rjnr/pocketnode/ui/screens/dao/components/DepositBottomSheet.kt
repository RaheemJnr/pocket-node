package com.rjnr.pocketnode.ui.screens.dao.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.gateway.models.DaoConstants
import com.rjnr.pocketnode.core.format.AmountInputError
import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.core.format.formatCkbBalanceNeverUp
import com.rjnr.pocketnode.core.format.formatCkbFixed
import com.rjnr.pocketnode.core.format.formatCkbForInput
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import com.rjnr.pocketnode.ui.util.AmountFieldEdit
import com.rjnr.pocketnode.ui.util.amountFieldShannons
import com.rjnr.pocketnode.ui.util.editAmountField
import com.rjnr.pocketnode.ui.util.rerenderAmountField
import com.rjnr.pocketnode.ui.util.resolve
import com.rjnr.pocketnode.ui.util.toUiMessage
import kotlin.math.roundToLong

/**
 * The deposit amount field: [text] exactly as typed, the shannons it last parsed to (so a
 * locale change can write the same value in the new symbols) and why the last edit was
 * refused. Pure, so the sheet's input rules are unit-tested without a UI.
 */
internal data class DepositAmountInput(
    val text: String = "",
    val lastShannons: Long? = null,
    val error: AmountInputError? = null,
) {
    /** An accepted edit replaces the text as typed; a refused one keeps it and records why. */
    fun edit(newText: String, locale: AmountLocale): DepositAmountInput =
        when (val edit = editAmountField(newText, locale)) {
            is AmountFieldEdit.Accepted -> DepositAmountInput(edit.text, edit.shannons, null)
            is AmountFieldEdit.Rejected -> copy(error = edit.error)
        }

    /** MAX: the exact value in the locale's separator and digits, never grouped. */
    fun max(maxShannons: Long, locale: AmountLocale): DepositAmountInput =
        edit(formatCkbForInput(maxShannons.coerceAtLeast(0L), locale), locale)

    /**
     * After a locale change: the same value in the new symbols, a value-less draft the new
     * locale refuses cleared, otherwise unchanged. A refused-edit message is dropped, since
     * it named the old separator.
     */
    fun relocalized(locale: AmountLocale): DepositAmountInput =
        when (val rerendered = rerenderAmountField(text, lastShannons, locale)) {
            null -> copy(error = null)
            "" -> DepositAmountInput()
            else -> DepositAmountInput(rerendered, lastShannons, null)
        }

    /** The shannons the deposit would lock, 0 while the field holds none. */
    fun shannons(locale: AmountLocale): Long = amountFieldShannons(text, locale) ?: 0L

    /**
     * Whether Deposit is enabled: a value from the minimum up to [maxDepositable], and no
     * refused-edit message showing (the user is still correcting the amount).
     */
    fun canDeposit(locale: AmountLocale, maxDepositable: Long): Boolean {
        if (error != null) return false
        val shannons = shannons(locale)
        return shannons >= DaoConstants.MIN_DEPOSIT_SHANNONS && shannons <= maxDepositable
    }

    companion object {
        /** Saves the draft, not the message: a refused-edit message does not outlive the sheet. */
        val Saver: Saver<DepositAmountInput, Any> = listSaver(
            save = { listOf(it.text, it.lastShannons) },
            restore = { saved -> DepositAmountInput(text = saved[0] as String, lastShannons = saved[1] as Long?) },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DepositBottomSheet(
    availableBalance: Long,
    isBalanceLive: Boolean = true,
    currentApc: Double,
    onDeposit: (Long) -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val amountLocale = LocalAmountLocale.current
    // #524: typed input survives the re-auth lock and rotation.
    var amountInput by rememberSaveable(stateSaver = DepositAmountInput.Saver) { mutableStateOf(DepositAmountInput()) }
    LaunchedEffect(amountLocale) { amountInput = amountInput.relocalized(amountLocale) }
    val amountText = amountInput.text
    var reserveEnabled by rememberSaveable { mutableStateOf(true) }
    var showRules by remember { mutableStateOf(false) }

    val amountShannons = amountInput.shannons(amountLocale)
    val maxDepositable = if (reserveEnabled) {
        (availableBalance - DaoConstants.RESERVE_SHANNONS).coerceAtLeast(0L)
    } else {
        availableBalance
    }
    val isValid = amountInput.canDeposit(amountLocale, maxDepositable)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = com.rjnr.pocketnode.ui.util.centredContentMaxWidth())
                .align(Alignment.CenterHorizontally)
                .padding(horizontal = 24.dp)
                .padding(bottom = 32.dp)
        ) {
            Text(
                text = stringResource(R.string.deposit_bottom_sheet_deposit_to_nervos_dao),
                style = MaterialTheme.typography.titleLarge
            )

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = if (isBalanceLive) stringResource(R.string.deposit_bottom_sheet_available_ckb, formatCkbBalanceNeverUp(maxDepositable, amountLocale)) else stringResource(R.string.send_balance_updating),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(16.dp))

            // Amount label
            Text(
                stringResource(R.string.send_review_amount),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.9f),
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            Spacer(modifier = Modifier.height(8.dp))

            // Amount input row (matches SendScreen pattern)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp)
                    .background(
                        MaterialTheme.colorScheme.surfaceVariant,
                        RoundedCornerShape(8.dp)
                    )
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                BasicTextField(
                    value = amountText,
                    onValueChange = { newValue -> amountInput = amountInput.edit(newValue, amountLocale) },
                    modifier = Modifier.weight(1f),
                    textStyle = TextStyle(
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    ),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    singleLine = true,
                    decorationBox = { innerTextField ->
                        if (amountText.isEmpty()) {
                            Text(
                                stringResource(R.string.deposit_bottom_sheet_min_102_ckb),
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                            )
                        }
                        innerTextField()
                    }
                )
                Surface(
                    color = MaterialTheme.colorScheme.primary.copy(alpha = 0.1f),
                    shape = CircleShape,
                    onClick = { amountInput = amountInput.max(maxDepositable, amountLocale) },
                    enabled = maxDepositable >= DaoConstants.MIN_DEPOSIT_SHANNONS,
                ) {
                    Text(
                        stringResource(R.string.deposit_bottom_sheet_max),
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        color = MaterialTheme.colorScheme.primary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    stringResource(R.string.deposit_bottom_sheet_ckb),
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                    fontSize = 14.sp
                )
            }

            // Helper + validation text
            Text(
                stringResource(R.string.deposit_bottom_sheet_min_102_ckb_max_8),
                modifier = Modifier.padding(top = 8.dp, start = 4.dp),
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.4f),
                fontSize = 12.sp
            )
            val inputError = amountInput.error
            if (inputError != null) {
                // The field kept the previous text; say why until the next accepted edit.
                Text(
                    inputError.toUiMessage(amountLocale).resolve(),
                    modifier = Modifier.padding(top = 4.dp, start = 4.dp),
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp
                )
            } else if (amountText.isNotEmpty() && amountShannons < DaoConstants.MIN_DEPOSIT_SHANNONS) {
                Text(
                    stringResource(R.string.deposit_bottom_sheet_minimum_deposit_is_102_ckb),
                    modifier = Modifier.padding(top = 4.dp, start = 4.dp),
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp
                )
            } else if (amountText.isNotEmpty() && amountShannons > maxDepositable) {
                Text(
                    stringResource(R.string.deposit_bottom_sheet_exceeds_available_balance),
                    modifier = Modifier.padding(top = 4.dp, start = 4.dp),
                    color = MaterialTheme.colorScheme.error,
                    fontSize = 12.sp
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            Row(
                verticalAlignment = Alignment.CenterVertically
            ) {
                Checkbox(
                    checked = reserveEnabled,
                    onCheckedChange = { reserveEnabled = it }
                )
                Text(
                    text = stringResource(R.string.deposit_bottom_sheet_reserve_62_ckb_for_future),
                    style = MaterialTheme.typography.bodyMedium
                )
            }

            // Reward estimates
            if (amountShannons >= DaoConstants.MIN_DEPOSIT_SHANNONS) {
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        // Approximate reward display only; deposit uses exact amountShannons.
                        val reward30d = estimatedDaoRewardShannons(amountShannons, currentApc, months = 1)
                        val reward360d = estimatedDaoRewardShannons(amountShannons, currentApc, months = 12)
                        Text(
                            text = stringResource(R.string.deposit_bottom_sheet_estimated_rewards),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = stringResource(R.string.deposit_bottom_sheet_reward_30_days, formatCkbFixed(reward30d, 4, amountLocale)),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            text = stringResource(R.string.deposit_bottom_sheet_reward_360_days, formatCkbFixed(reward360d, 4, amountLocale)),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Expandable rules
            TextButton(onClick = { showRules = !showRules }) {
                Text(if (showRules) stringResource(R.string.deposit_bottom_sheet_hide_nervos_dao_rules) else stringResource(R.string.deposit_bottom_sheet_nervos_dao_rules))
            }
            AnimatedVisibility(visible = showRules) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        val rules = listOf(
                            stringResource(R.string.deposit_bottom_sheet_minimum_deposit_102_ckb),
                            stringResource(R.string.deposit_bottom_sheet_lock_period_180_epochs_30),
                            stringResource(R.string.deposit_bottom_sheet_you_can_withdraw_anytime_but),
                            stringResource(R.string.deposit_bottom_sheet_unlock_becomes_available_after_the)
                        )
                        rules.forEach { rule ->
                            Text(
                                text = stringResource(R.string.common_bullet_item, rule),
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(vertical = 2.dp)
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(stringResource(R.string.dao_sheet_cancel))
                }
                Button(
                    onClick = { onDeposit(amountShannons) },
                    enabled = isValid,
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(stringResource(R.string.dao_sheet_deposit))
                }
            }
        }
    }
}

/**
 * The estimated reward on [amountShannons] after [months] at [apcPercent] a year, in whole
 * shannons. The APC is a floating-point estimate, so this is the one Double step; the result
 * is formatted from the integer like every other amount.
 */
internal fun estimatedDaoRewardShannons(amountShannons: Long, apcPercent: Double, months: Int): Long {
    val reward = amountShannons.toDouble() * apcPercent / 100 / 12 * months
    // roundToLong throws on NaN (an APC not loaded yet) and saturates an infinite APC to
    // Long.MAX_VALUE (about 92 billion CKB on screen); show zero for both.
    return if (reward.isNaN() || reward.isInfinite()) 0L else reward.roundToLong()
}
