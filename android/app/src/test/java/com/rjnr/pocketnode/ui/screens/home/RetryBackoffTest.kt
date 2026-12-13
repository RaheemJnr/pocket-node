package com.rjnr.pocketnode.ui.screens.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RetryBackoffTest {
    private var now = 1_000L
    private val backoff = RetryBackoff(now = { now })

    @Test
    fun `attempts are open until a read fails`() {
        assertTrue(backoff.canAttempt())
    }

    @Test
    fun `a failure holds retries for 15 s and the wait doubles up to 2 min`() {
        backoff.onFailure()
        assertFalse(backoff.canAttempt())
        now += 14_999
        assertFalse(backoff.canAttempt())
        now += 1
        assertTrue(backoff.canAttempt())

        backoff.onFailure() // second failure: 30 s
        now += 29_999
        assertFalse(backoff.canAttempt())
        now += 1
        assertTrue(backoff.canAttempt())

        repeat(10) { backoff.onFailure() } // capped at 120 s
        now += 119_999
        assertFalse(backoff.canAttempt())
        now += 1
        assertTrue(backoff.canAttempt())
    }

    @Test
    fun `a success clears the wait and the next failure starts at 15 s again`() {
        backoff.onFailure()
        backoff.onFailure()
        backoff.onSuccess()
        assertTrue(backoff.canAttempt())
        backoff.onFailure()
        now += 15_000
        assertTrue(backoff.canAttempt())
    }
}
