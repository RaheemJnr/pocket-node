package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.storage.EmptyTransactionStore
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.storage.SyncWalletDirectory
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.sync.state.SyncStateCache
import com.rjnr.pocketnode.data.sync.state.SyncStateJson
import com.rjnr.pocketnode.data.sync.state.SyncStateParser
import com.rjnr.pocketnode.data.sync.state.SyncStateResult
import com.rjnr.pocketnode.data.wallet.AddressUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Sync diet step 3a: `sync_progress.lightStartBlockNumber` is the wallet's
 * start intent. An ordinary registration resumes from the saved point and may
 * only lower it; only the user's explicit new sync start (a wallet named by
 * `syncModeOverride`, or `exactStartWalletIds`) writes a higher one.
 */
class SyncCoordinatorLightStartTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val network = NetworkType.TESTNET
    private val tip = LightClientFixtures.TIP_HEADER_NUMBER

    private fun argsFor(n: Int) = "0x" + n.toString(16).padStart(2, '0').repeat(20)

    private fun script(n: Int) = Script(
        codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
        hashType = "type",
        args = argsFor(n),
    )

    private fun wallet(id: String, n: Int) =
        WalletRecord(id, mainnetAddress = "", testnetAddress = AddressUtils.encode(script(n), network), lastActiveAt = 0L)

    private val fake = FakeLightClientApi()
        .enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        .enqueueFlag("setScripts", true)
    private val rows = FakeSyncProgressStore()
    private val cache = SyncStateCache()
    private val directory = SyncWalletDirectory()

    private val coordinator = SyncCoordinator(
        walletRegistry = directory,
        syncProgressStore = rows,
        subAccountCandidateStore = FakeSubAccountCandidateStore(),
        transactionStore = EmptyTransactionStore,
        lightClient = fake,
        syncPreferences = FakeSyncPreferences(),
        json = json,
        logger = NoopLogger,
        clock = FakeClock(),
        queryContext = Dispatchers.Unconfined,
        syncStateCache = cache,
    )

    private fun context(
        active: String,
        saved: Map<String, Long>,
        override: Pair<String, SyncMode>? = null,
    ) = SyncCoordinator.SyncContext(
        network = network,
        activeWalletId = active,
        awaitNodeReady = { true },
        getWalletSyncBlock = { id -> if (id == override?.first) 0L else saved[id] ?: 0L },
        onScriptsRegistered = {},
        syncModeOverride = { id -> override?.takeIf { it.first == id }?.let { it.second to null } },
    )

    private fun row(id: String, lightStart: Long, saved: Long) {
        rows.rows[id to network.name] = SyncProgressRecord(id, network.name, lightStart, saved, 0L)
    }

    private fun lightStart(id: String) = rows.rows[id to network.name]?.lightStartBlockNumber

    @Test
    fun `a re-registration from the saved point never raises the light start`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L, saved = 50_000L)

        coordinator.registerAllWalletScripts(context("A", saved = mapOf("A" to 50_000L)))
        coordinator.registerAllWalletScripts(context("A", saved = mapOf("A" to 60_000L)))

        assertEquals(1_000L, lightStart("A"), "the start intent stays where the history begins")
        assertEquals(50_000L, rows.rows["A" to network.name]?.localSavedBlockNumber, "progress untouched")
    }

    @Test
    fun `a registration from an earlier block lowers the light start`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L, saved = 50_000L)
        // The light client's cursor is at 500: the wallet resumes from it.
        fake.enqueue("getScripts", SyncStateJson.scripts(argsFor(1) to 500L))

        coordinator.registerAllWalletScripts(context("A", saved = mapOf("A" to 500L)))

        assertEquals(500L, lightStart("A"))
    }

    @Test
    fun `a wallet with no row is recorded at the block it registered from`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        fake.enqueue("getScripts", SyncStateJson.scripts(argsFor(1) to 7_000L))

        coordinator.registerAllWalletScripts(context("A", saved = mapOf("A" to 7_000L)))

        assertEquals(7_000L, lightStart("A"))
        assertEquals(7_000L, rows.rows["A" to network.name]?.localSavedBlockNumber)
    }

    @Test
    fun `an explicit resync still raises its own wallet's start and only its own`() = runTest {
        directory.replace(listOf(wallet("A", 1), wallet("B", 2)), "A")
        row("A", lightStart = 1_000L, saved = 50_000L)
        row("B", lightStart = 2_000L, saved = 90_000L)

        coordinator.registerAllWalletScripts(
            context("A", saved = mapOf("A" to 50_000L, "B" to 90_000L), override = "A" to SyncMode.RECENT),
        )

        assertEquals(tip - 200_000L, lightStart("A"), "the user's new start is written exactly")
        assertEquals(2_000L, lightStart("B"), "the other wallet resumed and keeps its lower start")
    }

    @Test
    fun `setScriptsLocked writes the exact start only for the named wallets`() = runTest {
        row("A", lightStart = 1_000L, saved = 50_000L)
        row("B", lightStart = 2_000L, saved = 90_000L)
        val statuses = listOf(
            JniScriptStatus(script(1), "lock", "0x" + 30_000L.toString(16)),
            JniScriptStatus(script(2), "lock", "0x" + 30_000L.toString(16)),
        )

        coordinator.withRegistrationLock {
            setScriptsLocked(
                statuses, listOf("A", "B"), SyncCoordinator.CMD_SET_SCRIPTS_ALL, network,
                exactStartWalletIds = setOf("A"),
            )
        }

        assertEquals(30_000L, lightStart("A"))
        assertEquals(2_000L, lightStart("B"))
    }

    private fun lastSetScriptsEntries(): List<kotlinx.serialization.json.JsonObject> {
        val payload = fake.callsTo("setScripts").last().args.first() as String
        return Json.parseToJsonElement(payload).let { it as kotlinx.serialization.json.JsonArray }
            .map { it as kotlinx.serialization.json.JsonObject }
    }

    private fun registerBoth(exact: Set<String>) = runTest {
        val statuses = listOf(
            JniScriptStatus(script(1), "lock", "0x" + 30_000L.toString(16)),
            JniScriptStatus(script(2), "lock", "0x" + 30_000L.toString(16)),
        )
        coordinator.withRegistrationLock {
            setScriptsLocked(
                statuses, listOf("A", "B"), SyncCoordinator.CMD_SET_SCRIPTS_ALL, network,
                exactStartWalletIds = exact,
            )
        }
    }

    @Test
    fun `only an exact-start wallet's script asks the light client for a rescan`() {
        registerBoth(exact = setOf("A"))
        val (a, b) = lastSetScriptsEntries()
        assertEquals("true", a["rescan"]?.toString())
        assertNull(b["rescan"], "the field is absent, not false")
    }

    @Test
    fun `an ordinary registration never carries the rescan field`() {
        registerBoth(exact = emptySet())
        lastSetScriptsEntries().forEach { assertNull(it["rescan"]) }
    }

    @Test
    fun `an ordinary resume through registerAllWalletScripts never asks for a rescan`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L, saved = 50_000L)
        coordinator.registerAllWalletScripts(context("A", saved = mapOf("A" to 50_000L)))
        val payload = fake.callsTo("setScripts").last().args.first() as String
        assertEquals(false, payload.contains("rescan"))
    }

    @Test
    fun `an explicit resync through registerAllWalletScripts asks for a rescan`() = runTest {
        directory.replace(listOf(wallet("A", 1)), "A")
        row("A", lightStart = 1_000L, saved = 50_000L)
        coordinator.registerAllWalletScripts(
            context("A", saved = mapOf("A" to 50_000L), override = "A" to SyncMode.RECENT),
        )
        val payload = fake.callsTo("setScripts").last().args.first() as String
        assertEquals(true, payload.contains("\"rescan\":true"))
    }

    private fun cacheARead() {
        val ok = assertIs<SyncStateResult.Ok>(
            SyncStateParser.parseEnvelope(SyncStateJson.response(SyncStateJson.entry(argsFor(1), floor = 99))),
        )
        cache.recordSuccess(ok.state, readAtMs = 1L)
    }

    private fun register(exact: Set<String>) = runTest {
        val statuses = listOf(JniScriptStatus(script(1), "lock", "0x" + 30_000L.toString(16)))
        coordinator.withRegistrationLock {
            setScriptsLocked(statuses, listOf("A"), SyncCoordinator.CMD_SET_SCRIPTS_ALL, network, exactStartWalletIds = exact)
        }
    }

    @Test
    fun `an exact start drops the cached sync record the light client may reseed`() {
        cacheARead()
        register(exact = setOf("A"))
        assertNull(cache.latest)
    }

    @Test
    fun `an ordinary registration keeps the cached sync record`() {
        cacheARead()
        register(exact = emptySet())
        assertNotNull(cache.latest)
    }
    @Test
    fun `the cached sync record is dropped even when bookkeeping fails after the set lands`() {
        cacheARead()
        row("A", lightStart = 1_000L, saved = 50_000L)
        rows.failUpdateLightStart = IllegalStateException("disk full")

        runCatching { register(exact = setOf("A")) }

        assertEquals(1, fake.callsTo("setScripts").size, "the set landed")
        assertNull(cache.latest, "invalidated before the failing write")
    }

    /**
     * K3: the saved point no longer advances. A registered wallet with no
     * proven record is measured by the cursor the last poll tick noted, so one
     * that keeps up with the leader stays in the BALANCED set.
     */
    @Test
    fun `BALANCED keeps a wallet with no proven record whose cursor keeps up`() = runTest {
        val a = wallet("A", 1)
        val b = wallet("B", 2)
        rows.rows["A" to network.name] = SyncProgressRecord("A", network.name, 1_000L, 200_000L, 0L)
        rows.rows["B" to network.name] = SyncProgressRecord("B", network.name, 1_000L, 1_000L, 0L)

        val frozen = coordinator.applyBalancedFilter(listOf(a, b), "A", network)
        assertEquals(listOf("A"), frozen.map { it.walletId }, "a frozen saved point drops B")

        coordinator.noteCursors(mapOf("A" to 200_000L, "B" to 199_000L))
        val kept = coordinator.applyBalancedFilter(listOf(a, b), "A", network)
        assertEquals(listOf("A", "B"), kept.map { it.walletId }, "this tick's cursor keeps B")
        assertEquals(1_000L, rows.rows["B" to network.name]?.localSavedBlockNumber, "and nothing is written")
    }

    /**
     * K3 review: a cold start registers before any poll has noted a cursor.
     * The light client's own cursors are read then, so a wallet with no proven
     * record that kept up is not dropped for its frozen saved point.
     */
    @Test
    fun `BALANCED reads the light client cursors before the first poll`() = runTest {
        val a = wallet("A", 1)
        val b = wallet("B", 2)
        rows.rows["A" to network.name] = SyncProgressRecord("A", network.name, 1_000L, 200_000L, 0L)
        rows.rows["B" to network.name] = SyncProgressRecord("B", network.name, 1_000L, 1_000L, 0L)
        fake.enqueue("getScripts", SyncStateJson.scripts(argsFor(1) to 200_000L, argsFor(2) to 199_000L))

        val kept = coordinator.applyBalancedFilter(listOf(a, b), "A", network)

        assertEquals(listOf("A", "B"), kept.map { it.walletId }, "the native cursor keeps B")
        assertEquals(1_000L, rows.rows["B" to network.name]?.localSavedBlockNumber, "and nothing is written")
    }
}
