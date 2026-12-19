package com.rjnr.pocketnode.ui.screens.dao

import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.core.format.formatCkbBalance
import com.rjnr.pocketnode.core.format.formatCkbFixed
import com.rjnr.pocketnode.ui.screens.dao.components.estimatedDaoRewardShannons
import com.rjnr.pocketnode.ui.screens.dao.components.formatApcPercent
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

/**
 * The DAO screens format through the shared locale formatters: the overview,
 * dialogs and earnings use [formatCkbBalance], the deposit card's full-precision
 * amount uses [formatCkbFixed] with eight digits. These pins are the en-US
 * outputs the old Double formatters gave, now integer-exact.
 */
class DaoFormatTest {

    private val enUs = AmountLocale.of(".", ",", "0")!!
    private val esEs = AmountLocale.of(",", ".", "0")!!

    private fun formatCkb(shannons: Long) = formatCkbBalance(shannons, enUs)
    private fun formatCkbFull(shannons: Long) = formatCkbFixed(shannons, 8, enUs)

    // -- balance form (2 decimal places, thousand separators) --

    @Test
    fun `formatCkb returns 0_00 for zero shannons`() {
        assertEquals("0.00", formatCkb(0L))
    }

    @Test
    fun `formatCkb returns 1_00 for one CKB`() {
        assertEquals("1.00", formatCkb(100_000_000L))
    }

    @Test
    fun `formatCkb returns 102_00 for min deposit`() {
        assertEquals("102.00", formatCkb(10_200_000_000L))
    }

    @Test
    fun `formatCkb truncates to 2 decimal places`() {
        // 123,456,789 shannons = 1.23456789 CKB → "1.23"
        assertEquals("1.23", formatCkb(123_456_789L))
    }

    @Test
    fun `formatCkb rounds sub-shannon amounts to zero`() {
        assertEquals("0.00", formatCkb(1L))
    }

    @Test
    fun `formatCkb handles large amounts with thousand separators`() {
        assertEquals("10,000.00", formatCkb(1_000_000_000_000L))
    }

    @Test
    fun `formatCkb rounds up at midpoint`() {
        assertEquals("1.01", formatCkb(100_500_000L))
    }

    // -- full form (8 decimal places, thousand separators) --

    @Test
    fun `formatCkbFull returns 0_00000000 for zero shannons`() {
        assertEquals("0.00000000", formatCkbFull(0L))
    }

    @Test
    fun `formatCkbFull returns full precision`() {
        // 19413969478266 shannons = 194,139.69478266 CKB
        assertEquals("194,139.69478266", formatCkbFull(19_413_969_478_266L))
    }

    @Test
    fun `formatCkbFull shows thousand separators`() {
        // 1,000,000,000,000 shannons = 10,000 CKB
        assertEquals("10,000.00000000", formatCkbFull(1_000_000_000_000L))
    }

    @Test
    fun `formatCkbFull is exact above 2^53 shannons where a Double is not`() {
        assertEquals("90,071,992.54740993", formatCkbFull(9_007_199_254_740_993L))
    }

    // -- deposit sheet rewards and APC --

    @Test
    fun `reward estimate is the APC share of the amount in whole shannons`() {
        // 50,000 CKB at 2.4% a year: 100 CKB a month, 1,200 CKB a year.
        assertEquals(10_000_000_000L, estimatedDaoRewardShannons(5_000_000_000_000L, 2.4, months = 1))
        assertEquals(120_000_000_000L, estimatedDaoRewardShannons(5_000_000_000_000L, 2.4, months = 12))
        assertEquals("1,200.0000", formatCkbFixed(120_000_000_000L, 4, enUs))
    }

    @Test
    fun `reward estimate with an APC not loaded yet is zero, not a crash`() {
        assertEquals(0L, estimatedDaoRewardShannons(5_000_000_000_000L, Double.NaN, months = 12))
    }

    @Test
    fun `reward estimate with an infinite APC is zero, not 92 billion CKB`() {
        assertEquals(0L, estimatedDaoRewardShannons(1_000_000_000L, Double.POSITIVE_INFINITY, months = 12))
        assertEquals(0L, estimatedDaoRewardShannons(1_000_000_000L, Double.NEGATIVE_INFINITY, months = 1))
    }

    @Test
    fun `APC reads with the locale decimal`() {
        assertEquals("2.46", formatApcPercent(2.4567, enUs))
        assertEquals("2,46", formatApcPercent(2.4567, esEs))
        assertEquals("0.00", formatApcPercent(Double.NaN, enUs))
    }

    /** 1.005 is stored as 1.00499999...; the binary product rounded it to "1.00". */
    @Test
    fun `an APC on a decimal tie rounds half up like the old percent format`() {
        assertEquals("1.01", formatApcPercent(1.005, enUs))
        assertEquals("1,01", formatApcPercent(1.005, esEs))
        assertEquals(String.format(Locale.US, "%.2f", 1.005), formatApcPercent(1.005, enUs))
        assertEquals("2.46", formatApcPercent(2.455, enUs))
    }
}
