package com.rjnr.pocketnode.core.format

import com.rjnr.pocketnode.core.format.AmountInputError.GROUPING_NOT_ALLOWED
import com.rjnr.pocketnode.core.format.AmountInputError.MULTIPLE_DECIMAL_SEPARATORS
import com.rjnr.pocketnode.core.format.AmountInputError.SIGN_NOT_ALLOWED
import com.rjnr.pocketnode.core.format.AmountInputError.TOO_LARGE
import com.rjnr.pocketnode.core.format.AmountInputError.TOO_MANY_DECIMALS
import com.rjnr.pocketnode.core.format.AmountInputError.UNSUPPORTED_CHARACTER
import com.rjnr.pocketnode.core.format.AmountInputError.WRONG_SEPARATOR
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The parser table, with literal locales so CLDR differences between the JVM and iOS cannot
 * make it flaky. Every mixed cell is the first-offender result of the scan rule: reading left
 * to right, the first character that is not a digit or the locale decimal decides the error.
 */
class AmountParseTableTest {

    private fun v(shannons: Long): AmountParse = AmountParse.Value(shannons)
    private fun err(e: AmountInputError): AmountParse = AmountParse.Invalid(e)

    /** Asserts [input] gives [expected] in every listed locale, naming the locale on failure. */
    private fun row(input: String, expected: Map<Named, AmountParse>) {
        for ((named, want) in expected) {
            assertEquals(want, parseCkbAmount(input, named.locale), "\"$input\" in ${named.id}")
        }
    }

    private fun all(expected: AmountParse): Map<Named, AmountParse> = ALL.associateWith { expected }

    private fun split(
        dot: AmountParse? = null,
        en: AmountParse? = dot,
        zh: AmountParse? = dot,
        deCh: AmountParse? = dot,
        comma: AmountParse? = null,
        es: AmountParse? = comma,
        ru: AmountParse? = comma,
        fr: AmountParse? = comma,
        ar: AmountParse,
    ): Map<Named, AmountParse> = mapOf(
        EN to en!!, ZH to zh!!, DE_CH to deCh!!, ES to es!!, RU to ru!!, FR to fr!!, AR to ar,
    )

    @Test
    fun plainInteger() = row("61", all(v(6_100_000_000)))

    @Test
    fun dotFraction() = row(
        "1.5",
        split(dot = v(150_000_000), es = err(GROUPING_NOT_ALLOWED), ru = err(WRONG_SEPARATOR),
            fr = err(WRONG_SEPARATOR), ar = err(WRONG_SEPARATOR)),
    )

    @Test
    fun commaFraction() = row(
        "1,5",
        split(en = err(GROUPING_NOT_ALLOWED), zh = err(GROUPING_NOT_ALLOWED), deCh = err(WRONG_SEPARATOR),
            comma = v(150_000_000), ar = err(WRONG_SEPARATOR)),
    )

    @Test
    fun dotThousandIsNeverOneThousand() = row(
        "1.000",
        split(dot = v(100_000_000), es = err(GROUPING_NOT_ALLOWED), ru = err(WRONG_SEPARATOR),
            fr = err(WRONG_SEPARATOR), ar = err(WRONG_SEPARATOR)),
    )

    @Test
    fun commaThousandIsNeverOneThousand() = row(
        "1,000",
        split(en = err(GROUPING_NOT_ALLOWED), zh = err(GROUPING_NOT_ALLOWED), deCh = err(WRONG_SEPARATOR),
            comma = v(100_000_000), ar = err(WRONG_SEPARATOR)),
    )

    @Test
    fun machinePaste() = row(
        "1234.5",
        split(dot = v(123_450_000_000), es = err(GROUPING_NOT_ALLOWED), ru = err(WRONG_SEPARATOR),
            fr = err(WRONG_SEPARATOR), ar = err(WRONG_SEPARATOR)),
    )

    @Test
    fun enDisplayPaste() = row(
        // en, zh: "," (index 2) is their grouping. de-CH: "," is the other separator.
        // es: "," is the decimal, then "." (index 6) is its grouping. ru, fr: "." is the
        // other separator. ar-EG: "," (index 2) is the other separator.
        "12,345.60",
        split(en = err(GROUPING_NOT_ALLOWED), zh = err(GROUPING_NOT_ALLOWED), deCh = err(WRONG_SEPARATOR),
            es = err(GROUPING_NOT_ALLOWED), ru = err(WRONG_SEPARATOR), fr = err(WRONG_SEPARATOR),
            ar = err(WRONG_SEPARATOR)),
    )

    @Test
    fun internalSpacesAndApostrophesAreGrouping() {
        for (input in listOf("1 000", "1\u00A0000", "1\u202F000", "1'000", "1\u2019000", "1\u2009000", "1\u02BC000")) {
            row(input, all(err(GROUPING_NOT_ALLOWED)))
        }
    }

    @Test
    fun edgeWhitespaceIsTrimmed() {
        row("  61\n", all(v(6_100_000_000)))
        row("\t61\r\n", all(v(6_100_000_000)))
        row("\u00A0\u202F\u2009\u300061\u3000", all(v(6_100_000_000)))
    }

    @Test
    fun internalWhitespaceOutsideTheGroupingSetIsUnsupported() {
        row("6\t1", all(err(UNSUPPORTED_CHARACTER)))
        row("6\n1", all(err(UNSUPPORTED_CHARACTER)))
        row("1\u3000000", all(err(UNSUPPORTED_CHARACTER)))
    }

    @Test
    fun fullWidthDot() = row(
        "\uFF11\uFF12.\uFF15",
        split(dot = v(1_250_000_000), es = err(GROUPING_NOT_ALLOWED), ru = err(WRONG_SEPARATOR),
            fr = err(WRONG_SEPARATOR), ar = err(WRONG_SEPARATOR)),
    )

    @Test
    fun fullWidthComma() = row(
        "\uFF11\uFF12\uFF0C\uFF15",
        split(en = err(GROUPING_NOT_ALLOWED), zh = err(GROUPING_NOT_ALLOWED), deCh = err(WRONG_SEPARATOR),
            comma = v(1_250_000_000), ar = err(WRONG_SEPARATOR)),
    )

    @Test
    fun fullWidthFullStopIsADot() = row(
        "\uFF11\uFF12\uFF0E\uFF15",
        split(dot = v(1_250_000_000), es = err(GROUPING_NOT_ALLOWED), ru = err(WRONG_SEPARATOR),
            fr = err(WRONG_SEPARATOR), ar = err(WRONG_SEPARATOR)),
    )

    @Test
    fun ideographicFullStopIsNotADecimalMark() = row("12\u30025", all(err(UNSUPPORTED_CHARACTER)))

    @Test
    fun arabicIndicDigitsOnlyInTheirLocale() = row(
        "\u0661\u0662",
        split(dot = err(UNSUPPORTED_CHARACTER), comma = err(UNSUPPORTED_CHARACTER), ar = v(1_200_000_000)),
    )

    @Test
    fun arabicIndicWithArabicDecimal() = row(
        "\u0661\u0662\u066B\u0665",
        split(dot = err(UNSUPPORTED_CHARACTER), comma = err(UNSUPPORTED_CHARACTER), ar = v(1_250_000_000)),
    )

    @Test
    fun arabicExtras() {
        // ASCII and native digits may mix: each is an exact digit value.
        row("1\u0662", mapOf(AR to v(1_200_000_000)))
        row("1\u066B5", mapOf(AR to v(150_000_000)))
        // The Arabic thousands separator is ar-EG's grouping.
        row("\u0661\u066C\u0660\u0660\u0660", mapOf(AR to err(GROUPING_NOT_ALLOWED)))
        // U+066C in a locale that does not group with it is still a separator, never a digit.
        row("1\u066C000", split(dot = err(WRONG_SEPARATOR), comma = err(WRONG_SEPARATOR), ar = err(GROUPING_NOT_ALLOWED)))
        // Another script's digits are not normalised, even in a native-digit locale.
        row("\u0967\u0968", mapOf(AR to err(UNSUPPORTED_CHARACTER)))
        row("\u06F1\u06F2", mapOf(AR to err(UNSUPPORTED_CHARACTER)))
    }

    @Test
    fun persianDigitsInAPersianLocale() {
        val fa = assertNotNull(AmountLocale.of("\u066B", "\u066C", "\u06F0"))
        assertEquals(v(1_250_000_000), parseCkbAmount("\u06F1\u06F2\u066B\u06F5", fa))
        assertEquals(err(UNSUPPORTED_CHARACTER), parseCkbAmount("\u0661\u0662", fa))
    }

    @Test
    fun devanagariAndBengaliInTheirLocales() {
        val hi = assertNotNull(AmountLocale.of(".", ",", "\u0966"))
        assertEquals(v(1_234_500_000_000), parseCkbAmount("\u0967\u0968\u0969\u096A\u096B", hi))
        val bn = assertNotNull(AmountLocale.of(".", ",", "\u09E6"))
        assertEquals(v(999_950_000_000), parseCkbAmount("\u09EF\u09EF\u09EF\u09EF.\u09EB", bn))
    }

    @Test
    fun signs() {
        for (input in listOf("-61", "+61", "\u221261", "61-", "\uFE6361", "\uFF0B61", "\uFF0D61")) {
            row(input, all(err(SIGN_NOT_ALLOWED)))
        }
    }

    @Test
    fun exponentAndOtherCharacters() {
        row("1e8", all(err(UNSUPPORTED_CHARACTER)))
        row("1E8", all(err(UNSUPPORTED_CHARACTER)))
        row("\$61", all(err(UNSUPPORTED_CHARACTER)))
        row("61 CKB", all(err(GROUPING_NOT_ALLOWED)))
        row("61CKB", all(err(UNSUPPORTED_CHARACTER)))
    }

    @Test
    fun emptyAndBlank() {
        row("", all(AmountParse.Empty))
        row("   ", all(AmountParse.Empty))
        row("\n\u3000\t", all(AmountParse.Empty))
    }

    @Test
    fun ownSeparatorAloneIsIncomplete() {
        for (named in ALL) {
            assertEquals(AmountParse.Incomplete, parseCkbAmount(named.sep, named.locale), named.id)
            assertEquals(AmountParse.Incomplete, parseCkbAmount(" ${named.sep}\n", named.locale), named.id)
        }
        assertEquals(AmountParse.Incomplete, parseCkbAmount("\uFF0E", EN.locale))
        assertEquals(AmountParse.Incomplete, parseCkbAmount("\uFF0C", ES.locale))
    }

    @Test
    fun otherSeparatorAlone() {
        row(".", split(dot = AmountParse.Incomplete, es = err(GROUPING_NOT_ALLOWED), ru = err(WRONG_SEPARATOR),
            fr = err(WRONG_SEPARATOR), ar = err(WRONG_SEPARATOR)))
        row(",", split(en = err(GROUPING_NOT_ALLOWED), zh = err(GROUPING_NOT_ALLOWED), deCh = err(WRONG_SEPARATOR),
            comma = AmountParse.Incomplete, ar = err(WRONG_SEPARATOR)))
    }

    @Test
    fun leadingAndTrailingSeparatorAreNumeric() {
        for (named in ALL) {
            assertEquals(v(50_000_000), parseCkbAmount("${named.sep}5", named.locale), named.id)
            assertEquals(v(6_100_000_000), parseCkbAmount("61${named.sep}", named.locale), named.id)
        }
    }

    @Test
    fun eightDecimalsAtMost() {
        for (named in ALL) {
            val s = named.sep
            assertEquals(v(1), parseCkbAmount("0${s}00000001", named.locale), named.id)
            assertEquals(err(TOO_MANY_DECIMALS), parseCkbAmount("0${s}000000001", named.locale), named.id)
            assertEquals(err(TOO_MANY_DECIMALS), parseCkbAmount("1${s}000000000", named.locale), named.id)
        }
    }

    @Test
    fun longBounds() {
        for (named in ALL) {
            val s = named.sep
            assertEquals(v(Long.MAX_VALUE), parseCkbAmount("92233720368${s}54775807", named.locale), named.id)
            assertEquals(err(TOO_LARGE), parseCkbAmount("92233720368${s}54775808", named.locale), named.id)
            assertEquals(err(TOO_LARGE), parseCkbAmount("100000000000000000000", named.locale), named.id)
        }
    }

    @Test
    fun multipleDecimalSeparators() {
        for (named in ALL) {
            val s = named.sep
            assertEquals(err(MULTIPLE_DECIMAL_SEPARATORS), parseCkbAmount("1${s}2${s}3", named.locale), named.id)
            assertEquals(err(MULTIPLE_DECIMAL_SEPARATORS), parseCkbAmount("$s$s", named.locale), named.id)
        }
    }

    @Test
    fun leadingZeros() {
        row("007", all(v(700_000_000)))
        row("0000000000000000000000001", all(v(100_000_000)))
    }

    @Test
    fun shannonsOrNull() {
        assertEquals(5L, AmountParse.Value(5).shannonsOrNull())
        assertNull(AmountParse.Empty.shannonsOrNull())
        assertNull(AmountParse.Incomplete.shannonsOrNull())
        assertNull(AmountParse.Invalid(TOO_LARGE).shannonsOrNull())
    }

    // --- AmountLocale.of validation ---

    @Test
    fun ofAcceptsTheSupportedSymbols() {
        for (named in ALL) assertNotNull(named.locale, named.id)
        assertNotNull(AmountLocale.of(".", "", "0"))
        for (zero in listOf("\u0660", "\u06F0", "\u0966", "\u09E6")) {
            assertNotNull(AmountLocale.of(".", ",", zero), zero)
        }
    }

    @Test
    fun ofRefusesEverythingElse() {
        assertNull(AmountLocale.of("", ",", "0"))
        assertNull(AmountLocale.of("..", ",", "0"))
        assertNull(AmountLocale.of("\u066C", ",", "0"))
        assertNull(AmountLocale.of("'", ",", "0"))
        assertNull(AmountLocale.of(".", ".", "0"))
        assertNull(AmountLocale.of(",", ",", "0"))
        assertNull(AmountLocale.of(".", ",,", "0"))
        assertNull(AmountLocale.of(".", "5", "0"))
        assertNull(AmountLocale.of(".", "\u0661", "\u0660"))
    }

    @Test
    fun groupingAllowlist() {
        for (g in listOf("", ",", "\u0020", "\u00A0", "\u202F", "\u2009", "'", "\u2019", "\u066C")) {
            assertEquals(g, assertNotNull(AmountLocale.of(".", g, "0"), "grouping \"$g\"").groupingSeparator)
        }
        assertEquals(".", assertNotNull(AmountLocale.of(",", ".", "0")).groupingSeparator)
        assertEquals("\u066C", assertNotNull(AmountLocale.of("\u066B", "\u066C", "\u0660")).groupingSeparator)
    }

    @Test
    fun groupingOutsideTheAllowlistIsRefused() {
        val refused = listOf(
            // Full-width forms the parser rewrites into separators or digits.
            "\uFF0E", "\uFF0C", "\uFF10", "\uFF11",
            // Lone surrogates, controls, signs, ideographic space, the Arabic decimal mark.
            "\uD835", "\uDC00", "\u000A", "\u0009", "\u0000", "-", "+", "\u2212", "\u3000", "\u066B",
            // Other lookalikes and marks.
            "\u02BC", "\u200F", "\u00B7", "\u2024", "a", "_",
        )
        for (g in refused) {
            assertNull(AmountLocale.of(".", g, "0"), "grouping U+${g.firstOrNull()?.code?.toString(16)}")
            assertNull(AmountLocale.of(",", g, "0"), "grouping U+${g.firstOrNull()?.code?.toString(16)}")
        }
    }

    @Test
    fun anUnsupportedZeroDigitDegradesToAsciiAndKeepsTheSeparators() {
        for (zero in listOf("", "1", "00", "\uFF10", "\u0661", "\u0E50", "\u1040", "a")) {
            val locale = assertNotNull(AmountLocale.of(",", ".", zero), "zero \"$zero\"")
            assertEquals(",", locale.decimalSeparator)
            assertEquals(".", locale.groupingSeparator)
            assertEquals("0", locale.zeroDigit)
            // The comma locale still accepts its own separator.
            assertEquals(v(150_000_000), parseCkbAmount("1,5", locale))
        }
        // A bad separator still refuses the locale whatever the zero digit.
        assertNull(AmountLocale.of(";", ".", "1"))
    }

    @Test
    fun edgeFormatMarksAreTrimmed() {
        for (mark in FORMAT_MARKS) {
            row("${mark}61", all(v(6_100_000_000)))
            row("61$mark", all(v(6_100_000_000)))
            row("$mark\u00A061\u2069\u000A", all(v(6_100_000_000)))
        }
        row("\u2067\u0661\u0662\u066B\u0665\u2069", mapOf(AR to v(1_250_000_000)))
    }

    @Test
    fun interiorFormatMarksAreUnsupported() {
        for (mark in FORMAT_MARKS) {
            row("6${mark}1", all(err(UNSUPPORTED_CHARACTER)))
        }
    }

    @Test
    fun machineAndFallback() {
        assertEquals(".", AmountLocale.MACHINE.decimalSeparator)
        assertEquals("", AmountLocale.MACHINE.groupingSeparator)
        assertEquals("0", AmountLocale.MACHINE.zeroDigit)
        assertEquals(".", AmountLocale.FALLBACK.decimalSeparator)
        assertEquals(",", AmountLocale.FALLBACK.groupingSeparator)
        assertEquals("0", AmountLocale.FALLBACK.zeroDigit)
        assertEquals(AmountLocale.FALLBACK, EN.locale)
        assertEquals(AmountLocale.FALLBACK.hashCode(), EN.locale.hashCode())
    }

    class Named(val id: String, val locale: AmountLocale) {
        val sep: String get() = locale.decimalSeparator
        override fun toString(): String = id
    }

    companion object {
        private fun named(id: String, decimal: String, grouping: String, zero: String = "0") =
            Named(id, AmountLocale.of(decimal, grouping, zero) ?: error("invalid test locale $id"))

        val EN = named("en-US", ".", ",")
        val ES = named("es-ES", ",", ".")
        val RU = named("ru-RU", ",", "\u00A0")
        val ZH = named("zh-CN", ".", ",")
        val DE_CH = named("de-CH", ".", "\u2019")
        val FR = named("fr-FR", ",", "\u202F")
        val AR = named("ar-EG", "\u066B", "\u066C", "\u0660")
        val ALL = listOf(EN, ES, RU, ZH, DE_CH, FR, AR)

        /** Zero-width and bidi marks a paste from right-to-left text carries. */
        val FORMAT_MARKS = listOf(
            "\u200B", "\u200E", "\u200F", "\u061C", "\u2066", "\u2067", "\u2068", "\u2069", "\uFEFF",
        )
    }
}
