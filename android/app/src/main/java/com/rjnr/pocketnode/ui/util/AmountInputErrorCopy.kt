package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.format.AmountInputError
import com.rjnr.pocketnode.core.format.AmountLocale

/**
 * The inline copy for a refused amount edit: the shared parser decides the key, this
 * picks the string. Copy that names the decimal separator gets [locale]'s, so an es-ES
 * user reads "Use , for decimals". Exhaustive, so a new key cannot ship without copy.
 */
internal fun AmountInputError.toUiMessage(locale: AmountLocale): UiMessage {
    val separator = listOf(locale.decimalSeparator)
    return when (this) {
        AmountInputError.WRONG_SEPARATOR -> UiMessage.Resource(R.string.amount_error_wrong_separator, separator)
        AmountInputError.GROUPING_NOT_ALLOWED -> UiMessage.Resource(R.string.amount_error_grouping_not_allowed, separator)
        AmountInputError.MULTIPLE_DECIMAL_SEPARATORS -> UiMessage.Resource(R.string.amount_error_multiple_decimal_separators, separator)
        AmountInputError.TOO_MANY_DECIMALS -> UiMessage.Resource(R.string.amount_error_too_many_decimals)
        AmountInputError.SIGN_NOT_ALLOWED -> UiMessage.Resource(R.string.amount_error_sign_not_allowed)
        AmountInputError.UNSUPPORTED_CHARACTER -> UiMessage.Resource(R.string.amount_error_unsupported_character, separator)
        AmountInputError.TOO_LARGE -> UiMessage.Resource(R.string.amount_error_too_large)
    }
}
