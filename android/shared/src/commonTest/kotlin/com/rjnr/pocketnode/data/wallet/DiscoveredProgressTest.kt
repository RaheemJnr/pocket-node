package com.rjnr.pocketnode.data.wallet

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Where a restored discovered account starts: never above its own scan cursor. */
class DiscoveredProgressTest {

    /** The reviewer's probe: registered at 100k, cursor 120k, parent saved at 299k. */
    @Test
    fun `a candidate still scanning below the parent starts at its own cursor not the parents height`() {
        val start = DiscoveredProgress.childStart(parentPosition = 299_000, cursor = 120_000, registeredFromBlock = 100_000)
        assertEquals(120_000L, start)
    }

    @Test
    fun `an unregistered candidate falls back to where it was registered from`() {
        assertEquals(100_000L, DiscoveredProgress.childStart(299_000, cursor = null, registeredFromBlock = 100_000))
    }

    @Test
    fun `a candidate level with or ahead of the parent takes the parents height`() {
        assertEquals(299_000L, DiscoveredProgress.childStart(299_000, cursor = 299_000, registeredFromBlock = 100_000))
        assertEquals(299_000L, DiscoveredProgress.childStart(299_000, cursor = 300_000, registeredFromBlock = 100_000))
    }

    @Test
    fun `the live cursor wins over the registration start`() {
        assertEquals(250_000L, DiscoveredProgress.childStart(299_000, cursor = 250_000, registeredFromBlock = 100_000))
    }

    @Test
    fun `with neither a cursor nor a registration start no progress is copied`() {
        assertNull(DiscoveredProgress.childStart(299_000, cursor = null, registeredFromBlock = 0))
        assertNull(DiscoveredProgress.childStart(299_000, cursor = 0, registeredFromBlock = 0))
    }

    @Test
    fun `with no parent progress nothing is copied`() {
        assertNull(DiscoveredProgress.childStart(null, cursor = 120_000, registeredFromBlock = 100_000))
    }
}
