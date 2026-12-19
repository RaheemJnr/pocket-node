package com.rjnr.pocketnode.core.format

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The expected strings here are the output of the JVM `String.format("%.Nf", shannons / 1e8)`
 * this code replaced, captured from a JDK 22 run before the swap (#455). They are also the
 * mathematically correct HALF_UP rounding of the exact shannon value, which is the point:
 * the integer path owes no allegiance to double representation, so it gives the same answer
 * on Kotlin/Native, where `kotlin.math.round` breaks ties the other way.
 */
class DecimalTest {

    // --- the four rounding cases the Double path got wrong ---

    @Test
    fun roundsHalfUpAtTwoDecimals() {
        // 61.005 CKB
        assertEquals("61.01", formatFixedPoint(6_100_500_000L, 8, 2))
        // 12.345 CKB
        assertEquals("12.35", formatFixedPoint(1_234_500_000L, 8, 2))
    }

    @Test
    fun roundsHalfUpAtOneDecimal() {
        assertEquals("1.1", formatFixedPoint(1050L, 3, 1))
        assertEquals("1.3", formatFixedPoint(1250L, 3, 1))
    }

    @Test
    fun roundsAwayFromZeroOnTiesNotToEven() {
        // Ties-to-even (Math.rint, the JVM behaviour of kotlin.math.round) would give
        // "0.2" for both; HALF_UP gives 0.3 for the 0.25 tie.
        assertEquals("0.3", formatFixedPoint(250L, 3, 1))   // 0.25: HALF_EVEN would give 0.2
        assertEquals("0.5", formatFixedPoint(4500L, 4, 1))  // 0.45: HALF_EVEN would give 0.4
        assertEquals("0.2", formatFixedPoint(249L, 3, 1))   // below the tie, rounds down
    }

    // --- zero, smallest unit, sign ---

    @Test
    fun formatsZero() {
        assertEquals("0.00000000", formatFixedPoint(0L, 8, 8))
        assertEquals("0.00", formatFixedPoint(0L, 8, 2))
        assertEquals("0", formatFixedPoint(0L, 8, 0))
    }

    @Test
    fun formatsOneShannon() {
        assertEquals("0.00000001", formatFixedPoint(1L, 8, 8))
        // Rounded away entirely at coarser precision, but still a zero, not an error.
        assertEquals("0.00", formatFixedPoint(1L, 8, 2))
    }

    @Test
    fun formatsNegativeAmounts() {
        assertEquals("-61.01", formatFixedPoint(-6_100_500_000L, 8, 2))
        assertEquals("-0.00000001", formatFixedPoint(-1L, 8, 8))
        // Sign survives a magnitude that rounds to zero, as %f does.
        assertEquals("-0.00", formatFixedPoint(-1L, 8, 2))
    }

    @Test
    fun carriesRoundingAcrossTheDecimalPoint() {
        // 0.999 -> 1.00, i.e. the increment grows the integer part.
        assertEquals("1.00", formatFixedPoint(99_500_000L, 8, 2))
        assertEquals("10.0", formatFixedPoint(9_950L, 3, 1))
    }

    // --- Long extremes: the magnitude must never be negated ---

    @Test
    fun formatsLongMaxValue() {
        assertEquals("92233720368.54775807", formatFixedPoint(Long.MAX_VALUE, 8, 8))
        assertEquals("92233720368.55", formatFixedPoint(Long.MAX_VALUE, 8, 2))
    }

    @Test
    fun formatsLongMinValue() {
        assertEquals("-92233720368.54775808", formatFixedPoint(Long.MIN_VALUE, 8, 8))
        assertEquals("-92233720368.55", formatFixedPoint(Long.MIN_VALUE, 8, 2))
    }

    // --- shannonsToCkbString ---

    @Test
    fun stripsTrailingZerosForDustChangeMessages() {
        assertEquals("0", shannonsToCkbString(0L))
        assertEquals("60", shannonsToCkbString(6_000_000_000L))
        assertEquals("61.00000001", shannonsToCkbString(6_100_000_001L))
        assertEquals("0.00000001", shannonsToCkbString(1L))
        assertEquals("0.5", shannonsToCkbString(50_000_000L))
        assertEquals("-92233720368.54775808", shannonsToCkbString(Long.MIN_VALUE))
    }

    // --- formatCkbBalance ---

    @Test
    fun formatsAWalletBalanceWithTwoDecimalsAndGroupedThousands() {
        // The same output as the Android home card's "%,.2f CKB", minus the
        // trip through a Double.
        assertEquals("0.00", formatCkbBalance(0L, EN_US_AMOUNTS))
        assertEquals("61.00", formatCkbBalance(6_100_000_000L, EN_US_AMOUNTS))
        assertEquals("1,234.56", formatCkbBalance(123_456_000_000L, EN_US_AMOUNTS))
        assertEquals("12,345.60", formatCkbBalance(1_234_560_000_000L, EN_US_AMOUNTS))
        assertEquals("100.00", formatCkbBalance(10_000_000_000L, EN_US_AMOUNTS))
    }

    @Test
    fun roundsHalfAwayFromZeroLikeTheAndroidFormatter() {
        assertEquals("0.01", formatCkbBalance(500_000L, EN_US_AMOUNTS))
        assertEquals("0.00", formatCkbBalance(499_999L, EN_US_AMOUNTS))
    }

    @Test
    fun formatsBalancesPastTheDoublePrecisionLimit() {
        // 21 billion CKB, more than the whole supply, is 2.1e18 shannons: well
        // inside Long and well past 2^53, where a Double stops representing a
        // shannon exactly.
        assertEquals("21,000,000,000.00", formatCkbBalance(2_100_000_000_000_000_000L, EN_US_AMOUNTS))
        assertEquals("92,233,720,368.55", formatCkbBalance(Long.MAX_VALUE, EN_US_AMOUNTS))
    }

    @Test
    fun keepsTheSignOnANegativeBalance() {
        assertEquals("-61.00", formatCkbBalance(-6_100_000_000L, EN_US_AMOUNTS))
    }

    @Test
    fun takesItsSeparatorsFromTheLocale() {
        assertEquals(
            "12.345,60",
            formatCkbBalance(1_234_560_000_000L, requireNotNull(AmountLocale.of(",", ".", "0"))),
        )
    }

    // ---- formatCkbAmount ----

    @Test
    fun anAmountKeepsTwoDecimalsAndGroupsThousands() {
        assertEquals("61.00", formatCkbAmount(6_100_000_000L, EN_US_AMOUNTS))
        assertEquals("12,345.60", formatCkbAmount(1_234_560_000_000L, EN_US_AMOUNTS))
    }

    /**
     * The point of the 2-to-8 window: a thousand-shannon fee has to stay
     * visible on the same sheet as a round amount, so neither is padded to the
     * other's width.
     */
    @Test
    fun anAmountShowsAsManyDecimalsAsItActuallyHas() {
        assertEquals("0.00001", formatCkbAmount(1_000L, EN_US_AMOUNTS))
        assertEquals("60.999995", formatCkbAmount(6_099_999_500L, EN_US_AMOUNTS))
        assertEquals("0.00000001", formatCkbAmount(1L, EN_US_AMOUNTS))
    }

    @Test
    fun anAmountIsExactPastTheDoublePrecisionLimit() {
        assertEquals("21,000,000,000.00", formatCkbAmount(2_100_000_000_000_000_000L, EN_US_AMOUNTS))
    }

    // ---- formatCkbFixed ----

    @Test
    fun aFixedWidthAmountPadsToTheRequestedDecimals() {
        assertEquals("0.001000", formatCkbFixed(100_000L, decimals = 6, locale = EN_US_AMOUNTS))
        assertEquals("0.000000", formatCkbFixed(0L, decimals = 6, locale = EN_US_AMOUNTS))
        assertEquals("61", formatCkbFixed(6_100_000_000L, decimals = 0, locale = EN_US_AMOUNTS))
    }

    // ---- ckbToShannons ----

    @Test
    fun aTypedAmountBecomesShannons() {
        assertEquals(6_100_000_000L, ckbToShannons("61"))
        assertEquals(6_150_000_000L, ckbToShannons("61.5"))
        assertEquals(1L, ckbToShannons("0.00000001"))
        assertEquals(50_000_000L, ckbToShannons(".5"))
        assertEquals(6_100_000_000L, ckbToShannons("61."))
        assertEquals(0L, ckbToShannons("0"))
    }

    @Test
    fun excessPrecisionAndWhitespaceAreRejectedWithoutChangingTheAmount() {
        listOf("1.000000009", "1.9999999999", "1.000000000", "  61  ", "61\n").forEach {
            assertNull(ckbToShannons(it), it)
        }
    }

    @Test
    fun anythingThatIsNotAnAmountAnswersNull() {
        assertNull(ckbToShannons(""))
        assertNull(ckbToShannons("."))
        assertNull(ckbToShannons("61.5.5"))
        assertNull(ckbToShannons("-61"))
        assertNull(ckbToShannons("6e1"))
        assertNull(ckbToShannons("1,000"))
        assertNull(ckbToShannons("abc"))
    }

    /**
     * ASCII `0`-`9` only. `Char.isDigit` also answers true for these, and the
     * refusal should come from the rule rather than from `toLongOrNull`
     * happening to choke on them.
     */
    @Test
    fun digitsOutsideAsciiAreNotAmounts() {
        assertNull(ckbToShannons("\u0666\u0661"))   // Arabic-Indic 61
        assertNull(ckbToShannons("\uFF16\uFF11"))   // fullwidth 61
        assertNull(ckbToShannons("\u0967\u0966"))   // Devanagari 10
    }

    /**
     * Past `Long.MAX_VALUE` shannons there is no answer, and a wrapped one
     * would be a send for a completely different amount.
     */
    @Test
    fun maxAndDepositTextRoundTripsEveryShannonAboveDoublePrecision() {
        listOf(9_007_199_254_740_993L, 2_100_000_000_000_000_001L, Long.MAX_VALUE).forEach {
            val text = formatCkbForInput(it, EN_US_AMOUNTS)
            assertEquals(AmountParse.Value(it), parseCkbAmount(text, EN_US_AMOUNTS))
            assertEquals(it, ckbToShannons(formatCkbMachine(it)))
        }
    }

    @Test
    fun anAmountTooLargeForALongAnswersNull() {
        assertEquals(Long.MAX_VALUE, ckbToShannons("92233720368.54775807"))
        assertEquals(Long.MAX_VALUE, ckbToShannons("00092233720368.54775807"))
        assertEquals(0L, ckbToShannons("000.00000000"))
        assertNull(ckbToShannons("92233720368.54775808"))
        assertNull(ckbToShannons("100000000000000000000"))
    }

    // --- formatCkbBalanceNeverUp ---

    @Test
    fun balanceNeverUpFloorsInsteadOfRoundingUp() {
        assertEquals("99.99", formatCkbBalanceNeverUp(9_999_900_000L))
        assertEquals("99.99", formatCkbBalanceNeverUp(9_999_999_999L))
        assertEquals("9,899.99", formatCkbBalanceNeverUp(989_999_999_999L))
        assertEquals("0.00", formatCkbBalanceNeverUp(900_000L))
        assertEquals("0.00", formatCkbBalanceNeverUp(999_999L))
        assertEquals("0.01", formatCkbBalanceNeverUp(1_000_000L))
    }

    @Test
    fun balanceNeverUpLeavesExactValuesUnchanged() {
        assertEquals("0.00", formatCkbBalanceNeverUp(0L))
        assertEquals("61.00", formatCkbBalanceNeverUp(6_100_000_000L))
        assertEquals("1,234.56", formatCkbBalanceNeverUp(123_456_000_000L))
        assertEquals("21,000,000,000.00", formatCkbBalanceNeverUp(2_100_000_000_000_000_000L))
    }

    @Test
    fun balanceNeverUpDiffersFromRoundedFormatter() {
        // 0.005 rounds up to 0.01 in formatCkbBalance; the never-up form stays 0.00.
        assertEquals("0.01", formatCkbBalance(500_000L))
        assertEquals("0.00", formatCkbBalanceNeverUp(500_000L))
    }
}
