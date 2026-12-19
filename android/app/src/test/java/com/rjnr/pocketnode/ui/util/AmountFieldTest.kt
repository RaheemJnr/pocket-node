package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.core.format.AmountInputError
import com.rjnr.pocketnode.core.format.AmountLocale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AmountFieldTest {

    private val en = AmountLocale.of(".", ",", "0")!!
    private val es = AmountLocale.of(",", ".", "0")!!
    private val ru = AmountLocale.of(",", " ", "0")!!
    private val ar = AmountLocale.of("٫", "٬", "٠")!!

    @Test
    fun `accepted edits keep the raw text and carry the parsed shannons`() {
        assertEquals(AmountFieldEdit.Accepted("1,5", 150_000_000L), editAmountField("1,5", es))
        assertEquals(AmountFieldEdit.Accepted("１２，５", 1_250_000_000L), editAmountField("１２，５", es))
        assertEquals(AmountFieldEdit.Accepted("١٢٫٥", 1_250_000_000L), editAmountField("١٢٫٥", ar))
        assertEquals(AmountFieldEdit.Accepted(" 61\n", 6_100_000_000L), editAmountField(" 61\n", en))
        assertEquals(AmountFieldEdit.Accepted("", null), editAmountField("", es))
        assertEquals(AmountFieldEdit.Accepted(",", null), editAmountField(",", es))
    }

    @Test
    fun `refused edits carry the parser key`() {
        assertEquals(AmountFieldEdit.Rejected(AmountInputError.GROUPING_NOT_ALLOWED), editAmountField("1.000", es))
        assertEquals(AmountFieldEdit.Rejected(AmountInputError.WRONG_SEPARATOR), editAmountField("1.5", ru))
        assertEquals(AmountFieldEdit.Rejected(AmountInputError.GROUPING_NOT_ALLOWED), editAmountField("1,5", en))
        assertEquals(AmountFieldEdit.Rejected(AmountInputError.TOO_MANY_DECIMALS), editAmountField("0,000000001", es))
    }

    @Test
    fun `re-render writes the last value in the new locale only when the text no longer reads as it`() {
        assertEquals("1,5", rerenderAmountField("1.5", 150_000_000L, es))
        assertEquals("1.5", rerenderAmountField("1,5", 150_000_000L, en))
        assertEquals("١٫٥", rerenderAmountField("1.5", 150_000_000L, ar))
        // "61" means the same everywhere: left as typed.
        assertNull(rerenderAmountField("61", 6_100_000_000L, es))
        // No value: kept when the new locale accepts it, cleared when it refuses it.
        assertNull(rerenderAmountField(",", null, es))
        assertNull(rerenderAmountField("", null, es))
        assertEquals("", rerenderAmountField(".", null, es))
    }

    @Test
    fun `every key has copy and the separator ones name the locale decimal`() {
        AmountInputError.entries.forEach { key ->
            val text = UiMessageText.resolve(key.toUiMessage(es))
            assertTrue("$key: $text", text.isNotBlank() && !text.contains("%"))
        }
        assertEquals("Use , for decimals, with no thousands separators.",
            UiMessageText.resolve(AmountInputError.WRONG_SEPARATOR.toUiMessage(es)))
        assertEquals("Use . only once.",
            UiMessageText.resolve(AmountInputError.MULTIPLE_DECIMAL_SEPARATORS.toUiMessage(en)))
        assertEquals("Use digits and ٫ only.",
            UiMessageText.resolve(AmountInputError.UNSUPPORTED_CHARACTER.toUiMessage(ar)))
        assertEquals("CKB has at most 8 decimal places.",
            UiMessageText.resolve(AmountInputError.TOO_MANY_DECIMALS.toUiMessage(es)))
    }
}
