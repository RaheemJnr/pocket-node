package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.models.AccountStatusResponse
import com.rjnr.pocketnode.data.sync.state.RecordingLogger
import com.rjnr.pocketnode.data.sync.state.SyncStateCheckInputs
import com.rjnr.pocketnode.data.sync.state.SyncStateJson
import com.rjnr.pocketnode.data.sync.state.SyncStateReader
import com.rjnr.pocketnode.data.sync.state.SyncStateShadowCheck
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The sync state check with a `get_sync_state` call that blocks on a real IO
 * thread, the way a long Rust hold would: the poll keeps its cadence, only one
 * check is ever in flight, and stop() cancels a blocked one. JVM only, for the
 * real thread and latch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncPollerBlockedSyncStateCheckTest {

    /** A bridge whose callRpc blocks until [gate] opens. Thread-safe counters only. */
    private class GatedApi : FakeLightClientApi() {
        val gate = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val rpcCalls = AtomicInteger(0)
        val inFlight = AtomicInteger(0)
        val maxInFlight = AtomicInteger(0)

        override fun status(): Int = 1

        override fun callRpc(method: String): String? {
            rpcCalls.incrementAndGet()
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            entered.countDown()
            try {
                gate.await(10, TimeUnit.SECONDS)
            } finally {
                inFlight.decrementAndGet()
            }
            return SyncStateJson.response(SyncStateJson.entry(SyncStateJson.ARGS_A))
        }

        override fun getScripts(): String? = SyncStateJson.scripts(SyncStateJson.ARGS_A to 1_000L)

        override fun getTipHeader(): String? = null
    }

    private class Source : SyncPollSource {
        val polls = AtomicInteger(0)
        override fun hasWalletInfo(): Boolean = true
        override suspend fun getAccountStatus(): Result<AccountStatusResponse> {
            polls.incrementAndGet()
            return Result.success(AccountStatusResponse("addr", true, "1005", "1000", 1.0, true))
        }
        override suspend fun syncStateCheckInputs(): SyncStateCheckInputs =
            SyncStateCheckInputs({ "wallet-a" }, "TESTNET", emptyMap())
    }

    private class Rig {
        val clock = FakeClock()
        val logger = RecordingLogger()
        val api = GatedApi()
        val source = Source()
        val poller = SyncPoller(
            FakeSyncPreferences(),
            logger,
            clock,
            SyncStateShadowCheck(
                SyncStateReader(api, logger, Dispatchers.IO),
                api,
                Json { ignoreUnknownKeys = true },
                logger,
                clock,
                Dispatchers.IO,
            ),
        )

        fun TestScope.tick() {
            clock.advance(10_000)
            advanceTimeBy(10_000)
            runCurrent()
        }

        /** Start, run a minute of ticks, and wait for the check to block in callRpc. */
        fun TestScope.startAndBlock() {
            poller.start(backgroundScope, source)
            runCurrent()
            repeat(6) { tick() }
            // Each IO hop resumes on the test dispatcher, so keep running it
            // until the check has made it into callRpc.
            var reached = false
            repeat(250) {
                if (reached) return@repeat
                runCurrent()
                reached = api.entered.await(20, TimeUnit.MILLISECONDS)
            }
            assertTrue(reached, "the check reached callRpc")
        }

        /** Let the dispatcher pick up whatever the IO thread handed back. */
        fun TestScope.settle() {
            repeat(50) {
                runCurrent()
                if (api.inFlight.get() == 0) {
                    Thread.sleep(20)
                    runCurrent()
                    return
                }
                Thread.sleep(20)
            }
        }

        fun summaries() = synchronized(logger) { logger.containing("summary").size }
    }

    @Test
    fun `poll ticks keep their cadence while a check is blocked and only one check is in flight`() = runTest {
        val rig = Rig()
        with(rig) {
            startAndBlock()
            val before = source.polls.get()
            // Two more check intervals pass while the first call is still held.
            repeat(12) { tick() }
            assertTrue(source.polls.get() - before >= 12, "ticks kept running: ${source.polls.get() - before}")
            assertEquals(1, api.rpcCalls.get(), "no second check while one is in flight")
            assertEquals(1, api.maxInFlight.get())

            // Control: once released, the check completes and summarises.
            api.gate.countDown()
            settle()
            assertEquals(1, summaries())
        }
    }

    @Test
    fun `stop cancels a blocked check`() = runTest {
        val rig = Rig()
        with(rig) {
            startAndBlock()
            poller.stop()
            api.gate.countDown()
            settle()
            assertEquals(0, summaries(), "a cancelled check compares nothing")
            repeat(12) { tick() }
            assertEquals(1, api.rpcCalls.get(), "no check after stop")
        }
    }
}
