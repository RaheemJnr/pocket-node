package com.rjnr.pocketnode.data.send

import com.rjnr.pocketnode.data.transaction.AmountRefusalText
import com.rjnr.pocketnode.data.transaction.TransactionBuilder

/**
 * The two pieces of send-screen judgement that are not UI: what a raw failure
 * means, and whether an amount is about to empty the wallet.
 *
 * Both are decisions rather than decoration. [classifySendError] turns a
 * node's own words into a cause a user can act on, and getting one of its
 * branches wrong tells somebody to reopen the app when they should be waiting
 * for a confirmation. [sweepWarning] decides whether the review sheet demands
 * an acknowledgement before a send that leaves nothing behind. A second,
 * independently written copy of either on a platform is a second thing to get
 * wrong.
 *
 * Nothing here is user-facing text. Shared code cannot be localised, so it
 * answers with keys and numbers and each platform maps them to its own
 * strings.
 */

/** Every distinct cause [classifySendError] can name. */
enum class SendErrorKey {
    /** The wallet holds more coins than one read covers, so a MAX figure would be partial. The user enters an amount instead. */
    WALLET_TOO_LARGE_FOR_MAX,
    FETCH_CELLS_FAILED,
    NO_CELLS_AVAILABLE,

    /**
     * The balance does not cover the send. [ClassifiedSendError.haveShannons] and
     * [ClassifiedSendError.needShannons] hold the figures when the refusal names both.
     */
    INSUFFICIENT_BALANCE,

    /**
     * A DAO withdraw's plain cells cannot pay its fee. [ClassifiedSendError.needShannons] is
     * the fee and [ClassifiedSendError.haveShannons] what the plain cells hold, when the
     * refusal names both. Not "this transaction needs": the figures are the fee alone.
     */
    FEE_SHORTFALL,

    /**
     * The amount is below what this recipient's lock needs to store the output.
     * [ClassifiedSendError.amountShannons] holds that minimum, exact.
     */
    RECIPIENT_MINIMUM,
    BELOW_MINIMUM_CELL,

    /**
     * The change would fall below one whole cell. [ClassifiedSendError.amountShannons] holds the
     * change when the refusal came from the builder.
     */
    DUST_CHANGE,

    /**
     * A gap-limit sweep found too little to pay the fee and still fill one cell.
     * [ClassifiedSendError.amountShannons] holds the funds found.
     */
    SWEEP_REFUSED,
    UNCONFIRMED_DEPENDENCY,
    INPUT_ALREADY_SPENT,
    NODE_NOT_READY,
    VERIFICATION_FAILED,
    BROADCAST_REJECTED,
    SEND_FAILED,
    NOT_SYNCED,
    INTERNAL_DATA_ERROR,

    /** No branch recognised the failure; the platform shows [ClassifiedSendError.rawDetail] after a generic lead-in. */
    OTHER,
}

/**
 * A classified failure: the cause, the raw text it came from (null when the
 * failure carried no message at all), and the amounts the refusal names, in
 * shannons, when it names them.
 *
 * The raw text is machine text: an amount in it is "60.123", which reads as
 * sixty thousand in a locale whose decimal is a comma, or a bare shannon
 * count. A platform shows the amounts through its own locale formatter and
 * shows [shownDetail], never [rawDetail], as the small "raw reason" line.
 */
data class ClassifiedSendError(
    val key: SendErrorKey,
    val rawDetail: String?,
    /** The change of a dust refusal or the funds of a refused sweep. */
    val amountShannons: Long? = null,
    /** What an insufficient-balance refusal says the wallet has; set only with [needShannons]. */
    val haveShannons: Long? = null,
    /** What an insufficient-balance refusal says the send needs; set only with [haveShannons]. */
    val needShannons: Long? = null,
) {
    /** True when the localized message can name an amount from this classification. */
    val namesAnAmount: Boolean
        get() = amountShannons != null || (haveShannons != null && needShannons != null)

    /**
     * The raw reason a screen may print under the localized message, or null when
     * it carries amounts in machine format (the dust, sweep, insufficient balance
     * and minimum-cell refusals), or when the raw text is itself a sentence meant
     * for the user ([SendErrorKey.WALLET_TOO_LARGE_FOR_MAX]). For those the
     * localized message says what the raw text adds, in the user's locale; the
     * full text still reaches the logs.
     */
    val shownDetail: String?
        get() = if (key in KEYS_WITHOUT_RAW_DETAIL) null else rawDetail

    private companion object {
        val KEYS_WITHOUT_RAW_DETAIL = setOf(
            SendErrorKey.DUST_CHANGE,
            SendErrorKey.SWEEP_REFUSED,
            SendErrorKey.INSUFFICIENT_BALANCE,
            SendErrorKey.FEE_SHORTFALL,
            SendErrorKey.RECIPIENT_MINIMUM,
            SendErrorKey.BELOW_MINIMUM_CELL,
            SendErrorKey.WALLET_TOO_LARGE_FOR_MAX,
        )
    }
}

/**
 * Classifies a raw send/broadcast failure.
 *
 * The branches are tried most-specific-first, and reordering them changes
 * which cause a user sees. The Rust bridge returns the real rejection reason
 * (through the `"Broadcast rejected: ..."` exception [SendPipeline] raises off
 * `BROADCAST_ERROR_PREFIX`), so the broadcast branches name local
 * verification failures instead of blaming the network.
 *
 * A null [raw] classifies as [SendErrorKey.OTHER] with a null detail.
 *
 * For a dust or sweep refusal built by [TransactionBuilder], the amount it names
 * is read back as shannons ([ClassifiedSendError.amountShannons]) so the
 * platform can show it in the user's locale instead of the machine text. An
 * insufficient-balance refusal that names both figures as shannon integers
 * carries them in [ClassifiedSendError.haveShannons] and
 * [ClassifiedSendError.needShannons].
 */
fun classifySendError(raw: String?): ClassifiedSendError {
    val message = raw ?: ""
    val key = when {
        raw == null -> SendErrorKey.OTHER

        message.contains("too many coins to calculate the maximum", ignoreCase = true) ->
            SendErrorKey.WALLET_TOO_LARGE_FOR_MAX

        // Cell/UTXO fetch
        message.contains("Failed to get cells", ignoreCase = true) -> SendErrorKey.FETCH_CELLS_FAILED
        message.contains("No cells available", ignoreCase = true) ||
            message.contains("Insufficient cells", ignoreCase = true) -> SendErrorKey.NO_CELLS_AVAILABLE

        // Amount/build. The dust, sweep and recipient-minimum refusals mention
        // "minimum" and can mention 61 too, so they are matched before the
        // minimum-cell branch; the withdraw fee shortfall before the general
        // insufficient balance it also starts with.
        message.contains(AmountRefusalText.RECIPIENT_MINIMUM_PREFIX) -> SendErrorKey.RECIPIENT_MINIMUM
        AmountRefusalText.isWithdrawFee(message) -> SendErrorKey.FEE_SHORTFALL
        message.contains("Insufficient balance", ignoreCase = true) -> SendErrorKey.INSUFFICIENT_BALANCE
        message.contains("Dust change refused", ignoreCase = true) -> SendErrorKey.DUST_CHANGE
        message.contains("Sweep refused", ignoreCase = true) -> SendErrorKey.SWEEP_REFUSED
        message.contains("minimum", ignoreCase = true) && message.contains("61", ignoreCase = true) ->
            SendErrorKey.BELOW_MINIMUM_CELL

        // Broadcast rejected with a real reason (from the bridge). Specific,
        // actionable causes first.
        message.contains("Unknown(", ignoreCase = true) -> SendErrorKey.UNCONFIRMED_DEPENDENCY
        message.contains("Dead(", ignoreCase = true) -> SendErrorKey.INPUT_ALREADY_SPENT
        message.contains("light client not ready", ignoreCase = true) -> SendErrorKey.NODE_NOT_READY
        message.contains("verification failed", ignoreCase = true) -> SendErrorKey.VERIFICATION_FAILED
        // Any other broadcast rejection: usually deterministic and local.
        message.contains("Broadcast rejected", ignoreCase = true) -> SendErrorKey.BROADCAST_REJECTED
        message.contains("Send failed", ignoreCase = true) ||
            message.contains("broadcast", ignoreCase = true) -> SendErrorKey.SEND_FAILED

        // Sync
        message.contains("not synced", ignoreCase = true) ||
            message.contains("sync", ignoreCase = true) -> SendErrorKey.NOT_SYNCED

        // Data/parsing (likely a bug)
        message.contains("json", ignoreCase = true) ||
            message.contains("parse", ignoreCase = true) ||
            message.contains("serial", ignoreCase = true) ||
            message.contains("missing", ignoreCase = true) -> SendErrorKey.INTERNAL_DATA_ERROR

        else -> SendErrorKey.OTHER
    }
    val amount = when (key) {
        SendErrorKey.DUST_CHANGE, SendErrorKey.SWEEP_REFUSED -> AmountRefusalText.amountShannons(message)
        SendErrorKey.RECIPIENT_MINIMUM -> AmountRefusalText.recipientMinimumShannons(message)
        else -> null
    }
    if (key == SendErrorKey.INSUFFICIENT_BALANCE || key == SendErrorKey.FEE_SHORTFALL) {
        val have = AmountRefusalText.haveShannons(message)
        val need = AmountRefusalText.needShannons(message)
        if (have != null && need != null) {
            return ClassifiedSendError(key, raw, haveShannons = have, needShannons = need)
        }
    }
    return ClassifiedSendError(key, raw, amount)
}

/**
 * What a send would leave behind, when that is little enough to be worth
 * stopping for (#447).
 *
 * Integer shannons throughout. The displayed balance is rounded to two
 * decimals and must never drive this: a sheet that says "you will have 0.00
 * CKB left" off a rounded subtraction is a sheet that can be wrong by a whole
 * cell.
 */
data class SweepWarning(
    /** Spendable capacity left once the amount and the fee have gone, clamped at zero. */
    val remainingShannons: Long,
    /**
     * True when [remainingShannons] is under one minimal cell, i.e. the wallet
     * genuinely cannot fund another transaction. Between that and the
     * 1%-of-balance line it still can, and the copy softens accordingly.
     */
    val belowMinCell: Boolean,
)

/** A secp256k1-blake160 cell cannot hold less than 61 CKB. */
const val MIN_CELL_SHANNONS: Long = TransactionBuilder.MIN_CELL_CAPACITY

/**
 * How much the wallet should keep back: one minimal cell, or 1% of the
 * balance when that is larger.
 *
 * The percentage catches the "swept a big wallet" case, where 61 CKB left out
 * of 50,000 is still effectively everything gone.
 */
fun sweepThreshold(balanceShannons: Long): Long =
    maxOf(MIN_CELL_SHANNONS, balanceShannons / 100)

/** Spendable capacity after the send, clamped at zero. */
fun sweepRemainingAfter(balanceShannons: Long, totalShannons: Long): Long =
    (balanceShannons - totalShannons).coerceAtLeast(0L)

/**
 * The warning for a send of [amountShannons] paying [feeShannons] out of
 * [balanceShannons], or null when nothing needs saying.
 *
 * A zero balance answers null rather than "you are about to sweep": zero means
 * "not loaded yet" far more often than it means "empty", and warning on it
 * would fire on every send made before the first balance tick.
 */
fun sweepWarning(
    balanceShannons: Long,
    amountShannons: Long,
    feeShannons: Long,
): SweepWarning? {
    if (balanceShannons <= 0L) return null
    val total = amountShannons + feeShannons
    val remaining = sweepRemainingAfter(balanceShannons, total)
    if (remaining >= sweepThreshold(balanceShannons)) return null
    return SweepWarning(
        remainingShannons = remaining,
        belowMinCell = remaining < MIN_CELL_SHANNONS,
    )
}
