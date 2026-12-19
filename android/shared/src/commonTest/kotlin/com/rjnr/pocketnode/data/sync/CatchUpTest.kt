package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CatchUpTest {

    /** Live-scripted node: the tip and script heights can change between polls. */
    private class LiveNode : FakeLightClientApi() {
        var tipNumber = 1_000L
        var tipTimestampMs = 0L
        var scriptBlocks: Map<String, Long> = mapOf(ARGS to 1_000L)
        var nullScriptReads = 0
        var tipJsonNull = 0

        override fun getTipHeader(): String? {
            calls += Call("getTipHeader", emptyList())
            if (tipJsonNull > 0) { tipJsonNull--; return null }
            return """{"hash":"0x00","number":"0x${tipNumber.toString(16)}","epoch":"0x0",
                "timestamp":"0x${tipTimestampMs.toString(16)}","parent_hash":"0x00",
                "transactions_root":"0x00","proposals_hash":"0x00","extra_hash":"0x00",
                "dao":"0x00","nonce":"0x0"}"""
        }

        override fun getScripts(): String? {
            calls += Call("getScripts", emptyList())
            if (nullScriptReads > 0) { nullScriptReads--; return null }
            return scriptBlocks.entries.joinToString(prefix = "[", postfix = "]") { (args, block) ->
                """{"script":{"code_hash":"0x9b","hash_type":"type","args":"$args"},
                    "script_type":"lock","block_number":"0x${block.toString(16)}"}"""
            }
        }

        override fun getPeers(): String? {
            calls += Call("getPeers", emptyList())
            return """[{"version":"1","node_id":"a","connected_duration":"0x1"},
                {"version":"1","node_id":"b","connected_duration":"0x1"}]"""
        }
    }

    private val node = LiveNode()
    private val json = Json { ignoreUnknownKeys = true }

    private fun TestScope.nowMs() = BASE + testScheduler.currentTime

    private fun TestScope.catchUp(): CatchUp {
        val clock = Clock { nowMs() }
        node.tipTimestampMs = nowMs()
        return CatchUp(node, json, NoopLogger, clock, queryContext = Dispatchers.Unconfined)
    }

    @Test
    fun returnsCaughtUpWhenAllScriptsWithinTen() = runTest {
        node.scriptBlocks = mapOf(ARGS to 995L)
        val r = catchUp().run(nowMs() + 30_000, { true })
        assertEquals(CatchUp.Outcome.CAUGHT_UP, r.outcome)
        assertTrue(r.tipFresh)
        assertEquals(1_000L, r.tipEnd)
        assertEquals(995L, r.minScriptEnd)
        assertEquals(2, r.peersMax)
    }

    @Test
    fun staleTipIsNotCaughtUp() = runTest {
        val c = catchUp()
        node.tipTimestampMs = nowMs() - 11 * 60 * 1_000L
        val r = c.run(nowMs() + 10_000, { true })
        assertEquals(CatchUp.Outcome.DEADLINE, r.outcome)
        assertFalse(r.tipFresh)
    }

    @Test
    fun returnsByDeadline() = runTest {
        node.scriptBlocks = mapOf(ARGS to 0L)
        val r = catchUp().run(nowMs() + 10_000, { true })
        assertEquals(CatchUp.Outcome.DEADLINE, r.outcome)
        assertEquals(0L, r.minScriptEnd)
        assertTrue(r.elapsedMs <= 8_000L, "elapsed ${r.elapsedMs} must leave the 2 s margin")
    }

    @Test
    fun nodeNotReadyReturnsWithoutPolling() = runTest {
        val r = catchUp().run(nowMs() + 30_000, { false })
        assertEquals(CatchUp.Outcome.NODE_NOT_READY, r.outcome)
        assertTrue(node.calls.none { it.function == "getTipHeader" || it.function == "getScripts" })
    }

    @Test
    fun noScriptsReturnsNoScripts() = runTest {
        node.scriptBlocks = emptyMap()
        val r = catchUp().run(nowMs() + 30_000, { true })
        assertEquals(CatchUp.Outcome.NO_SCRIPTS, r.outcome)
    }

    @Test
    fun scriptArgsFilterIgnoresOtherScripts() = runTest {
        node.scriptBlocks = mapOf(ARGS to 1_000L, "0xbb" to 0L)
        val r = catchUp().run(nowMs() + 30_000, { true }, scriptArgs = setOf(ARGS))
        assertEquals(CatchUp.Outcome.CAUGHT_UP, r.outcome)
    }

    @Test
    fun cancellationPropagates() = runTest {
        node.scriptBlocks = mapOf(ARGS to 0L)
        val c = catchUp()
        var finished = false
        val job = launch {
            c.run(nowMs() + 600_000, { true })
            finished = true
        }
        advanceTimeBy(3_000)
        runCurrent()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertFalse(finished)
        val callsAtCancel = node.calls.size
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(callsAtCancel, node.calls.size)
    }

    @Test
    fun neverCallsStartStopSetScriptsSend() = runTest {
        node.scriptBlocks = mapOf(ARGS to 0L)
        catchUp().run(nowMs() + 10_000, { true })
        val forbidden = setOf("start", "stop", "setScripts", "sendTransaction", "init")
        assertTrue(node.calls.none { it.function in forbidden }, node.calls.map { it.function }.toString())
    }

    @Test
    fun unregisteredFilterArgIsNotCaughtUp() = runTest {
        node.scriptBlocks = mapOf(ARGS to 1_000L)
        val r = catchUp().run(nowMs() + 10_000, { true }, scriptArgs = setOf(ARGS, "0xnotregistered"))
        assertEquals(CatchUp.Outcome.DEADLINE, r.outcome)
    }

    @Test
    fun transientNullScriptsKeepsPolling() = runTest {
        node.nullScriptReads = 5
        val r = catchUp().run(nowMs() + 30_000, { true })
        assertEquals(CatchUp.Outcome.CAUGHT_UP, r.outcome)
    }

    @Test
    fun emptyScriptsNeedsThreeConsecutiveReads() = runTest {
        node.scriptBlocks = emptyMap()
        val r = catchUp().run(nowMs() + 30_000, { true })
        assertEquals(CatchUp.Outcome.NO_SCRIPTS, r.outcome)
        assertEquals(3, node.callsTo("getScripts").size)
    }

    @Test
    fun futureTipIsNotFresh() = runTest {
        val c = catchUp()
        node.tipTimestampMs = nowMs() + 6 * 60 * 60 * 1_000L
        val r = c.run(nowMs() + 10_000, { true })
        assertEquals(CatchUp.Outcome.DEADLINE, r.outcome)
        assertFalse(r.tipFresh)
    }

    @Test
    fun elapsedIsNeverNegative() = runTest {
        var t = BASE
        val clock = Clock { t -= 5_000; t }
        val c = CatchUp(node, json, NoopLogger, clock, queryContext = Dispatchers.Unconfined)
        node.tipTimestampMs = BASE
        val r = c.run(BASE + 600_000, { true })
        assertTrue(r.elapsedMs >= 0L, "elapsed ${r.elapsedMs}")
    }

    @Test
    fun nodeReadyExceptionIsNodeNotReady() = runTest {
        val r = catchUp().run(nowMs() + 30_000, { error("boom") })
        assertEquals(CatchUp.Outcome.NODE_NOT_READY, r.outcome)
    }

    @Test
    fun tipStartComesFromFirstSuccessfulRead() = runTest {
        node.tipJsonNull = 2
        node.scriptBlocks = mapOf(ARGS to 0L)
        val r = catchUp().run(nowMs() + 10_000, { true })
        assertEquals(1_000L, r.tipStart)
    }

    private companion object {
        const val BASE = 1_700_000_000_000L
        const val ARGS = "0xaa"
    }
}
