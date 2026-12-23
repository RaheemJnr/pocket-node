package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.models.AccountStatusResponse
import com.rjnr.pocketnode.data.sync.state.RecordingLogger
import com.rjnr.pocketnode.data.sync.state.SyncStateCheckInputs
import com.rjnr.pocketnode.data.sync.state.SyncStateJson
import com.rjnr.pocketnode.data.sync.state.SyncStateReader
import com.rjnr.pocketnode.data.sync.state.SyncStateShadowCheck
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The sync state shadow check's cadence on the poll loop (sync diet step 2b). */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncPollerSyncStateCheckTest {

    private class Source(
        var inputs: () -> SyncStateCheckInputs? = {
            SyncStateCheckInputs({ "wallet-a" }, "TESTNET", emptyMap())
        },
    ) : SyncPollSource {
        var pollCount = 0
        override fun hasWalletInfo(): Boolean = true
        override suspend fun getAccountStatus(): Result<AccountStatusResponse> {
            pollCount++
            return Result.success(AccountStatusResponse("addr", true, "1005", "1000", 1.0, true))
        }
        override suspend fun syncStateCheckInputs(): SyncStateCheckInputs? = inputs()
    }

    private class Rig {
        val clock = FakeClock()
        val logger = RecordingLogger()
        val api = FakeLightClientApi().apply {
            statusCode = 1
            enqueue("callRpc", SyncStateJson.response(SyncStateJson.entry(SyncStateJson.ARGS_A)))
            enqueue("getScripts", SyncStateJson.scripts(SyncStateJson.ARGS_A to 1_000L))
        }
        val poller = SyncPoller(
            FakeSyncPreferences(),
            logger,
            clock,
            SyncStateShadowCheck(
                SyncStateReader(api, NoopLogger, EmptyCoroutineContext),
                api,
                Json { ignoreUnknownKeys = true },
                logger,
                clock,
                EmptyCoroutineContext,
            ),
        )

        /** Ten seconds of loop (one synced-cadence tick) and of wall clock. */
        fun TestScope.tick() {
            clock.advance(10_000)
            advanceTimeBy(10_000)
            runCurrent()
        }
    }

    @Test
    fun `runs at most once a minute by the wall clock`() = runTest {
        val rig = Rig()
        val source = Source()
        rig.poller.start(backgroundScope, source)
        runCurrent()
        assertEquals(0, rig.api.callsTo("callRpc").size, "the first tick does not check")

        with(rig) { repeat(5) { tick() } }
        assertEquals(0, rig.api.callsTo("callRpc").size, "50 s after start: none yet")

        with(rig) { tick() }
        assertEquals(1, rig.api.callsTo("callRpc").size, "60 s after start")

        with(rig) { repeat(5) { tick() } }
        assertEquals(1, rig.api.callsTo("callRpc").size, "50 s later: still one")

        with(rig) { tick() }
        assertEquals(2, rig.api.callsTo("callRpc").size, "60 s after the first")
        assertTrue(source.pollCount >= 13)
    }

    @Test
    fun `a clock that goes backwards does not stop the check`() = runTest {
        val rig = Rig()
        rig.poller.start(backgroundScope, Source())
        runCurrent()
        with(rig) { repeat(6) { tick() } }
        assertEquals(1, rig.api.callsTo("callRpc").size)

        // The wall clock steps back ten minutes (NTP, or the user).
        rig.clock.now -= 10 * 60 * 1_000L
        with(rig) { tick() }
        assertEquals(2, rig.api.callsTo("callRpc").size, "runs now instead of in ten minutes")

        with(rig) { repeat(5) { tick() } }
        assertEquals(2, rig.api.callsTo("callRpc").size, "and the interval restarts from the new time")
        with(rig) { tick() }
        assertEquals(3, rig.api.callsTo("callRpc").size)
    }

    @Test
    fun `never reads the record while the node is not running`() = runTest {
        val rig = Rig()
        rig.api.statusCode = 0
        rig.poller.start(backgroundScope, Source())
        runCurrent()
        with(rig) { repeat(20) { tick() } }
        assertTrue(rig.api.callsTo("callRpc").isEmpty())
    }

    @Test
    fun `no inputs from the source means no check`() = runTest {
        val rig = Rig()
        rig.poller.start(backgroundScope, Source(inputs = { null }))
        runCurrent()
        with(rig) { repeat(20) { tick() } }
        assertTrue(rig.api.callsTo("status").isEmpty())
        assertTrue(rig.api.callsTo("callRpc").isEmpty())
    }

    @Test
    fun `a failing check never stops the poll`() = runTest {
        val rig = Rig()
        val source = Source(inputs = { throw IllegalStateException("boom") })
        rig.poller.start(backgroundScope, source)
        runCurrent()
        with(rig) { repeat(20) { tick() } }
        assertTrue(source.pollCount >= 21, "polls kept running: ${source.pollCount}")
        assertEquals(1, rig.logger.lines.count { it.level == 'w' })
    }

    @Test
    fun `stop cancels the loop and the check with it`() = runTest {
        val rig = Rig()
        rig.poller.start(backgroundScope, Source())
        runCurrent()
        with(rig) { repeat(6) { tick() } }
        rig.poller.stop()
        with(rig) { repeat(20) { tick() } }
        assertEquals(1, rig.api.callsTo("callRpc").size)
    }
}
