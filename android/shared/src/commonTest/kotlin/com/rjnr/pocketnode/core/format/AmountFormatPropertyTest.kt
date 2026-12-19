package com.rjnr.pocketnode.core.format

import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.ALL
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.AR
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.DE_CH
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.EN
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.ES
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.FR
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.RU
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.ZH
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Properties of the locale formatters against [parseCkbAmount], over a fixed sample plus
 * 10,000 seeded LCG values, and golden strings per locale.
 */
class AmountFormatPropertyTest {

    private val locales: List<Pair<String, AmountLocale>> =
        ALL.map { it.id to it.locale } + listOf("MACHINE" to AmountLocale.MACHINE)

    // --- round trip ---

    @Test
    fun inputFormatRoundTripsInEveryLocale() {
        for ((id, locale) in locales) {
            for (v in SAMPLES) {
                val text = formatCkbForInput(v, locale)
                assertEquals(AmountParse.Value(v), parseCkbAmount(text, locale), "$v in $id as \"$text\"")
            }
        }
    }

    // --- display never misparses ---

    @Test
    fun displayFormattersNeverParseToAnotherValue() {
        val formatters: List<Triple<String, Int, (Long, AmountLocale) -> String>> = buildList {
            add(Triple("balance", 2) { v, l -> formatCkbBalance(v, l) })
            add(Triple("amount", 8) { v, l -> formatCkbAmount(v, l) })
            add(Triple("trimmed", 8) { v, l -> formatCkbTrimmed(v, l) })
            add(Triple("input", 8) { v, l -> formatCkbForInput(v, l) })
            for (d in 0..8) add(Triple("fixed$d", d) { v, l -> formatCkbFixed(v, d, l) })
        }
        for ((id, locale) in locales) {
            for ((name, decimals, format) in formatters) {
                for (v in SAMPLES) {
                    val text = format(v, locale)
                    val parsed = parseCkbAmount(text, locale)
                    val expected = roundedShannons(v, decimals)
                    val where = "$name($v) in $id as \"$text\""
                    when (parsed) {
                        is AmountParse.Invalid -> {
                            // Ungrouped text that fits in a Long has no reason to be refused.
                            if (expected != null && expected < 1_000 * ONE_CKB) fail("$where refused: $parsed")
                        }
                        is AmountParse.Value -> assertEquals(expected, parsed.shannons, where)
                        else -> fail("$where gave $parsed")
                    }
                }
            }
        }
    }

    @Test
    fun groupedDisplayIsRefusedNotMisread() {
        assertEquals(
            AmountParse.Invalid(AmountInputError.GROUPING_NOT_ALLOWED),
            parseCkbAmount(formatCkbAmount(1_000 * ONE_CKB, ES.locale), ES.locale),
        )
        assertEquals(
            AmountParse.Invalid(AmountInputError.GROUPING_NOT_ALLOWED),
            parseCkbAmount(formatCkbAmount(1_000 * ONE_CKB, EN.locale), EN.locale),
        )
    }

    // --- cross-locale safety ---

    @Test
    fun inputTextFromOneLocaleIsTheSameValueOrAnErrorInAnother() {
        val distinct = locales.distinctBy { it.second }
        for ((id1, l1) in distinct) {
            for ((id2, l2) in distinct) {
                if (l1 == l2) continue
                for (v in SAMPLES) {
                    val text = formatCkbForInput(v, l1)
                    when (val parsed = parseCkbAmount(text, l2)) {
                        is AmountParse.Invalid -> Unit
                        is AmountParse.Value ->
                            assertEquals(v, parsed.shannons, "\"$text\" from $id1 read in $id2")
                        else -> fail("\"$text\" from $id1 read in $id2 gave $parsed")
                    }
                }
            }
        }
    }

    // --- goldens per locale ---

    @Test
    fun balanceGoldens() {
        val v = 1_234_560_000_000L
        assertEquals("12,345.60", formatCkbBalance(v, EN.locale))
        assertEquals("12.345,60", formatCkbBalance(v, ES.locale))
        assertEquals("12\u00A0345,60", formatCkbBalance(v, RU.locale))
        assertEquals("12,345.60", formatCkbBalance(v, ZH.locale))
        assertEquals("12\u2019345.60", formatCkbBalance(v, DE_CH.locale))
        assertEquals("12\u202F345,60", formatCkbBalance(v, FR.locale))
        assertEquals("\u0661\u0662\u066C\u0663\u0664\u0665\u066B\u0666\u0660", formatCkbBalance(v, AR.locale))
        assertEquals("12345.60", formatCkbBalance(v, AmountLocale.MACHINE))
    }

    @Test
    fun inputGoldens() {
        val v = 123_450_000_000L
        assertEquals("1234.5", formatCkbForInput(v, EN.locale))
        assertEquals("1234,5", formatCkbForInput(v, ES.locale))
        assertEquals("1234,5", formatCkbForInput(v, RU.locale))
        assertEquals("1234.5", formatCkbForInput(v, DE_CH.locale))
        assertEquals("1234,5", formatCkbForInput(v, FR.locale))
        assertEquals("\u0661\u0662\u0663\u0664\u066B\u0665", formatCkbForInput(v, AR.locale))
        assertEquals("0", formatCkbForInput(0, ES.locale))
        assertEquals("\u0660", formatCkbForInput(0, AR.locale))
        assertEquals("0,00000001", formatCkbForInput(1, ES.locale))
        // Exact past 2^53, where a Double would no longer hold the shannons.
        assertEquals("90071992,54740993", formatCkbForInput(9_007_199_254_740_993, ES.locale))
    }

    @Test
    fun amountFixedTrimmedGoldens() {
        assertEquals("0.00001", formatCkbAmount(1_000, EN.locale))
        assertEquals("0,00001", formatCkbAmount(1_000, ES.locale))
        assertEquals("1,000.00", formatCkbAmount(1_000 * ONE_CKB, EN.locale))
        assertEquals("1.000,00", formatCkbAmount(1_000 * ONE_CKB, ES.locale))
        assertEquals("0,123457", formatCkbFixed(12_345_678, 6, ES.locale))
        assertEquals("1\u00A0234\u00A0567,8900", formatCkbFixed(123_456_789_000_000, 4, RU.locale))
        assertEquals("0,001", formatCkbTrimmed(100_000, FR.locale))
        // Formatters that can print no fraction never group.
        assertEquals("10000", formatCkbTrimmed(10_000 * ONE_CKB, DE_CH.locale))
        assertEquals("1000", formatCkbTrimmed(1_000 * ONE_CKB, ES.locale))
        assertEquals("1000,5", formatCkbTrimmed(1_000 * ONE_CKB + 50_000_000, ES.locale))
        assertEquals("1000", formatCkbFixed(1_000 * ONE_CKB, 0, EN.locale))
        assertEquals("1000", formatCkbFixed(1_000 * ONE_CKB, 0, ES.locale))
        assertEquals("1,000.0", formatCkbFixed(1_000 * ONE_CKB, 1, EN.locale))
        assertEquals("1.000,0", formatCkbFixed(1_000 * ONE_CKB, 1, ES.locale))
        assertEquals("\u0660\u066B\u0660\u0660\u0661", formatCkbTrimmed(100_000, AR.locale))
    }

    @Test
    fun fiatGoldens() {
        assertEquals("12,345.67", formatFiatCents(1_234_567, EN.locale))
        assertEquals("12.345,67", formatFiatCents(1_234_567, ES.locale))
        assertEquals("\u0661\u0662\u066C\u0663\u0664\u0665\u066B\u0666\u0667", formatFiatCents(1_234_567, AR.locale))
        assertEquals("0.05", formatFiatCents(5, EN.locale))
        assertEquals("0,00", formatFiatCents(0, FR.locale))
    }

    @Test
    fun transactionRecordGoldens() {
        val inbound = record(balanceShannons = 123_456_000_000, direction = "in", feeShannons = 100_000)
        assertEquals("+1,234.56 CKB", inbound.formattedAmount(EN.locale))
        assertEquals("+1.234,56 CKB", inbound.formattedAmount(ES.locale))
        assertEquals("+\u0661\u066C\u0662\u0663\u0664\u066B\u0665\u0666 CKB", inbound.formattedAmount(AR.locale))
        assertEquals("0,001 CKB", inbound.formattedFee(ES.locale))
        val small = record(balanceShannons = 50_000, direction = "out", feeShannons = null)
        assertEquals("-0,0005 CKB", small.formattedAmount(ES.locale))
        assertNull(small.formattedFee(ES.locale))
        val bigFee = record(balanceShannons = 1, direction = "out", feeShannons = 1_000 * ONE_CKB)
        assertEquals("1000 CKB", bigFee.formattedFee(ES.locale))
    }

    // --- cross-locale safety of every human formatter ---

    @Test
    fun everyHumanFormatterIsTheSameValueOrAnErrorInAnotherLocale() {
        val formatters: List<Pair<String, (Long, AmountLocale) -> Pair<String, Long?>>> = buildList {
            add("balance" to { v, l -> formatCkbBalance(v, l) to roundedShannons(v, 2) })
            add("amount" to { v, l -> formatCkbAmount(v, l) to v })
            add("trimmed" to { v, l -> formatCkbTrimmed(v, l) to v })
            add("input" to { v, l -> formatCkbForInput(v, l) to v })
            for (d in 0..8) add("fixed$d" to { v, l -> formatCkbFixed(v, d, l) to roundedShannons(v, d) })
            for (direction in listOf("in", "out", "self", "dao_withdraw")) {
                add("formattedAmount/$direction" to { v, l ->
                    record(v, direction, null).formattedAmount(l) to roundedShannons(v, tierDecimals(v))
                })
            }
            add("formattedFee" to { v, l -> record(0, "out", v).formattedFee(l)!! to v })
            // Fiat cents read back as CKB would be cents * 10^6 shannons.
            add("fiat" to { v, l ->
                formatFiatCents(v, l) to (if (v > Long.MAX_VALUE / 1_000_000) null else v * 1_000_000)
            })
        }
        val distinct = locales.distinctBy { it.second }
        for ((name, format) in formatters) {
            for ((id1, l1) in distinct) {
                for (v in CROSS_SAMPLES) {
                    val (text, expected) = format(v, l1)
                    for ((id2, l2) in distinct) {
                        if (l1 == l2) continue
                        when (val parsed = parseCkbAmount(text, l2)) {
                            is AmountParse.Invalid -> Unit
                            is AmountParse.Value ->
                                assertEquals(expected, parsed.shannons, "$name($v) \"$text\" from $id1 read in $id2")
                            else -> fail("$name($v) \"$text\" from $id1 read in $id2 gave $parsed")
                        }
                    }
                }
            }
        }
    }

    @Test
    fun inputFormatRefusesNegativeAmounts() {
        assertFailsWith<IllegalArgumentException> { formatCkbForInput(-1, EN.locale) }
        assertFailsWith<IllegalArgumentException> { formatCkbForInput(Long.MIN_VALUE, ES.locale) }
        assertEquals("0", formatCkbForInput(0, EN.locale))
    }

    // --- fiat cents ---

    @Test
    fun fiatCentsUsesTheSharedPriceProduct() {
        assertEquals(0L, fiatCents(0, 0.5))
        assertEquals(0L, fiatCents(ONE_CKB, 0.0))
        assertEquals(1L, fiatCents(ONE_CKB, 0.01))
        assertEquals(50L, fiatCents(ONE_CKB / 2, 1.0))
        assertEquals(1_234_567L, fiatCents(1_234_567 * ONE_CKB, 0.01))
        // 2.5 cents: ties round toward positive infinity.
        assertEquals(3L, fiatCents(ONE_CKB, 0.025))
        assertEquals(922_337_203_685L, fiatCents(Long.MAX_VALUE, 0.1))
        assertEquals("12.345,67", formatFiatCents(fiatCents(1_234_567 * ONE_CKB, 0.01)!!, ES.locale))
    }

    @Test
    fun fiatCentsRefusesWhatCannotBeAPrice() {
        assertNull(fiatCents(ONE_CKB, Double.NaN))
        assertNull(fiatCents(ONE_CKB, Double.POSITIVE_INFINITY))
        assertNull(fiatCents(ONE_CKB, Double.NEGATIVE_INFINITY))
        assertNull(fiatCents(ONE_CKB, -0.01))
        assertNull(fiatCents(-1, 1.0))
        assertNull(fiatCents(Long.MAX_VALUE, 1e10))
        assertNull(fiatCents(ONE_CKB, Double.MAX_VALUE))
        assertEquals(0L, fiatCents(ONE_CKB, -0.0))
    }

    // --- machine pins and unchanged legacy signatures ---

    @Test
    fun machineFormatUsesDotAndAsciiOnly() {
        assertEquals("1234.5", formatCkbMachine(123_450_000_000))
        assertEquals("0.00000001", formatCkbMachine(1))
        assertEquals("0", formatCkbMachine(0))
        assertEquals("92233720368.54775807", formatCkbMachine(Long.MAX_VALUE))
        for (v in SAMPLES) {
            val text = formatCkbMachine(v)
            assertTrue(text.all { it in '0'..'9' || it == '.' }, text)
            assertEquals(v, ckbToShannons(text), text)
            assertEquals(text, formatCkbForInput(v, AmountLocale.MACHINE))
        }
    }

    @Test
    fun machineLocaleRendersTheMachineForms() {
        for (v in SAMPLES) {
            assertEquals(formatCkbMachine(v), formatCkbTrimmed(v, AmountLocale.MACHINE))
            if (v >= 0) assertEquals(formatCkbMachine(v), formatCkbForInput(v, AmountLocale.MACHINE))
        }
        val inbound = record(balanceShannons = 123_456_000_000, direction = "in", feeShannons = 100_000)
        assertEquals("+1234.56 CKB", inbound.formattedAmount(AmountLocale.MACHINE))
        assertEquals("+1,234.56 CKB", inbound.formattedAmount(EN.locale))
        assertEquals("0.001 CKB", inbound.formattedFee(EN.locale))
    }

    private fun record(balanceShannons: Long, direction: String, feeShannons: Long?) = TransactionRecord(
        txHash = "0x00",
        blockNumber = "0x1",
        blockHash = "0x00",
        timestamp = 0,
        balanceChange = "0x" + balanceShannons.toString(16),
        direction = direction,
        fee = "0x0",
        confirmations = 1,
        feeShannons = feeShannons,
    )

    companion object {
        private const val ONE_CKB = 100_000_000L

        /**
         * [v] rounded HALF_UP to [decimals] CKB fraction digits, in shannons, or null when
         * the rounded value no longer fits in a Long.
         */
        fun roundedShannons(v: Long, decimals: Int): Long? {
            var p = 1L
            repeat(8 - decimals) { p *= 10 }
            var q = v / p
            if (p > 1 && (v % p) * 2 >= p) q++
            if (q > Long.MAX_VALUE / p) return null
            return q * p
        }

        /** The display precision tier [TransactionRecord.formattedAmount] uses for [v]. */
        fun tierDecimals(v: Long): Int = when {
            v >= 100_000_000L -> 2
            v >= 10_000L -> 4
            else -> 8
        }

        /** The fixed sample, whole-number amounts past a thousand, and the first LCG values. */
        val CROSS_SAMPLES: List<Long> by lazy {
            (
                SAMPLES.take(13) +
                    listOf(1_000_000 * ONE_CKB, 1_234_567 * ONE_CKB, 12_000 * ONE_CKB + 50_000_000) +
                    SAMPLES.drop(13).take(1_500)
                ).distinct()
        }

        val SAMPLES: List<Long> = buildList {
            addAll(
                listOf(
                    0L, 1L, 99_999_999L, 100_000_000L, 123_456_789_012L,
                    (1L shl 53) - 1, 1L shl 53, (1L shl 53) + 1, Long.MAX_VALUE,
                    999L * ONE_CKB + 99_999_999L, 1_000 * ONE_CKB, 50_000_000L, 5L,
                ),
            )
            // Seeded 64-bit LCG (Knuth's MMIX constants), shifted so every magnitude shows up.
            var state = 0x5DEECE66DL
            fun next(): Long {
                state = state * 6364136223846793005L + 1442695040888963407L
                return state
            }
            repeat(10_000) {
                val raw = next() ushr 1
                val shift = ((next() ushr 58).toInt()) % 63
                add(raw ushr shift)
            }
        }
    }
}
