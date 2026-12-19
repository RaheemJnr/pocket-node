package com.rjnr.pocketnode.ui.amount

import com.rjnr.pocketnode.core.format.AmountInputError
import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.core.format.AmountParse
import com.rjnr.pocketnode.core.format.formatCkbAmount
import com.rjnr.pocketnode.core.format.formatCkbBalance
import com.rjnr.pocketnode.core.format.formatCkbFixed
import com.rjnr.pocketnode.core.format.formatCkbTrimmed
import com.rjnr.pocketnode.core.format.formatFiatCents
import com.rjnr.pocketnode.core.format.parseCkbAmount
import com.rjnr.pocketnode.core.locale.toAmountLocale
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import com.rjnr.pocketnode.ui.screens.dao.components.formatApcPercent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * No amount the Android app shows can be read as a different amount in another
 * locale. Each converted surface's text, written under one locale's symbols, is
 * parsed under every other locale: the result is either refused or the very
 * value the text shows in its own locale. A screenshot or a copied figure from
 * a phone in one region can therefore never be typed as another value on a
 * phone in another.
 *
 * Every surface below is the exact call the composable or ViewModel makes. The
 * locales come from the JDK number symbols through the app's own builder.
 */
class AmountDisplayNeverMisreadTest {

    private val tags = listOf(
        "en-US", "es-ES", "ru-RU", "de-CH", "ar-EG", "fr-FR", "de-DE", "it-IT",
        "pt-BR", "en-IN", "hi-IN", "fa-IR", "nl-NL", "pl-PL", "zh-CN", "ja-JP",
    )

    private val locales: List<Pair<String, AmountLocale>> = tags.map { it to Locale.forLanguageTag(it).toAmountLocale() }

    /** 0 to a million CKB, whole and fractional, plus the 2^53 neighbourhood. */
    private val values = listOf(
        0L, 1L, 999L, 100_000L, 99_999_999L, 100_000_000L, 150_000_000L, 6_100_000_000L,
        100_000_000_000L, 123_456_789_012L, 1_234_560_000_000L, 100_000_000_000_000L,
        9_007_199_254_740_993L,
    )

    private fun record(shannons: Long, direction: String) = TransactionRecord(
        txHash = "0x" + "ab".repeat(32), blockNumber = "0x100", blockHash = "0x" + "cd".repeat(32),
        timestamp = 0L, balanceChange = "0x" + shannons.toString(16), direction = direction,
        fee = "0x0", confirmations = 1, feeShannons = shannons,
    )

    /** Surface name to its text for (value, locale), "CKB", "~", "+" and "-" included as shown. */
    private val surfaces: List<Pair<String, (Long, AmountLocale) -> String>> = listOf(
        "home balance, account switcher, found funds, send available and bulk total, DAO overview and dialogs, deposit available, delete-wallet total" to
            { v, l -> "${formatCkbBalance(v, l)} CKB" },
        "home fiat" to { v, l -> "≈ $${formatFiatCents(v, l)} USD" },
        "send review amount, total and sweep warning" to { v, l -> "${formatCkbAmount(v, l)} CKB" },
        "send review fee, dust warning, sweep dialog fee" to { v, l -> "${formatCkbTrimmed(v, l)} CKB" },
        "send fee estimate" to { v, l -> "~${formatCkbFixed(v, 6, l)} CKB" },
        "DAO card full amount" to { v, l -> "${formatCkbFixed(v, 8, l)} CKB" },
        "DAO deposit rewards" to { v, l -> "~${formatCkbFixed(v, 4, l)} CKB" },
        "DAO APC" to { v, l -> "~${formatApcPercent(v / 1_000_000.0, l)}%" },
        "activity incoming" to { v, l -> record(v, "in").formattedAmount(l) },
        "activity outgoing" to { v, l -> record(v, "out").formattedAmount(l) },
        "activity detail fee" to { v, l -> record(v, "out").formattedFee(l)!! },
    )

    /** The bare number of a surface text: currency words, "~", "≈ $", "%" and the sign removed. */
    private fun number(text: String): String = text
        .removePrefix("≈ $").removeSuffix(" USD").removeSuffix(" CKB").removeSuffix("%")
        .removePrefix("~").removePrefix("+").removePrefix("-")

    /**
     * The value [text] shows in [own]: its grouping marks dropped, then parsed in [own]. Null
     * when it is past the parser's shannon range (a fiat figure for a huge balance), where any
     * value read in another locale would be a misread.
     */
    private fun shownValue(text: String, own: AmountLocale): Long? {
        val ungrouped = if (own.groupingSeparator.isEmpty()) text else text.replace(own.groupingSeparator, "")
        val parsed = parseCkbAmount(ungrouped, own)
        if (parsed == AmountParse.Invalid(AmountInputError.TOO_LARGE)) return null
        assertTrue("$text must be a number in its own locale, got $parsed", parsed is AmountParse.Value)
        return (parsed as AmountParse.Value).shannons
    }

    @Test
    fun `no surface is read as another value in another locale`() {
        var checked = 0
        val misreads = mutableListOf<String>()
        for ((name, surface) in surfaces) for ((ownTag, own) in locales) for (v in values) {
            val text = number(surface(v, own))
            val shown = shownValue(text, own)
            for ((otherTag, other) in locales) {
                if (otherTag == ownTag) continue
                checked++
                when (val read = parseCkbAmount(text, other)) {
                    is AmountParse.Invalid -> Unit
                    is AmountParse.Value -> if (read.shannons != shown) {
                        misreads += "$name: \"$text\" ($ownTag, $shown) read as ${read.shannons} in $otherTag"
                    }
                    else -> misreads += "$name: \"$text\" ($ownTag) parsed as $read in $otherTag"
                }
            }
        }
        println("NEVER_MISREAD checked=$checked misreads=${misreads.size}")
        assertEquals(misreads.take(10).joinToString("\n"), 0, misreads.size)
        assertEquals(surfaces.size * tags.size * values.size * (tags.size - 1), checked)
    }

    @Test
    fun `the locale set covers both separators, native digits and every grouping mark in use`() {
        val symbols = locales.map { it.second }
        assertTrue(symbols.any { it.decimalSeparator == "." })
        assertTrue(symbols.any { it.decimalSeparator == "," })
        assertTrue(symbols.any { it.zeroDigit != "0" })
        assertTrue(symbols.map { it.groupingSeparator }.toSet().size >= 4)
    }
}
