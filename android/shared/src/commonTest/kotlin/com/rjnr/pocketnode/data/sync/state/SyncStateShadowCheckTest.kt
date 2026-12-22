package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.storage.SyncProgressStartStore
import com.rjnr.pocketnode.data.storage.SyncStartStore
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
        val cache = SyncStateCache()
        val check = SyncStateShadowCheck(
            reader = SyncStateReader(api, logger, EmptyCoroutineContext),
            api = api,
            json = Json { ignoreUnknownKeys = true },
            logger = logger,
            clock = clock,
            queryContext = EmptyCoroutineContext,
            cache = cache,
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
            tipHeader: Boolean = true,
        ) {
            api.reset()
            api.statusCode = 1
            api.enqueue("callRpc", rpc)
            api.enqueue("getScripts", scripts)
            if (tipHeader) api.enqueue("getTipHeader", SyncStateJson.tipHeader(tip, clock.now - tipAgeMs))
        }

        suspend fun run() = check.check { SyncStateCheckInputs({ wallets[it] }, progress) }

        /** Answer the same way and check [times] times, a minute apart. */
        suspend fun runTimes(
            times: Int,
            rpc: String = SyncStateJson.response(SyncStateJson.entry(ARGS_A)),
            scripts: String = SyncStateJson.scripts(ARGS_A to 1_000L),
            tipAgeMs: Long = 0,
            tipHeader: Boolean = true,
        ) = repeat(times) {
            answer(rpc = rpc, scripts = scripts, tipAgeMs = tipAgeMs, tipHeader = tipHeader)
            run()
            clock.advance(60_000)
        }

        fun disagreements() = logger.containing("sync state disagrees")
    }

    private val ahead = SyncStateJson.response(SyncStateJson.entry(ARGS_A, syncedTo = 1_002, legacyCursor = 1_000))
    private val notReady = SyncStateJson.response(SyncStateJson.entry(ARGS_A, ready = false))

    @Test
    fun `each clean read lands in the cache and a failed one keeps it`() = runTest {
        val rig = Rig()
        rig.answer(rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, floor = 77)))
        rig.run()
        val first = rig.cache.latest
        assertEquals(78L, rig.cache.lockRecord(ARGS_A)?.coveredFrom)
        assertEquals(rig.clock.now, first?.readAtMs)

        rig.clock.advance(60_000)
        rig.answer(rpc = SyncStateJson.error(-32603))
        rig.run()
        assertTrue(rig.cache.latest === first, "an RPC error does not take the record away")
        assertEquals(SyncStateCache.FAILURE_RPC_ERROR, rig.cache.lastFailure)

        rig.answer(rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, floor = 50)))
        rig.run()
        assertEquals(51L, rig.cache.lockRecord(ARGS_A)?.coveredFrom)
        assertEquals(null, rig.cache.lastFailure)
    }

    @Test
    fun `an old native library is recorded as the cache's failure`() = runTest {
        val rig = Rig()
        rig.answer(rpc = SyncStateJson.error(SyncStateParser.METHOD_NOT_FOUND))
        rig.run()
        assertEquals(null, rig.cache.latest)
        assertEquals(SyncStateCache.FAILURE_METHOD_MISSING, rig.cache.lastFailure)
    }

    @Test
    fun `no disagreement line when the record matches`() = runTest {
        val rig = Rig()
        rig.runTimes(3)
        assertTrue(rig.disagreements().isEmpty(), rig.logger.lines.toString())
    }

    @Test
    fun `record ahead of the cursor`() = runTest {
        val rig = Rig()
        rig.runTimes(SyncStateShadowCheck.AHEAD_CHECKS, rpc = ahead)
        val line = rig.disagreements().single().msg
        assertTrue("wallet=wallet-a" in line && "kind=record_ahead" in line && "cursor=1000" in line, line)
    }

    @Test
    fun `record missing while the cursor is above 0`() = runTest {
        val rig = Rig()
        rig.runTimes(1, rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, syncedTo = null, floor = null, legacyCursor = 1_000)))
        assertTrue(rig.disagreements().isEmpty(), "needs ${SyncStateShadowCheck.MISSING_CHECKS} checks")
        rig.runTimes(1, rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, syncedTo = null, floor = null, legacyCursor = 1_000)))
        assertTrue("kind=record_missing" in rig.disagreements().single().msg)
    }

    @Test
    fun `a script missing from the record list is record missing too`() = runTest {
        val rig = Rig()
        // Once could be a script registered between the two reads.
        rig.runTimes(1, rpc = SyncStateJson.response())
        assertTrue(rig.disagreements().isEmpty())
        rig.runTimes(1, rpc = SyncStateJson.response())
        assertTrue("kind=record_missing" in rig.disagreements().single().msg)
    }

    @Test
    fun `record behind the cursor`() = runTest {
        // K3: measured against the cursor only. The saved block no longer
        // advances, so it is neither compared nor printed.
        val rig = Rig()
        rig.answer(
            rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, legacyCursor = 2_001)),
            scripts = SyncStateJson.scripts(ARGS_A to 2_001L),
            tip = 2_005,
        )
        rig.run()
        val line = rig.disagreements().single { "kind=record_behind" in it.msg }.msg
        assertTrue("synced_to=1000 cursor=2001 floor=100 light_start=100" in line, line)
        assertFalse("saved=" in line, line)

        val within = Rig()
        within.answer(
            rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, legacyCursor = 2_000)),
            scripts = SyncStateJson.scripts(ARGS_A to 2_000L),
            tip = 2_005,
        )
        within.run()
        assertFalse(within.disagreements().any { "kind=record_behind" in it.msg }, "exactly the window is fine")
    }

    @Test
    fun `a saved block far ahead of the record is not a disagreement`() = runTest {
        // A 1.8.10 row whose saved point stopped advancing at K3, or one far
        // above: neither is compared any more.
        val rig = Rig()
        rig.progress = listOf(rig.row("wallet-a", start = 100, saved = 23_000_000))
        rig.runTimes(3)
        assertTrue(rig.disagreements().isEmpty(), rig.logger.lines.toString())
    }

    @Test
    fun `the lines still parse with the release gate format`() = runTest {
        val rig = Rig()
        rig.progress = listOf(rig.row("wallet-a", start = 90, saved = 1_000))
        rig.answer()
        rig.run()
        // tools/release-gate lib/synclog.py: "sync state disagrees " lines with
        // kind=, floor=<n> and light_start=<n> (app_late: floor below
        // light_start), and "sync state summary " with checks=, wallets= and
        // rpc_ms=<min>/<max>/<last>.
        val line = rig.disagreements().single().msg
        assertTrue(line.startsWith("sync state disagrees "), line)
        assertTrue(Regex("""\bkind=floor_mismatch\b""").containsMatchIn(line), line)
        assertEquals("100", Regex("""\bfloor=(\d+)""").find(line)?.groupValues?.get(1), line)
        assertEquals("90", Regex("""\blight_start=(\d+)""").find(line)?.groupValues?.get(1), line)
        val summary = rig.logger.containing("sync state summary").single().msg
        assertTrue(summary.startsWith("sync state summary "), summary)
        assertTrue(Regex("""\bchecks=\d+""").containsMatchIn(summary), summary)
        assertTrue(Regex("""\bwallets=\d+""").containsMatchIn(summary), summary)
        assertTrue(Regex("""\brpc_ms=[\d-]+/\d+/""").containsMatchIn(summary), summary)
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
        rig.runTimes(SyncStateShadowCheck.READY_CHECKS, rpc = notReady)
        assertEquals(1, rig.disagreements().size, rig.logger.lines.toString())
        assertTrue("kind=ready_disagrees ready=app_ready" in rig.disagreements().single().msg)

        // Stale tip: the app rule says not ready, the record says ready.
        rig.runTimes(SyncStateShadowCheck.READY_CHECKS, tipAgeMs = 11 * 60 * 1_000L)
        assertEquals(2, rig.disagreements().size)
        assertTrue("kind=ready_disagrees ready=record_ready" in rig.disagreements().last().msg)
    }

    @Test
    fun `ready disagreement is logged only after three checks in a row and flips are counted`() = runTest {
        val rig = Rig()
        // Disagree, disagree, agree, disagree, disagree: never three in a row.
        rig.runTimes(2, rpc = notReady)
        rig.runTimes(1)
        rig.runTimes(2, rpc = notReady)
        assertTrue(rig.disagreements().isEmpty(), rig.logger.lines.toString())
        rig.runTimes(1, rpc = notReady)
        assertEquals(1, rig.disagreements().size)

        rig.clock.advance(SyncStateShadowCheck.SUMMARY_INTERVAL_MS)
        rig.runTimes(1)
        val summary = rig.logger.containing("summary").last().msg
        // The first summary came with the first check; since then the
        // comparison changed disagree -> agree -> disagree -> agree.
        assertTrue("ready_flips=3" in summary, summary)
    }

    @Test
    fun `record ahead is logged only after two checks in a row`() = runTest {
        val rig = Rig()
        rig.runTimes(1, rpc = ahead)
        rig.runTimes(1)
        rig.runTimes(1, rpc = ahead)
        assertTrue(rig.disagreements().isEmpty(), rig.logger.lines.toString())
        rig.runTimes(1, rpc = ahead)
        assertTrue("kind=record_ahead" in rig.disagreements().single().msg)
    }

    @Test
    fun `an unknown ready on either side is not compared`() = runTest {
        val rig = Rig()
        rig.runTimes(3, rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, ready = null)))
        rig.runTimes(3, rpc = notReady, tipHeader = false)
        rig.runTimes(3, rpc = SyncStateJson.response(SyncStateJson.entry(ARGS_A, ready = false, legacyCursor = null)))
        assertFalse(rig.disagreements().any { "ready_disagrees" in it.msg }, rig.logger.lines.toString())
    }

    @Test
    fun `a repeated disagreement logs once and clears once and logs again when it returns`() = runTest {
        val rig = Rig()
        rig.runTimes(4, rpc = ahead)
        assertEquals(1, rig.disagreements().size)

        rig.runTimes(2)
        assertEquals(1, rig.logger.containing("agrees again").size)

        rig.runTimes(SyncStateShadowCheck.AHEAD_CHECKS, rpc = ahead)
        assertEquals(2, rig.disagreements().size)
    }

    @Test
    fun `scripts with no wallet are skipped`() = runTest {
        val rig = Rig()
        rig.runTimes(
            3,
            rpc = SyncStateJson.response(
                SyncStateJson.entry(ARGS_A),
                SyncStateJson.entry(ARGS_CANDIDATE, syncedTo = 5_000),
            ),
            scripts = SyncStateJson.scripts(ARGS_A to 1_000L, ARGS_CANDIDATE to 10L),
        )
        assertTrue(rig.disagreements().isEmpty(), rig.logger.lines.toString())
    }

    @Test
    fun `a cursor that moved between the two reads makes no disagreement`() = runTest {
        val rig = Rig()
        // get_scripts, read after get_sync_state, sees a rewind and then
        // forward progress; the record agrees with its own legacy_cursor.
        rig.runTimes(3, scripts = SyncStateJson.scripts(ARGS_A to 500L))
        rig.runTimes(3, scripts = SyncStateJson.scripts(ARGS_A to 3_000L))
        assertTrue(rig.disagreements().isEmpty(), rig.logger.lines.toString())
    }

    @Test
    fun `unavailable inputs neither clear a disagreement nor log it again`() = runTest {
        val rig = Rig()
        rig.runTimes(SyncStateShadowCheck.READY_CHECKS, rpc = notReady)
        rig.runTimes(SyncStateShadowCheck.AHEAD_CHECKS, rpc = SyncStateJson.response(
            SyncStateJson.entry(ARGS_A, syncedTo = 1_002, legacyCursor = 1_000, ready = false),
        ))
        assertEquals(2, rig.disagreements().size, rig.logger.lines.toString())

        // No tip header: ready is undecided.
        rig.runTimes(2, rpc = SyncStateJson.response(
            SyncStateJson.entry(ARGS_A, syncedTo = 1_002, legacyCursor = 1_000, ready = false),
        ), tipHeader = false)
        // No legacy cursor: ahead and ready are undecided.
        rig.runTimes(2, rpc = SyncStateJson.response(
            SyncStateJson.entry(ARGS_A, syncedTo = 1_002, legacyCursor = null, ready = false),
        ))
        // No ready_for_send.
        rig.runTimes(2, rpc = SyncStateJson.response(
            SyncStateJson.entry(ARGS_A, syncedTo = 1_002, legacyCursor = 1_000, ready = null),
        ))
        // Wallet in neither list and get_scripts unreadable.
        rig.runTimes(2, rpc = SyncStateJson.response(), scripts = "garbage")
        assertTrue(rig.logger.containing("agrees again").isEmpty(), rig.logger.lines.toString())

        // The next valid read that still disagrees adds nothing.
        rig.runTimes(1, rpc = SyncStateJson.response(
            SyncStateJson.entry(ARGS_A, syncedTo = 1_002, legacyCursor = 1_000, ready = false),
        ))
        assertEquals(2, rig.disagreements().size, rig.logger.lines.toString())
        assertTrue(rig.logger.containing("agrees again").isEmpty())
    }

    @Test
    fun `a read that agrees clears the disagreement`() = runTest {
        val rig = Rig()
        rig.runTimes(SyncStateShadowCheck.READY_CHECKS, rpc = notReady)
        rig.runTimes(1, tipHeader = false)
        assertTrue(rig.logger.containing("agrees again").isEmpty())
        rig.runTimes(1)
        val cleared = rig.logger.containing("agrees again")
        assertEquals(1, cleared.size)
        assertTrue("kind=ready_disagrees" in cleared.single().msg)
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
    fun `summary at most once an hour with the call time`() = runTest {
        val rig = Rig()
        // Each get_sync_state call takes 40 ms on the wall clock.
        val slow = object : FakeLightClientApi() {
            override fun callRpc(method: String): String? {
                rig.clock.advance(40)
                return super.callRpc(method)
            }
        }.apply {
            statusCode = 1
            enqueue("callRpc", SyncStateJson.response(SyncStateJson.entry(ARGS_A)))
            enqueue("getScripts", SyncStateJson.scripts(ARGS_A to 1_000L))
        }
        val check = SyncStateShadowCheck(
            SyncStateReader(slow, rig.logger, EmptyCoroutineContext), slow,
            Json { ignoreUnknownKeys = true }, rig.logger, rig.clock, EmptyCoroutineContext,
        )
        repeat(3) {
            check.check { SyncStateCheckInputs({ rig.wallets[it] }, rig.progress) }
            rig.clock.advance(60_000)
        }
        assertEquals(1, rig.logger.containing("summary").size)
        assertTrue("rpc_ms=40/40/40" in rig.logger.containing("summary").single().msg)

        rig.progress = listOf(rig.row("wallet-a", start = 90, saved = 1_000))
        rig.clock.advance(SyncStateShadowCheck.SUMMARY_INTERVAL_MS)
        check.check { SyncStateCheckInputs({ rig.wallets[it] }, rig.progress) }
        val summaries = rig.logger.containing("summary")
        assertEquals(2, summaries.size)
        val last = summaries.last().msg
        assertTrue("checks=4" in last && "floor_mismatch=1" in last && "rpc_ms=40/40/40" in last, last)
    }

    @Test
    fun `no address or args or script hash in any line`() = runTest {
        val rig = Rig()
        rig.progress = listOf(rig.row("wallet-a", start = 90, saved = 5_000), rig.row("wallet-b", start = 1, saved = 1))
        rig.runTimes(
            3,
            rpc = SyncStateJson.response(
                SyncStateJson.entry(ARGS_A, syncedTo = 1_002, ready = false, legacyCursor = 1_000),
                SyncStateJson.entry(ARGS_B, syncedTo = null, floor = null, legacyCursor = 900),
                divergences = mapOf("stale_rebuilt" to 3),
            ),
            scripts = SyncStateJson.scripts(ARGS_A to 1_000L, ARGS_B to 900L),
        )
        rig.answer(rpc = SyncStateJson.error(-32603))
        rig.run()
        rig.answer(rpc = "garbage")
        rig.run()
        // K3: 4, not 5: record_behind against the saved block is gone.
        assertTrue(rig.disagreements().size >= 4, rig.logger.lines.toString())
        val forbidden = listOf(ARGS_A, ARGS_B, CODE_HASH).flatMap { listOf(it, it.removePrefix("0x"), it.removePrefix("0x").take(16)) } +
            listOf("ckb1", "ckt1", "script=", "hash=")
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
    fun `the same failure is not logged again after a success until an hour has passed`() = runTest {
        val rig = Rig()
        val failure = SyncStateJson.error(-32603)
        rig.runTimes(1, rpc = failure)
        rig.runTimes(1)
        rig.runTimes(1, rpc = failure)
        assertEquals(1, rig.logger.lines.count { it.level == 'w' }, rig.logger.lines.toString())

        rig.clock.advance(SyncStateShadowCheck.FAILURE_REPEAT_MS)
        rig.runTimes(1, rpc = failure)
        assertEquals(2, rig.logger.lines.count { it.level == 'w' })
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

/** The shadow check lowers a wallet's start choice to its proven record (sync diet step 4, K1). */
class SyncStateShadowCheckStartLoweringTest {

    private class Rig(
        start: Long = 5_000,
        val failing: Boolean = false,
        hasRow: Boolean = true,
        private val supersedeOnRead: Boolean = false,
    ) {
        val clock = FakeClock()
        val api = FakeLightClientApi().apply { statusCode = 1 }
        val logger = RecordingLogger()
        val rows = FakeSyncProgressStore(
            if (hasRow) listOf(SyncProgressRecord("wallet-a", "TESTNET", start, 7_000, 0L)) else emptyList(),
        )
        val cache = SyncStateCache()
        private val real = SyncProgressStartStore(rows)
        val writes = mutableListOf<Long>()
        private val store = object : SyncStartStore by real {
            override suspend fun get(walletId: String, network: String): Long? {
                // A user's exact start lands after the read began, before the write.
                if (supersedeOnRead) cache.invalidate()
                return real.get(walletId, network)
            }

            override suspend fun lower(walletId: String, network: String, block: Long, ts: Long): Int {
                writes += block
                if (failing) error("disk")
                return real.lower(walletId, network, block, ts)
            }
        }
        val check = SyncStateShadowCheck(
            reader = SyncStateReader(api, logger, EmptyCoroutineContext),
            api = api,
            json = Json { ignoreUnknownKeys = true },
            logger = logger,
            clock = clock,
            queryContext = EmptyCoroutineContext,
            cache = cache,
            startStore = store,
        )

        suspend fun run(entry: String) {
            api.reset()
            api.statusCode = 1
            api.enqueue("callRpc", SyncStateJson.response(entry))
            api.enqueue("getScripts", SyncStateJson.scripts(ARGS_A to 1_000L))
            api.enqueue("getTipHeader", SyncStateJson.tipHeader(1_005, clock.now))
            val progress = rows.rows.values.toList()
            check.check { SyncStateCheckInputs({ if (it == ARGS_A) "wallet-a" else null }, progress) }
            clock.advance(60_000)
        }

        fun start() = rows.rows["wallet-a" to "TESTNET"]!!.lightStartBlockNumber
    }

    @Test
    fun `a proven record lowers a higher start choice and logs it once`() = runTest {
        val rig = Rig(start = 5_000)
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
        assertEquals(100L, rig.start())
        assertEquals(7_000L, rig.rows.rows["wallet-a" to "TESTNET"]!!.localSavedBlockNumber)
        assertEquals(
            listOf("start choice lowered wallet=wallet-a from=5000 to=100"),
            rig.logger.containing("start choice lowered").map { it.msg },
        )
    }

    @Test
    fun `a lower or equal start choice is untouched`() = runTest {
        for (start in listOf(100L, 40L)) {
            val rig = Rig(start = start)
            rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
            assertEquals(start, rig.start())
            assertTrue(rig.writes.isEmpty())
        }
    }

    @Test
    fun `an unproven record writes nothing`() = runTest {
        val rig = Rig(start = 5_000)
        rig.run(SyncStateJson.entry(ARGS_A, floor = null))
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100, syncedTo = null))
        rig.run(SyncStateJson.entry(ARGS_B, floor = 100))
        rig.api.reset()
        rig.api.statusCode = 1
        rig.api.enqueue("callRpc", SyncStateJson.error(-32603))
        rig.check.check { SyncStateCheckInputs({ "wallet-a" }, rig.rows.rows.values.toList()) }
        assertTrue(rig.writes.isEmpty())
        assertEquals(5_000L, rig.start())
    }

    @Test
    fun `the same read twice writes once and a lower floor writes again`() = runTest {
        val rig = Rig(start = 5_000)
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
        assertEquals(listOf(100L), rig.writes)
        rig.run(SyncStateJson.entry(ARGS_A, floor = 50))
        assertEquals(listOf(100L, 50L), rig.writes)
        assertEquals(50L, rig.start())
    }

    @Test
    fun `a start raised within the same generation is lowered again`() = runTest {
        val rig = Rig(start = 5_000)
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
        // A registration that invalidated the cache before this generation was read
        // writes its later start only now: the next check must still see it.
        rig.rows.rows["wallet-a" to "TESTNET"] = rig.rows.rows["wallet-a" to "TESTNET"]!!.copy(lightStartBlockNumber = 4_000)
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
        assertEquals(listOf(100L, 100L), rig.writes)
        assertEquals(100L, rig.start())
    }

    @Test
    fun `a start raised by a later registration is lowered again on the same floor`() = runTest {
        val rig = Rig(start = 5_000)
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
        // The user picks a later exact start: the registration writes it and invalidates the cache.
        rig.rows.rows["wallet-a" to "TESTNET"] = rig.rows.rows["wallet-a" to "TESTNET"]!!.copy(lightStartBlockNumber = 4_000)
        rig.cache.invalidate()
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
        assertEquals(listOf(100L, 100L), rig.writes)
        assertEquals(100L, rig.start())
        assertEquals(2, rig.logger.containing("start choice lowered").size)
    }

    @Test
    fun `a failed write does not break the read and is logged`() = runTest {
        val rig = Rig(start = 5_000, failing = true)
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
        assertEquals(5_000L, rig.start())
        assertEquals(1, rig.logger.containing("start choice not lowered wallet=wallet-a").size)
        assertEquals(101L, rig.cache.lockRecord(ARGS_A)?.coveredFrom, "the read is still in the cache")
        assertTrue(rig.logger.containing("sync state check skipped").isEmpty())
    }

    @Test
    fun `a read superseded before the write lowers nothing`() = runTest {
        val rig = Rig(start = 5_000, supersedeOnRead = true)
        rig.run(SyncStateJson.entry(ARGS_A, floor = 100))
        assertTrue(rig.writes.isEmpty())
        assertEquals(5_000L, rig.start())
        assertTrue(rig.logger.containing("start choice lowered").isEmpty())
    }

    @Test
    fun `a wallet with no row costs no update and is not retried`() = runTest {
        val rig = Rig(hasRow = false)
        repeat(3) { rig.run(SyncStateJson.entry(ARGS_A, floor = 100)) }
        assertTrue(rig.writes.isEmpty())
        assertTrue(rig.logger.containing("start choice lowered").isEmpty())
    }
}
