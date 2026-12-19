package com.rjnr.pocketnode.core.locale

import com.rjnr.pocketnode.core.format.AmountLocale
import java.text.DecimalFormatSymbols
import java.util.Locale

/**
 * The amount symbols of this locale, from its number symbols (not the monetary ones:
 * CKB is not an ICU currency, and fiat follows the same rules), or null when
 * [AmountLocale.of] refuses them.
 */
internal fun Locale.toAmountLocaleOrNull(): AmountLocale? {
    val symbols = DecimalFormatSymbols.getInstance(this)
    return AmountLocale.of(
        decimal = symbols.decimalSeparator.toString(),
        grouping = symbols.groupingSeparator.toString(),
        zeroDigit = symbols.zeroDigit.toString(),
    )
}

/**
 * The amount symbols of this locale, or [AmountLocale.FALLBACK] when the platform
 * reports separators the shared formatter and parser do not support.
 */
fun Locale.toAmountLocale(): AmountLocale = toAmountLocaleOrNull() ?: AmountLocale.FALLBACK
