package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.core.format.AmountInputError
import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.core.format.AmountParse
import com.rjnr.pocketnode.core.format.formatCkbForInput
import com.rjnr.pocketnode.core.format.parseCkbAmount
import com.rjnr.pocketnode.core.format.shannonsOrNull

/** What one edit of a CKB amount field does. Shared by Send and the DAO deposit sheet. */
internal sealed interface AmountFieldEdit {
    /**
     * Keep [text] in the field exactly as typed (native digits, full-width forms and edge
     * whitespace included). [shannons] is null while the field is empty or holds the
     * decimal separator alone.
     */
    data class Accepted(val text: String, val shannons: Long?) : AmountFieldEdit

    /** Keep the previous text and show [error] until the next accepted edit. */
    data class Rejected(val error: AmountInputError) : AmountFieldEdit
}

/**
 * Decides an edit with the shared parser and [locale]'s separator. Only the parse sees a
 * normalised copy; the accepted text is the raw [text], never written back normalised.
 */
internal fun editAmountField(text: String, locale: AmountLocale): AmountFieldEdit =
    when (val parse = parseCkbAmount(text, locale)) {
        is AmountParse.Value -> AmountFieldEdit.Accepted(text, parse.shannons)
        AmountParse.Empty, AmountParse.Incomplete -> AmountFieldEdit.Accepted(text, null)
        is AmountParse.Invalid -> AmountFieldEdit.Rejected(parse.error)
    }

/** The payable shannons in an amount field under [locale], or null when it holds none. */
internal fun amountFieldShannons(text: String, locale: AmountLocale): Long? =
    parseCkbAmount(text, locale).shannonsOrNull()

/**
 * The text to show after the locale changed under a draft, or null to keep [text].
 *
 * [lastShannons] is what the field last parsed to. When [text] no longer reads as that
 * value under [locale] (a "1.5" draft after a switch to es-ES), it is written out again
 * with [formatCkbForInput]. Without this the old text could only become an error, never
 * another value, because accepted text holds no grouping.
 *
 * A draft with no value (the old separator alone, say "." moving to es-ES, where "." is
 * grouping) that the new locale refuses is cleared rather than left as an error the user
 * cannot type past.
 */
internal fun rerenderAmountField(text: String, lastShannons: Long?, locale: AmountLocale): String? {
    if (lastShannons == null) {
        return if (editAmountField(text, locale) is AmountFieldEdit.Rejected) "" else null
    }
    if (amountFieldShannons(text, locale) == lastShannons) return null
    return formatCkbForInput(lastShannons, locale)
}
