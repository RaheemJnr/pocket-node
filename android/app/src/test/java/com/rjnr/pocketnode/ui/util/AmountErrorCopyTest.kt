package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.format.AmountLocale
import com.rjnr.pocketnode.data.send.classifySendError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The builder refusals that name an amount (dust change, a refused sweep) write it in machine
 * format: "60.123 CKB" is sixty thousand CKB to an es-ES reader. What reaches the screen is
 * the keyed copy with the amount carried as shannons and formatted in the user's locale, and
 * the raw line is withheld. Send, the Home sweep and the DAO screen each go through it.
 *
 * The raw texts below are the builder's exact words (TransactionBuilder) for these amounts.
 */
class AmountErrorCopyTest {

    private val enUs = requireNotNull(AmountLocale.of(".", ",", "0"))
    private val esEs = requireNotNull(AmountLocale.of(",", ".", "0"))
    private val arEg = requireNotNull(AmountLocale.of("٫", "٬", "٠"))

    private val sendDust =
        "Dust change refused: this send would leave 60.123 CKB of change below the 61 CKB minimum cell " +
            "capacity, which would be silently absorbed as transaction fee. Try sending a slightly different " +
            "amount or sending your full balance minus the fee."
    private val depositDust =
        "Dust change refused: this DAO deposit would leave 49.99 CKB below the 61 CKB minimum, which would " +
            "be silently absorbed as transaction fee. Adjust the deposit amount and retry."
    private val sweepRefused =
        "Sweep refused: the funds found (60.5 CKB) minus the fee would be below the 61 CKB minimum cell capacity."

    // ---- Send ----

    @Test
    fun `send dust names the change in the user's locale`() {
        assertTrue(UiMessageText.resolve(sendErrorMessage(sendDust), enUs).contains("leave 60.123 CKB of change"))
        val es = UiMessageText.resolve(sendErrorMessage(sendDust), esEs)
        assertTrue(es, es.contains("leave 60,123 CKB of change"))
        assertFalse(es, es.contains("60.123"))
        val ar = UiMessageText.resolve(sendErrorMessage(sendDust), arEg)
        assertTrue(ar, ar.contains("٦٠٫١٢٣ CKB"))
    }

    @Test
    fun `send dust withholds the raw line that carries the machine amount`() {
        assertNull(classifySendError(sendDust).shownDetail)
    }

    @Test
    fun `dust text without a readable amount keeps the amount free copy`() {
        assertEquals(
            UiMessage.Resource(R.string.send_error_dust_change),
            sendErrorMessage("Dust change refused: 3 CKB"),
        )
    }

    // ---- Home sweep ----

    @Test
    fun `a refused sweep names the funds found in the user's locale`() {
        assertEquals(
            "The funds found (60.5 CKB) are too small to move: after the network fee they would be below " +
                "the 61 CKB minimum cell capacity.",
            UiMessageText.resolve(sweepFailureMessage(sweepRefused), enUs),
        )
        val es = UiMessageText.resolve(sweepFailureMessage(sweepRefused), esEs)
        assertTrue(es, es.contains("(60,5 CKB)"))
        assertFalse(es, es.contains("60.5"))
    }

    @Test
    fun `any other sweep failure keeps its wrapper and words`() {
        assertEquals(
            "Could not move the funds: Broadcast rejected: PoolRejectedRBF",
            UiMessageText.resolve(sweepFailureMessage("Broadcast rejected: PoolRejectedRBF"), esEs),
        )
        assertEquals("Could not move the funds: ", UiMessageText.resolve(sweepFailureMessage(null), esEs))
    }

    // ---- DAO ----

    @Test
    fun `a dao deposit dust refusal names the change in the user's locale`() {
        val en = UiMessageText.resolve(daoFailureMessage(depositDust, deposit = true)!!, enUs)
        assertTrue(en, en.contains("leave 49.99 CKB of change"))
        val es = UiMessageText.resolve(daoFailureMessage(depositDust, deposit = true)!!, esEs)
        assertTrue(es, es.contains("leave 49,99 CKB of change"))
        assertFalse(es, es.contains("49.99"))
    }

    @Test
    fun `a dao withdraw dust refusal has its own copy without amount advice`() {
        val withdrawDust =
            "Dust change refused: this DAO withdraw would leave 0.5 CKB below the 61 CKB minimum, which would be " +
                "silently absorbed as transaction fee. Use a wallet cell with a slightly different capacity to cover the fee."
        assertEquals(
            UiMessage.Resource(R.string.dao_error_withdraw_dust_change_amount, listOf(CkbAmountArg(50_000_000L))),
            daoFailureMessage(withdrawDust, deposit = false),
        )
        val es = UiMessageText.resolve(daoFailureMessage(withdrawDust, deposit = false)!!, esEs)
        assertTrue(es, es.contains("leave 0,5 CKB of change"))
        assertFalse(es, es.contains("amount", ignoreCase = true))
        assertEquals(
            UiMessage.Resource(R.string.dao_error_withdraw_dust_change),
            daoFailureMessage("Dust change refused: 3 CKB", deposit = false),
        )
    }

    @Test
    fun `a negative dao change keeps the amount free copy instead of the raw text`() {
        val negative =
            "Dust change refused: this DAO deposit would leave -0.0005 CKB below the 61 CKB minimum, which would " +
                "be silently absorbed as transaction fee. Adjust the deposit amount and retry."
        assertEquals(UiMessage.Resource(R.string.dao_error_dust_change), daoFailureMessage(negative, deposit = true))
        val text = UiMessageText.resolve(daoFailureMessage(negative, deposit = true)!!, esEs)
        assertFalse(text, text.contains("0.0005") || text.contains("0,0005"))
    }

    // ---- insufficient balance ----

    @Test
    fun `insufficient balance names have and need in the user's locale`() {
        val raw = "Insufficient balance: have 6100000000, need at least 6200001000"
        assertEquals(
            "Insufficient balance for this transaction. You have 61 CKB; it needs at least 62.00001 CKB.",
            UiMessageText.resolve(sendErrorMessage(raw), enUs),
        )
        assertEquals(
            "Insufficient balance for this transaction. You have 61 CKB; it needs at least 62,00001 CKB.",
            UiMessageText.resolve(sendErrorMessage(raw), esEs),
        )
        val ar = UiMessageText.resolve(sendErrorMessage(raw), arEg)
        assertTrue(ar, ar.contains("You have ٦١ CKB; it needs at least ٦٢٫٠٠٠٠١ CKB."))
        assertEquals(
            UiMessage.Resource(R.string.send_error_insufficient_balance),
            sendErrorMessage("Insufficient balance including transaction fee"),
        )
    }

    // ---- recipient minimum ----

    private val ruRu = requireNotNull(AmountLocale.of(",", " ", "0"))

    @Test
    fun `the recipient minimum is formatted in the user's locale, exact`() {
        // The shared policy's exact words for a 22-byte ACP recipient (63 CKB); the shared tests build it.
        val raw = "Recipient minimum refused: this recipient requires at least 63 CKB to store the output."
        assertEquals(
            UiMessage.Resource(R.string.send_error_recipient_minimum_amount, listOf(CkbAmountArg(6_300_000_000L))),
            sendErrorMessage(raw),
        )
        assertEquals(
            "This recipient requires at least 63 CKB to store the output.",
            UiMessageText.resolve(sendErrorMessage(raw), enUs),
        )
        // A fractional minimum shows each locale's decimal and digits, never rounded down.
        val fractional = "Recipient minimum refused: this recipient requires at least 63.5 CKB to store the output."
        val expected = mapOf(enUs to "63.5", esEs to "63,5", ruRu to "63,5", arEg to "٦٣٫٥")
        expected.forEach { (locale, amount) ->
            assertEquals(
                "This recipient requires at least $amount CKB to store the output.",
                UiMessageText.resolve(sendErrorMessage(fractional), locale),
            )
        }
        assertTrue(UiMessageText.resolve(sendErrorMessage(raw), arEg).contains("٦٣ CKB"))
    }

    // ---- DAO insufficient balance and fee shortfall ----

    @Test
    fun `a dao deposit the cells cannot cover names have and need in the user's locale`() {
        val raw = "Insufficient balance. Need 45000100000, have 40000000000"
        assertEquals(
            UiMessage.Resource(
                R.string.send_error_insufficient_balance_amounts,
                listOf(CkbAmountArg(40_000_000_000L), CkbAmountArg(45_000_100_000L)),
            ),
            daoFailureMessage(raw, deposit = true),
        )
        assertEquals(
            "Insufficient balance for this transaction. You have 400 CKB; it needs at least 450,001 CKB.",
            UiMessageText.resolve(daoFailureMessage(raw, deposit = true)!!, esEs),
        )
        assertEquals(
            UiMessage.Resource(R.string.send_error_insufficient_balance),
            daoFailureMessage("Insufficient balance including transaction fee", deposit = true),
        )
    }

    @Test
    fun `a dao withdraw fee shortfall is worded as a fee, in the user's locale`() {
        val raw = "Insufficient balance to cover withdraw fee. Need 1000 shannons, have 0"
        val message = daoFailureMessage(raw, deposit = false)!!
        assertEquals(
            UiMessage.Resource(R.string.dao_error_withdraw_fee_insufficient_amounts, listOf(CkbAmountArg(0L), CkbAmountArg(1_000L))),
            message,
        )
        assertEquals(
            "Not enough CKB outside your deposits to pay the network fee. You have 0 CKB available; the fee is 0.00001 CKB.",
            UiMessageText.resolve(message, enUs),
        )
        val es = UiMessageText.resolve(message, esEs)
        assertTrue(es, es.contains("the fee is 0,00001 CKB"))
        val ar = UiMessageText.resolve(message, arEg)
        assertTrue(ar, ar.contains("the fee is ٠٫٠٠٠٠١ CKB"))
        assertFalse(UiMessageText.resolve(message, enUs).contains("shannons"))
    }

    @Test
    fun `other dao failures pass through verbatim and no message stays null`() {
        val raw = "This deposit is already being withdrawn."
        assertEquals(UiMessage.Raw(raw), daoFailureMessage(raw, deposit = false))
        assertNull(daoFailureMessage(null, deposit = true))
    }

    // ---- the arg resolves at display time, not when the ViewModel built it ----

    @Test
    fun `one message renders in whichever locale resolves it`() {
        val message = sendErrorMessage(sendDust)
        assertTrue(UiMessageText.resolve(message, enUs).contains("60.123"))
        assertTrue(UiMessageText.resolve(message, esEs).contains("60,123"))
    }
}
