package com.rjnr.pocketnode.ui.util

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.core.format.formatCkbTrimmed
import com.rjnr.pocketnode.core.locale.LocalAmountLocale
import com.rjnr.pocketnode.core.locale.cachedAmountLocale

/**
 * Localizable user-facing message that ViewModels emit without holding
 * a `Context`. Composables resolve via [resolve] (or the suspending
 * `.resolveString(context)`).
 *
 * Two variants:
 *
 *  - [Resource] — `@StringRes` ID with optional positional format args.
 *    Use for every translatable string the VM produces.
 *  - [Raw] — verbatim text that escapes localization (chain error
 *    passthrough, transaction hashes shown inline, etc.). Use only
 *    when the source is genuinely untranslatable.
 *
 * Why a sealed type rather than `@StringRes Int`: most error paths
 * include dynamic content ("Network switch failed: ${e.message}"),
 * which can't be a pure resource ID. Carrying the args alongside the
 * ID keeps the VM stringResource-free and i18n-friendly while still
 * supporting format placeholders.
 *
 * Established by #133 to unblock the translation work in #132.
 */
sealed class UiMessage {
    data class Resource(
        @StringRes val id: Int,
        val args: List<Any> = emptyList(),
    ) : UiMessage()

    /** A `<plurals>` resource: [quantity] picks the form, [args] fill the placeholders (usually the count itself). */
    data class Plural(
        @PluralsRes val id: Int,
        val quantity: Int,
        val args: List<Any> = listOf(quantity),
    ) : UiMessage()

    /** Verbatim, non-localizable text. Avoid for new code unless the source is untranslatable. */
    data class Raw(val text: String) : UiMessage()
}

/**
 * A CKB amount placeholder for [UiMessage.Resource.args]: carried as shannons and formatted
 * only when the message is resolved, with the locale of that moment, so a ViewModel never
 * bakes a machine-format or stale-locale number into user-facing text. Rendered with
 * [formatCkbTrimmed] (exact, trailing zeros trimmed, never grouped); the "CKB" suffix belongs
 * to the string resource.
 */
data class CkbAmountArg(val shannons: Long)

/**
 * [UiMessage.Resource.args] / [UiMessage.Plural.args] with every [CkbAmountArg] formatted in
 * [locale] and every nested [UiMessage] (a localized sentence inside another, such as
 * "Line 3: <reason>") resolved through [nested].
 */
fun List<Any>.formatArgs(
    locale: AmountLocale,
    nested: (UiMessage) -> String = { error("A nested UiMessage needs a resolver") },
): Array<Any> =
    map {
        when (it) {
            is CkbAmountArg -> formatCkbTrimmed(it.shannons, locale)
            is UiMessage -> nested(it)
            else -> it
        }
    }.toTypedArray()

@Composable
fun UiMessage.resolve(): String {
    val locale = LocalAmountLocale.current
    val context = LocalContext.current
    val nested = { message: UiMessage -> message.resolveString(context) }
    return when (this) {
        is UiMessage.Resource -> stringResource(id, *args.formatArgs(locale, nested))
        is UiMessage.Plural -> pluralStringResource(id, quantity, *args.formatArgs(locale, nested))
        is UiMessage.Raw -> text
    }
}

/**
 * Non-@Composable resolver. Used by snackbar `showSnackbar` callbacks
 * and other coroutine-context resolvers that can't call `stringResource`.
 *
 * Callers obtain the [android.content.Context] from `LocalContext.current`
 * at the @Composable layer and pass it in. Never call from a ViewModel.
 */
fun UiMessage.resolveString(context: android.content.Context): String {
    val locale = cachedAmountLocale(context.resources.configuration.locales[0])
    val nested = { message: UiMessage -> message.resolveString(context) }
    return when (this) {
        is UiMessage.Resource ->
            if (args.isEmpty()) context.getString(id) else context.getString(id, *args.formatArgs(locale, nested))
        is UiMessage.Plural -> context.resources.getQuantityString(id, quantity, *args.formatArgs(locale, nested))
        is UiMessage.Raw -> text
    }
}
