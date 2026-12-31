package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.EmptyTransactionStore
import com.rjnr.pocketnode.data.storage.FakeSyncStartStore
import com.rjnr.pocketnode.data.storage.SyncStartRow
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.sync.state.SyncPositions.Companion.REASON_CURSOR
import com.rjnr.pocketnode.data.sync.state.SyncPositions.Companion.REASON_MODE
import com.rjnr.pocketnode.data.sync.state.SyncPositions.Companion.REASON_RECORD
import com.rjnr.pocketnode.data.sync.state.SyncPositions.Companion.REASON_START_CHOICE
import com.rjnr.pocketnode.data.sync.state.SyncStateJson.ARGS_A
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The one resume rule (sync diet step 4): record, then cursor, then the
 * wallet's own start, then the mode start. Each step falls lower than real
 * coverage, never higher. There is no saved sync point (K4).
 */
class SyncPositionsTest {

    private val network = NetworkType.TESTNET
    private val script = Script(SyncStateJson.CODE_HASH, "type", ARGS_A)
    private val modeStart = 900_000L

    private val api = FakeLightClientApi()
    private val rows = FakeSyncStartStore()
    private val logger = RecordingLogger()
    private var txBlocks: List<String> = emptyList()
    private val transactions = object : TransactionStore by EmptyTransactionStore {
        override suspend fun getBlockNumbers(walletId: String, network: String): List<String> = txBlocks
    }

    private val positions = SyncPositions(
        lightClient = api,
        syncStartStore = rows,
        transactionStore = transactions,
        historyRecovery = null,
        logger = logger,
        queryContext = Dispatchers.Unconfined,
    )

    private fun record(syncedTo: Long?, floor: Long? = 100) =
        api.enqueue("callRpc", SyncStateJson.response(SyncStateJson.entry(ARGS_A, floor = floor, syncedTo = syncedTo)))

    private fun noRecord() = api.enqueue("callRpc", SyncStateJson.response())

    private fun cursor(block: Long) = api.enqueue("getScripts", SyncStateJson.scripts(ARGS_A to block))

    /** A get_scripts read that worked and does not list the script. */
    private fun notRegistered() = api.enqueue("getScripts", "[]")

    private fun row(intent: Long) {
        rows.rows["A" to network.name] = SyncStartRow("A", network.name, intent, 0L)
    }

    private suspend fun resume() = positions.resumeStart("A", network, script, modeStart)

    // --- one test per branch ---

    @Test
    fun `a proven record of a registered script gives the lower of synced_to and the cursor`() = runTest {
        record(syncedTo = 30_000)
        cursor(35_000)
        row(intent = 1_000)

        assertEquals(ResumeStart(30_000, REASON_RECORD), resume())
    }

    @Test
    fun `a record higher than the cursor uses the cursor`() = runTest {
        record(syncedTo = 40_000)
        cursor(35_000)

        assertEquals(ResumeStart(35_000, REASON_RECORD), resume())
    }

    @Test
    fun `a proven record of a script not registered gives synced_to`() = runTest {
        record(syncedTo = 30_000)
        notRegistered()
        row(intent = 1_000)

        assertEquals(ResumeStart(30_000, REASON_RECORD), resume())
    }

    @Test
    fun `with no proven record the cursor is used not the start choice`() = runTest {
        noRecord()
        cursor(30_000)
        row(intent = 1_000)

        assertEquals(ResumeStart(30_000, REASON_CURSOR), resume())
    }

    @Test
    fun `with no record and no cursor the own start is used and logged`() = runTest {
        noRecord()
        row(intent = 1_000)

        assertEquals(ResumeStart(1_000, REASON_START_CHOICE), resume())
        assertEquals(1, logger.containing("resume start wallet=A reason=start_choice block=1000").size)
    }

    @Test
    fun `the start choice takes the lowest of the intent and the cached history and a chosen mode start`() = runTest {
        noRecord()
        row(intent = 5_000)
        txBlocks = listOf("0x" + 3_000L.toString(16))

        assertEquals(ResumeStart(2_000, REASON_START_CHOICE), resume())
    }

    @Test
    fun `a mode start counted from the tip does not lower a recorded start`() = runTest {
        noRecord()
        row(intent = modeStart + 50_000)

        assertEquals(
            ResumeStart(modeStart + 50_000, REASON_START_CHOICE),
            positions.resumeStart("A", network, script, modeStart, ModeStartKind.FROM_TIP),
        )
        assertEquals(ResumeStart(modeStart, REASON_MODE), resume(), "a chosen start still lowers it")
    }

    @Test
    fun `cached history still lowers a recorded start under a mode start counted from the tip`() = runTest {
        noRecord()
        row(intent = modeStart + 50_000)
        txBlocks = listOf("0x" + 3_000L.toString(16))

        assertEquals(
            ResumeStart(2_000, REASON_START_CHOICE),
            positions.resumeStart("A", network, script, modeStart, ModeStartKind.FROM_TIP),
        )
    }

    @Test
    fun `nothing known gives the mode start`() = runTest {
        noRecord()

        assertEquals(ResumeStart(modeStart, REASON_MODE), resume())
    }

    // --- unproven and failed reads fall through ---

    @Test
    fun `an unproven record falls through to the cursor`() = runTest {
        for ((name, answer) in listOf(
            "floor null" to SyncStateJson.response(SyncStateJson.entry(ARGS_A, floor = null, syncedTo = 10)),
            "synced_to null" to SyncStateJson.response(SyncStateJson.entry(ARGS_A, floor = 5, syncedTo = null)),
            "script missing" to SyncStateJson.response(),
        )) {
            api.reset()
            api.enqueue("callRpc", answer)
            cursor(30_000)
            assertEquals(ResumeStart(30_000, REASON_CURSOR), resume(), name)
        }
    }

    @Test
    fun `a failed read falls through and is not retried`() = runTest {
        for (answer in listOf(SyncStateJson.error(-32603), null, "not json")) {
            api.reset()
            api.enqueue("callRpc", answer)
            cursor(30_000)
            assertEquals(ResumeStart(30_000, REASON_CURSOR), resume())
            assertEquals(1, api.callsTo("callRpc").size, "one read per decision")
        }
    }

    @Test
    fun `a bridge that throws falls through to the next source`() = runTest {
        val throwing = object : FakeLightClientApi() {
            override fun callRpc(method: String): String? = throw IllegalStateException("native")
            override fun getScripts(): String? = throw IllegalStateException("native")
        }
        row(intent = 1_000)
        val own = SyncPositions(throwing, rows, EmptyTransactionStore, null, logger, Dispatchers.Unconfined)

        assertEquals(ResumeStart(1_000, REASON_START_CHOICE), own.resumeStart("A", network, script, modeStart))
    }

    // --- never higher than the lowest known source ---

    @Test
    fun `no source gives a value higher than the lowest known one`() = runTest {
        val values = listOf<Long?>(null, 10_000, 40_000, 80_000)
        for (syncedTo in values) for (cur in values) for (intent in values) {
            api.reset()
            rows.rows.clear()
            if (syncedTo != null) record(syncedTo) else noRecord()
            if (cur != null) cursor(cur) else notRegistered()
            if (intent != null) row(intent = intent)
            val got = resume().block
            val label = "record=$syncedTo cursor=$cur intent=$intent got=$got"
            val ceiling = when {
                syncedTo != null || cur != null -> listOfNotNull(syncedTo, cur).min()
                else -> listOfNotNull(intent, modeStart).min()
            }
            assertTrue(got <= maxOf(ceiling, 1L), label)
            assertTrue(got <= modeStart || syncedTo != null || cur != null, label)
        }
    }

    @Test
    fun `a stale cache never raises the start above the fresh read`() = runTest {
        // The cache (the shadow check's last read) says 900; a reorg lowering
        // or a rescan since took the record back to 500. Only the fresh read counts.
        val cache = SyncStateCache()
        val stale = SyncStateParser.parseEnvelope(SyncStateJson.response(SyncStateJson.entry(ARGS_A, syncedTo = 900)))
        cache.recordSuccess((stale as SyncStateResult.Ok).state, readAtMs = 0L)
        record(syncedTo = 500)
        notRegistered()

        assertEquals(ResumeStart(500, REASON_RECORD), resume())
        assertEquals(900L, cache.lockRecord(ARGS_A)?.syncedTo, "the cache is not what decided")
    }

    // --- upgrade cases ---

    @Test
    fun `a 1_8_10 wallet with a record resumes from the record not its start`() = runTest {
        row(intent = 1_000_000)
        record(syncedTo = 1_900_000)
        cursor(1_950_000)

        assertEquals(ResumeStart(1_900_000, REASON_RECORD), resume())
    }

    @Test
    fun `a 1_8_6 BALANCED-inactive wallet with no record and no cursor resumes from its own start`() = runTest {
        // Never registered on this build: no record, not in get_scripts. The
        // light client of 1.8.6 had no get_sync_state either. Its old saved
        // point (1_500_000) was folded into the start by the migration, which
        // kept the lower of the two (800_000): never a saved point.
        row(intent = 800_000)
        api.enqueue("callRpc", SyncStateJson.error(SyncStateParser.METHOD_NOT_FOUND))

        assertEquals(ResumeStart(800_000, REASON_START_CHOICE), resume())
        assertEquals(1, logger.containing("resume start wallet=A reason=start_choice block=800000").size)
    }

    @Test
    fun `a wallet with no row gets its start choice and then its mode start`() = runTest {
        noRecord()
        txBlocks = listOf("0x" + 500_000L.toString(16))
        assertEquals(ResumeStart(499_000, REASON_START_CHOICE), resume())

        txBlocks = emptyList()
        assertEquals(ResumeStart(modeStart, REASON_MODE), resume())
    }

    // --- edges ---

    @Test
    fun `a record at genesis resumes from 1 outside Full history and 0 in it`() = runTest {
        record(syncedTo = 0)
        notRegistered()
        assertEquals(ResumeStart(1, REASON_RECORD), resume())
        assertEquals(ResumeStart(0, REASON_RECORD), positions.resumeStart("A", network, script, 0L))
    }

    @Test
    fun `an unseeded script ignores record and cursor and never starts above its cursor`() = runTest {
        record(syncedTo = 30_000)
        row(intent = 60_000)

        val start = positions.resumeStartFrom("A", network, script, modeStart, null, cursor = 40_000, unseeded = true)

        assertEquals(ResumeStart(40_000, REASON_START_CHOICE), start)
        assertTrue(api.callsTo("callRpc").isEmpty(), "no record is read for an unseeded script")
    }

    @Test
    fun `a caller's fresh read and cursor are used without another read`() = runTest {
        val read = SyncStateParser.parseEnvelope(SyncStateJson.response(SyncStateJson.entry(ARGS_A, syncedTo = 30_000)))

        val start = positions.resumeStartFrom("A", network, script, modeStart, read, cursor = 20_000, unseeded = false)

        assertEquals(ResumeStart(20_000, REASON_RECORD), start)
        assertTrue(api.calls.isEmpty())
    }

    @Test
    fun `sync position is null with nothing known and logs no decision`() = runTest {
        noRecord()
        row(intent = 5_000)

        assertNull(positions.syncPosition("A", network, script))
        assertTrue(logger.containing("resume start").isEmpty())
    }

    @Test
    fun `the args match whatever their case`() = runTest {
        record(syncedTo = 30_000)
        val upper = script.copy(args = ARGS_A.uppercase().replace("0X", "0x"))
        api.enqueue("getScripts", SyncStateJson.scripts(ARGS_A to 20_000L))

        assertEquals(ResumeStart(20_000, REASON_RECORD), positions.resumeStart("A", network, upper, modeStart))
    }

    @Test
    fun `each decision is logged once with the wallet id only`() = runTest {
        record(syncedTo = 30_000)
        notRegistered()
        resume()

        val decisions = logger.containing("resume start wallet=A")
        assertEquals(listOf("resume start wallet=A reason=record block=30000"), decisions.map { it.msg })
        assertFalse(logger.lines.any { ARGS_A.removePrefix("0x") in it.msg.lowercase() })
    }

    // --- review K2: unseeded scripts and the shared reader ---

    private fun unseededCursor(block: Long) = api.enqueue(
        "getScripts",
        """[{"script":${SyncStateJson.script(ARGS_A)},"script_type":"lock",""" +
            """"block_number":"0x${block.toString(16)}","history_unseeded":true}]""",
    )

    @Test
    fun `an unseeded script with no row starts at its cursor and is not labelled mode`() = runTest {
        // No start choice and no hints: the cursor cap is the only thing
        // below the mode start. A "mode" label would let a caller swap the
        // capped block back for the mode start, above the native cursor.
        val start = positions.resumeStartFrom("A", network, script, 900_000L, null, cursor = 40_000, unseeded = true)

        assertEquals(ResumeStart(40_000, REASON_START_CHOICE), start)
    }

    @Test
    fun `mode is the reason only when the block is exactly the mode start`() = runTest {
        noRecord()
        assertEquals(ResumeStart(modeStart, REASON_MODE), resume())

        // A genesis start outside Full history becomes 1: not the mode start.
        val genesis = positions.resumeStartFrom("A", network, script, 5L, null, cursor = 0, unseeded = true)
        assertEquals(ResumeStart(1, REASON_START_CHOICE), genesis)
    }

    @Test
    fun `resumeStart reads the unseeded flag itself and caps at the native cursor`() = runTest {
        record(syncedTo = 30_000)
        unseededCursor(40_000)
        row(intent = 60_000)

        assertEquals(ResumeStart(40_000, REASON_START_CHOICE), resume())
        assertTrue(api.callsTo("callRpc").isEmpty(), "no record is read for an unseeded script")
    }

    @Test
    fun `sync position counts nothing for an unseeded script`() = runTest {
        record(syncedTo = 30_000)
        unseededCursor(40_000)
        row(intent = 1_000)

        assertNull(positions.syncPosition("A", network, script))
        assertTrue(api.callsTo("callRpc").isEmpty())
    }

    @Test
    fun `sync position uses the record and cursor of a seeded script`() = runTest {
        record(syncedTo = 30_000)
        cursor(35_000)

        assertEquals(ResumeStart(30_000, REASON_RECORD), positions.syncPosition("A", network, script))
    }

    // --- a failed get_scripts read is not "not registered" ---

    @Test
    fun `a failed get_scripts read takes the record when there is one`() = runTest {
        // The cursor read fails, so the record cannot be capped by it.
        row(intent = 1_000)
        for (failure in listOf<String?>(null, "not json")) {
            api.reset()
            record(syncedTo = 40_000)
            api.enqueue("getScripts", failure)
            assertEquals(ResumeStart(40_000, REASON_RECORD), resume(), "answer=$failure")
        }
    }

    @Test
    fun `a failed get_scripts read with no record takes the own start`() = runTest {
        noRecord()
        api.enqueue("getScripts", null)
        row(intent = 1_000)

        assertEquals(ResumeStart(1_000, REASON_START_CHOICE), resume())
    }

    @Test
    fun `a failed get_scripts read with no record falls to the own start when the bridge throws`() = runTest {
        val throwing = object : FakeLightClientApi() {
            override fun getScripts(): String? = throw IllegalStateException("native")
        }
        throwing.enqueue("callRpc", SyncStateJson.response())
        row(intent = 5_000)
        val own = SyncPositions(throwing, rows, EmptyTransactionStore, null, logger, Dispatchers.Unconfined)

        assertEquals(ResumeStart(5_000, REASON_START_CHOICE), own.resumeStart("A", network, script, modeStart))
    }

    @Test
    fun `a failed get_scripts read with a record and a lower start takes the record`() = runTest {
        record(syncedTo = 40_000)
        api.enqueue("getScripts", null)
        row(intent = 5_000)

        assertEquals(ResumeStart(40_000, REASON_RECORD), resume())
    }

    @Test
    fun `sync position is null when the get_scripts read fails`() = runTest {
        record(syncedTo = 40_000)
        row(intent = 1_000)

        assertNull(positions.syncPosition("A", network, script))
    }

    @Test
    fun `sync position of a script not registered is its record alone`() = runTest {
        record(syncedTo = 40_000)
        notRegistered()
        row(intent = 1_000)

        assertEquals(ResumeStart(40_000, REASON_RECORD), positions.syncPosition("A", network, script))
    }

    @Test
    fun `a shared reader probes an old native library once`() = runTest {
        api.enqueue("callRpc", SyncStateJson.error(SyncStateParser.METHOD_NOT_FOUND))
        val reader = SyncStateReader(api, logger, Dispatchers.Unconfined)
        val shared = SyncPositions(
            api, rows, EmptyTransactionStore, null, logger, Dispatchers.Unconfined,
            reader = reader,
        )
        reader.read()
        cursor(30_000)

        assertEquals(ResumeStart(30_000, REASON_CURSOR), shared.resumeStart("A", network, script, modeStart))
        assertEquals(1, api.callsTo("callRpc").size, "the shared reader is already off")
        assertEquals(1, logger.containing("get_sync_state is not in this light client build").size)
    }

    // --- no saved sync point anywhere ---

    @Test
    fun `no record and no cursor resumes from the own start never a saved point`() = runTest {
        noRecord()
        notRegistered()
        row(intent = 7_000)
        assertEquals(ResumeStart(7_000, REASON_START_CHOICE), resume())

        api.reset()
        noRecord()
        notRegistered()
        assertNull(positions.syncPosition("A", network, script), "a start is not a sync position")
    }

    @Test
    fun `every decision is labelled record cursor start choice or mode`() = runTest {
        val values = listOf<Long?>(null, 10_000, 80_000)
        for (syncedTo in values) for (cur in values) for (intent in values) {
            api.reset()
            rows.rows.clear()
            if (syncedTo != null) record(syncedTo) else noRecord()
            if (cur != null) cursor(cur) else notRegistered()
            if (intent != null) row(intent = intent)
            val reason = resume().reason
            assertTrue(reason in setOf(REASON_RECORD, REASON_CURSOR, REASON_START_CHOICE, REASON_MODE), reason)
        }
    }
}
