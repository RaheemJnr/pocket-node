package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.EmptyTransactionStore
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.storage.SyncProgressStartStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.sync.state.SyncPositions.Companion.REASON_CURSOR
import com.rjnr.pocketnode.data.sync.state.SyncPositions.Companion.REASON_LEGACY_SAVED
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
 * The one resume rule (sync diet step 4, K2): record, then cursor, then the
 * legacy saved point, then the wallet's own start, then the mode start. Each
 * step falls lower than real coverage, never higher.
 */
class SyncPositionsTest {

    private val network = NetworkType.TESTNET
    private val script = Script(SyncStateJson.CODE_HASH, "type", ARGS_A)
    private val modeStart = 900_000L

    private val api = FakeLightClientApi()
    private val rows = FakeSyncProgressStore()
    private val logger = RecordingLogger()
    private var txBlocks: List<String> = emptyList()
    private val transactions = object : TransactionStore by EmptyTransactionStore {
        override suspend fun getBlockNumbers(walletId: String, network: String): List<String> = txBlocks
    }

    private val positions = SyncPositions(
        lightClient = api,
        syncProgressStore = rows,
        syncStartStore = SyncProgressStartStore(rows),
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

    private fun row(intent: Long, saved: Long) {
        rows.rows["A" to network.name] = SyncProgressRecord("A", network.name, intent, saved, 0L)
    }

    private suspend fun resume() = positions.resumeStart("A", network, script, modeStart)

    // --- one test per branch ---

    @Test
    fun `a proven record of a registered script gives the lower of synced_to and the cursor`() = runTest {
        record(syncedTo = 30_000)
        cursor(35_000)
        row(intent = 1_000, saved = 50_000)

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
        row(intent = 1_000, saved = 50_000)

        assertEquals(ResumeStart(30_000, REASON_RECORD), resume())
    }

    @Test
    fun `with no proven record the cursor is used not the higher saved point`() = runTest {
        noRecord()
        cursor(30_000)
        row(intent = 1_000, saved = 50_000)

        assertEquals(ResumeStart(30_000, REASON_CURSOR), resume())
    }

    @Test
    fun `legacy saved is used only with no record and no cursor and is logged`() = runTest {
        noRecord()
        row(intent = 1_000, saved = 50_000)

        assertEquals(ResumeStart(50_000, REASON_LEGACY_SAVED), resume())
        assertEquals(1, logger.containing("resume start wallet=A reason=legacy_saved block=50000").size)
    }

    @Test
    fun `a saved point of 0 falls through to the start choice`() = runTest {
        noRecord()
        row(intent = 5_000, saved = 0)

        assertEquals(ResumeStart(5_000, REASON_START_CHOICE), resume())
    }

    @Test
    fun `the start choice takes the lowest of the intent and the cached history and the mode start`() = runTest {
        noRecord()
        row(intent = 5_000, saved = 0)
        txBlocks = listOf("0x" + 3_000L.toString(16))

        assertEquals(ResumeStart(2_000, REASON_START_CHOICE), resume())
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
        row(intent = 1_000, saved = 50_000)
        val own = SyncPositions(throwing, rows, SyncProgressStartStore(rows), EmptyTransactionStore, null, logger, Dispatchers.Unconfined)

        assertEquals(ResumeStart(50_000, REASON_LEGACY_SAVED), own.resumeStart("A", network, script, modeStart))
    }

    // --- never higher than the lowest known source ---

    @Test
    fun `no source gives a value higher than the lowest known one`() = runTest {
        val values = listOf<Long?>(null, 10_000, 40_000, 80_000)
        for (syncedTo in values) for (cur in values) for (saved in values) for (intent in values) {
            api.reset()
            rows.rows.clear()
            if (syncedTo != null) record(syncedTo) else noRecord()
            if (cur != null) cursor(cur) else notRegistered()
            if (saved != null || intent != null) row(intent = intent ?: 0, saved = saved ?: 0)
            val got = resume().block
            val label = "record=$syncedTo cursor=$cur saved=$saved intent=$intent got=$got"
            val ceiling = when {
                syncedTo != null || cur != null -> listOfNotNull(syncedTo, cur).min()
                saved != null -> saved
                else -> listOfNotNull(intent?.takeIf { it > 0 }, modeStart).min()
            }
            assertTrue(got <= ceiling, label)
            assertTrue(got <= modeStart || syncedTo != null || cur != null || saved != null, label)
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
    fun `a 1_8_10 wallet with a record resumes from the record not saved`() = runTest {
        row(intent = 1_000_000, saved = 2_000_000)
        record(syncedTo = 1_900_000)
        cursor(1_950_000)

        assertEquals(ResumeStart(1_900_000, REASON_RECORD), resume())
    }

    @Test
    fun `a 1_8_6 BALANCED-inactive wallet with no record and no cursor resumes from legacy saved`() = runTest {
        // Never registered on this build: no record, not in get_scripts. The
        // light client of 1.8.6 had no get_sync_state either.
        row(intent = 1_000_000, saved = 1_500_000)
        api.enqueue("callRpc", SyncStateJson.error(SyncStateParser.METHOD_NOT_FOUND))

        assertEquals(ResumeStart(1_500_000, REASON_LEGACY_SAVED), resume())
        assertEquals(1, logger.containing("resume start wallet=A reason=legacy_saved block=1500000").size)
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
    fun `an unseeded script ignores record and cursor and saved and never starts above its cursor`() = runTest {
        record(syncedTo = 30_000)
        row(intent = 60_000, saved = 50_000)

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
        row(intent = 5_000, saved = 0)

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
        row(intent = 60_000, saved = 50_000)

        assertEquals(ResumeStart(40_000, REASON_START_CHOICE), resume())
        assertTrue(api.callsTo("callRpc").isEmpty(), "no record is read for an unseeded script")
    }

    @Test
    fun `sync position counts nothing for an unseeded script`() = runTest {
        record(syncedTo = 30_000)
        unseededCursor(40_000)
        row(intent = 1_000, saved = 50_000)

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
    fun `a failed get_scripts read takes the saved point when it is below the record`() = runTest {
        // synced_to 40_000 while the real cursor is 35_000 (a rescan in
        // progress); the cursor read fails, so the record cannot be capped.
        row(intent = 1_000, saved = 30_000)
        for (failure in listOf<String?>(null, "not json")) {
            api.reset()
            record(syncedTo = 40_000)
            api.enqueue("getScripts", failure)
            assertEquals(ResumeStart(30_000, REASON_LEGACY_SAVED), resume(), "answer=$failure")
        }
    }

    @Test
    fun `a failed get_scripts read takes the record when it is below the saved point`() = runTest {
        record(syncedTo = 20_000)
        api.enqueue("getScripts", null)
        row(intent = 1_000, saved = 30_000)

        assertEquals(ResumeStart(20_000, REASON_RECORD), resume())
    }

    @Test
    fun `a failed get_scripts read with no record takes the saved point`() = runTest {
        noRecord()
        api.enqueue("getScripts", null)
        row(intent = 1_000, saved = 30_000)

        assertEquals(ResumeStart(30_000, REASON_LEGACY_SAVED), resume())
    }

    @Test
    fun `a failed get_scripts read with no record and no saved point falls to the own start`() = runTest {
        val throwing = object : FakeLightClientApi() {
            override fun getScripts(): String? = throw IllegalStateException("native")
        }
        throwing.enqueue("callRpc", SyncStateJson.response())
        row(intent = 5_000, saved = 0)
        val own = SyncPositions(throwing, rows, SyncProgressStartStore(rows), EmptyTransactionStore, null, logger, Dispatchers.Unconfined)

        assertEquals(ResumeStart(5_000, REASON_START_CHOICE), own.resumeStart("A", network, script, modeStart))
    }

    @Test
    fun `a failed get_scripts read with a record and no saved point takes the record`() = runTest {
        record(syncedTo = 40_000)
        api.enqueue("getScripts", null)
        row(intent = 5_000, saved = 0)

        assertEquals(ResumeStart(40_000, REASON_RECORD), resume())
    }

    @Test
    fun `sync position is null when the get_scripts read fails`() = runTest {
        record(syncedTo = 40_000)
        row(intent = 1_000, saved = 30_000)

        assertNull(positions.syncPosition("A", network, script))
    }

    @Test
    fun `sync position of a script not registered is its record alone`() = runTest {
        record(syncedTo = 40_000)
        notRegistered()
        row(intent = 1_000, saved = 30_000)

        assertEquals(ResumeStart(40_000, REASON_RECORD), positions.syncPosition("A", network, script))
    }

    @Test
    fun `a shared reader probes an old native library once`() = runTest {
        api.enqueue("callRpc", SyncStateJson.error(SyncStateParser.METHOD_NOT_FOUND))
        val reader = SyncStateReader(api, logger, Dispatchers.Unconfined)
        val shared = SyncPositions(
            api, rows, SyncProgressStartStore(rows), EmptyTransactionStore, null, logger, Dispatchers.Unconfined,
            reader = reader,
        )
        reader.read()
        cursor(30_000)

        assertEquals(ResumeStart(30_000, REASON_CURSOR), shared.resumeStart("A", network, script, modeStart))
        assertEquals(1, api.callsTo("callRpc").size, "the shared reader is already off")
        assertEquals(1, logger.containing("get_sync_state is not in this light client build").size)
    }
}
