package com.rjnr.pocketnode.data.gateway

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class SingleFlightTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test
    fun `two concurrent callers for one key run one load and share the result`() = runBlocking {
        val flight = SingleFlight<String, Int>(scope)
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var runs = 0
        val load: suspend () -> Int = { runs++; started.complete(Unit); release.await(); 42 }

        val a = async { flight.run("w", load) }
        withTimeout(5_000) { started.await() }
        val b = async { flight.run("w", load) }
        delay(50)
        release.complete(Unit)

        assertEquals(42, withTimeout(5_000) { a.await() })
        assertEquals(42, withTimeout(5_000) { b.await() })
        assertEquals(1, runs)
    }

    @Test
    fun `a later call starts a fresh load and a different key runs its own`() = runBlocking {
        val flight = SingleFlight<String, Int>(scope)
        var runs = 0
        assertEquals(1, flight.run("a") { ++runs })
        assertEquals(2, flight.run("a") { ++runs })
        assertEquals(3, flight.run("b") { ++runs })
    }

    @Test
    fun `cancelling one caller does not cancel the load the other is waiting on`() = runBlocking {
        val flight = SingleFlight<String, Int>(scope)
        val release = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        var runs = 0
        val load: suspend () -> Int = { runs++; started.complete(Unit); release.await(); 7 }

        val first = async { flight.run("w", load) }
        withTimeout(5_000) { started.await() }
        val second = async { flight.run("w", load) }
        delay(50)
        first.cancelAndJoin()
        release.complete(Unit)

        assertEquals(7, withTimeout(5_000) { second.await() })
        assertEquals(1, runs)
    }
}
