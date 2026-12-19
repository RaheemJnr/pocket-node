package com.rjnr.pocketnode.core.format

import kotlin.math.roundToLong

/**
 * Fixed-point decimal formatting for commonMain, where `java.util.Formatter` and
 * `java.math.BigDecimal` do not exist (#455).
 *
 * Everything here works on the exact integer value (shannons, confirmations) and never on a
 * `Double`: `kotlin.math.round` ties differently per platform (JVM rounds half to even via
 * `Math.rint`, Kotlin/Native rounds half away from zero), and pre-multiplying a `Double` by a
 * power of ten reintroduces binary representation error. Integer digits give one answer on
 * every target, and it is the answer `String.format("%.Nf", …)` used to give.
 *
 * Two kinds of surface, kept apart by signature (D-M4-3):
 *
 * - **Human** text (balances, amounts, fees, fiat, amount fields) is locale-aware. Every human
 *   formatter takes an [AmountLocale] with no default, so each caller states which locale it
 *   renders for: the platform builds one from the device's number symbols. There is no
 *   no-locale overload to fall back on.
 * - **Machine** text (exception and log messages, CSV, cache values, any future QR or URI
 *   amount) is fixed: ".", no grouping, ASCII digits, through [formatCkbMachine], read back
 *   exactly by [ckbToShannons]. It never depends on the device locale.
 */

/**
 * Renders [value] scaled by 10^-[scaleDigits] with exactly [decimals] fraction digits,
 * rounding half away from zero (`RoundingMode.HALF_UP`, what `%f` applied).
 *
 * e.g. `formatFixedPoint(6_100_500_000, scaleDigits = 8, decimals = 2)` -> `"61.01"`.
 *
 * Safe for every [Long] including `MIN_VALUE`: the magnitude is taken from `toString()`,
 * so nothing is ever negated.
 */
internal fun formatFixedPoint(value: Long, scaleDigits: Int, decimals: Int): String {
    require(scaleDigits >= 0) { "scaleDigits must be >= 0" }
    require(decimals in 0..scaleDigits) { "decimals must be in 0..$scaleDigits" }

    val magnitude = value.toString().removePrefix("-")
    // One guaranteed integer digit in front of the scaled fraction digits.
    val padded = magnitude.padStart(scaleDigits + 1, '0')
    val fractionStart = padded.length - scaleDigits

    val kept = padded.substring(0, fractionStart + decimals)
    val discarded = padded.substring(fractionStart + decimals)
    // HALF_UP only ever depends on the first discarded digit: below 5 rounds down, 5 and
    // above rounds away from zero (a tie included).
    val rounded = if (discarded.isNotEmpty() && discarded[0] >= '5') incrementDigits(kept) else kept

    val whole = rounded.dropLast(decimals).trimStart('0').ifEmpty { "0" }
    val fraction = rounded.takeLast(decimals)
    val sign = if (value < 0) "-" else ""
    return if (decimals == 0) "$sign$whole" else "$sign$whole.$fraction"
}

/**
 * [shannons] as CKB in machine format: trailing fraction zeros trimmed, ".", no grouping,
 * ASCII digits. For exception and log text, CSV-like output and any future QR or URI
 * amount, never for a human surface. [ckbToShannons] reads it back exactly.
 */
fun formatCkbMachine(shannons: Long): String = shannonsToCkbString(shannons)

/**
 * Exact shannons -> CKB string with trailing fraction zeros stripped, i.e. the
 * `BigDecimal(shannons).divide(BigDecimal(100_000_000)).stripTrailingZeros().toPlainString()`
 * this replaces.
 */
internal fun shannonsToCkbString(shannons: Long): String =
    formatFixedPoint(shannons, scaleDigits = 8, decimals = 8)
        .trimEnd('0')
        .trimEnd('.')

/**
 * A wallet balance as the home screen shows it: exactly two fraction digits and
 * grouped thousands, e.g. `1_234_560_000_000` -> `"12,345.60"`.
 *
 * The same output as the Android home card's
 * `String.format(Locale.US, "%,.2f CKB", balanceCkb)`, minus its trip through a
 * `Double`. 21 billion CKB is 2.1e18 shannons, comfortably inside `Long` but
 * well past the 2^53 where a `Double` stops representing shannons exactly, so
 * the balance is formatted from the integer all the way down.
 *
 * [groupSeparator] and [decimalSeparator] are parameters rather than a locale
 * lookup: `commonMain` has no locale API, and the wallet renders one canonical
 * form today. A platform that wants its own can pass them.
 */
fun formatCkbBalance(
    shannons: Long,
    groupSeparator: String = ",",
    decimalSeparator: String = ".",
): String = grouped(
    formatFixedPoint(shannons, scaleDigits = 8, decimals = 2),
    groupSeparator,
    decimalSeparator,
)

/**
 * A balance as the wallet shows it: [formatCkbBalance], but FLOORED to the
 * hundredth instead of rounded half up, so a displayed balance is never more
 * than the wallet holds (9,899.99999 CKB reads `9,899.99`, not `9,900.00`).
 * Only for balances; amounts, fees and transaction values keep their exact
 * formatting.
 */
fun formatCkbBalanceNeverUp(
    shannons: Long,
    groupSeparator: String = ",",
    decimalSeparator: String = ".",
): String {
    val hundredth = 1_000_000L
    // Floor (not truncate) so a negative figure also moves away from zero;
    // clamped so flooring Long.MIN_VALUE cannot overflow.
    val safe = maxOf(shannons, Long.MIN_VALUE + hundredth)
    val floored = safe - (((safe % hundredth) + hundredth) % hundredth)
    return formatCkbBalance(floored, groupSeparator, decimalSeparator)
}

/**
 * An amount as the send review sheet shows it: grouped thousands and between
 * two and eight fraction digits, e.g. `6_100_000_000` -> `"61.00"` and
 * `1_000` -> `"0.00001"`.
 *
 * The Android `SendReviewSheet.formatReviewCkb`, integer-exact and shared.
 * Two digits minimum so a whole-number amount reads as money rather than as a
 * count; eight maximum so a fee of a thousand shannons is still visible rather
 * than rounded to `0.00`. Trailing zeros past the second digit are dropped,
 * which is why a fee and a round amount can show different widths on the same
 * sheet: each is shown to the precision it actually has.
 */
fun formatCkbAmount(
    shannons: Long,
    groupSeparator: String = ",",
    decimalSeparator: String = ".",
): String {
    val full = formatFixedPoint(shannons, scaleDigits = 8, decimals = 8)
    val whole = full.substringBefore('.')
    // Never below two digits, so "61" is "61.00" rather than "61".
    val fraction = full.substringAfter('.').trimEnd('0').padEnd(2, '0')
    return "$whole.$fraction"
}

/** Exact machine form with trailing zeros trimmed but never below two fraction digits. */
private fun minTwoDecimals(shannons: Long): String {
    val full = formatFixedPoint(shannons, scaleDigits = 8, decimals = 8)
    val whole = full.substringBefore('.')
    val fraction = full.substringAfter('.').trimEnd('0').padEnd(2, '0')
    return "$whole.$fraction"
}

// --- Locale-aware human formatters (D-M4-3) ---
//
// Each is integer-exact on top of [formatFixedPoint], uses the locale's decimal separator and
// renders digits from its zero digit. None has a default locale: every caller chooses.
//
// Grouping rule: the whole part is grouped in threes only when the output always carries
// fraction digits. Grouped text with no fraction ("1.000" in es-ES) is a valid whole number in
// a locale whose decimal is that grouping character (1 CKB in en-US), so a formatter that can
// print no fraction never groups. With a fraction present, the decimal separator of one locale
// is always an error in a locale with a different decimal, so grouped text can only be refused,
// never read as another value.

/**
 * A wallet balance in [locale]: exactly two fraction digits (HALF_UP), grouped, e.g.
 * `1_234_560_000_000` -> `"12,345.60"` in en-US and `"12.345,60"` in es-ES.
 */
fun formatCkbBalance(shannons: Long, locale: AmountLocale): String =
    localized(formatFixedPoint(shannons, scaleDigits = 8, decimals = 2), locale, group = true)

/**
 * [formatCkbBalance] for a balance on screen, in [locale], FLOORED to the hundredth so the text is
 * never more than the wallet holds (9,899.99999 CKB reads `9,899.99`, not `9,900.00`). Grouping and
 * separators are still the locale's. The exact figure stays one tap away on the DAO screen and in
 * transaction details. Floors rather than truncates so a negative figure also moves away from zero.
 */
fun formatCkbBalanceNeverUp(shannons: Long, locale: AmountLocale): String {
    val hundredth = 1_000_000L
    val safe = maxOf(shannons, Long.MIN_VALUE + hundredth)
    val floored = safe - (((safe % hundredth) + hundredth) % hundredth)
    return formatCkbBalance(floored, locale)
}

/**
 * An amount as the review sheets show it, in [locale]: grouped, exact, between two and eight
 * fraction digits (trailing zeros past the second dropped), e.g. `6_100_000_000` -> `"61.00"`
 * and `1_000` -> `"0.00001"` in en-US.
 */
fun formatCkbAmount(shannons: Long, locale: AmountLocale): String =
    localized(minTwoDecimals(shannons), locale, group = true)

/**
 * [shannons] as CKB with exactly [decimals] fraction digits (HALF_UP) in [locale]. Grouped when
 * [decimals] > 0; with no fraction digits it is never grouped (see the grouping rule above).
 */
fun formatCkbFixed(shannons: Long, decimals: Int, locale: AmountLocale): String =
    localized(formatFixedPoint(shannons, scaleDigits = 8, decimals = decimals), locale, group = decimals > 0)

/**
 * The fee form of #497 in [locale]: trailing zeros trimmed, exact, **never grouped** (a whole
 * number has no fraction to make grouping safe). The send review sheet and the transaction
 * detail sheet both call this one function so they cannot diverge.
 */
fun formatCkbTrimmed(shannons: Long, locale: AmountLocale): String =
    localized(shannonsToCkbString(shannons), locale, group = false)

/**
 * [shannons] as text for an amount field (Max, retry prefill, re-render after a locale
 * change): trimmed, **no grouping**, the locale's decimal separator and digits.
 * `parseCkbAmount(formatCkbForInput(v, locale), locale)` is always `Value(v)`.
 *
 * @throws IllegalArgumentException when [shannons] is negative: an amount field never holds
 *   a sign, so a negative value is a caller bug, not something to render.
 */
fun formatCkbForInput(shannons: Long, locale: AmountLocale): String {
    require(shannons >= 0) { "formatCkbForInput needs a non-negative amount" }
    return localized(shannonsToCkbString(shannons), locale, group = false)
}

/**
 * A percentage (the DAO APC) with exactly two fraction digits in [locale], grouped, e.g.
 * `2.4567` -> `"2.46"` in en-US and `"2,46"` in es-ES. NaN or infinite (not loaded yet) reads
 * as zero.
 *
 * Rounds HALF_UP on the value's shortest decimal form, the digits `toString()` prints, not on
 * the binary product: `(1.005 * 100).roundToLong()` is 100 because 1.005 is stored as
 * 1.00499999..., while a reader of "1.005" expects 1.01, which is also what `"%.2f"` printed.
 */
fun formatPercent(percent: Double, locale: AmountLocale): String =
    localized(formatFixedPoint(percentHundredths(percent), scaleDigits = 2, decimals = 2), locale, group = true)

/**
 * [percent] in hundredths, HALF_UP on its shortest decimal form (see [formatPercent]). Zero for
 * NaN or infinity; values too large for a `Long` of hundredths saturate.
 */
internal fun percentHundredths(percent: Double): Long {
    if (percent.isNaN() || percent.isInfinite()) return 0L
    // Shortest round-trip form on every target, e.g. "1.005", "-2.5E-4", "1.0E21".
    val text = percent.toString()
    val negative = text.startsWith("-")
    val unsigned = text.removePrefix("-")
    val mantissa = unsigned.substringBefore('E').substringBefore('e')
    val exponent = unsigned.substringAfter('E', unsigned.substringAfter('e', "0")).toInt()
    val whole = mantissa.substringBefore('.')
    val fraction = mantissa.substringAfter('.', "")
    // digits * 10^(exponent - fraction.length) is the exact decimal value of the shortest form.
    val digits = (whole + fraction).trimStart('0').ifEmpty { return 0L }
    val pointShift = exponent - fraction.length + 2 // + 2: hundredths
    val scaled: String
    val roundUp: Boolean
    if (pointShift >= 0) {
        scaled = digits + "0".repeat(pointShift)
        roundUp = false
    } else {
        val keep = digits.length + pointShift
        scaled = if (keep > 0) digits.substring(0, keep) else "0"
        val firstDropped = if (keep >= 0) digits[keep] else '0'
        roundUp = firstDropped >= '5'
    }
    // More than 18 digits of hundredths cannot be a percentage worth showing; saturate.
    val magnitude = scaled.toLongOrNull()?.let { if (roundUp && it < Long.MAX_VALUE) it + 1 else it } ?: Long.MAX_VALUE
    return if (negative) -magnitude else magnitude
}

/**
 * A fiat value in cents as two fraction digits, grouped, in [locale]. The currency template
 * ("≈ $%s USD") stays in the platform string resource. Get the cents from [fiatCents].
 */
fun formatFiatCents(cents: Long, locale: AmountLocale): String =
    localized(formatFixedPoint(cents, scaleDigits = 2, decimals = 2), locale, group = true)

/**
 * The fiat value of [shannons] at [price] (fiat per CKB) in whole cents:
 * `(shannons.toDouble() / 1e8 * price * 100).roundToLong()`, the same expression on every
 * platform. Null when the price is NaN, infinite or negative, when [shannons] is negative, or
 * when the result does not fit in a `Long`.
 *
 * This price product is the one place a `Double` is allowed near an amount: the price itself
 * arrives as a floating-point number and the result is an estimate. `roundToLong` rounds ties
 * toward positive infinity on every target.
 */
fun fiatCents(shannons: Long, price: Double): Long? {
    if (shannons < 0 || price.isNaN() || price.isInfinite() || price < 0.0) return null
    val cents = shannons.toDouble() / 1e8 * price * 100
    // 2^63 as a Double; anything at or above it would saturate instead of fitting.
    if (cents.isNaN() || cents >= 9.223372036854775807E18) return null
    return cents.roundToLong()
}

/**
 * A CKB amount as the user typed it, in shannons, or null if it is not a CKB
 * amount at all.
 *
 * The money path's only string-to-integer step, so it never goes near a
 * floating-point type: the digits are concatenated and parsed once as a
 * `Long`. `0.1 + 0.2` is the reason, and so is the fact that a `Double`
 * stops representing shannons exactly somewhere around 90 million CKB (#321).
 *
 * Accepts only ASCII `0`-`9` and one optional `.`, with at most eight
 * fraction digits. Leading `.5` and trailing `61.` are numeric; empty text
 * and `.` alone are mid-entry states, not amounts. Whitespace, signs, exponent,
 * grouping, localized digits/separators, excess precision (even zero digits)
 * and Long overflow return null. Nothing is stripped, rounded or truncated.
 * Input uses this locale-independent form on both platforms; zero/minimum-send
 * rules belong to business validation, separate from this grammar.
 */
fun ckbToShannons(text: String): Long? {
    if (text.isEmpty()) return null
    if (text.count { it == '.' } > 1) return null
    if (!text.all { it in '0'..'9' || it == '.' }) return null

    val whole = text.substringBefore('.')
    val rawFraction = if (text.contains('.')) text.substringAfter('.') else ""
    if (whole.isEmpty() && rawFraction.isEmpty()) return null
    if (rawFraction.length > 8) return null

    val fraction = rawFraction.padEnd(8, '0')
    return (whole + fraction).toLongOrNull()
}

/** Groups the whole part of an already-formatted fixed-point string. */
private fun grouped(fixed: String, groupSeparator: String, decimalSeparator: String): String {
    val negative = fixed.startsWith("-")
    val unsigned = if (negative) fixed.substring(1) else fixed
    val whole = unsigned.substringBefore('.')
    val fraction = unsigned.substringAfter('.', missingDelimiterValue = "")
    val group = buildString {
        whole.forEachIndexed { index, digit ->
            if (index > 0 && (whole.length - index) % 3 == 0) append(groupSeparator)
            append(digit)
        }
    }
    return (if (negative) "-" else "") + group +
        if (fraction.isEmpty()) "" else decimalSeparator + fraction
}

/**
 * Renders a machine fixed-point string ("-1234.5", ASCII, ".") in [locale]: optional grouping
 * of the whole part, the locale decimal separator, and digits from its zero digit. The sign
 * stays ASCII "-".
 */
internal fun localized(fixed: String, locale: AmountLocale, group: Boolean): String {
    val separated = grouped(
        fixed,
        if (group) locale.groupingSeparator else "",
        locale.decimalSeparator,
    )
    val zero = locale.nativeZero ?: return separated
    return buildString(separated.length) {
        for (c in separated) append(if (c in '0'..'9') zero + (c - '0') else c)
    }
}

/** Adds one to a decimal digit string, growing it on overflow ("99" -> "100"). */
private fun incrementDigits(digits: String): String {
    val chars = digits.toCharArray()
    for (i in chars.indices.reversed()) {
        if (chars[i] == '9') {
            chars[i] = '0'
        } else {
            chars[i] = chars[i] + 1
            return chars.concatToString()
        }
    }
    return "1" + chars.concatToString()
}
