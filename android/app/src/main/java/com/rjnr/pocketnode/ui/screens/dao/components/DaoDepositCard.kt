package com.rjnr.pocketnode.ui.screens.dao.components

import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.rjnr.pocketnode.data.gateway.models.DaoConstants
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import androidx.compose.ui.res.stringResource
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.gateway.models.DaoDeposit
import com.rjnr.pocketnode.core.format.formatCkbBalanceNeverUp
import com.rjnr.pocketnode.core.format.formatCkbFixed
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val DaoGreen = Color(0xFF1ED882)

@Composable
fun DaoDepositCard(
    deposit: DaoDeposit,
    onWithdraw: () -> Unit,
    onUnlock: () -> Unit,
    modifier: Modifier = Modifier,
    // #529: false while this position already has a withdraw or unlock in
    // flight. The chain-visible status lags the broadcast by minutes, so the
    // button must close on what the app knows, not on what the scan shows.
    actionEnabled: Boolean = true,
    checkingWithdrawal: Boolean = false,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Full-precision amount
            Text(
                text = stringResource(R.string.common_ckb_amount, formatCkbFixed(deposit.capacity, 8, LocalAmountLocale.current)),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            // Compensation + APC row
            if (deposit.compensation > 0) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = stringResource(R.string.common_ckb_amount_gain, formatCkbBalanceNeverUp(deposit.compensation, LocalAmountLocale.current)),
                        style = MaterialTheme.typography.bodySmall,
                        color = DaoGreen
                    )
                    if (deposit.apc > 0.0) {
                        Spacer(modifier = Modifier.width(8.dp))
                        ApcLabel(
                            apc = deposit.apc,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Progress bar with triangle marker
            CompensationProgressBar(
                progress = deposit.compensationCycleProgress,
                phase = deposit.cyclePhase
            )

            Spacer(modifier = Modifier.height(6.dp))

            // Cycle countdown text
            val cycleText = if (checkingWithdrawal && deposit.status in setOf(DaoCellStatus.LOCKED, DaoCellStatus.UNLOCKABLE)) {
                stringResource(R.string.dao_checking_withdrawal_details)
            } else when (deposit.status) {
                DaoCellStatus.DEPOSITED -> {
                    val remainingProgress = 1f - deposit.compensationCycleProgress
                    val remainingDays = (remainingProgress * DaoConstants.WITHDRAW_EPOCHS * DaoConstants.HOURS_PER_EPOCH / 24).toInt()
                    if (remainingDays > 0) pluralStringResource(R.plurals.dao_deposit_card_next_cycle_days, remainingDays, remainingDays)
                    else stringResource(R.string.dao_deposit_card_compensation_cycle_ending_soon)
                }
                DaoCellStatus.LOCKED -> {
                    // Missing evidence cannot be presented as a zero-hour wait.
                    val hours = deposit.lockRemainingHours
                    if (deposit.unlockEpoch == null || hours == null) {
                        stringResource(if (deposit.withdrawBlockNumber != null) R.string.dao_withdrawal_details_unavailable
                            else R.string.dao_waiting_deposit_details)
                    } else if (hours == 0) {
                        stringResource(R.string.dao_unlock_less_than_hour)
                    } else {
                        val days = hours / 24
                        val h = hours % 24
                        val timeStr = when {
                            days > 0 && h > 0 -> stringResource(R.string.duration_days_hours, days, h)
                            days > 0 -> stringResource(R.string.duration_days, days)
                            else -> stringResource(R.string.duration_hours, h)
                        }
                        stringResource(R.string.dao_deposit_card_withdrawal_in_progress_unlock_in, timeStr)
                    }
                }
                DaoCellStatus.UNLOCKABLE -> stringResource(R.string.dao_deposit_card_ready_to_unlock)
                DaoCellStatus.DEPOSITING, DaoCellStatus.WITHDRAWING, DaoCellStatus.UNLOCKING ->
                    stringResource(R.string.dao_deposit_card_confirming)
                else -> ""
            }
            if (cycleText.isNotEmpty()) {
                Text(
                    text = cycleText,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Deposit date with clock icon. On its own row — the timestamp is
            // long ("Deposited 2026-05-23 18:49:27") and previously shared a
            // SpaceBetween row with the action button, which squeezed
            // "Withdraw" onto two lines on narrower screens (#304 follow-up).
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Outlined.Schedule,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.width(4.dp))
                Text(
                    text = formatStatusWithDate(deposit.status, deposit.depositTimestamp),
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // A cached row the light client has not re-read yet: its button
            // is disabled, so say why rather than leave it silently grey.
            if (deposit.awaitingIndex) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.dao_card_rereading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // An earlier withdraw or unlock for this position left the pool and
            // never confirmed, so the position was handed back. Its normal
            // action below is the retry.
            if (deposit.earlierTxNotConfirmed) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.dao_card_earlier_tx_not_confirmed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            // Action button (or progress) below the date — full width so the
            // label can never wrap and the tap target is generous.
            when (deposit.status) {
                DaoCellStatus.DEPOSITED -> {
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onWithdraw,
                        enabled = actionEnabled && !checkingWithdrawal,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DaoGreen,
                            contentColor = Color.Black
                        )
                    ) {
                        Text(stringResource(R.string.dao_card_withdraw), fontWeight = FontWeight.Medium)
                    }
                }
                DaoCellStatus.UNLOCKABLE -> {
                    Spacer(modifier = Modifier.height(12.dp))
                    Button(
                        onClick = onUnlock,
                        enabled = actionEnabled && !checkingWithdrawal,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = DaoGreen,
                            contentColor = Color.Black
                        )
                    ) {
                        Text(stringResource(R.string.dao_card_unlock), fontWeight = FontWeight.Medium)
                    }
                }
                DaoCellStatus.DEPOSITING, DaoCellStatus.WITHDRAWING, DaoCellStatus.UNLOCKING -> {
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.dp
                        )
                    }
                }
                else -> { /* no action button */ }
            }
        }
    }
}

@Composable
private fun formatStatusWithDate(status: DaoCellStatus, timestampMs: Long): String {
    val prefix = when (status) {
        DaoCellStatus.DEPOSITED, DaoCellStatus.DEPOSITING -> stringResource(R.string.dao_deposit_card_deposited)
        DaoCellStatus.LOCKED, DaoCellStatus.UNLOCKABLE -> stringResource(R.string.dao_deposit_card_locked)
        DaoCellStatus.WITHDRAWING, DaoCellStatus.UNLOCKING -> stringResource(R.string.dao_deposit_card_withdrawing)
        DaoCellStatus.COMPLETED -> stringResource(R.string.dao_deposit_card_completed)
    }
    if (timestampMs <= 0L) return prefix
    val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    return "$prefix ${sdf.format(Date(timestampMs))}"
}
