package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.sync.state.SyncStateJson.ARGS_A
import com.rjnr.pocketnode.data.sync.state.SyncStateJson.ARGS_B
import com.rjnr.pocketnode.data.sync.state.SyncStateJson.ARGS_CANDIDATE
import com.rjnr.pocketnode.data.sync.state.SyncStateJson.CODE_HASH
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncStateShadowCheckTest {

    private class Rig {
        val clock = FakeClock()
        val api = FakeLightClientApi().apply { statusCode = 1 }
        val logger = RecordingLogger()
        val check = SyncStateShadowCheck(
            reader = SyncStateReader(api, logger, EmptyCoroutineContext),
            api = api,
            json = Json { ignoreUnknownKeys = true },
            logger = logger,
            clock = clock,
            queryContext = EmptyCoroutineContext,
        )
        val wallets = mutableMapOf(ARGS_A to "wallet-a", ARGS_B to "wallet-b")
        var progress = listOf(row("wallet-a", start = 100, saved = 1_000))

        fun row(id: String, start: Long, saved: Long) =
            SyncProgressRecord(id, "TESTNET", start, saved, 0L)

        /** Script the next check's answers. The tip header is fresh unless [tipAgeMs] says otherwise. */
        fun answer(
            rpc: String = SyncStateJson.response(SyncStateJson.entry(ARGS_A)),
            scripts: String = SyncStateJson.scripts(ARGS_A to 1_000L),
            tip: Long = 1_005,
            tipAgeMs: Long = 0,
        ) {
            api.reset()
            api.statusCode = 1
            api.enqueue("callRpc", rpc)
            api.enqueue("getScripts", scripts)
            api.enqueue("getTipHeader", SyncStateJson.tipHeader(tip, clock.now - tipAgeMs))
        }

        suspend fun run() = check.check { SyncStateCheckInputs({ wallets[it] }, progress) }

        fun disagreements() = logger.containing("sync state disagrees")
    }

    @Test
    fun `no disagreement line when the record matches`() = runTest {
        val rig = Rig()
        rig.answer()
        rig.run()
        assertTrue(rig.disagreements().isEmpty(), rig.logger.lines.toString())
        assertEquals(1, rig.api.callsTo("callRpc").size)
    }

    @Test
    fun `record ahead of the cursor`() = runTest {
        val rig = Rig()
        rig.answer(rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, syncedTo = 1_002)))
        rig.run()
        val line = rig.disagreements().single().msg
        assertTrue("wallet=wallet-a" in line && "kind=record_ahead" in line && "cursor=1000" in line, line)
    }

    @Test
    fun `record missing while the app has a block`() = runTest {
        val rig = Rig()
        rig.answer(rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, syncedTo = null, floor = null)))
        rig.run()
        assertTrue("kind=record_missing" in rig.disagreements().single().msg)
    }

    @Test
    fun `a script missing from the record list is record missing too`() = runTest {
        val rig = Rig()
        rig.answer(rpc = SyncStateJson.response())
        rig.run()
        assertTrue("kind=record_missing" in rig.disagreements().single().msg)
    }

    @Test
    fun `record behind the saved block`() = runTest {
        val rig = Rig()
        rig.progress = listOf(rig.row("wallet-a", start = 100, saved = 2_001))
        rig.answer(scripts = SyncStateJson.scripts(ARGS_A to 1_000L), tip = 2_005)
        rig.run()
        assertTrue(rig.disagreements().any { "kind=record_behind" in it.msg }, rig.logger.lines.toString())

        val within = Rig()
        within.progress = listOf(within.row("wallet-a", start = 100, saved = 2_000))
        within.answer(scripts = SyncStateJson.scripts(ARGS_A to 1_000L), tip = 2_005)
        within.run()
        assertFalse(within.disagreements().any { "kind=record_behind" in it.msg }, "exactly the window is fine")
    }

    @Test
    fun `floor differs from the light start`() = runTest {
        val rig = Rig()
        rig.progress = listOf(rig.row("wallet-a", start = 90, saved = 1_000))
        rig.answer()
        rig.run()
        val line = rig.disagreements().single().msg
        assertTrue("kind=floor_mismatch" in line && "floor=100" in line && "light_start=90" in line, line)
    }

    @Test
    fun `ready disagrees says which side was ready and logs again when the side flips`() = runTest {
        val rig = Rig()
        rig.answer(rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, ready = false)))
        rig.run()
        assertEquals(1, rig.disagreements().size, rig.logger.lines.toString())
        assertTrue("kind=ready_disagrees ready=app_ready" in rig.disagreements().single().msg)

        // Stale tip: the app rule says not ready, the record says ready.
        rig.answer(tipAgeMs = 11 * 60 * 1_000L)
        rig.run()
        assertEquals(2, rig.disagreements().size)
        assertTrue("kind=ready_disagrees ready=record_ready" in rig.disagreements().last().msg)
    }

    @Test
    fun `an unknown ready on either side is not compared`() = runTest {
        val rig = Rig()
        rig.answer(rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, ready = null)))
        rig.run()
        rig.answer(tip = 1_005, scripts = "garbage")
        rig.run()
        assertFalse(rig.disagreements().any { "ready_disagrees" in it.msg }, rig.logger.lines.toString())
    }

    @Test
    fun `a repeated disagreement logs once and clears once and logs again when it returns`() = runTest {
        val rig = Rig()
        val ahead = SyncStateJson.response(SyncStateJson.entry(ARGS_A, syncedTo = 1_002))
        repeat(3) {
            rig.answer(rpc = ahead)
            rig.run()
            rig.clock.advance(60_000)
        }
        assertEquals(1, rig.disagreements().size)

        rig.answer()
        rig.run()
        rig.answer()
        rig.run()
        assertEquals(1, rig.logger.containing("agrees again").size)

        rig.answer(rpc = ahead)
        rig.run()
        assertEquals(2, rig.disagreements().size)
    }

    @Test
    fun `scripts with no wallet are skipped`() = runTest {
        val rig = Rig()
        rig.answer(
            rpc = SyncStateJson.response(
                SyncStateJson.entry(ARGS_A),
                SyncStateJson.entry(ARGS_CANDIDATE, syncedTo = 5_000),
            ),
            scripts = SyncStateJson.scripts(ARGS_A to 1_000L, ARGS_CANDIDATE to 10L),
        )
        rig.run()
        assertTrue(rig.disagreements().isEmpty(), rig.logger.lines.toString())
    }

    @Test
    fun `divergence counters log when they go up`() = runTest {
        val rig = Rig()
        fun rpc(removed: Long) = SyncStateJson.response(
            SyncStateJson.entry(ARGS_A),
            divergences = mapOf("data_removed" to removed, "rewind_kept" to 0),
        )
        rig.answer(rpc = rpc(0))
        rig.run()
        rig.answer(rpc = rpc(2))
        rig.run()
        rig.answer(rpc = rpc(2))
        rig.run()
        val lines = rig.logger.containing("divergence data_removed")
        assertEquals(1, lines.size)
        assertTrue("data_removed=2 (+2)" in lines.single().msg)
    }

    @Test
    fun `summary at most once an hour`() = runTest {
        val rig = Rig()
        repeat(3) {
            rig.answer()
            rig.run()
            rig.clock.advance(60_000)
        }
        assertEquals(1, rig.logger.containing("summary").size)
        rig.clock.advance(60 * 60 * 1_000L)
        rig.answer(rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, syncedTo = 1_002)))
        rig.run()
        val summaries = rig.logger.containing("summary")
        assertEquals(2, summaries.size)
        assertTrue("checks=4" in summaries.last().msg && "record_ahead=1" in summaries.last().msg, summaries.last().msg)
    }

    @Test
    fun `no address or args or code hash in any line`() = runTest {
        val rig = Rig()
        rig.progress = listOf(rig.row("wallet-a", start = 90, saved = 5_000), rig.row("wallet-b", start = 1, saved = 1))
        rig.answer(
            rpc = SyncStateJson.response(
                SyncStateJson.entry(ARGS_A, syncedTo = 1_002, ready = false),
                SyncStateJson.entry(ARGS_B, syncedTo = null, floor = null),
                divergences = mapOf("stale_rebuilt" to 3),
            ),
            scripts = SyncStateJson.scripts(ARGS_A to 1_000L, ARGS_B to 900L),
        )
        rig.run()
        rig.answer(rpc = SyncStateJson.error(-32603))
        rig.run()
        rig.answer(rpc = "garbage")
        rig.run()
        assertTrue(rig.disagreements().size >= 4, rig.logger.lines.toString())
        val forbidden = listOf(ARGS_A, ARGS_B, CODE_HASH).flatMap { listOf(it, it.removePrefix("0x"), it.removePrefix("0x").take(16)) } +
            listOf("ckb1", "ckt1")
        for (line in rig.logger.lines) {
            for (bad in forbidden) assertFalse(bad in line.msg, "leaked '$bad' in: ${line.msg}")
        }
    }

    @Test
    fun `failures never escape and log once per cause`() = runTest {
        val rig = Rig()
        val throwing = object : FakeLightClientApi() {
            init { statusCode = 1 }
            override fun getScripts(): String? = throw IllegalStateException("native")
        }.enqueue("callRpc", SyncStateJson.response(SyncStateJson.entry(ARGS_A)))
        val check = SyncStateShadowCheck(
            SyncStateReader(throwing, rig.logger, EmptyCoroutineContext), throwing,
            Json { ignoreUnknownKeys = true }, rig.logger, rig.clock, EmptyCoroutineContext,
        )
        repeat(3) { check.check { SyncStateCheckInputs({ "wallet-a" }, emptyList()) } }
        repeat(3) { check.check { throw IllegalStateException("inputs") } }
        val warnings = rig.logger.lines.filter { it.level == 'w' }
        assertEquals(1, warnings.size, warnings.toString())
        assertFalse("native" in warnings.single().msg, "exception messages are not logged")

        rig.answer(rpc = SyncStateJson.error(-32603))
        repeat(2) { rig.run() }
        rig.answer(rpc = null.toString())
        repeat(2) { rig.run() }
        assertEquals(3, rig.logger.lines.count { it.level == 'w' })
    }

    @Test
    fun `nothing is read while the node is not running or there are no inputs`() = runTest {
        val rig = Rig()
        rig.answer()
        rig.api.statusCode = 2
        rig.run()
        rig.api.statusCode = 1
        rig.check.check { null }
        assertTrue(rig.api.callsTo("callRpc").isEmpty())
        assertTrue(rig.logger.lines.isEmpty())
    }

    @Test
    fun `method not found turns the check off with one line`() = runTest {
        val rig = Rig()
        rig.answer(rpc = SyncStateJson.error(-32601))
        repeat(3) { rig.run() }
        assertTrue(rig.check.isDisabled)
        assertEquals(1, rig.api.callsTo("callRpc").size)
        assertEquals(1, rig.logger.lines.size, rig.logger.lines.toString())
    }
}
