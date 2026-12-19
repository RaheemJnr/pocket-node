package com.rjnr.pocketnode.data.transaction

import com.rjnr.pocketnode.core.format.ckbToShannons
import com.rjnr.pocketnode.core.format.formatCkbMachine

/**
 * The text of the builder refusals that carry an amount, and the one reader that takes the
 * amount back out.
 *
 * The message is machine text, for logs and exception messages: the amount is
 * [formatCkbMachine] (".", ASCII, no grouping), which reads as another number in a locale whose
 * decimal is a comma. It must not reach a human surface as is. The send-error classifier reads
 * the amount back as shannons through [amountShannons], and each platform formats it in the
 * user's locale. Building and reading live side by side so the two cannot drift; a test builds
 * every refusal through the real builder and classifies it.
 */
internal object AmountRefusalText {
    const val DUST_PREFIX = "Dust change refused: "
    const val SWEEP_PREFIX = "Sweep refused: "

    private const val DUST_LEAD = "would leave "
    private const val SWEEP_LEAD = "the funds found ("
    private const val UNIT = " CKB"

    /**
     * "Dust change refused: this [operation] would leave <amount> CKB [rest]", where the amount
     * is [changeShannons] in machine format.
     */
    fun dustChange(operation: String, changeShannons: Long, rest: String): String =
        "${DUST_PREFIX}this $operation $DUST_LEAD${formatCkbMachine(changeShannons)}$UNIT $rest"

    /** "Sweep refused: the funds found (<amount> CKB) minus the fee ...", [totalShannons] in machine format. */
    fun sweep(totalShannons: Long, minimumCkb: Long): String =
        "${SWEEP_PREFIX}$SWEEP_LEAD${formatCkbMachine(totalShannons)}$UNIT) minus the " +
            "fee would be below the $minimumCkb CKB minimum cell capacity."

    /**
     * The amount a dust or sweep refusal built here carries, in shannons, or null when [raw]
     * is not one of them (or was cut short before the amount ended). A negative change (a fee
     * larger than the amount reserved for it) also answers null: the platforms then use the
     * copy that names no amount.
     */
    fun amountShannons(raw: String): Long? =
        amountAfter(raw, DUST_PREFIX, DUST_LEAD) ?: amountAfter(raw, SWEEP_PREFIX, SWEEP_LEAD)

    const val RECIPIENT_MINIMUM_PREFIX = "Recipient minimum refused: "
    private const val RECIPIENT_MINIMUM_LEAD = "requires at least "

    /**
     * "Recipient minimum refused: this recipient requires at least <amount> CKB to store the
     * output.", the amount being [minimumShannons] in machine format, exact (not rounded down).
     */
    fun recipientMinimum(minimumShannons: Long): String =
        "${RECIPIENT_MINIMUM_PREFIX}this recipient $RECIPIENT_MINIMUM_LEAD${formatCkbMachine(minimumShannons)}$UNIT " +
            "to store the output."

    /** The minimum a [recipientMinimum] refusal names, in shannons, or null when [raw] is not one. */
    fun recipientMinimumShannons(raw: String): Long? = amountAfter(raw, RECIPIENT_MINIMUM_PREFIX, RECIPIENT_MINIMUM_LEAD)

    /**
     * The phase-1 DAO withdraw's refusal when the wallet's plain cells cannot pay the fee. Its
     * "need" is the fee and its "have" what the plain cells hold, both bare shannon integers,
     * so [haveShannons] and [needShannons] read it like any insufficient-balance refusal.
     */
    const val WITHDRAW_FEE_LEAD = "Insufficient balance to cover withdraw fee"

    fun withdrawFee(feeShannons: Long, haveShannons: Long): String =
        "$WITHDRAW_FEE_LEAD. Need $feeShannons shannons, have $haveShannons"

    /** True when [raw] is a [withdrawFee] refusal. */
    fun isWithdrawFee(raw: String): Boolean = raw.contains(WITHDRAW_FEE_LEAD, ignoreCase = true)

    private const val INSUFFICIENT_LEAD = "Insufficient balance"
    private const val HAVE = "have "
    private const val NEED = "need "
    private const val AT_LEAST = "at least "

    /**
     * What an insufficient-balance refusal says the wallet has, in shannons: the bare integer
     * after "have" in "Insufficient balance: have 6100000000, need at least 6200001000" or
     * "Insufficient balance. Need 45000100000, have 40000000000". Null when there is none.
     */
    fun haveShannons(raw: String): Long? = shannonsAfter(raw, HAVE)

    /** What an insufficient-balance refusal says the send needs, in shannons ("need [at least] N"). */
    fun needShannons(raw: String): Long? = shannonsAfter(raw, NEED)

    private fun shannonsAfter(raw: String, word: String): Long? {
        val leadAt = raw.indexOf(INSUFFICIENT_LEAD, ignoreCase = true)
        if (leadAt < 0) return null
        val wordAt = raw.indexOf(word, startIndex = leadAt + INSUFFICIENT_LEAD.length, ignoreCase = true)
        if (wordAt < 0) return null
        var from = wordAt + word.length
        if (raw.startsWith(AT_LEAST, startIndex = from, ignoreCase = true)) from += AT_LEAST.length
        var end = from
        while (end < raw.length && raw[end] in '0'..'9') end++
        if (end == from) return null
        // "1.5" is not a shannon count: refuse a decimal rather than read its whole part.
        if (end + 1 < raw.length && raw[end] == '.' && raw[end + 1] in '0'..'9') return null
        return raw.substring(from, end).toLongOrNull()
    }

    private fun amountAfter(raw: String, prefix: String, lead: String): Long? {
        val prefixAt = raw.indexOf(prefix)
        if (prefixAt < 0) return null
        val leadAt = raw.indexOf(lead, startIndex = prefixAt + prefix.length)
        if (leadAt < 0) return null
        val from = leadAt + lead.length
        val end = raw.indexOf(UNIT, startIndex = from)
        if (end < 0) return null
        return ckbToShannons(raw.substring(from, end))
    }
}
