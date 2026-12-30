package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.storage.SyncStartRow
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.storage.EmptyTransactionStore
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.FakeSyncStartStore
import com.rjnr.pocketnode.data.storage.SyncWalletDirectory
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.sync.state.RecordingLogger
import com.rjnr.pocketnode.data.sync.state.SyncStateCache
import com.rjnr.pocketnode.data.sync.state.SyncStateJson
import com.rjnr.pocketnode.data.sync.state.SyncStateParser
import com.rjnr.pocketnode.data.wallet.AddressUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sync diet step 3c and step 4 (K2): a resuming wallet registers by the one
 * resume rule (SyncPositions): its proven sync record (the lower of
 * `synced_to` and its `get_scripts` cursor), else its cursor, else the legacy
 * saved point, never the saved point a row-deleting rewind leaves too high.
 */
class SyncCoordinatorRegistrationStartTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val network = NetworkType.TESTNET
    private val tip = LightClientFixtures.TIP_HEADER_NUMBER

    private fun argsFor(n: Int) = "0x" + n.toString(16).padStart(2, '0').repeat(20)

    private fun script(n: Int) = Script(
        codeHash = SyncStateJson.CODE_HASH,
        hashType = "type",
        args = argsFor(n),
    )

    private fun wallet(id: String, n: Int) =
        WalletRecord(id, mainnetAddress = "", testnetAddress = AddressUtils.encode(script(n), network), lastActiveAt = 0L)

    private val fake = FakeLightClientApi()
        .enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        .enqueueFlag("setScripts", true)
    private val rows = FakeSyncStartStore()
    private val directory = SyncWalletDirectory()
    private val prefs = FakeSyncPreferences()
    private val logger = RecordingLogger()
    private val cache = SyncStateCache()

    private val coordinator = SyncCoordinator(
        walletRegistry = directory,
        syncStartStore = rows,
        subAccountCandidateStore = FakeSubAccountCandidateStore(),
        transactionStore = EmptyTransactionStore,
        lightClient = fake,
        syncPreferences = prefs,
        json = json,
        logger = logger,
        clock = FakeClock(),
        queryContext = Dispatchers.Unconfined,
        syncStateCache = cache,
    )

    /** The same coordinator before any peer has sent a tip header: the tip wait expires. */
    private fun coordinatorWithoutTip(): SyncCoordinator {
        fake.reset()
        fake.enqueue("getTipHeader", null).enqueueFlag("setScripts", true)
        return SyncCoordinator(
            walletRegistry = directory,
            syncStartStore = rows,
            subAccountCandidateStore = FakeSubAccountCandidateStore(),
            transactionStore = EmptyTransactionStore,
            lightClient = fake,
            syncPreferences = prefs,
            json = json,
            logger = logger,
            // Every read moves time on, so the bounded tip wait ends.
            clock = object : Clock {
                private var now = 0L
                override fun nowMs(): Long = now.also { now += 1_000L }
            },
            queryContext = Dispatchers.Unconfined,
            syncStateCache = cache,
        )
    }

    private fun context(
        active: String,
        override: Pair<String, SyncMode>? = null,
    ) = SyncCoordinator.SyncContext(
        network = network,
        activeWalletId = active,
        awaitNodeReady = { true },
        onScriptsRegistered = {},
        syncModeOverride = { id -> override?.takeIf { it.first == id }?.let { it.second to null } },
    )

    private fun row(id: String, lightStart: Long) {
        rows.rows[id to network.name] = SyncStartRow(id, network.name, lightStart, 0L)
    }

    private fun syncState(vararg entries: String) = fake.enqueue("callRpc", SyncStateJson.response(*entries))

    private fun cursors(vararg pairs: Pair<Int, Long>) =
        fake.enqueue("getScripts", SyncStateJson.scripts(*pairs.map { argsFor(it.first) to it.second }.toTypedArray()))

    /** The block each script in the last CMD_SET_SCRIPTS_ALL registered from, by args. */
    private fun registeredStarts(): Map<String, Long> {
        val raw = fake.callsTo("setScripts").last().args[0] as String
        return json.decodeFromString<List<JniScriptStatus>>(raw)
            .associate { it.script.args to it.blockNumber.removePrefix("0x").toLong(16) }
    }

    @Test
    fun `a resuming wallet registers from the lower of synced_to and its cursor`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        syncState(SyncStateJson.entry(argsFor(1), syncedTo = 40_000))
        cursors(1 to 35_000L)

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(35_000L, registeredStarts()[argsFor(1)])
        assertEquals(1, fake.callsTo("callRpc").size, "one sync record read per pass")
        assertTrue(logger.containing("resume start wallet=A reason=record block=35000").isNotEmpty())
        assertNull(cache.latest, "the registration read is never published into the cache")
    }

    @Test
    fun `a rewind that lowered the cursor and record registers from the lowered point`() = runTest {
        // A row-deleting rewind took the cursor and the record back to
        // 30_000, and the wallet holds no cell rows: a higher start would be
        // accepted and 30_001 onwards never scanned.
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L)
        syncState(SyncStateJson.entry(argsFor(1), syncedTo = 30_000))
        cursors(1 to 30_000L)

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(30_000L, registeredStarts()[argsFor(1)])
    }

    @Test
    fun `a proven record beats the mode start when no start is recorded`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        syncState(SyncStateJson.entry(argsFor(1), syncedTo = 30_000))

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(30_000L, registeredStarts()[argsFor(1)])
    }

    @Test
    fun `an rpc error falls back to the cursor not the start choice`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L)
        fake.enqueue("callRpc", SyncStateJson.error(-32603))
        cursors(1 to 30_000L)

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(30_000L, registeredStarts()[argsFor(1)])
        assertTrue(logger.containing("sync record not used wallet=A reason=rpc_error").isNotEmpty())
        assertTrue(logger.containing("resume start wallet=A reason=cursor block=30000").isNotEmpty())
    }

    @Test
    fun `an rpc error with no cursor falls back to the own start`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L)
        fake.enqueue("callRpc", SyncStateJson.error(-32603))

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(1_000L, registeredStarts()[argsFor(1)])
        assertTrue(logger.containing("resume start wallet=A reason=start_choice block=1000").isNotEmpty())
    }

    @Test
    fun `an old native library without get_sync_state falls back to the cursor`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L)
        fake.enqueue("callRpc", SyncStateJson.error(SyncStateParser.METHOD_NOT_FOUND))
        cursors(1 to 30_000L)

        coordinator.registerAllWalletScripts(context("A"))
        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(30_000L, registeredStarts()[argsFor(1)])
        assertEquals(1, fake.callsTo("callRpc").size, "the reader turns off after -32601")
        assertEquals(1, logger.containing("sync record not used wallet=A reason=method_missing").size)
    }

    @Test
    fun `the resync wallet registers from its exact new start`() = runTest {
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "A")
        syncState(SyncStateJson.entry(argsFor(1), syncedTo = 30_000), SyncStateJson.entry(argsFor(2), syncedTo = 20_000))
        cursors(1 to 30_000L, 2 to 25_000L)

        coordinator.registerAllWalletScripts(
            context("A", override = "A" to SyncMode.RECENT),
        )

        val starts = registeredStarts()
        assertEquals(tip - 200_000L, starts[argsFor(1)], "the override is exact")
        assertEquals(20_000L, starts[argsFor(2)], "the other wallet resumes from its record")
    }

    @Test
    fun `an unseeded script keeps its own start`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L)
        syncState(SyncStateJson.entry(argsFor(1), syncedTo = 30_000))
        fake.enqueue(
            "getScripts",
            """[{"script":${SyncStateJson.script(argsFor(1))},"script_type":"lock",""" +
                """"block_number":"0x${40_000L.toString(16)}","history_unseeded":true}]""",
        )
        coordinator.registerAllWalletScripts(context("A"))

        // The lowest of its start choice (1_000), its mode start and its
        // native cursor; the record and the cursor do not count.
        assertEquals(1_000L, registeredStarts()[argsFor(1)])
    }

    @Test
    fun `BALANCED drops a laggard by its record progress`() = runTest {
        prefs.setSyncStrategy(SyncStrategy.BALANCED)
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "A")
        // A has no record and is measured by its cursor, 500_000; B's
        // record says it is at 300_000, 200_000 behind.
        syncState(SyncStateJson.entry(argsFor(2), syncedTo = 300_000))
        cursors(1 to 500_000L)

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(setOf(argsFor(1)), registeredStarts().keys)
        assertEquals(1, fullReads(), "the filter and the starts share one full read")
    }

    @Test
    fun `BALANCED keeps a dropped wallet out by its unregistered record`() = runTest {
        // B was dropped earlier, so the full read lists only A. Its own read
        // still finds the record the light client kept (300_000), so nothing
        // can bring it back above the unscanned range.
        prefs.setSyncStrategy(SyncStrategy.BALANCED)
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "A")
        syncState(SyncStateJson.entry(argsFor(1), syncedTo = 500_000))
        syncState(SyncStateJson.entry(argsFor(2), syncedTo = 300_000))

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(setOf(argsFor(1)), registeredStarts().keys)
        val requests = fake.callsTo("callRpc").map { it.args[0] as String }
        assertEquals(listOf(SyncStateParser.REQUEST_ALL, SyncStateParser.lockRequest(argsFor(2))), requests)
    }

    @Test
    fun `a wallet resumes from its own record read`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L)
        syncState(SyncStateJson.entry(argsFor(1), syncedTo = 30_000))
        fake.enqueue("getScripts", "[]")

        val start = coordinator.syncPositions.resumeStart("A", network, script(1), tip - 200_000L)

        assertEquals(30_000L, start.block)
        assertEquals(listOf(SyncStateParser.lockRequest(argsFor(1))), fake.callsTo("callRpc").map { it.args[0] })
    }

    @Test
    fun `a failed own read with no cursor falls back to the own start`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L)
        fake.enqueue("callRpc", SyncStateJson.error(-32603))
        fake.enqueue("getScripts", "[]")

        val start = coordinator.syncPositions.resumeStart("A", network, script(1), tip - 200_000L)

        assertEquals(1_000L, start.block)
        assertTrue(logger.containing("sync record not used wallet=A reason=rpc_error").isNotEmpty())
    }

    private fun fullReads() = fake.callsTo("callRpc").count { it.args[0] == SyncStateParser.REQUEST_ALL }

    @Test
    fun `BALANCED keeps both wallets when the read fails`() = runTest {
        prefs.setSyncStrategy(SyncStrategy.BALANCED)
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "A")
        fake.enqueue("callRpc", SyncStateJson.error(-32603))

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(setOf(argsFor(1), argsFor(2)), registeredStarts().keys)
    }

    // An upgraded 1.8.6 wallet: no sync record, no cursor, and the start the
    // upgrade kept. On testnet a tip-relative mode start is 0 until the tip is
    // known, which must not replace that start.
    @Test
    fun `with no tip yet a Recent or New wallet keeps its recorded start`() = runTest {
        for (mode in listOf(SyncMode.RECENT, SyncMode.NEW_WALLET)) {
            val early = coordinatorWithoutTip()
            directory.replace(listOf(wallet("A", 1)), "A")
            prefs.setSyncMode(mode, walletId = "A")
            row("A", lightStart = 23_557_000L)
            syncState()
            cursors()

            early.registerAllWalletScripts(context("A"))

            assertEquals(23_557_000L, registeredStarts()[argsFor(1)], mode.name)
            assertEquals(23_557_000L, rows.rows["A" to network.name]!!.startBlock, mode.name)
        }
    }

    @Test
    fun `with no tip yet a Full history wallet still registers from genesis`() = runTest {
        val early = coordinatorWithoutTip()
        directory.replace(listOf(wallet("A", 1)), "A")
        prefs.setSyncMode(SyncMode.FULL_HISTORY, walletId = "A")
        row("A", lightStart = 23_557_000L)
        syncState()
        cursors()

        early.registerAllWalletScripts(context("A"))

        assertEquals(0L, registeredStarts()[argsFor(1)])
    }

    // The saved start wins over a Recent or New mode start: a 1.8.6 wallet with
    // no record and no cursor, synced to near the tip, must not rescan 200,000 blocks.
    @Test
    fun `with the tip known a Recent or New wallet resumes from its recorded start near the tip`() = runTest {
        for (mode in listOf(SyncMode.RECENT, SyncMode.NEW_WALLET)) {
            fake.reset()
            fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER).enqueueFlag("setScripts", true)
            directory.replace(listOf(wallet("A", 1)), "A")
            prefs.setSyncMode(mode, walletId = "A")
            // NEW_WALLET's mode start is the tip itself, so this is below both.
            row("A", lightStart = tip - 1_000L)
            syncState()
            cursors()

            coordinator.registerAllWalletScripts(context("A"))

            assertEquals(tip - 1_000L, registeredStarts()[argsFor(1)], mode.name)
            assertEquals(tip - 1_000L, rows.rows["A" to network.name]!!.startBlock, mode.name)
        }
    }

    @Test
    fun `a chosen custom height below the recorded start still wins`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        prefs.setSyncMode(SyncMode.CUSTOM, walletId = "A")
        prefs.setCustomBlockHeight(5_000L, walletId = "A")
        row("A", lightStart = tip - 1_000L)
        syncState()
        cursors()

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(5_000L, registeredStarts()[argsFor(1)])
    }

    // Testnet, before any tip: a Recent or New wallet with nothing recorded
    // registers from 0, but that 0 is not saved as its start.
    @Test
    fun `with no tip and nothing recorded a Recent or New wallet saves no start`() = runTest {
        for (mode in listOf(SyncMode.RECENT, SyncMode.NEW_WALLET)) {
            val early = coordinatorWithoutTip()
            directory.replace(listOf(wallet("A", 1)), "A")
            prefs.setSyncMode(mode, walletId = "A")
            syncState()
            cursors()

            early.registerAllWalletScripts(context("A"))

            assertNull(rows.rows["A" to network.name], mode.name)
        }
    }

    @Test
    fun `with no tip and nothing recorded a Full history wallet saves genesis`() = runTest {
        val early = coordinatorWithoutTip()
        directory.replace(listOf(wallet("A", 1)), "A")
        prefs.setSyncMode(SyncMode.FULL_HISTORY, walletId = "A")
        syncState()
        cursors()

        early.registerAllWalletScripts(context("A"))

        assertEquals(0L, rows.rows["A" to network.name]!!.startBlock)
    }

    private fun storedStart() = rows.rows["A" to network.name]?.startBlock

    // Review finding 1A: an unseeded script caps the start at its cursor, 0.
    @Test
    fun `an unseeded script at cursor 0 with no tip does not lower the recorded start`() = runTest {
        val early = coordinatorWithoutTip()
        directory.replace(listOf(wallet("A", 1)), "A")
        prefs.setSyncMode(SyncMode.RECENT, walletId = "A")
        row("A", lightStart = 23_557_000L)
        syncState()
        fake.enqueue(
            "getScripts",
            SyncStateJson.scripts(argsFor(1) to 0L).replace("}]", ",\"history_unseeded\":true}]"),
        )

        early.registerAllWalletScripts(context("A"))

        assertEquals(1L, registeredStarts()[argsFor(1)])
        assertEquals(23_557_000L, storedStart())
    }

    // Review finding 1B: a record proven at genesis.
    @Test
    fun `a genesis record with no tip does not lower the recorded start`() = runTest {
        val early = coordinatorWithoutTip()
        directory.replace(listOf(wallet("A", 1)), "A")
        prefs.setSyncMode(SyncMode.RECENT, walletId = "A")
        row("A", lightStart = 23_557_000L)
        syncState(SyncStateJson.entry(argsFor(1), floor = 0, syncedTo = 0))
        cursors()

        early.registerAllWalletScripts(context("A"))

        assertEquals(1L, registeredStarts()[argsFor(1)])
        assertEquals(23_557_000L, storedStart())
    }

    /** The first launch of a wallet with nothing recorded, before any tip. */
    private suspend fun registerBeforeAnyTip(mode: SyncMode) {
        val early = coordinatorWithoutTip()
        directory.replace(listOf(wallet("A", 1)), "A")
        prefs.setSyncMode(mode, walletId = "A")
        syncState()
        cursors()
        early.registerAllWalletScripts(context("A"))
        assertNull(storedStart())
        fake.reset()
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER).enqueueFlag("setScripts", true)
    }

    // Review finding 2: the next launch resumes far above where the scan began.
    @Test
    fun `a wallet first seen with the tip known is seeded with its record floor`() = runTest {
        registerBeforeAnyTip(SyncMode.RECENT)
        syncState(SyncStateJson.entry(argsFor(1), floor = 0, syncedTo = tip - 50_000L))
        cursors(1 to tip - 50_000L)

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(tip - 50_000L, registeredStarts()[argsFor(1)])
        assertEquals(1L, storedStart())
    }

    @Test
    fun `with no record floor the seed is the mode start not the resume block`() = runTest {
        registerBeforeAnyTip(SyncMode.RECENT)
        syncState()
        cursors(1 to tip - 50_000L)

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(tip - 200_000L, storedStart())
    }

    // A New wallet's mode start is the tip, above what it has scanned: the seed
    // never goes above the resume block.
    @Test
    fun `a New wallet with no record floor is not seeded above its resume block`() = runTest {
        registerBeforeAnyTip(SyncMode.NEW_WALLET)
        syncState()
        cursors(1 to tip - 50_000L)

        coordinator.registerAllWalletScripts(context("A"))

        assertEquals(tip - 50_000L, storedStart())
    }

    // The re-register after a send (ten blocks below the tip) is not a start.
    @Test
    fun `a partial re-register of a wallet with no start seeds none`() = runTest {
        fake.enqueue("getScripts", SyncStateJson.scripts())

        coordinator.setScriptsAndRecord(
            listOf(JniScriptStatus(script(1), "lock", "0x" + (tip - 10).toString(16))),
            listOf("A"),
            SyncCoordinator.CMD_SET_SCRIPTS_PARTIAL,
            network,
        )

        assertNull(storedStart())
    }
}
