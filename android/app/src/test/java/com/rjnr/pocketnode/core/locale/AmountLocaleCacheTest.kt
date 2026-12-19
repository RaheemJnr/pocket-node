package com.rjnr.pocketnode.core.locale

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.util.Locale

/**
 * [LocalAmountLocale] is read in every list row; the `DecimalFormatSymbols` build behind it
 * runs once per platform locale, and the cached value is the one the builder would make.
 */
class AmountLocaleCacheTest {

    @Test
    fun `one locale builds once and answers the same instance`() {
        val es = Locale.forLanguageTag("es-ES")
        val first = cachedAmountLocale(es)
        assertSame(first, cachedAmountLocale(Locale.forLanguageTag("es-ES")))
        assertEquals(es.toAmountLocale(), first)
    }

    @Test
    fun `different locales keep their own symbols`() {
        val en = cachedAmountLocale(Locale.US)
        val es = cachedAmountLocale(Locale.forLanguageTag("es-ES"))
        assertEquals(".", en.decimalSeparator)
        assertEquals(",", es.decimalSeparator)
        assertNotEquals(en, es)
    }

    @Test
    fun `a missing locale falls back to the default instead of crashing`() {
        assertEquals(Locale.getDefault().toAmountLocale(), cachedAmountLocale(null))
    }
}
