package com.rjnr.pocketnode.core.format

/**
 * The number symbols a CKB amount is shown and typed with: one decimal separator, one
 * grouping separator (or none) and the zero of the digit block to display.
 *
 * `commonMain` has no locale API, so each platform builds this from its own number
 * symbols (Android `DecimalFormatSymbols`, iOS `NumberFormatter`) and passes it in.
 * The parser is given the separator explicitly and never guesses it (see
 * [parseCkbAmount]).
 *
 * The fields are `String`, not `Char`: a Kotlin `Char` reaches Swift as `unichar`,
 * which is awkward there. [of] enforces the single-code-unit rule instead.
 *
 * Instances only come from [of], [MACHINE] and [FALLBACK], so every value in
 * circulation has passed validation.
 */
class AmountLocale private constructor(
    /** Exactly one UTF-16 unit: ".", "," or U+066B (Arabic decimal separator). */
    val decimalSeparator: String,
    /** "" (no grouping) or one character from a fixed allowlist, never [decimalSeparator]. */
    val groupingSeparator: String,
    /** "0", or the zero of one supported native digit block. */
    val zeroDigit: String,
) {
    /** True when [zeroDigit] is not ASCII, i.e. digits are displayed in a native block. */
    internal val nativeZero: Char? get() = zeroDigit[0].takeIf { it != '0' }

    override fun equals(other: Any?): Boolean =
        other is AmountLocale &&
            decimalSeparator == other.decimalSeparator &&
            groupingSeparator == other.groupingSeparator &&
            zeroDigit == other.zeroDigit

    override fun hashCode(): Int =
        (decimalSeparator.hashCode() * 31 + groupingSeparator.hashCode()) * 31 + zeroDigit.hashCode()

    override fun toString(): String =
        "AmountLocale(decimal=${escape(decimalSeparator)}, " +
            "grouping=${escape(groupingSeparator)}, zero=${escape(zeroDigit)})"

    companion object {
        private val DECIMAL_SEPARATORS = setOf(".", ",", "\u066B")

        /**
         * Grouping characters real number formats use. Anything else (full-width forms the
         * parser rewrites into separators, U+3000, signs, controls, lone surrogates) would let
         * display text read back as another value or as nothing sensible, so it is refused.
         */
        private val GROUPING_SEPARATORS = setOf(
            "", ",", ".", "\u0020", "\u00A0", "\u202F", "\u2009", "'", "\u2019", "\u066C",
        )

        // Arabic-Indic, Extended Arabic-Indic (Persian), Devanagari, Bengali.
        private val NATIVE_ZERO_DIGITS = setOf("\u0660", "\u06F0", "\u0966", "\u09E6")

        /**
         * Validates and builds a locale, or returns null when a separator is outside what the
         * formatter and parser support. The caller falls back to [FALLBACK] (and logs it)
         * rather than this throwing.
         *
         * An unsupported [zeroDigit] alone does not refuse the locale: the separators are kept
         * and digits degrade to ASCII "0", so a comma locale keeps accepting its own keyboard
         * separator. Nothing is logged here; a platform builder that cares can compare
         * [AmountLocale.zeroDigit] with what it passed.
         */
        fun of(decimal: String, grouping: String, zeroDigit: String): AmountLocale? {
            if (decimal !in DECIMAL_SEPARATORS) return null
            if (grouping !in GROUPING_SEPARATORS) return null
            if (grouping == decimal) return null
            val zeroOk = zeroDigit in NATIVE_ZERO_DIGITS && zeroDigit[0].isDigit() && zeroDigit[0].digitToInt() == 0
            return AmountLocale(decimal, grouping, if (zeroOk) zeroDigit else "0")
        }

        /** Machine format: ".", no grouping, ASCII. CSV, logs, exception text, future URIs. */
        val MACHINE: AmountLocale = AmountLocale(".", "", "0")

        /** Used when a platform reports something [of] refuses: ".", ",", ASCII. */
        val FALLBACK: AmountLocale = AmountLocale(".", ",", "0")

        private fun escape(s: String): String =
            "\"" + s.map { c ->
                if (c.code in 0x20..0x7E) c.toString()
                else "\\u" + c.code.toString(16).uppercase().padStart(4, '0')
            }.joinToString("") + "\""
    }
}
