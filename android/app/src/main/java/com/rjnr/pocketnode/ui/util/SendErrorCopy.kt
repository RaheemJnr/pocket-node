package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.send.ClassifiedSendError
import com.rjnr.pocketnode.data.send.SendErrorKey
import com.rjnr.pocketnode.data.send.classifySendError

/**
 * Maps a raw send/broadcast failure to a user-facing message: the shared
 * classifier decides the cause, this picks the string for it. Pure and
 * top-level for testability.
 *
 * An amount the refusal names travels as a [CkbAmountArg] (shannons) and is
 * formatted with the locale when the message is shown, never as the raw
 * machine text.
 */
internal fun sendErrorMessage(raw: String?): UiMessage = classifySendError(raw).toUiMessage()

/**
 * A failed gap-limit sweep (Home). The shared refusal names the funds found in
 * machine format, so it is shown through its key with the amount in the
 * user's locale; any other failure keeps the "Could not move the funds: ..."
 * wrapper around its own words.
 */
internal fun sweepFailureMessage(raw: String?): UiMessage {
    val classified = classifySendError(raw)
    return if (classified.key == SendErrorKey.SWEEP_REFUSED) {
        classified.toUiMessage()
    } else {
        UiMessage.Resource(R.string.sweep_failed, listOf(raw ?: ""))
    }
}

/**
 * A failed DAO deposit, withdraw or unlock. A dust refusal gets keyed copy for
 * its operation, naming the change in the user's locale when the text carries
 * a readable one (a negative change, a fee beyond the reservation, does not,
 * and gets the copy without an amount). A deposit can be made smaller; a
 * withdraw or unlock has no amount to adjust, so its copy asks for a little
 * more CKB in the wallet instead.
 *
 * An insufficient balance (a deposit the cells cannot cover) and a withdraw's fee
 * shortfall go through the Send path's keyed copy, with the figures the refusal
 * names read back as shannons and shown in the user's locale; the fee shortfall
 * is worded as a fee, since its figures are the fee, not the transaction. Every
 * other failure is shown as before, verbatim (the gateway's own refusals are
 * already written for the user). Null when there is no message.
 */
internal fun daoFailureMessage(raw: String?, deposit: Boolean): UiMessage? {
    if (raw == null) return null
    val classified = classifySendError(raw)
    if (classified.key == SendErrorKey.INSUFFICIENT_BALANCE || classified.key == SendErrorKey.FEE_SHORTFALL) {
        return classified.toUiMessage()
    }
    if (classified.key != SendErrorKey.DUST_CHANGE) return UiMessage.Raw(raw)
    val amount = classified.amountShannons
    return when {
        deposit && amount != null ->
            UiMessage.Resource(R.string.dao_error_dust_change_amount, listOf(CkbAmountArg(amount)))
        deposit -> UiMessage.Resource(R.string.dao_error_dust_change)
        amount != null ->
            UiMessage.Resource(R.string.dao_error_withdraw_dust_change_amount, listOf(CkbAmountArg(amount)))
        else -> UiMessage.Resource(R.string.dao_error_withdraw_dust_change)
    }
}

internal fun ClassifiedSendError.toUiMessage(): UiMessage = when (key) {
    SendErrorKey.FETCH_CELLS_FAILED -> UiMessage.Resource(R.string.send_error_fetch_cells_failed)
    SendErrorKey.NO_CELLS_AVAILABLE -> UiMessage.Resource(R.string.send_error_no_cells_available)
    SendErrorKey.WALLET_TOO_LARGE_FOR_MAX -> UiMessage.Resource(R.string.send_error_wallet_too_large_for_max)
    SendErrorKey.INSUFFICIENT_BALANCE -> {
        val have = haveShannons
        val need = needShannons
        if (have != null && need != null) {
            UiMessage.Resource(
                R.string.send_error_insufficient_balance_amounts,
                listOf(CkbAmountArg(have), CkbAmountArg(need)),
            )
        } else {
            UiMessage.Resource(R.string.send_error_insufficient_balance)
        }
    }
    SendErrorKey.FEE_SHORTFALL -> {
        val have = haveShannons
        val need = needShannons
        if (have != null && need != null) {
            UiMessage.Resource(
                R.string.dao_error_withdraw_fee_insufficient_amounts,
                listOf(CkbAmountArg(have), CkbAmountArg(need)),
            )
        } else {
            UiMessage.Resource(R.string.dao_error_withdraw_fee_insufficient)
        }
    }
    SendErrorKey.RECIPIENT_MINIMUM -> amountShannons?.let {
        UiMessage.Resource(R.string.send_error_recipient_minimum_amount, listOf(CkbAmountArg(it)))
    } ?: UiMessage.Resource(R.string.send_error_recipient_minimum)
    SendErrorKey.BELOW_MINIMUM_CELL -> UiMessage.Resource(R.string.send_error_below_minimum_cell)
    SendErrorKey.DUST_CHANGE -> amountShannons?.let {
        UiMessage.Resource(R.string.send_error_dust_change_amount, listOf(CkbAmountArg(it)))
    } ?: UiMessage.Resource(R.string.send_error_dust_change)
    SendErrorKey.SWEEP_REFUSED -> amountShannons?.let {
        UiMessage.Resource(R.string.send_error_sweep_refused_amount, listOf(CkbAmountArg(it)))
    } ?: UiMessage.Resource(R.string.send_error_sweep_refused)
    SendErrorKey.UNCONFIRMED_DEPENDENCY -> UiMessage.Resource(R.string.send_error_unconfirmed_dependency)
    SendErrorKey.INPUT_ALREADY_SPENT -> UiMessage.Resource(R.string.send_error_input_already_spent)
    SendErrorKey.NODE_NOT_READY -> UiMessage.Resource(R.string.send_error_node_not_ready)
    SendErrorKey.VERIFICATION_FAILED -> UiMessage.Resource(R.string.send_error_verification_failed)
    SendErrorKey.BROADCAST_REJECTED -> UiMessage.Resource(R.string.send_error_broadcast_rejected)
    SendErrorKey.SEND_FAILED -> UiMessage.Resource(R.string.send_error_send_failed)
    SendErrorKey.NOT_SYNCED -> UiMessage.Resource(R.string.send_error_not_synced)
    SendErrorKey.INTERNAL_DATA_ERROR -> UiMessage.Resource(R.string.send_error_internal_data)
    SendErrorKey.OTHER -> {
        val detail = rawDetail
        if (detail == null) {
            UiMessage.Resource(R.string.send_error_other_unknown)
        } else {
            UiMessage.Resource(R.string.send_error_other, listOf(detail))
        }
    }
}
