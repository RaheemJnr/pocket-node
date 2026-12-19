package com.rjnr.pocketnode.ui.screens.dao

import com.rjnr.pocketnode.core.format.AmountInputError
import com.rjnr.pocketnode.core.locale.toAmountLocale
import com.rjnr.pocketnode.ui.screens.dao.components.DepositAmountInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

/** The DAO deposit sheet's amount field, under the device's number symbols. */
class DepositAmountInputTest {

    private val es = Locale.forLanguageTag("es-ES").toAmountLocale()
    private val ru = Locale.forLanguageTag("ru-RU").toAmountLocale()
    private val en = Locale.forLanguageTag("en-US").toAmountLocale()
    private val ar = Locale.forLanguageTag("ar-EG").toAmountLocale()

    @Test
    fun `es - Max writes the comma separator and parses back exactly`() {
        val input = DepositAmountInput().max(123_450_000_000L, es)
        assertEquals("1234,5", input.text)
        assertEquals(123_450_000_000L, input.shannons(es))
        val huge = DepositAmountInput().max(9_007_199_254_740_993L, es)
        assertEquals("90071992,54740993", huge.text)
        assertEquals(9_007_199_254_740_993L, huge.shannons(es))
    }

    @Test
    fun `es - comma accepted, dot and grouped refused with the previous text kept`() {
        val typed = DepositAmountInput().edit("102,5", es)
        assertEquals("102,5", typed.text)
        assertEquals(10_250_000_000L, typed.shannons(es))
        assertNull(typed.error)

        val dot = typed.edit("1.5", es)
        assertEquals("102,5", dot.text)
        assertEquals(AmountInputError.GROUPING_NOT_ALLOWED, dot.error)
        assertEquals(10_250_000_000L, dot.shannons(es))

        val grouped = typed.edit("1.000", es)
        assertEquals("102,5", grouped.text)
        assertEquals(AmountInputError.GROUPING_NOT_ALLOWED, grouped.error)

        // The next accepted edit clears the message.
        assertNull(dot.edit("102,", es).error)
    }

    @Test
    fun `ru - dot is the wrong separator`() {
        val input = DepositAmountInput().edit("1.5", ru)
        assertEquals("", input.text)
        assertEquals(AmountInputError.WRONG_SEPARATOR, input.error)
    }

    @Test
    fun `full-width and native digits are accepted and kept as typed`() {
        val fullWidth = DepositAmountInput().edit("１０２，５", es)
        assertEquals("１０２，５", fullWidth.text)
        assertEquals(10_250_000_000L, fullWidth.shannons(es))
        val native = DepositAmountInput().edit("١٠٢٫٥", ar)
        assertEquals("١٠٢٫٥", native.text)
        assertEquals(10_250_000_000L, native.shannons(ar))
        assertEquals("١٢٣٤٫٥", DepositAmountInput().max(123_450_000_000L, ar).text)
    }

    @Test
    fun `a separator-only draft the new locale refuses is cleared, one it accepts is kept`() {
        assertEquals(DepositAmountInput(), DepositAmountInput().edit(".", en).relocalized(es))
        assertEquals(",", DepositAmountInput().edit(",", ru).relocalized(es).text)
    }

    @Test
    fun `Deposit is disabled while a refused-edit message shows`() {
        val max = 1_000_00000000L
        val valid = DepositAmountInput().edit("102,5", es)
        assertEquals(true, valid.canDeposit(es, max))
        val refused = valid.edit("1.5", es)
        assertEquals(10_250_000_000L, refused.shannons(es))
        assertEquals(false, refused.canDeposit(es, max))
        assertEquals(true, refused.edit("102,5", es).canDeposit(es, max))
        assertEquals(false, DepositAmountInput().edit("101", es).canDeposit(es, max))
        assertEquals(false, DepositAmountInput().edit("102,5", es).canDeposit(es, 100_00000000L))
    }

    @Test
    fun `the message is not saved, so a restored or reopened sheet starts without it`() {
        val refused = DepositAmountInput().edit("102,5", es).edit("1.5", es)
        val restored = with(DepositAmountInput.Saver) {
            val saved = androidx.compose.runtime.saveable.SaverScope { true }.save(refused)!!
            restore(saved)!!
        }
        assertEquals("102,5", restored.text)
        assertEquals(10_250_000_000L, restored.lastShannons)
        assertNull(restored.error)
        // A locale change also drops a message that named the old separator.
        assertNull(refused.relocalized(es).error)
    }

    @Test
    fun `a locale change re-renders the same value`() {
        val en1 = DepositAmountInput().edit("102.5", en)
        val es1 = en1.relocalized(es)
        assertEquals("102,5", es1.text)
        assertEquals(10_250_000_000L, es1.shannons(es))
        // Unchanged when the text already reads the same.
        val whole = DepositAmountInput().edit("102", en)
        assertEquals(whole, whole.relocalized(es))
    }
}
