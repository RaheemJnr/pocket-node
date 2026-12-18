package com.rjnr.pocketnode.data.send

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class InFlightSendsTest {
    @Test
    fun releasingASecondClaimLeavesTheFirstSubmitsClaim() = runTest {
        val inFlight = InFlightSends()
        inFlight.claim("0xaa")
        inFlight.claim("0xaa") // a second submit of the same hash
        inFlight.release("0xaa") // its insert failed
        assertTrue(inFlight.isOwned("0xaa"), "the first submit's claim was dropped")
        inFlight.release("0xaa")
        assertFalse(inFlight.isOwned("0xaa"))
    }

    @Test
    fun releaseWithoutAClaimIsHarmless() = runTest {
        val inFlight = InFlightSends()
        inFlight.release("0xaa")
        inFlight.claim("0xaa")
        assertTrue(inFlight.isOwned("0xaa"))
    }
}
