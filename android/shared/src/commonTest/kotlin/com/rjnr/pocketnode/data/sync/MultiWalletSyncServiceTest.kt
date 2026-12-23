package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.LightClientFixtures
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.selectCandidatesForRegistration
import com.rjnr.pocketnode.data.gateway.historicalStartBlock
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.storage.EmptyTransactionStore
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.SubAccountCandidateRecord
import com.rjnr.pocketnode.data.storage.SubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.storage.SyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncWalletDirectory
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.storage.WalletRegistry
import com.rjnr.pocketnode.data.sync.state.ScriptSyncState
import com.rjnr.pocketnode.data.sync.state.SyncState
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.parity.M3ParityFixtures
import kotlinx.coroutines.Dispatchers
import kotlin.concurrent.atomics.incrementAndFetch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The sync service with more than one wallet: which wallets register, what a
 * mode choice for one of them does to the others, the poll's progress fan-out,
 * and a switch of the active wallet.
 *
 * Two wallets throughout. A has a stored mode and progress; B is the one whose
 * mode is chosen or switched to.
 */
class MultiWalletSyncServiceTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val network = NetworkType.TESTNET
    private val tip = LightClientFixtures.TIP_HEADER_NUMBER
    private val codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8"

    private val argsA = "0xda648442dbb7347e467d1d09da13e5cd3a0ef0e1"
    private val argsB = "0x" + "11".repeat(20)
    private val argsCandidate = "0x" + "22".repeat(20)

    private fun addressFor(args: String) =
        AddressUtils.encode(Script(codeHash = codeHash, hashType = "type", args = args), network)

    private val addressA = addressFor(argsA)
    private val addressB = addressFor(argsB)
    private val recordA = WalletRecord("A", mainnetAddress = "", testnetAddress = addressA, lastActiveAt = 2L)
    private val recordB = WalletRecord("B", mainnetAddress = "", testnetAddress = addressB, lastActiveAt = 1L)
    private val activeA = ActiveWallet(addressA, argsA)
    private val activeB = ActiveWallet(addressB, argsB)

    private val fake = FakeLightClientApi()
        .enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        .enqueueFlag("setScripts", true)
    private val preferences = FakeSyncPreferences()
    private val rows = FakeSyncProgressStore()
    private val store = HookedStore(rows)
    private val directory = SyncWalletDirectory()
    private val clock = FakeClock()

    /** Counts registry reads, which is how a BALANCED re-evaluation shows. */
    private val countingRegistry = object : WalletRegistry {
        var reads = 0
        override suspend fun allWallets(): List<WalletRecord> {
            reads++
            return directory.allWallets()
        }
    }

    private var candidates: List<SubAccountCandidateRecord> = emptyList()
    private val candidateStore = object : SubAccountCandidateStore {
        override suspend fun getForParent(parentId: String) = candidates.filter { it.parentWalletId == parentId }
        override suspend fun updateRegisteredFrom(parentId: String, derivationPath: String, fromBlock: Long) = Unit
        override suspend fun allScriptArgs() = candidates.map { it.scriptArgs }
        override suspend fun insertAll(candidates: List<SubAccountCandidateRecord>, createdAt: Long) = Unit
        override suspend fun getByState(state: String) = candidates.filter { it.state == state }
        override suspend fun updateState(parentId: String, derivationPath: String, state: String) = Unit
    }

    private val coordinator = SyncCoordinator(
        walletRegistry = countingRegistry,
        syncProgressStore = store,
        subAccountCandidateStore = candidateStore,
        transactionStore = EmptyTransactionStore,
        lightClient = fake,
        syncPreferences = preferences,
        json = json,
        logger = NoopLogger,
        clock = clock,
        queryContext = Dispatchers.Unconfined,
    )

    private val service = SingleWalletSyncService(
        coordinator = coordinator,
        engine = SyncEngine(fake, preferences, json, NoopLogger, clock, Dispatchers.Unconfined),
        syncProgressStore = store,
        directory = directory,
        syncPreferences = preferences,
        logger = NoopLogger,
        clock = clock,
    )

    @AfterTest
    fun tearDown() {
        service.close()
    }

    /** [FakeSyncProgressStore] with a one-shot hook before the bulk read. */
    private class HookedStore(private val inner: FakeSyncProgressStore) : SyncProgressStore by inner {
        var beforeGetAll: (suspend () -> Unit)? = null
        override suspend fun getAllForNetwork(network: String): List<SyncProgressRecord> {
            beforeGetAll?.let { beforeGetAll = null; it() }
            return inner.getAllForNetwork(network)
        }
    }

    private fun row(id: String, lightStart: Long, localSaved: Long) {
        rows.rows[id to network.name] =
            SyncProgressRecord(id, network.name, lightStart, localSaved, updatedAt = 1L)
    }

    private fun activate(active: String, wallets: List<WalletRecord> = listOf(recordA, recordB)): Boolean =
        service.setWallets(wallets, if (active == "A") activeA else activeB, active, network) ==
            SetWalletsResult.ACTIVE_CHANGED

    private fun sets(): List<List<JniScriptStatus>> =
        fake.callsTo("setScripts").map { json.decodeFromString(it.args[0] as String) }

    private fun status(args: String, block: Long) = JniScriptStatus(
        script = Script(codeHash = codeHash, hashType = "type", args = args),
        scriptType = "lock",
        blockNumber = "0x${block.toString(16)}",
    )

    private fun hex(block: Long) = "0x${block.toString(16)}"

    /** A with RECENT and saved progress at 5000, B with no mode. */
    private fun givenAHasProgress() {
        preferences.setSyncMode(SyncMode.RECENT, walletId = "A")
        row("A", lightStart = 5_000L, localSaved = 5_000L)
    }

    /** Both wallets registered from saved progress: A at 5000, B at 7000. */
    private suspend fun givenBothRegistered(active: String = "A") {
        givenAHasProgress()
        preferences.setSyncMode(SyncMode.RECENT, walletId = "B")
        row("B", lightStart = 7_000L, localSaved = 7_000L)
        activate(active)
        service.reregisterFromSavedProgress { true }
        assertEquals("A", coordinator.getWalletIdForScript(argsA))
        assertEquals("B", coordinator.getWalletIdForScript(argsB))
    }

    // MARK: - Which wallets register

    @Test
    fun `re-registration registers only the wallets with a stored mode`() = runTest {
        givenAHasProgress()
        activate("A")

        service.reregisterFromSavedProgress { true }

        val set = sets().single()
        assertEquals(listOf(argsA), set.map { it.script.args }, "B has no mode yet")
        assertEquals(hex(5_000L), set.single().blockNumber)
        assertTrue(service.isRegistered.value)
    }

    @Test
    fun `a mode choice registers every wallet in one set`() = runTest {
        givenAHasProgress()
        activate("B")

        assertTrue(service.registerWallet(SyncMode.RECENT, null, "B") { true })

        val calls = fake.callsTo("setScripts")
        assertEquals(1, calls.size, "one set, never a one-script set that drops A")
        assertEquals(SyncCoordinator.CMD_SET_SCRIPTS_ALL, calls.single().args[1])
        val byArgs = sets().single().associate { it.script.args to it.blockNumber }
        assertEquals(hex(historicalStartBlock(SyncMode.RECENT, null, tip, network)), byArgs[argsB])
        assertEquals(hex(5_000L), byArgs[argsA], "A resumes where it got to")

        assertEquals(SyncMode.RECENT, preferences.getSyncModeOrNull(walletId = "B"))
        assertTrue(preferences.hasCompletedInitialSync(walletId = "B"))
        val b = rows.rows["B" to network.name]
        assertEquals(tip - 200_000L, b?.lightStartBlockNumber)
        assertEquals(tip - 200_000L, b?.localSavedBlockNumber, "B's new row starts at its start")
        val a = rows.rows["A" to network.name]
        assertEquals(5_000L, a?.localSavedBlockNumber, "A's progress untouched")
        assertEquals(5_000L, a?.lightStartBlockNumber)
        assertTrue(service.isRegistered.value)
    }

    @Test
    fun `a refused set writes no prefs and leaves the rows alone`() = runTest {
        givenAHasProgress()
        row("B", lightStart = 9_000L, localSaved = 9_500L)
        fake.reset()
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER).enqueueFlag("setScripts", false)
        activate("B")
        val before = rows.rows.toMap()
        val epoch = service.registrationEpoch

        assertFalse(service.registerWallet(SyncMode.FULL_HISTORY, null, "B") { true })

        assertNull(preferences.getSyncModeOrNull(walletId = "B"))
        assertEquals(before, rows.rows.toMap())
        assertEquals(epoch, service.registrationEpoch)
        assertFalse(service.isRegistered.value)
    }

    @Test
    fun `a choice whose wallet is left out of the landed set answers false and writes nothing`() = runTest {
        givenAHasProgress()
        // B's stored address does not decode, so the set lands with A only.
        val brokenB = recordB.copy(testnetAddress = "ckt1notanaddress")
        activate("B", listOf(recordA, brokenB))

        assertFalse(service.registerWallet(SyncMode.RECENT, null, "B") { true })

        assertEquals(listOf(argsA), sets().single().map { it.script.args })
        assertNull(preferences.getSyncModeOrNull(walletId = "B"))
        assertNull(rows.rows["B" to network.name])
        assertFalse(service.isRegistered.value)
        assertNull(coordinator.registeredActiveWalletId)
    }

    @Test
    fun `a switch while the set is computed aborts the choice`() = runTest {
        givenAHasProgress()
        activate("B")
        // A's saved block is read under the lock; switching there is the
        // last moment before the set.
        store.beforeGetAll = { activate("A") }

        assertFalse(service.registerWallet(SyncMode.RECENT, null, "B") { true })

        assertTrue(fake.callsTo("setScripts").isEmpty(), "nothing reached the light client")
        assertNull(preferences.getSyncModeOrNull(walletId = "B"))
    }

    /** A light client that switches [target] to A on the first tip read. */
    private inner class SwitchAtTip : FakeLightClientApi() {
        lateinit var target: SingleWalletSyncService
        private var switched = false
        override fun getTipHeader(): String? {
            if (!switched) {
                switched = true
                target.setWallets(listOf(recordA, recordB), activeA, "A", network)
            }
            return LightClientFixtures.TIP_HEADER
        }
    }

    @Test
    fun `a switch during the tip wait refuses the choice and writes nothing`() = runTest {
        givenAHasProgress()
        val api = SwitchAtTip()
        api.enqueueFlag("setScripts", true)
        val switchingCoordinator = SyncCoordinator(
            directory, store, candidateStore, EmptyTransactionStore, api, preferences, json,
            NoopLogger, clock, Dispatchers.Unconfined,
        )
        val engine = SyncEngine(api, preferences, json, NoopLogger, clock, Dispatchers.Unconfined)
        val switching = SingleWalletSyncService(
            switchingCoordinator, engine, store, directory, preferences, NoopLogger, clock,
        )
        api.target = switching
        switching.setWallets(listOf(recordA, recordB), activeB, "B", network)

        // The switch lands before the lock; the check under the lock sees B
        // is no longer active and the choice made for it goes nowhere.
        assertFalse(switching.registerWallet(SyncMode.RECENT, null, "B") { true })

        assertTrue(api.callsTo("setScripts").isEmpty(), "nothing reached the light client")
        assertNull(preferences.getSyncModeOrNull(walletId = "B"))
        assertNull(rows.rows["B" to network.name])
        assertNull(switchingCoordinator.registeredActiveWalletId)
        assertEquals("A" to network.name, switching.activeWalletAndNetworkOrNull())
        // That the tracker is left alone is pinned in
        // SingleWalletSyncServiceEngineOrderTest, where the calls are visible.
        switching.close()
    }

    @Test
    fun `a choice for a wallet that is no longer active is refused on entry`() = runTest {
        // What choose() hits when a switch lands while it waits for the node.
        givenAHasProgress()
        activate("A")
        activate("B")

        assertFalse(service.registerWallet(SyncMode.FULL_HISTORY, null, "A") { true })

        assertTrue(fake.callsTo("setScripts").isEmpty())
        assertNull(preferences.getSyncModeOrNull(walletId = "B"), "B never gets the mode chosen for A")
        assertEquals(SyncMode.RECENT, preferences.getSyncModeOrNull(walletId = "A"), "A's own mode untouched")
    }

    // MARK: - A tick read across a switch or a registration

    /** A light client whose script read runs [onScriptsRead] once, in the middle of a tick. */
    private inner class InterruptedRead(private val scripts: String) : FakeLightClientApi() {
        var onScriptsRead: (() -> Unit)? = null
        override fun getTipHeader(): String? = LightClientFixtures.TIP_HEADER
        override fun getScripts(): String? {
            onScriptsRead?.let {
                onScriptsRead = null
                it()
            }
            return scripts
        }
    }

    private fun serviceOver(api: FakeLightClientApi, dispatcher: kotlinx.coroutines.CoroutineDispatcher) =
        SingleWalletSyncService(
            SyncCoordinator(
                directory, store, candidateStore, EmptyTransactionStore, api, preferences, json,
                NoopLogger, clock, Dispatchers.Unconfined,
            ),
            SyncEngine(api, preferences, json, NoopLogger, clock, dispatcher),
            store, directory, preferences, NoopLogger, clock, dispatcher,
        )

    @Test
    fun `a tick read across a switch publishes nothing for the new wallet`() = runTest {
        val api = InterruptedRead(scriptsJson(status(argsA, 6_000L), status(argsB, 7_000L)))
        val polling = serviceOver(api, StandardTestDispatcher(testScheduler))
        polling.setWallets(listOf(recordA, recordB), activeA, "A", network)
        // The switch to B lands while this tick's chain read is in flight.
        api.onScriptsRead = { polling.setWallets(listOf(recordA, recordB), activeB, "B", network) }

        polling.startPolling()
        advanceTimeBy(10)
        val afterSwitch = polling.syncProgress.value
        advanceTimeBy(11_000)
        val nextTick = polling.syncProgress.value
        polling.stopPolling()

        assertEquals(0L, afterSwitch.syncedToBlock, "A's 6000 must not show as B's progress")
        assertEquals(7_000L, nextTick.syncedToBlock, "the next tick reports B")
        polling.close()
    }

    @Test
    fun `a tick read across a mode change publishes nothing from the old range`() = runTest {
        val api = InterruptedRead(scriptsJson(status(argsA, 6_000L)))
        api.enqueueFlag("setScripts", true)
        val polling = serviceOver(api, StandardTestDispatcher(testScheduler))
        polling.setWallets(listOf(recordA, recordB), activeA, "A", network)
        val scope = this
        // A new mode lands (and resets the tracker) while the tick reads.
        api.onScriptsRead = {
            scope.launch(Dispatchers.Unconfined) {
                assertTrue(polling.registerWallet(SyncMode.FULL_HISTORY, null, "A") { true })
            }
        }

        polling.startPolling()
        advanceTimeBy(10)
        val afterChange = polling.syncProgress.value
        polling.stopPolling()

        assertEquals(SyncMode.FULL_HISTORY, preferences.getSyncModeOrNull(walletId = "A"), "the change landed mid-tick")
        assertEquals(0L, afterChange.syncedToBlock, "the old range's 6000 must not land in the reset tracker")
        polling.close()
    }

    // MARK: - Epoch bumps from two threads

    /** Counts landed sets without recording calls, so it is safe on several threads. */
    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    private class CountingApi : FakeLightClientApi() {
        val landed = kotlin.concurrent.atomics.AtomicLong(0L)
        override fun getTipHeader(): String? = LightClientFixtures.TIP_HEADER
        override fun setScripts(scriptsJson: String, command: Int): Boolean {
            landed.incrementAndFetch()
            return true
        }
        override fun getScripts(): String? = "[]"
    }

    @OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
    @Test
    fun `switches and landed sets on two threads never lose an epoch bump`() = runTest {
        val api = CountingApi()
        preferences.setSyncMode(SyncMode.RECENT, walletId = "A")
        preferences.setSyncMode(SyncMode.RECENT, walletId = "B")
        val concurrentCoordinator = SyncCoordinator(
            directory, rows, candidateStore, EmptyTransactionStore, api, preferences, json,
            NoopLogger, clock,
        )
        val concurrent = SingleWalletSyncService(
            concurrentCoordinator, SyncEngine(api, preferences, json, NoopLogger, clock),
            rows, directory, preferences, NoopLogger, clock,
        )
        val changes = kotlin.concurrent.atomics.AtomicLong(0L)
        val registrationsDone = kotlin.concurrent.atomics.AtomicBoolean(false)
        if (concurrent.setWallets(listOf(recordA, recordB), activeA, "A", network) == SetWalletsResult.ACTIVE_CHANGED) {
            changes.incrementAndFetch()
        }

        withContext(Dispatchers.Default) {
            withTimeout(60_000) {
                coroutineScope {
                    // Landed sets on one worker, under the registration lock.
                    val registrations = async {
                        repeat(5_000) { concurrent.reregisterFromSavedProgress { true } }
                        registrationsDone.store(true)
                    }
                    // Switches on another, with no lock at all, like the main thread.
                    val switches = async {
                        var i = 0
                        while (!registrationsDone.load()) {
                            i++
                            val result = concurrent.setWallets(
                                listOf(recordA, recordB),
                                if (i % 2 == 0) activeB else activeA,
                                if (i % 2 == 0) "B" else "A",
                                network,
                            )
                            if (result == SetWalletsResult.ACTIVE_CHANGED) changes.incrementAndFetch()
                        }
                    }
                    registrations.await()
                    switches.await()
                }
            }
        }

        assertTrue(api.landed.load() > 100, "landings happened")
        assertEquals(
            changes.load() + api.landed.load(),
            concurrent.registrationEpoch,
            "every switch and every landed set bumps the epoch exactly once",
        )
        concurrent.close()
    }

    // MARK: - Poll fan-out

    @Test
    fun `the poll notes every registered wallet and never advances the saved point`() = runTest {
        givenBothRegistered()

        val moved = service.recordProgress(listOf(status(argsA, 6_000L), status(argsB, 8_000L)), service.registrationEpoch)

        assertTrue(moved)
        // Sync diet step 4 (K3): before, A went to 6000 and B to 8000.
        assertEquals(5_000L, rows.rows["A" to network.name]?.localSavedBlockNumber)
        assertEquals(7_000L, rows.rows["B" to network.name]?.localSavedBlockNumber)
        assertEquals(5_000L, rows.rows["A" to network.name]?.lightStartBlockNumber, "the start is left alone")
    }

    @Test
    fun `the poll never rewinds a wallet`() = runTest {
        givenBothRegistered()

        // A first sighting counts as a move (no in-memory state), and still
        // writes nothing.
        assertTrue(service.recordProgress(listOf(status(argsA, 4_000L), status(argsB, 6_000L)), service.registrationEpoch))

        assertEquals(5_000L, rows.rows["A" to network.name]?.localSavedBlockNumber)
        assertEquals(7_000L, rows.rows["B" to network.name]?.localSavedBlockNumber)
    }

    @Test
    fun `the poll maps script args case-insensitively`() = runTest {
        givenBothRegistered()

        assertTrue(service.recordProgress(listOf(status(argsA.uppercase().replace("0X", "0x"), 6_000L)), service.registrationEpoch))
        // Mapped to A: the same cursor under A's exact args is not a move.
        assertFalse(service.recordProgress(listOf(status(argsA, 6_000L)), service.registrationEpoch))
    }

    @Test
    fun `a cursor move re-checks and no move does not and a fresh process re-checks`() = runTest {
        givenBothRegistered()
        val epoch = service.registrationEpoch

        assertTrue(service.recordProgress(listOf(status(argsA, 5_000L), status(argsB, 7_000L)), epoch), "first sighting")
        assertFalse(service.recordProgress(listOf(status(argsA, 5_000L), status(argsB, 7_000L)), epoch), "no move")
        assertTrue(service.recordProgress(listOf(status(argsA, 5_100L), status(argsB, 7_000L)), epoch), "A moved")
        assertFalse(service.recordProgress(listOf(status(argsB, 7_000L)), epoch), "A absent keeps its last value")

        // A restart: a new process's coordinator has no cursors, so the same
        // numbers re-check rather than skip.
        val restarted = SyncCoordinator(
            directory, rows, candidateStore, EmptyTransactionStore, fake, preferences, json, NoopLogger, clock,
        )
        assertTrue(restarted.noteCursors(mapOf("A" to 5_100L, "B" to 7_000L)), "missing in-memory state means re-check")
        assertFalse(restarted.noteCursors(mapOf("A" to 5_100L, "B" to 7_000L)))
    }

    @Test
    fun `candidate scripts never get a progress row`() = runTest {
        candidates = listOf(SubAccountCandidateRecord("A", "m/44'/309'/0'/0/1", 0, argsCandidate))
        givenBothRegistered()
        assertEquals(3, sets().last().size, "the candidate was registered beside the wallets")
        val before = rows.rows.toMap()

        assertFalse(service.recordProgress(listOf(status(argsCandidate, 9_000L)), service.registrationEpoch))

        assertEquals(before, rows.rows.toMap())
    }

    /**
     * What iOS records at import: account indices 1..10 per phrase wallet,
     * every one PENDING, and nothing on the chain axis. The coordinator takes
     * the five lowest per parent, so three registered wallets cost at most
     * 3 x 5 = 15 candidate scripts, however many rows exist.
     */
    private fun iosShapedCandidates(parent: String, salt: Int = 0x30) = (1..10).map {
        SubAccountCandidateRecord(
            parentWalletId = parent,
            derivationPath = "m/44'/309'/$it'/0/0",
            accountIndex = it,
            scriptArgs = "0x" + (salt + it).toString(16).padStart(2, '0').repeat(20),
        )
    }

    @Test
    fun `iOS-shaped candidates register five per parent and never more`() = runTest {
        val forA = iosShapedCandidates("A", salt = 0x30)
        val forB = iosShapedCandidates("B", salt = 0x50)
        candidates = forA + forB
        givenBothRegistered()

        val registered = sets().last().map { it.script.args }
        assertEquals(2 + 10, registered.size, "two wallets plus five candidates each")
        for (rowsOfParent in listOf(forA, forB)) {
            val lowestFive = rowsOfParent.sortedBy { it.accountIndex }.take(5).map { it.scriptArgs }.toSet()
            assertEquals(lowestFive, registered.filter { it in rowsOfParent.map { r -> r.scriptArgs } }.toSet())
        }
    }

    @Test
    fun `three parents of iOS-shaped candidates select fifteen scripts in all`() {
        val selected = listOf("A", "B", "C").flatMap {
            selectCandidatesForRegistration(iosShapedCandidates(it), accountAxisCap = 5)
        }
        assertEquals(15, selected.size)
        assertTrue(selected.all { it.accountIndex in 1..5 }, "the lowest five of each, never a chain-axis slot")
    }

    @Test
    fun `a script whose wallet left the list gets no row`() = runTest {
        givenBothRegistered()
        rows.rows.remove("B" to network.name)
        // B is gone from the list; its script is still registered until the
        // next set.
        activate("A", listOf(recordA))

        assertFalse(service.recordProgress(listOf(status(argsB, 9_000L)), service.registrationEpoch))

        assertNull(rows.rows["B" to network.name])
    }

    @Test
    fun `a poll read before a switch writes nothing`() = runTest {
        givenBothRegistered()
        val epochDuringPoll = service.registrationEpoch

        assertTrue(activate("B"))

        assertFalse(
            service.recordProgress(listOf(status(argsA, 6_000L), status(argsB, 8_000L)), epochDuringPoll),
            "late results for the old active wallet are discarded",
        )
        assertEquals(5_000L, rows.rows["A" to network.name]?.localSavedBlockNumber)
        assertEquals(7_000L, rows.rows["B" to network.name]?.localSavedBlockNumber)
    }

    @Test
    fun `the poll skips its write while a registration holds the lock`() = runTest {
        givenBothRegistered()
        val epoch = service.registrationEpoch

        val moved = coordinator.withRegistrationLock {
            service.recordProgress(listOf(status(argsA, 6_000L)), epoch)
        }

        assertFalse(moved)
        assertEquals(5_000L, rows.rows["A" to network.name]?.localSavedBlockNumber)
    }

    @Test
    fun `under BALANCED a tick that moved re-evaluates the set and one that did not does not`() = runTest {
        preferences.setSyncStrategy(SyncStrategy.BALANCED)
        givenBothRegistered()
        val polling = pollingService(StandardTestDispatcher(testScheduler))
        polling.setWallets(listOf(recordA, recordB), activeA, "A", network)
        polling.reregisterFromSavedProgress { true }

        fake.enqueue("getScripts", scriptsJson(status(argsA, 5_000L), status(argsB, 7_000L)))
        val readsAtStart = countingRegistry.reads
        polling.startPolling()
        advanceTimeBy(10)
        polling.stopPolling()
        // K3: the first tick of a process has no cursors to compare with, so
        // it re-checks (before, it compared with the saved point and did not).
        assertEquals(readsAtStart + 1, countingRegistry.reads, "the first tick re-checks")

        fake.reset()
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", scriptsJson(status(argsA, 5_000L), status(argsB, 7_000L)))
        val readsBefore = countingRegistry.reads
        polling.startPolling()
        advanceTimeBy(10)
        polling.stopPolling()
        assertEquals(readsBefore, countingRegistry.reads, "nothing moved, nothing re-evaluated")

        fake.reset()
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER).enqueueFlag("setScripts", true)
        fake.enqueue("getScripts", scriptsJson(status(argsA, 6_000L), status(argsB, 7_000L)))
        polling.startPolling()
        advanceTimeBy(10)
        polling.stopPolling()
        assertEquals(readsBefore + 1, countingRegistry.reads, "a moved tick re-evaluates once")
        assertEquals(1, fake.callsTo("getScripts").size, "one chain read per tick")
        assertEquals(1, fake.callsTo("getTipHeader").size)
        polling.close()
    }

    @Test
    fun `the active wallet's numbers are the single-wallet poll's`() = runTest {
        val state = ChainSyncState(tip, listOf(status(argsB, 1L), status(argsA, tip - 5L)))
        val engine1 = SyncEngine(FakeLightClientApi(), preferences, json, NoopLogger, clock)
        val engine2 = SyncEngine(
            FakeLightClientApi()
                .enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
                .enqueue("getScripts", scriptsJson(status(argsB, 1L), status(argsA, tip - 5L))),
            preferences, json, NoopLogger, clock,
        )

        val fromFanOut = SingleWalletSyncPollSource.statusFrom(engine1, state, activeA)
        val fromSingle = SingleWalletSyncPollSource(engine2) { activeA }.getAccountStatus().getOrThrow()

        assertEquals(fromSingle, fromFanOut)
    }

    // MARK: - Switching the active wallet

    @Test
    fun `setWallets reports a switch and bumps the epoch and recomputes the registered flag`() = runTest {
        givenBothRegistered(active = "A")
        assertTrue(service.isRegistered.value)
        val epoch = service.registrationEpoch

        assertFalse(activate("A"), "the same active wallet is not a switch")
        assertEquals(epoch, service.registrationEpoch)

        assertTrue(activate("B"))
        assertTrue(service.registrationEpoch > epoch)
        assertFalse(service.isRegistered.value, "the last set was computed for A")
        assertEquals("B" to network.name, service.activeWalletAndNetworkOrNull())
    }

    @Test
    fun `a refused list changes nothing`() = runTest {
        activate("A")
        val epoch = service.registrationEpoch

        assertEquals(SetWalletsResult.REFUSED, service.setWallets(listOf(recordA, recordA), activeB, "B", network))

        assertEquals("A" to network.name, service.activeWalletAndNetworkOrNull())
        assertEquals(epoch, service.registrationEpoch)
        assertEquals(listOf(recordA, recordB), directory.allWallets())
    }

    @Test
    fun `switching registers the new active wallet once`() = runTest {
        givenBothRegistered(active = "A")
        assertTrue(activate("B"))
        val before = fake.callsTo("setScripts").size

        service.ensureActiveRegistered { true }
        service.ensureActiveRegistered { true }

        assertEquals(before + 1, fake.callsTo("setScripts").size)
        assertEquals("B", coordinator.registeredActiveWalletId)
        assertTrue(service.isRegistered.value)
    }

    @Test
    fun `ensureActiveRegistered does nothing for a wallet with no mode`() = runTest {
        givenAHasProgress()
        activate("A")
        service.reregisterFromSavedProgress { true }
        activate("B")
        val before = fake.callsTo("setScripts").size

        service.ensureActiveRegistered { true }

        assertEquals(before, fake.callsTo("setScripts").size)
    }

    @Test
    fun `ensureActiveRegistered swallows a switch that supersedes it`() = runTest {
        givenBothRegistered(active = "A")
        activate("B")
        store.beforeGetAll = { activate("A") }

        service.ensureActiveRegistered { true }

        assertEquals("A", coordinator.registeredActiveWalletId, "the set computed for B never landed")
    }

    @Test
    fun `prepareActiveWallet measures progress from the new wallet's start`() = runTest {
        // B started at 1000; halfway between that and the tip is 50%.
        row("B", lightStart = 1_000L, localSaved = 1_000L)
        val halfway = 1_000L + (tip - 1_000L) / 2
        val polling = pollingService(StandardTestDispatcher(testScheduler))
        polling.setWallets(listOf(recordA, recordB), activeB, "B", network)
        fake.enqueue("getScripts", scriptsJson(status(argsB, halfway)))

        polling.prepareActiveWallet()
        polling.startPolling()
        advanceTimeBy(10)
        val percentage = polling.syncProgress.value.percentage
        polling.stopPolling()

        assertEquals(50.0, percentage, 0.01, "measured from B's start, not from its first sample")
        polling.close()
    }

    /** A clean `get_sync_state` read in [engine]'s cache with one lock record per (args, floor). */
    private fun recordIn(engine: SyncEngine, vararg floors: Pair<String, Long?>) {
        val state = SyncState(
            scripts = floors.map { (args, floor) ->
                ScriptSyncState(codeHash, "type", args, "lock", floor, floor, tip, true, floor, floor)
            },
            divergences = emptyMap(),
        )
        engine.syncStateCache.recordSuccess(state, clock.nowMs())
    }

    @Test
    fun `prepareActiveWallet measures progress from the record when it starts lower`() = runTest {
        // The saved start climbed to 9000; the record covers B from 1000.
        row("B", lightStart = 9_000L, localSaved = 9_000L)
        val halfway = 1_000L + (tip - 1_000L) / 2
        val dispatcher = StandardTestDispatcher(testScheduler)
        val engine = SyncEngine(fake, preferences, json, NoopLogger, clock, dispatcher)
        recordIn(engine, argsB to 999L)
        val polling = pollingService(dispatcher, engine)
        polling.setWallets(listOf(recordA, recordB), activeB, "B", network)
        fake.enqueue("getScripts", scriptsJson(status(argsB, halfway)))

        polling.prepareActiveWallet()
        polling.startPolling()
        advanceTimeBy(10)
        val percentage = polling.syncProgress.value.percentage
        polling.stopPolling()

        assertEquals(50.0, percentage, 0.01, "measured from the record's start, block 1000")
        polling.close()
    }

    @Test
    fun `coverageStartFor takes the record when known and the saved start otherwise`() = runTest {
        val engine = SyncEngine(fake, preferences, json, NoopLogger, clock, Dispatchers.Unconfined)
        val svc = pollingService(Dispatchers.Unconfined, engine)
        svc.setWallets(listOf(recordA, recordB), activeA, "A", network)

        // No record yet: the saved start, or nothing.
        assertEquals(5_000L, svc.coverageStartFor("A", network, 5_000L))
        assertNull(svc.coverageStartFor("A", network, null))

        recordIn(engine, argsA to 99L, argsB to 7_000L)
        assertEquals(100L, svc.coverageStartFor("A", network, 5_000L), "active wallet, record lower")
        assertEquals(7_001L, svc.coverageStartFor("B", network, 5_000L), "inactive wallet, the record wins even when higher")
        assertEquals(7_001L, svc.coverageStartFor("B", network, null), "the record alone with no row")
        assertEquals(5_000L, svc.coverageStartFor("A", NetworkType.MAINNET, 5_000L), "another network never reads the record")
        assertEquals(5_000L, svc.coverageStartFor("nobody", network, 5_000L))
        svc.close()
    }

    // MARK: - Start block parity

    @Test
    fun `the coordinator's start block equals the clamped start the old path used`() {
        M3ParityFixtures.startBlocks.forEach { case ->
            val engine = SyncEngine(FakeLightClientApi(), preferences, json, NoopLogger, clock)
            val old = clampStartBlock(
                engine.startBlockFor(case.mode, case.network, case.tipHeight, case.customBlockHeight)
                    .toLongOrNull() ?: 0L,
                case.mode,
                case.tipHeight,
                case.network,
            )
            assertEquals(
                old,
                historicalStartBlock(case.mode, case.customBlockHeight, case.tipHeight, case.network),
                "${case.mode} at tip ${case.tipHeight} on ${case.network}: ${case.note}",
            )
        }
    }

    // MARK: - Lock discipline

    @Test
    fun `no registration path waits for the node or the tip while holding the lock`() = runTest {
        var lockedAtTip = false
        val watching = object : FakeLightClientApi() {
            override fun getTipHeader(): String? {
                lockedAtTip = lockedAtTip || coordinatorRef?.isRegistrationLocked == true
                return LightClientFixtures.TIP_HEADER
            }
        }.enqueueFlag("setScripts", true)
        val watchingCoordinator = SyncCoordinator(
            directory, store, candidateStore, EmptyTransactionStore, watching, preferences, json,
            NoopLogger, clock, Dispatchers.Unconfined,
        )
        coordinatorRef = watchingCoordinator
        val watched = SingleWalletSyncService(
            watchingCoordinator, SyncEngine(watching, preferences, json, NoopLogger, clock, Dispatchers.Unconfined),
            store, directory, preferences, NoopLogger, clock,
        )
        givenAHasProgress()
        preferences.setSyncMode(SyncMode.RECENT, walletId = "B")
        watched.setWallets(listOf(recordA, recordB), activeA, "A", network)
        var lockedAtNodeReady = false
        val nodeReady = {
            lockedAtNodeReady = lockedAtNodeReady || watchingCoordinator.isRegistrationLocked
            true
        }

        watched.reregisterFromSavedProgress(nodeReady)
        watched.setWallets(listOf(recordA, recordB), activeB, "B", network)
        watched.ensureActiveRegistered(nodeReady)
        assertTrue(watched.registerWallet(SyncMode.FULL_HISTORY, null, "B", nodeReady))

        assertFalse(lockedAtTip, "the tip wait runs before the lock")
        assertFalse(lockedAtNodeReady, "the node check runs before the lock")
        assertEquals(3, watching.callsTo("setScripts").size)
        watched.close()
    }

    private var coordinatorRef: SyncCoordinator? = null

    @Test
    fun `switches and registrations and polls together never deadlock`() = runTest {
        // A real mutex on real threads: nothing here is on the test scheduler.
        val concurrentApi = object : FakeLightClientApi() {
            override fun getTipHeader(): String? = LightClientFixtures.TIP_HEADER
            override fun setScripts(scriptsJson: String, command: Int): Boolean = true
            override fun getScripts(): String? = null
        }
        val concurrentCoordinator = SyncCoordinator(
            directory, rows, candidateStore, EmptyTransactionStore, concurrentApi, preferences, json,
            NoopLogger, clock,
        )
        val concurrent = SingleWalletSyncService(
            concurrentCoordinator, SyncEngine(concurrentApi, preferences, json, NoopLogger, clock),
            rows, directory, preferences, NoopLogger, clock,
        )
        givenAHasProgress()
        preferences.setSyncMode(SyncMode.RECENT, walletId = "B")
        row("B", lightStart = 7_000L, localSaved = 7_000L)
        concurrent.setWallets(listOf(recordA, recordB), activeA, "A", network)

        withContext(Dispatchers.Default) {
            withTimeout(20_000) {
                coroutineScope {
                    val jobs = (0 until 40).map { i ->
                        async {
                            when (i % 4) {
                                0 -> concurrent.setWallets(
                                    listOf(recordA, recordB),
                                    if (i % 8 == 0) activeA else activeB,
                                    if (i % 8 == 0) "A" else "B",
                                    network,
                                )
                                1 -> concurrent.reregisterFromSavedProgress { true }
                                2 -> concurrent.ensureActiveRegistered { true }
                                else -> concurrent.recordProgress(
                                    listOf(status(argsA, 6_000L + i), status(argsB, 8_000L + i)),
                                    concurrent.registrationEpoch,
                                )
                            }
                            yield()
                        }
                    }
                    jobs.awaitAll()
                }
                // And the lock is free afterwards.
                concurrentCoordinator.withRegistrationLock { }
                concurrent.isRegistered.first { true }
            }
        }

        assertFalse(concurrentCoordinator.isRegistrationLocked)
        assertTrue(concurrentCoordinator.registeredActiveWalletId in setOf("A", "B"))
        concurrent.close()
    }

    /** A service whose poll loop and bridge reads run on [dispatcher]. */
    private fun pollingService(
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
        engine: SyncEngine = SyncEngine(fake, preferences, json, NoopLogger, clock, dispatcher),
    ): SingleWalletSyncService =
        SingleWalletSyncService(
            coordinator = coordinator,
            engine = engine,
            syncProgressStore = store,
            directory = directory,
            syncPreferences = preferences,
            logger = NoopLogger,
            clock = clock,
            scopeContext = dispatcher,
        )

    private fun scriptsJson(vararg statuses: JniScriptStatus): String = json.encodeToString(
        kotlinx.serialization.builtins.ListSerializer(JniScriptStatus.serializer()),
        statuses.toList(),
    )
}
