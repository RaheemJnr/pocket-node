package com.rjnr.pocketnode.ui.screens.home

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TrailingThrottleTest {

    @Test fun `first trigger runs now and later ones within the window collapse to one trailing run`() = runTest {
        val runs = mutableListOf<Long>()
        val throttle = TrailingThrottle(10_000, { currentTime }, this) { runs += currentTime; true }
        throttle.trigger(); runCurrent()
        assertEquals(listOf(0L), runs)

        advanceTimeBy(3_000)
        throttle.trigger(); throttle.trigger(); throttle.trigger(); runCurrent()
        assertEquals("nothing runs inside the window", listOf(0L), runs)

        advanceTimeBy(7_001)
        assertEquals("the dropped update is applied when the window ends, once", listOf(0L, 10_000L), runs)
    }

    @Test fun `never more than one run per interval`() = runTest {
        val runs = mutableListOf<Long>()
        val throttle = TrailingThrottle(10_000, { currentTime }, this) { runs += currentTime; true }
        repeat(60) { throttle.trigger(); advanceTimeBy(5_000) }
        runCurrent()
        runs.zipWithNext().forEach { (a, b) -> assertTrue("runs $a and $b are closer than 10 s", b - a >= 10_000) }
        assertTrue(runs.size > 20)
    }

    @Test fun `the injected clock is the only time source, so a stepped wall clock cannot stall it`() = runTest {
        var mono = 1_000_000L
        val runs = mutableListOf<Long>()
        val throttle = TrailingThrottle(10_000, { mono }, this) { runs += mono; true }
        throttle.trigger(); runCurrent()
        mono += 10_000
        throttle.trigger(); runCurrent()
        assertEquals(2, runs.size)
    }

    @Test fun `a skipped run does not consume the trailing trigger`() = runTest {
        val attempts = mutableListOf<Long>()
        var inFlight = true // the refresh is still running when the first attempts happen
        val throttle = TrailingThrottle(10_000, { currentTime }, this) {
            attempts += currentTime
            !inFlight
        }
        throttle.trigger(); runCurrent()          // t=0, skipped
        advanceTimeBy(10_001)                      // retry at 10_000, still skipped
        assertEquals(listOf(0L, 10_000L), attempts)
        inFlight = false                           // the in-flight refresh finished
        advanceTimeBy(10_000)                      // retry at 20_000 succeeds
        assertEquals(listOf(0L, 10_000L, 20_000L), attempts)
        advanceTimeBy(30_000)
        assertEquals("a successful run stops the retries", 3, attempts.size)
    }
}
