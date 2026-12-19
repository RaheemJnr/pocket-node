package com.rjnr.pocketnode.core.format

import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.ALL
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.AR
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.EN
import com.rjnr.pocketnode.core.format.AmountParseTableTest.Companion.ES
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * [normalizeAmountInput] is steps 1 and 2 of the parser on their own. Platforms parse a
 * normalised copy and keep the raw text in the field, so the two must agree on everything.
 */
class AmountInputNormalizeTest {

    @Test
    fun trimsEdgesAndMapsExactDigitForms() {
        assertEquals("12.5", normalizeAmountInput(" \uFF11\uFF12\uFF0E\uFF15\u000A", EN.locale))
        assertEquals("12,5", normalizeAmountInput("\u200F12\uFF0C5\u2069", ES.locale))
        assertEquals("12\u066B5", normalizeAmountInput("\u2067\u0661\u0662\u066B\u0665\u2069", AR.locale))
        assertEquals("", normalizeAmountInput(" \u3000\uFEFF\u000A ", EN.locale))
    }

    @Test
    fun leavesEverythingTheParserMustStillSee() {
        // Interior spaces, other scripts' digits, U+3002, signs and grouping are untouched.
        assertEquals("1 000", normalizeAmountInput("1 000", EN.locale))
        assertEquals("\u0661\u0662", normalizeAmountInput("\u0661\u0662", EN.locale))
        assertEquals("12\u30025", normalizeAmountInput("12\u30025", EN.locale))
        assertEquals("-61", normalizeAmountInput("-61", EN.locale))
        assertEquals("1.000", normalizeAmountInput("1.000", ES.locale))
        assertEquals("6\u200F1", normalizeAmountInput("6\u200F1", EN.locale))
    }

    @Test
    fun idempotentAndParsesTheSameAsTheRawText() {
        val locales = ALL.map { it.locale } + AmountLocale.MACHINE
        var state = 0x2545F4914F6CDD1DL
        fun next(): Int {
            state = state * 6364136223846793005L + 1442695040888963407L
            return (state ushr 33).toInt()
        }
        for (locale in locales) {
            repeat(4_000) {
                val length = next() % 11
                val text = buildString { repeat(length) { append(ALPHABET[next() % ALPHABET.length]) } }
                val once = normalizeAmountInput(text, locale)
                assertEquals(once, normalizeAmountInput(once, locale), "idempotent for \"$text\" in $locale")
                assertEquals(
                    parseCkbAmount(text, locale),
                    parseCkbAmount(once, locale),
                    "parse(normalize) for \"$text\" in $locale",
                )
            }
        }
    }

    private companion object {
        /** Digits of several scripts, every separator and space the parser knows, marks and junk. */
        val ALPHABET = "0123456789.,'+-eE# " +
            "\u00A0\u202F\u2009\u3000\u0009\u000A\u000D" +
            "\u066B\u066C\u2019\u02BC\u2212\uFE63\uFF0B\uFF0D" +
            "\uFF10\uFF11\uFF15\uFF19\uFF0E\uFF0C\u3002" +
            "\u0660\u0661\u0669\u06F0\u06F5\u0966\u0969\u09E6\u09EF" +
            "\u200B\u200E\u200F\u061C\u2066\u2067\u2068\u2069\uFEFF"
    }
}
