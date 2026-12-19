package com.rjnr.pocketnode.core.format

/** The outcome of reading a typed or pasted CKB amount with [parseCkbAmount]. */
sealed interface AmountParse {
    /** A CKB amount, exact in shannons. Zero and minimum-send rules are business validation. */
    data class Value(val shannons: Long) : AmountParse

    /** Nothing but edge whitespace: a valid mid-entry state, not payable. */
    data object Empty : AmountParse

    /** The locale's decimal separator alone: a valid mid-entry state, not payable. */
    data object Incomplete : AmountParse

    /** Not an amount; [error] is a key each platform maps to its own copy. */
    data class Invalid(val error: AmountInputError) : AmountParse
}

/**
 * Why a text is not an amount. Shared code returns keys only; each platform maps them to
 * localized copy and passes `AmountLocale.decimalSeparator` where the copy names it.
 */
enum class AmountInputError {
    WRONG_SEPARATOR,
    GROUPING_NOT_ALLOWED,
    MULTIPLE_DECIMAL_SEPARATORS,
    TOO_MANY_DECIMALS,
    SIGN_NOT_ALLOWED,
    UNSUPPORTED_CHARACTER,
    TOO_LARGE,
}

/** The shannons of a [AmountParse.Value], or null for every other outcome. A Swift convenience. */
fun AmountParse.shannonsOrNull(): Long? = (this as? AmountParse.Value)?.shannons

private const val MAX_FRACTION_DIGITS = 8

/**
 * Step 1: trimmed from the edges only, never from inside the digits. Whitespace, plus the
 * invisible format marks a paste from right-to-left text carries (zero-width space, LRM, RLM,
 * Arabic letter mark, the bidi isolates and the byte order mark). Inside the text all of
 * these except the grouping-like spaces stay [AmountInputError.UNSUPPORTED_CHARACTER].
 */
private val EDGE_TRIM = setOf(
    '\u0020', '\u0009', '\u000A', '\u000D', '\u00A0', '\u202F', '\u2009', '\u3000',
    '\u200B', '\u200E', '\u200F', '\u061C', '\u2066', '\u2067', '\u2068', '\u2069', '\uFEFF',
)

/** Step 4: decimal-like marks. Any of these that is not the locale decimal is never reinterpreted. */
private val SEPARATOR_LIKE = setOf('.', ',', '\u066B', '\u066C')

/** Step 4: grouping-like characters inside the digits. */
private val GROUPING_LIKE = setOf('\u0020', '\u00A0', '\u202F', '\u2009', '\'', '\u2019', '\u02BC')

/** Step 4: plus and minus signs, ASCII, math, small and full-width forms. */
private val SIGNS = setOf('-', '+', '\u2212', '\uFE63', '\uFF0B', '\uFF0D')

/**
 * Steps 1 and 2 of [parseCkbAmount] on their own: [text] with the edge whitespace and format
 * marks trimmed, and full-width digits and separators and [locale]'s native digits mapped to
 * ASCII. Nothing else is changed, so every error the parser reports is still visible.
 *
 * Idempotent, and `parseCkbAmount(normalizeAmountInput(t, l), l) == parseCkbAmount(t, l)`.
 *
 * This is for parsing only. An amount field keeps exactly what the user typed (native digits,
 * full-width forms, a trailing newline from a paste); a platform parses a normalised copy and
 * never writes it back into the field, which would rewrite the user's digits and can break an
 * IME composition in progress.
 */
fun normalizeAmountInput(text: String, locale: AmountLocale): String {
    // 1. Edge trim.
    val trimmed = text.trim { it in EDGE_TRIM }

    // 2. Exact digit and full-width normalisation.
    val nativeZero = locale.nativeZero
    return buildString(trimmed.length) {
        for (c in trimmed) {
            append(
                when {
                    c in '\uFF10'..'\uFF19' -> '0' + (c - '\uFF10')
                    c == '\uFF0E' -> '.'
                    c == '\uFF0C' -> ','
                    nativeZero != null && c in nativeZero..(nativeZero + 9) -> '0' + (c - nativeZero)
                    else -> c
                },
            )
        }
    }
}

/**
 * Reads [text] as a CKB amount written with [locale]'s decimal separator. It never guesses:
 * the other separator, grouping, signs and exponents are errors, so an accepted text means
 * the same value under every locale that shares its decimal separator and is an error under
 * every other one.
 *
 * The rules, applied in this order:
 * 1. Trim edge whitespace (space, tab, CR, LF, U+00A0, U+202F, U+2009, U+3000) and edge
 *    format marks (U+200B, U+200E, U+200F, U+061C, U+2066..U+2069, U+FEFF).
 * 2. Normalise exact digit forms: full-width digits U+FF10..U+FF19, U+FF0E to ".",
 *    U+FF0C to ",", and the locale's own native digits. Digits of any other script are
 *    left alone. U+3002 (ideographic full stop) is not a decimal mark and is not mapped.
 * 3. Nothing left: [AmountParse.Empty].
 * 4. Scan left to right; the first offending character decides the error: the locale
 *    grouping separator or grouping-like space or apostrophe is
 *    [AmountInputError.GROUPING_NOT_ALLOWED], another decimal-like mark is
 *    [AmountInputError.WRONG_SEPARATOR], a sign is [AmountInputError.SIGN_NOT_ALLOWED],
 *    anything else is [AmountInputError.UNSUPPORTED_CHARACTER].
 * 5. More than one decimal separator: [AmountInputError.MULTIPLE_DECIMAL_SEPARATORS].
 * 6. The separator alone: [AmountParse.Incomplete]. ".5" and "61." are numeric.
 * 7. More than eight fraction digits, zeros included: [AmountInputError.TOO_MANY_DECIMALS].
 *    Nothing is rounded or truncated.
 * 8. More than `Long.MAX_VALUE` shannons: [AmountInputError.TOO_LARGE].
 *
 * Steps 1 and 2 are [normalizeAmountInput]. The field itself keeps the raw text; see there.
 *
 * Integer-exact: the digits are concatenated and parsed once as a `Long`, never through a
 * floating-point type. [ckbToShannons] stays the machine-format parser.
 */
fun parseCkbAmount(text: String, locale: AmountLocale): AmountParse {
    // 1 and 2. Edge trim and exact digit and full-width normalisation.
    val normalised = normalizeAmountInput(text, locale)

    // 3. Empty.
    if (normalised.isEmpty()) return AmountParse.Empty

    // 4. First offending character.
    val decimal = locale.decimalSeparator[0]
    val grouping = locale.groupingSeparator.firstOrNull()
    for (c in normalised) {
        val error = when {
            c in '0'..'9' -> null
            c == decimal -> null
            c == grouping -> AmountInputError.GROUPING_NOT_ALLOWED
            c in SEPARATOR_LIKE -> AmountInputError.WRONG_SEPARATOR
            c in GROUPING_LIKE -> AmountInputError.GROUPING_NOT_ALLOWED
            c in SIGNS -> AmountInputError.SIGN_NOT_ALLOWED
            else -> AmountInputError.UNSUPPORTED_CHARACTER
        }
        if (error != null) return AmountParse.Invalid(error)
    }

    // 5. One decimal separator at most.
    if (normalised.count { it == decimal } > 1) {
        return AmountParse.Invalid(AmountInputError.MULTIPLE_DECIMAL_SEPARATORS)
    }

    // 6. The separator alone.
    val whole = normalised.substringBefore(decimal)
    val fraction = normalised.substringAfter(decimal, missingDelimiterValue = "")
    if (whole.isEmpty() && fraction.isEmpty()) return AmountParse.Incomplete

    // 7. At most eight fraction digits.
    if (fraction.length > MAX_FRACTION_DIGITS) {
        return AmountParse.Invalid(AmountInputError.TOO_MANY_DECIMALS)
    }

    // 8. Long overflow.
    val shannons = (whole + fraction.padEnd(MAX_FRACTION_DIGITS, '0')).toLongOrNull()
        ?: return AmountParse.Invalid(AmountInputError.TOO_LARGE)
    return AmountParse.Value(shannons)
}
