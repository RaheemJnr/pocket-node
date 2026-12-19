package com.rjnr.pocketnode.data.export

import com.rjnr.pocketnode.data.database.entity.TransactionEntity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Date text of the exported CSV: local time zone, locale independent digits. */
internal fun androidCsvDate(timestampMs: Long, timeZone: TimeZone = TimeZone.getDefault()): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { this.timeZone = timeZone }
        .format(Date(timestampMs))

internal fun TransactionEntity.toCsvRow() = TransactionCsvRow(
    timestampMs = timestamp,
    txHash = txHash,
    direction = direction,
    balanceChange = balanceChange,
    fee = fee,
    status = status,
    blockNumber = blockNumber,
    confirmations = confirmations,
    feeShannons = feeShannons,
)

internal fun List<TransactionEntity>.toCsv(): String =
    TransactionCsvExporter { androidCsvDate(it) }.exportToCsv(map { it.toCsvRow() })
