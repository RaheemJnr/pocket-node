package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.wallet.SubAccountNames
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A sub-account the app named is stored as English "Sub-account N" and shown
 * through the localized resource; a name anybody typed is shown as stored.
 */
class WalletNameCopyTest {

    @Test
    fun `the stored auto name is shown through the resource`() {
        assertEquals(
            UiMessage.Resource(R.string.wallet_sub_account_default_name, listOf(3)),
            walletNameMessage(SubAccountNames.auto(3)),
        )
        assertEquals("Sub-account 3", UiMessageText.resolve(walletNameMessage("Sub-account 3")))
    }

    @Test
    fun `a typed or suffixed name is shown exactly as stored`() {
        for (name in listOf("Savings", "Sub-account 3 old", "Main account 2", "Main account 2 (2)", "sub-account 3", "")) {
            assertEquals(UiMessage.Raw(name), walletNameMessage(name))
        }
    }
}
