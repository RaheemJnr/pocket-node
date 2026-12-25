package com.rjnr.pocketnode.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.format.formatCkbTrimmed
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import com.rjnr.pocketnode.data.history.RecoveryDaoRecord
import com.rjnr.pocketnode.data.history.RecoveryDirection
import com.rjnr.pocketnode.data.history.RecoveryRecords
import com.rjnr.pocketnode.data.history.RecoveryTransactionRecord
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private const val FIELD_SEPARATOR = " · "

/**
 * Older records saved before an update and not verified yet. Display only: no transaction click,
 * retry, send or DAO action.
 *
 * [onDontShowHere] is given on Home only. It hides the card there; Activity passes none, so the
 * list is always reachable.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HistoryRecoveryPanel(model: RecoveryRecords, onDontShowHere: (() -> Unit)? = null) {
    var expanded by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.older_records_title), style = MaterialTheme.typography.titleSmall)
            Text(stringResource(R.string.older_records_body), style = MaterialTheme.typography.bodySmall)
            // The two buttons wrap onto two lines when a language makes them too wide for one.
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { expanded = !expanded }) {
                    Text(stringResource(if (expanded) R.string.history_recovery_hide else R.string.history_recovery_show))
                }
                if (onDontShowHere != null) {
                    TextButton(onClick = onDontShowHere) {
                        Text(stringResource(R.string.older_records_dont_show_here))
                    }
                }
            }
            if (expanded) {
                Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (model.transactions.isNotEmpty()) {
                        Text(stringResource(R.string.older_records_transactions_heading), style = MaterialTheme.typography.titleSmall)
                        model.transactions.forEach { record ->
                            RecordRow(record.txHash, transactionDetails(record))
                        }
                    }
                    if (model.daoDeposits.isNotEmpty()) {
                        Text(stringResource(R.string.older_records_dao_heading), style = MaterialTheme.typography.titleSmall)
                        Text(stringResource(R.string.older_records_dao_note), style = MaterialTheme.typography.bodySmall)
                        model.daoDeposits.forEach { record ->
                            RecordRow(record.identity, daoDetails(record))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecordRow(identity: String, details: String) {
    Text(identity, style = MaterialTheme.typography.labelSmall)
    if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.bodySmall)
    HorizontalDivider()
}

/** What the old record held, in the user's language. A value it did not hold is left out. */
@Composable
private fun transactionDetails(record: RecoveryTransactionRecord): String {
    val amounts = LocalAmountLocale.current
    return listOfNotNull(
        record.direction?.let { stringResource(it.labelRes) },
        record.amountShannons?.let { stringResource(R.string.older_records_amount_ckb, formatCkbTrimmed(it, amounts)) },
        record.timestampMs?.let { mediumDate(it) },
        record.block?.let { stringResource(R.string.older_records_block, it.toString()) },
        record.feeShannons?.let { stringResource(R.string.older_records_fee_ckb, formatCkbTrimmed(it, amounts)) },
    ).joinToString(FIELD_SEPARATOR)
}

@Composable
private fun daoDetails(record: RecoveryDaoRecord): String {
    val amounts = LocalAmountLocale.current
    return listOfNotNull(
        record.capacityShannons?.let { stringResource(R.string.older_records_amount_ckb, formatCkbTrimmed(it, amounts)) },
        record.depositBlock?.let { stringResource(R.string.older_records_deposit_block, it.toString()) },
        record.withdrawBlock?.let { stringResource(R.string.older_records_withdraw_block, it.toString()) },
    ).joinToString(FIELD_SEPARATOR)
}

private val RecoveryDirection.labelRes: Int
    get() = when (this) {
        RecoveryDirection.RECEIVED -> R.string.older_records_received
        RecoveryDirection.SENT -> R.string.older_records_sent
        RecoveryDirection.DAO_DEPOSIT -> R.string.older_records_dao_deposit
        RecoveryDirection.DAO_WITHDRAW -> R.string.older_records_dao_withdraw
        RecoveryDirection.DAO_UNLOCK -> R.string.older_records_dao_unlock
    }

/** A day in the phone's language and time zone, for example "Jan 1, 2025". */
@Composable
private fun mediumDate(epochMs: Long): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(epochMs, locale) {
        DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
            .format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))
    }
}
