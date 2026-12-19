package com.rjnr.pocketnode.ui.screens.send

import com.rjnr.pocketnode.ui.util.UiMessageText
import com.rjnr.pocketnode.ui.util.sendErrorMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The send-error mapper must surface the REAL cause. The Alex report was a
 * local verification failure (an unresolvable input from a stale pending tx)
 * shown as "check your network" — misleading, since network state was
 * irrelevant. These assert the actionable, non-network-blaming copy.
 */
class SendErrorMessageTest {

    /** The English the user reads: shared classifier, then this app's string mapping. */
    private fun mapSendErrorMessage(raw: String?): String = UiMessageText.resolve(sendErrorMessage(raw))

    @Test
    fun `unknown input points at the blocking pending tx, not the network`() {
        val msg = mapSendErrorMessage(
            "Broadcast rejected: verification failed: Transaction(Resolve(Unknown([OutPoint(0xabc..0)])))"
        )
        assertTrue(msg.contains("previous transaction", ignoreCase = true))
        assertFalse(msg.contains("network connection", ignoreCase = true))
    }

    @Test
    fun `dead input tells the user coins were already spent`() {
        val msg = mapSendErrorMessage("Broadcast rejected: verification failed: Dead(OutPoint(0xabc..0))")
        assertTrue(msg.contains("already spent", ignoreCase = true))
        assertFalse(msg.contains("network connection", ignoreCase = true))
    }

    @Test
    fun `light client not ready asks to wait, not to check network`() {
        val msg = mapSendErrorMessage("Broadcast rejected: light client not ready (storage not initialized)")
        assertTrue(msg.contains("starting up", ignoreCase = true))
        assertFalse(msg.contains("network connection", ignoreCase = true))
    }

    @Test
    fun `null-returned send no longer blames the network`() {
        val msg = mapSendErrorMessage("Send failed - native returned null")
        assertFalse(
            "must not tell the user to check their network for a local failure",
            msg.contains("network connection", ignoreCase = true),
        )
        assertTrue(msg.contains("reopen", ignoreCase = true) || msg.contains("try again", ignoreCase = true))
    }

    @Test
    fun `existing build errors still map correctly`() {
        assertEquals(
            "Insufficient balance for this transaction.",
            mapSendErrorMessage("Insufficient balance: have X, need Y"),
        )
        assertTrue(mapSendErrorMessage("Dust change refused: ...").contains("61 CKB"))
        assertTrue(mapSendErrorMessage("Transfer amount must be at least 61 CKB (minimum cell capacity)").contains("Minimum"))
    }

    @Test
    fun `null message falls back without crashing`() {
        assertTrue(mapSendErrorMessage(null).isNotBlank())
        assertEquals("Transaction failed: Unknown error", mapSendErrorMessage(null))
    }

    @Test
    fun `every key maps to its exact current English text`() {
        val cases = listOf(
            "Failed to get cells: timeout" to
                "Could not fetch your available funds. Please ensure your wallet is synced and try again.",
            "No cells available for this address" to
                "Not enough funds available. Please wait for your wallet to fully sync.",
            "Insufficient cells to cover 100 CKB" to
                "Not enough funds available. Please wait for your wallet to fully sync.",
            "Insufficient balance: need 200, have 100" to
                "Insufficient balance for this transaction. You have 0.000001 CKB; it needs at least 0.000002 CKB.",
            "Insufficient balance including transaction fee" to "Insufficient balance for this transaction.",
            "Output capacity below minimum 61 CKB" to
                "Minimum transfer amount is 61 CKB due to CKB's cell model.",
            "Dust change refused: 3 CKB" to
                "This exact amount would leave less than 61 CKB of change, which CKB cannot store as a " +
                "separate output and the protocol would silently absorb into the transaction fee. Try " +
                "sending a slightly different amount, or send your full balance minus the fee.",
            "Broadcast rejected: Resolve failed Unknown(OutPoint(0xabc))" to
                "This send depends on a previous transaction that hasn't confirmed yet. Wait for it to " +
                "confirm, or reopen the app and try again.",
            "Broadcast rejected: Resolve failed Dead(OutPoint(0xabc))" to
                "Some of the coins for this transaction were already spent. Reopen the app to refresh " +
                "your balance, then try again.",
            "light client not ready" to "The wallet is still starting up. Please wait a moment and try again.",
            "Broadcast rejected: script verification failed" to
                "The network rejected this transaction. Reopen the app to refresh your wallet, then try again.",
            "Broadcast rejected: PoolRejectedRBF" to
                "The network rejected this transaction. Please reopen the app and try again.",
            "Send failed - native returned null" to
                "Could not send the transaction. Please reopen the app and try again.",
            "Wallet is not synced yet" to
                "Wallet is still syncing. Please wait for sync to complete before sending.",
            "Malformed json in the response" to
                "Internal error processing transaction data. Please try again or restart the app.",
            "kaboom" to "Transaction failed: kaboom",
            "kaboom 100% of %s" to "Transaction failed: kaboom 100% of %s",
        )
        cases.forEach { (raw, expected) -> assertEquals(raw, expected, mapSendErrorMessage(raw)) }
    }

    @Test
    fun `a read timeout and a lost page map to user copy, not raw text`() {
        val timeout = mapSendErrorMessage(com.rjnr.pocketnode.data.gateway.SpendableReadTimeoutException().message)
        assertTrue(timeout, timeout.contains("still syncing"))
        assertFalse(timeout.contains("Transaction failed"))
        for (what in listOf("cells", "transaction history", "cells (more than 5000)")) {
            val lost = mapSendErrorMessage(com.rjnr.pocketnode.data.gateway.PartialLedgerReadException(what).message)
            assertTrue(lost, lost.contains("Could not fetch your available funds"))
        }
    }

    @Test
    fun `a wallet too large for MAX shows the enter an amount copy`() {
        val msg = mapSendErrorMessage(com.rjnr.pocketnode.data.gateway.WalletTooLargeForMaxException().message)
        assertTrue(msg, msg.contains("Enter an amount instead"))
        assertFalse(msg.contains("Transaction failed"))
    }
}
