package com.rjnr.pocketnode.data.gateway

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The light client clamps a registration start above a wallet's scanned point.
 * The recorded start must be the one it runs from, and only ever lower than the
 * request: never raised past it, never reset to 0 or the tip.
 */
class EffectiveStartTest {

    @Test
    fun `a lower reported start wins`() {
        assertEquals(1_000L, effectiveRegisteredStart(requested = 5_000L, reported = 1_000L))
    }

    @Test
    fun `an equal or higher reported start keeps the request`() {
        assertEquals(5_000L, effectiveRegisteredStart(requested = 5_000L, reported = 5_000L))
        assertEquals(5_000L, effectiveRegisteredStart(requested = 5_000L, reported = 9_000L))
    }

    @Test
    fun `no reading keeps the request`() {
        assertEquals(5_000L, effectiveRegisteredStart(requested = 5_000L, reported = null))
    }

    @Test
    fun `a reported zero is the light client's own answer`() {
        // A genuine full-history scan reports 0; that is not a reset by the app.
        assertEquals(0L, effectiveRegisteredStart(requested = 5_000L, reported = 0L))
    }
}
