package com.rjnr.pocketnode.data.wallet

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The no-lock-screen keystore error is matched on the platform's English text, independent of app resources or locale. */
class KeyInvalidationMatchTest {
    @Test
    fun `keystore secure lock screen text is detected`() {
        assertTrue(isKeyInvalidation(IllegalStateException("Secure lock screen must be set up")))
        assertTrue(isKeyInvalidation(IllegalStateException("secure lock screen is not set")))
        assertFalse(isKeyInvalidation(IllegalStateException("something else")))
        assertFalse(isKeyInvalidation(RuntimeException("Secure lock screen")))
    }
}
