package com.rjnr.pocketnode.core.format

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The DAO APC percentage, shared by both platforms. The point is the tie: rounding the binary
 * product `(apc * 100).roundToLong()` turns 1.005 (stored as 1.00499999...) into "1.00", while
 * the number the user would read, and the old `"%.2f"`, is "1.01".
 */
class PercentFormatTest {

    private val es = requireNotNull(AmountLocale.of(",", ".", "0"))
    private val arEg = requireNotNull(AmountLocale.of("٫", "٬", "٠"))

    @Test
    fun aDecimalTieRoundsHalfUpOnTheDigitsTheValuePrintsAs() {
        assertEquals("1.01", formatPercent(1.005, EN_US_AMOUNTS))
        assertEquals("2.46", formatPercent(2.455, EN_US_AMOUNTS))
        assertEquals("0.01", formatPercent(0.005, EN_US_AMOUNTS))
        assertEquals("1.13", formatPercent(1.125, EN_US_AMOUNTS))
        assertEquals("-1.01", formatPercent(-1.005, EN_US_AMOUNTS))
    }

    @Test
    fun belowTheTieRoundsDown() {
        assertEquals("1.00", formatPercent(1.0049, EN_US_AMOUNTS))
        assertEquals("0.00", formatPercent(0.0049, EN_US_AMOUNTS))
        assertEquals("0.00", formatPercent(0.0005, EN_US_AMOUNTS))
    }

    @Test
    fun ordinaryValues() {
        assertEquals("2.46", formatPercent(2.4567, EN_US_AMOUNTS))
        assertEquals("2.48", formatPercent(2.48, EN_US_AMOUNTS))
        assertEquals("0.00", formatPercent(0.0, EN_US_AMOUNTS))
        assertEquals("100.00", formatPercent(100.0, EN_US_AMOUNTS))
        assertEquals("1,234.57", formatPercent(1234.5678, EN_US_AMOUNTS))
    }

    @Test
    fun exponentFormsAreReadExactly() {
        assertEquals("0.00", formatPercent(2.5E-4, EN_US_AMOUNTS))
        assertEquals("0.01", formatPercent(5.0E-3, EN_US_AMOUNTS))
        assertEquals("12,000,000.00", formatPercent(1.2E7, EN_US_AMOUNTS))
    }

    @Test
    fun notLoadedReadsAsZeroAndHugeSaturates() {
        assertEquals("0.00", formatPercent(Double.NaN, EN_US_AMOUNTS))
        assertEquals("0.00", formatPercent(Double.POSITIVE_INFINITY, EN_US_AMOUNTS))
        assertEquals("0.00", formatPercent(Double.NEGATIVE_INFINITY, EN_US_AMOUNTS))
        assertEquals(Long.MAX_VALUE, percentHundredths(1.0E21))
    }

    @Test
    fun theLocaleDecimalAndDigitsAreUsed() {
        assertEquals("2,46", formatPercent(2.4567, es))
        assertEquals("1,01", formatPercent(1.005, es))
        assertEquals("٢٫٤٦", formatPercent(2.4567, arEg))
    }
}
