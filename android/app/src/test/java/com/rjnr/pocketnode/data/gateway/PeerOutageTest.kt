package com.rjnr.pocketnode.data.gateway

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerOutageTest {
    private var now = 5_000L
    private val outage = PeerOutage { now }

    @Test
    fun `no peers at startup counts only after the grace period`() {
        assertFalse(outage.isOffline(0))
        now += PeerOutage.STARTUP_GRACE_MS - 1
        assertFalse(outage.isOffline(0))
        now += 1
        assertTrue(outage.isOffline(0))
    }

    @Test
    fun `losing the last peer counts at once and a new peer clears it`() {
        assertFalse(outage.isOffline(2))
        assertTrue(outage.isOffline(0))
        assertFalse(outage.isOffline(1))
    }
}
