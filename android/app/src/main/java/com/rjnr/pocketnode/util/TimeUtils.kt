package com.rjnr.pocketnode.util

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// Built per call: the default locale changes when the user picks an app
// language, and month names must follow without a process restart.
private fun formatter(pattern: String) = DateTimeFormatter.ofPattern(pattern, Locale.getDefault())

/**
 * Formats a raw CKB block timestamp string into a human-readable date/time.
 *
 * CKB block timestamps are Unix milliseconds encoded as hex strings (e.g. "0x18c8d0a7a00").
 * Decimal millisecond strings are also accepted.
 *
 * Returns "—" for null, empty, zero, or unparseable input.
 * Returns HH:mm for today's transactions, MMM dd for this year, MMM dd, yyyy otherwise.
 */
fun formatBlockTimestamp(raw: String?): String {
    if (raw.isNullOrBlank() || raw == "0x0" || raw == "0") return "—"
    return try {
        val millis = if (raw.startsWith("0x") || raw.startsWith("0X")) {
            raw.removePrefix("0x").removePrefix("0X").toLong(16)
        } else {
            raw.toLong()
        }
        if (millis <= 0) return "—"
        val dt = LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault())
        val today = LocalDate.now(ZoneId.systemDefault())
        when {
            dt.toLocalDate() == today -> dt.format(formatter("HH:mm"))
            dt.year == today.year -> dt.format(formatter("MMM dd"))
            else -> dt.format(formatter("MMM dd, yyyy"))
        }
    } catch (e: Exception) {
        "—"
    }
}
