package com.rjnr.pocketnode.core.locale

import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.core.format.AmountParse
import com.rjnr.pocketnode.core.format.formatCkbForInput
import com.rjnr.pocketnode.core.format.parseCkbAmount
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * The Android builder reads the JDK/ICU number symbols. CLDR data drifts between
 * versions (fr groups with U+00A0 or U+202F), so the decimal separator is pinned
 * exactly and the grouping only to the set the shared [AmountLocale.of] allows.
 */
class AmountLocaleBuilderTest {

    private val allowedGrouping = setOf(
        "", ",", ".", " ", " ", " ", " ", "'", "’", "٬",
    )

    private val expectedDecimal = mapOf(
        "es-ES" to ",",
        "ru-RU" to ",",
        "fr-FR" to ",",
        "de-CH" to ".",
        "zh-CN" to ".",
        "en-US" to ".",
        "ar-EG" to "٫",
    )

    private val samples = listOf(0L, 1L, 99_999_999L, 100_000_000L, 150_000_000L, 123_456_789_012L,
        9_007_199_254_740_993L, Long.MAX_VALUE)

    @Test
    fun `builder reports each locale's decimal separator exactly`() {
        expectedDecimal.forEach { (tag, decimal) ->
            val built = Locale.forLanguageTag(tag).toAmountLocaleOrNull()
            assertNotNull("$tag must be supported, not fall back", built)
            assertEquals(tag, decimal, built!!.decimalSeparator)
        }
    }

    @Test
    fun `builder grouping is in the shared allowlist and differs from the decimal`() {
        expectedDecimal.keys.forEach { tag ->
            val built = Locale.forLanguageTag(tag).toAmountLocale()
            assertTrue("$tag grouping ${built.groupingSeparator}", built.groupingSeparator in allowedGrouping)
            assertNotEquals(tag, built.decimalSeparator, built.groupingSeparator)
        }
    }

    @Test
    fun `builder keeps the swapped-separator locales apart`() {
        // es-ES groups with "." and de-CH decimals with ".": a builder that swapped
        // decimal and grouping would make "1.5" mean 1.5 CKB in es-ES.
        assertEquals(".", Locale.forLanguageTag("es-ES").toAmountLocale().groupingSeparator)
        assertEquals("’", Locale.forLanguageTag("de-CH").toAmountLocale().groupingSeparator)
        assertEquals(",", Locale.forLanguageTag("en-US").toAmountLocale().groupingSeparator)
    }

    @Test
    fun `ar-EG uses Arabic-Indic digits`() {
        assertEquals("٠", Locale.forLanguageTag("ar-EG").toAmountLocale().zeroDigit)
        assertEquals("0", Locale.forLanguageTag("en-US").toAmountLocale().zeroDigit)
    }

    @Test
    fun `input text round trips in every built locale`() {
        expectedDecimal.keys.forEach { tag ->
            val locale = Locale.forLanguageTag(tag).toAmountLocale()
            samples.forEach { shannons ->
                val text = formatCkbForInput(shannons, locale)
                assertEquals("$tag $text", AmountParse.Value(shannons), parseCkbAmount(text, locale))
            }
        }
    }
}
