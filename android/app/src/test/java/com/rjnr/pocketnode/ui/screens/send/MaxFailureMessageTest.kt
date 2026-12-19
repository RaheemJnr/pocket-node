package com.rjnr.pocketnode.ui.screens.send

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.ui.util.UiMessage
import com.rjnr.pocketnode.ui.util.UiMessageText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class MaxFailureMessageTest {
    @Test
    fun `missing wallet shows the resource text, never exception or UiMessage text`() {
        val message = maxFailureMessage(WalletNotInitializedException())
        assertEquals(UiMessage.Resource(R.string.vm_error_wallet_not_initialized), message)
        val text = UiMessageText.resolve(message)
        assertFalse(text.contains("Resource("))
        assertFalse(text.contains("wallet not initialized"))
    }

    @Test
    fun `a cold start and a lost page read as localized copy, not raw text`() {
        assertEquals(
            UiMessage.Resource(R.string.send_error_node_not_ready),
            maxFailureMessage(IllegalStateException("light client not ready (no tip yet) while trying to get cells")),
        )
        assertEquals(
            UiMessage.Resource(R.string.send_error_fetch_cells_failed),
            maxFailureMessage(IllegalStateException("Failed to get cells - light client returned no data (transient)")),
        )
        assertEquals(
            UiMessage.Resource(R.string.send_error_wallet_too_large_for_max),
            maxFailureMessage(com.rjnr.pocketnode.data.gateway.WalletTooLargeForMaxException()),
        )
    }

    @Test
    fun `other failures keep their message or fall back to a resource`() {
        assertEquals(UiMessage.Raw("boom"), maxFailureMessage(IllegalStateException("boom")))
        assertEquals(
            UiMessage.Resource(R.string.send_could_not_resolve_spendable_cells),
            maxFailureMessage(RuntimeException()),
        )
    }
}
