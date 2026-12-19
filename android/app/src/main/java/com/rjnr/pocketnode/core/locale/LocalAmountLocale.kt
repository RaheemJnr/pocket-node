package com.rjnr.pocketnode.core.locale

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.platform.LocalConfiguration
import com.rjnr.pocketnode.core.format.AmountLocale
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private val LocalAmountLocaleOverride = compositionLocalOf<AmountLocale?> { null }

/**
 * One [AmountLocale] per platform [Locale]: building one reads `DecimalFormatSymbols`, and
 * [LocalAmountLocale] is read in every Activity row, Home row and account row. A locale's
 * number symbols do not change while the process runs, and a device has a handful of locales
 * at most, so the cache never needs evicting.
 */
private val amountLocales = ConcurrentHashMap<Locale, AmountLocale>()

internal fun cachedAmountLocale(locale: Locale?): AmountLocale =
    (locale ?: Locale.getDefault()).let { amountLocales.getOrPut(it) { it.toAmountLocale() } }

/**
 * The amount symbols for composables, fed from `LocalConfiguration`, so a locale change
 * recomposes every reader. There is no silent default: without an override it is always
 * the configuration's first locale. Tests and previews can pin one with
 * `CompositionLocalProvider(LocalAmountLocale provides locale)`.
 */
object LocalAmountLocale {
    val current: AmountLocale
        @Composable get() = LocalAmountLocaleOverride.current
            ?: cachedAmountLocale(LocalConfiguration.current.locales[0])

    infix fun provides(value: AmountLocale): ProvidedValue<AmountLocale?> =
        LocalAmountLocaleOverride provides value
}
