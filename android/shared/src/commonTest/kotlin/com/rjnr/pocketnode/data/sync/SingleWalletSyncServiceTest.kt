package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.LightClientFixtures
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.SyncProgress
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.gateway.models.getCheckpoint
import com.rjnr.pocketnode.data.gateway.models.toFromBlock
import com.rjnr.pocketnode.data.storage.EmptySubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.EmptyTransactionStore
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.SubAccountCandidateRecord
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncWalletDirectory
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.SubAccountReconciler
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The iOS registration and polling driver.
 *
 * Everything is asserted through what the light client was actually handed
 * (`setScripts`) and what was written to the two stores, rather than through
 * the service's own accessors: the point of the class is the payload, and a
 * test that only checked its return value would pass with the wrong block.
 */
class SingleWalletSyncServiceTest {

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * The secp256k1-blake160 lock from [LightClientFixtures.GET_SCRIPTS], and its
     * address. Encoded from the script rather than pasted so the two cannot
     * drift: the service decodes the address back to a script and registers
     * that, and the assertions compare against these args.
     */
    private val scriptArgs = "0xda648442dbb7347e467d1d09da13e5cd3a0ef0e1"
    private val address = AddressUtils.encode(
        Script(
            codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
            hashType = "type",
            args = scriptArgs,
        ),
        NetworkType.TESTNET,
    )
    private val walletId = "wallet-a"
    private val network = NetworkType.TESTNET

    private val tip = LightClientFixtures.TIP_HEADER_NUMBER

    private val fake = FakeLightClientApi()
    private val preferences = FakeSyncPreferences()
    private val progressStore = FakeSyncProgressStore()
    private val registry = SyncWalletDirectory()
    private val clock = FakeClock()

    private val engine = SyncEngine(fake, preferences, json, NoopLogger, clock)

    private val coordinator = SyncCoordinator(
        walletRegistry = registry,
        syncProgressStore = progressStore,
        subAccountCandidateStore = EmptySubAccountCandidateStore,
        transactionStore = EmptyTransactionStore,
        lightClient = fake,
        syncPreferences = preferences,
        json = json,
        logger = NoopLogger,
        clock = clock,
    )

    private val service = makeService()

    /**
     * [scopeContext] is the poll loop's dispatcher. Most tests never start the
     * loop and take the production default; the polling ones pass the test
     * dispatcher so the loop runs on the test scheduler's virtual clock instead
     * of a real background thread.
     */
    private fun makeService(
        scopeContext: CoroutineDispatcher = Dispatchers.Default,
        reconciler: SubAccountReconciler? = null,
    ) =
        SingleWalletSyncService(
            coordinator = coordinator,
            // Its own engine, reading the node on the same dispatcher the loop
            // runs on. Sharing the default engine would leave the bridge reads
            // on `Dispatchers.Default`, outside the scheduler's virtual time,
            // and the assertions would race the poll.
            engine = SyncEngine(fake, preferences, json, NoopLogger, clock, scopeContext),
            syncProgressStore = progressStore,
            directory = registry,
            syncPreferences = preferences,
            logger = NoopLogger,
            clock = clock,
            scopeContext = scopeContext,
            reconciler = reconciler,
        )

    @AfterTest
    fun tearDown() {
        service.close()
    }

    /** Point [target] at the test wallet. Defaults to the shared instance. */
    private fun activate(target: SingleWalletSyncService = service) {
        target.setWallets(
            wallets = listOf(WalletRecord(walletId, mainnetAddress = "", testnetAddress = address, lastActiveAt = 0L)),
            activeWallet = ActiveWallet(address, scriptArgs),
            activeWalletId = walletId,
            network = network,
        )
    }

    /** Every script status the light client was handed, newest call last. */
    private fun registeredStatuses(): List<List<JniScriptStatus>> =
        fake.callsTo("setScripts").map { json.decodeFromString(it.args[0] as String) }

    private fun onlyRegisteredBlockHex(): String {
        val statuses = registeredStatuses().single()
        assertEquals(1, statuses.size, "one wallet registers exactly one script")
        assertEquals(scriptArgs, statuses.single().script.args)
        assertEquals("lock", statuses.single().scriptType)
        return statuses.single().blockNumber
    }

    // MARK: - registerWallet

    private fun expectedHexFor(mode: SyncMode, customBlockHeight: Long?): String {
        val block = mode.toFromBlock(customBlockHeight, tip, network).toLong()
        return "0x${block.toString(16)}"
    }

    /** Script the node to accept, point the service at the wallet, register. */
    private suspend fun register(mode: SyncMode, customBlockHeight: Long? = null): Boolean {
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueueFlag("setScripts", true)
        activate()
        return service.registerWallet(mode, customBlockHeight, walletId) { true }
    }

    @Test
    fun `NEW_WALLET registers from the tip`() = runTest {
        assertTrue(register(SyncMode.NEW_WALLET))

        assertEquals(expectedHexFor(SyncMode.NEW_WALLET, null), onlyRegisteredBlockHex())
        assertEquals("0x${tip.toString(16)}", onlyRegisteredBlockHex())
    }

    @Test
    fun `RECENT registers 200k blocks back`() = runTest {
        assertTrue(register(SyncMode.RECENT))

        assertEquals(expectedHexFor(SyncMode.RECENT, null), onlyRegisteredBlockHex())
        assertEquals("0x${(tip - 200_000L).toString(16)}", onlyRegisteredBlockHex())
    }

    @Test
    fun `FULL_HISTORY registers from genesis`() = runTest {
        assertTrue(register(SyncMode.FULL_HISTORY))

        assertEquals(expectedHexFor(SyncMode.FULL_HISTORY, null), onlyRegisteredBlockHex())
        assertEquals("0x0", onlyRegisteredBlockHex())
    }

    @Test
    fun `CUSTOM registers from the height the user gave`() = runTest {
        assertTrue(register(SyncMode.CUSTOM, customBlockHeight = 12_345L))

        assertEquals(expectedHexFor(SyncMode.CUSTOM, 12_345L), onlyRegisteredBlockHex())
        assertEquals("0x3039", onlyRegisteredBlockHex())
    }

    @Test
    fun `a successful registration records the start block and the mode`() = runTest {
        assertTrue(register(SyncMode.RECENT))

        val row = progressStore.rows[walletId to network.name]
        assertEquals(tip - 200_000L, row?.lightStartBlockNumber, "the registered start block")
        assertEquals(tip - 200_000L, row?.localSavedBlockNumber, "and nothing processed past it yet")
        assertEquals(clock.now, row?.updatedAt)

        assertEquals(SyncMode.RECENT, preferences.getSyncModeOrNull(walletId = walletId))
        assertTrue(preferences.hasCompletedInitialSync(walletId = walletId))
        assertTrue(service.isRegistered.value)
    }

    @Test
    fun `a clamped registration records the start the light client really runs from`() = runTest {
        // The light client keeps scanning an unfinished earlier range instead of
        // jumping to the requested later start, and reports that block back.
        val reported = 24_485L
        fake.enqueue("getScripts", LightClientFixtures.GET_SCRIPTS)
        assertTrue(register(SyncMode.RECENT))

        // What was asked of the light client is unchanged.
        assertEquals(expectedHexFor(SyncMode.RECENT, null), onlyRegisteredBlockHex())
        // What progress and the saved sync point describe is what it reports,
        // never 0 and never the request.
        val row = progressStore.rows[walletId to network.name]
        assertEquals(reported, row?.lightStartBlockNumber)
        assertEquals(reported, row?.localSavedBlockNumber)
    }

    @Test
    fun `a bookkeeping write that throws after the set still records the clamped start`() = runTest {
        val reported = 24_485L
        fake.enqueue("getScripts", LightClientFixtures.GET_SCRIPTS)
        progressStore.failUpdateLightStart = IllegalStateException("disk full")
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueueFlag("setScripts", true)
        activate()
        runCatching { service.registerWallet(SyncMode.RECENT, null, walletId) { true } }

        // The set landed and the write after it failed: the row holds what the
        // light client really runs from, not the request.
        val row = progressStore.rows[walletId to network.name]
        assertEquals(reported, row?.lightStartBlockNumber)
        assertEquals(reported, row?.localSavedBlockNumber)
    }

    @Test
    fun `a reported zero is never recorded for a wallet that asked for a later start`() = runTest {
        fake.enqueue(
            "getScripts",
            LightClientFixtures.GET_SCRIPTS.replace("\"0x5fa5\"", "\"0x0\""),
        )
        assertTrue(register(SyncMode.RECENT))

        val row = progressStore.rows[walletId to network.name]
        assertEquals(1L, row?.lightStartBlockNumber)
        assertEquals(1L, row?.localSavedBlockNumber)
    }

    @Test
    fun `a read-back without the wallet keeps the requested start`() = runTest {
        fake.enqueue("getScripts", "[]")
        assertTrue(register(SyncMode.RECENT))

        val row = progressStore.rows[walletId to network.name]
        assertEquals(tip - 200_000L, row?.lightStartBlockNumber)
        assertEquals(tip - 200_000L, row?.localSavedBlockNumber)
    }

    @Test
    fun `CUSTOM persists the height alongside the mode`() = runTest {
        assertTrue(register(SyncMode.CUSTOM, customBlockHeight = 12_345L))

        assertEquals(SyncMode.CUSTOM, preferences.getSyncModeOrNull(walletId = walletId))
        assertEquals(12_345L, preferences.getCustomBlockHeight(walletId = walletId))
    }

    @Test
    fun `a non custom mode leaves the custom height alone`() = runTest {
        assertTrue(register(SyncMode.RECENT))

        assertNull(preferences.getCustomBlockHeight(walletId = walletId))
    }

    @Test
    fun `a refused registration persists nothing`() = runTest {
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueueFlag("setScripts", false)
        activate()

        assertFalse(service.registerWallet(SyncMode.RECENT, null, walletId) { true })

        assertTrue(progressStore.rows.isEmpty(), "no sync_progress row for a refused registration")
        assertNull(preferences.getSyncModeOrNull(walletId = walletId))
        assertFalse(preferences.hasCompletedInitialSync(walletId = walletId))
        assertFalse(service.isRegistered.value)
    }

    @Test
    fun `a node that is not ready is not asked to register`() = runTest {
        activate()

        assertFalse(service.registerWallet(SyncMode.RECENT, null, walletId) { false })

        assertTrue(fake.callsTo("setScripts").isEmpty())
        assertTrue(progressStore.rows.isEmpty())
    }

    @Test
    fun `with no wallet there is nothing to register`() = runTest {
        assertFalse(service.registerWallet(SyncMode.RECENT, null, walletId) { true })

        assertTrue(fake.callsTo("setScripts").isEmpty())
    }

    @Test
    fun `a custom height past the tip is clamped back to recent`() = runTest {
        // Reachable from the sheet's block-height field. Registering a filter
        // above the tip would never match anything; `registerAccount` clamps the
        // same way.
        assertTrue(register(SyncMode.CUSTOM, customBlockHeight = tip + 1_000L))

        assertEquals("0x${(tip - 200_000L).toString(16)}", onlyRegisteredBlockHex())
    }

    // MARK: - reregisterFromSavedProgress

    @Test
    fun `a later launch re-registers from the block already processed`() = runTest {
        progressStore.rows[walletId to network.name] = SyncProgressRecord(
            walletId = walletId,
            network = network.name,
            lightStartBlockNumber = 1_000L,
            localSavedBlockNumber = 5_000L,
            updatedAt = clock.now,
        )
        // Only a wallet with a stored mode re-registers, as on a real launch.
        preferences.setSyncMode(SyncMode.RECENT, walletId = walletId)
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueueFlag("setScripts", true)
        activate()

        service.reregisterFromSavedProgress { true }

        // 5000 = 0x1388: the saved progress, not the block the mode implies.
        assertEquals("0x1388", onlyRegisteredBlockHex())
        assertTrue(service.isRegistered.value)
    }

    @Test
    fun `with no saved row the re-registration falls back to the stored mode`() = runTest {
        preferences.setSyncMode(SyncMode.FULL_HISTORY, walletId = walletId)
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueueFlag("setScripts", true)
        activate()

        service.reregisterFromSavedProgress { true }

        assertEquals("0x0", onlyRegisteredBlockHex())
    }

    @Test
    fun `re-registration with no wallet does nothing`() = runTest {
        service.reregisterFromSavedProgress { true }

        assertTrue(fake.callsTo("setScripts").isEmpty())
        assertFalse(service.isRegistered.value)
    }

    @Test
    fun `changing the mode is not undone by the next launch`() = runTest {
        // The regression this guards: `setScriptsAndRecord` writes through
        // `updateLightStart`, which preserves `localSavedBlockNumber` on
        // purpose. Leaving RECENT's progress behind would have the relaunch
        // resume from it and quietly ignore the new mode.
        assertTrue(register(SyncMode.RECENT))
        assertEquals(tip - 200_000L, progressStore.rows[walletId to network.name]?.localSavedBlockNumber)

        fake.calls.clear()
        assertTrue(service.registerWallet(SyncMode.FULL_HISTORY, null, walletId) { true })

        val row = progressStore.rows[walletId to network.name]
        assertEquals(0L, row?.lightStartBlockNumber, "the new mode's start block")
        assertEquals(0L, row?.localSavedBlockNumber, "and the old mode's progress is gone")

        fake.calls.clear()
        service.reregisterFromSavedProgress { true }

        assertEquals("0x0", onlyRegisteredBlockHex(), "the relaunch resumes on All history, not RECENT")
    }

    // MARK: - Mainnet clamp

    @Test
    fun `on mainnet a start block of zero falls back to the checkpoint`() = runTest {
        // RECENT on mainnet with no tip yet: `toFromBlock` answers
        // checkpoint - 200k, which is not zero, so drive the clamp with CUSTOM
        // and no height, the one combination that really resolves to 0.
        // The registration waits a bounded time for a tip that never comes;
        // a clock that moves on every read lets that wait run out.
        var ticking = clock.now
        val tickingClock = Clock { ticking.also { ticking += 100L } }
        val mainnetService = SingleWalletSyncService(
            coordinator = SyncCoordinator(
                walletRegistry = registry,
                syncProgressStore = progressStore,
                subAccountCandidateStore = EmptySubAccountCandidateStore,
                transactionStore = EmptyTransactionStore,
                lightClient = fake,
                syncPreferences = preferences,
                json = json,
                logger = NoopLogger,
                clock = tickingClock,
            ),
            engine = engine,
            syncProgressStore = progressStore,
            directory = registry,
            syncPreferences = preferences,
            logger = NoopLogger,
            clock = clock,
        )
        mainnetService.setWallets(
            wallets = listOf(WalletRecord(walletId, mainnetAddress = address, testnetAddress = "", lastActiveAt = 0L)),
            activeWallet = ActiveWallet(address, scriptArgs),
            activeWalletId = walletId,
            network = NetworkType.MAINNET,
        )
        fake.enqueueFlag("setScripts", true)
        // No tip header scripted: the node is up but has not heard from peers.

        assertTrue(mainnetService.registerWallet(SyncMode.CUSTOM, null, walletId) { true })

        val checkpoint = getCheckpoint(NetworkType.MAINNET)
        assertEquals(18_300_000L, checkpoint, "the mainnet checkpoint this test is pinned to")
        assertEquals("0x${checkpoint.toString(16)}", onlyRegisteredBlockHex())
        mainnetService.close()
    }

    // MARK: - Polling

    @Test
    fun `stopping the poll ends it and clears the coachmark edge`() = runTest {
        val polling = makeService(StandardTestDispatcher(testScheduler))
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", LightClientFixtures.GET_SCRIPTS)
        activate(polling)

        polling.startPolling()
        advanceTimeBy(10)
        assertTrue(polling.syncProgress.value.isSyncing, "the fixture script is far behind the tip")
        assertNotNull(polling.syncProgress.value.firstCatchingUpAtMs)

        polling.stopPolling()
        val callsAtStop = fake.callsTo("getTipHeader").size
        advanceTimeBy(60_000)

        // The last reading is deliberately left on screen; what `stop` clears
        // is the coachmark edge (#90), and what it ends is the loop.
        assertNull(
            polling.syncProgress.value.firstCatchingUpAtMs,
            "the grace timer restarts from a clean clock on the next start",
        )
        assertEquals(
            callsAtStop,
            fake.callsTo("getTipHeader").size,
            "no further polls after stop",
        )
        polling.close()
    }

    @Test
    fun `the poll never advances the saved progress when the script has moved on`() = runTest {
        progressStore.rows[walletId to network.name] = SyncProgressRecord(
            walletId = walletId,
            network = network.name,
            lightStartBlockNumber = 500L,
            localSavedBlockNumber = 500L,
            updatedAt = 1L,
        )
        // 900 = 0x384, the block the registered script has scanned to.
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", scriptsAt(900L))
        val polling = makeService(StandardTestDispatcher(testScheduler))
        activate(polling)
        registerFromSavedProgress(polling)
        polling.startPolling()
        advanceTimeBy(10)
        polling.stopPolling()

        // Sync diet step 4 (K3): the saved point is no longer advanced (it
        // was 900 before); the resume comes from the record or the cursor.
        assertEquals(500L, progressStore.rows[walletId to network.name]?.localSavedBlockNumber)
        assertEquals(
            500L,
            progressStore.rows[walletId to network.name]?.lightStartBlockNumber,
            "the registration block is left alone",
        )
        polling.close()
    }

    @Test
    fun `a poll read before a re-registration notes nothing and no poll writes the saved point`() = runTest {
        assertTrue(register(SyncMode.RECENT))
        // What a poll already in flight is carrying: the epoch as it was when
        // its `readChainSyncState` ran, and a block from the RECENT range.
        val epochDuringPoll = service.registrationEpoch
        val staleBlock = tip - 100_000L

        fake.enqueueFlag("setScripts", true)
        assertTrue(service.registerWallet(SyncMode.FULL_HISTORY, null, walletId) { true })
        assertEquals(0L, progressStore.rows[walletId to network.name]?.localSavedBlockNumber)

        assertFalse(service.recordProgress(statusesAt(staleBlock), epochDuringPoll), "a stale read is dropped")

        assertEquals(
            0L,
            progressStore.rows[walletId to network.name]?.localSavedBlockNumber,
            "the old range's block would be higher than the reset row forever",
        )

        // The same block on the current epoch is noted as a move (the first
        // sighting in this process) but, since K3, still never written.
        assertTrue(service.recordProgress(statusesAt(staleBlock), service.registrationEpoch))
        assertEquals(0L, progressStore.rows[walletId to network.name]?.localSavedBlockNumber)
    }

    @Test
    fun `a 1_8_10 row keeps its saved point across polls and resumes from the record`() = runTest {
        progressStore.rows[walletId to network.name] = SyncProgressRecord(
            walletId = walletId,
            network = network.name,
            lightStartBlockNumber = 22_000_000L,
            localSavedBlockNumber = 23_000_000L,
            updatedAt = 1L,
        )
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        activate()
        registerFromSavedProgress(service)

        for (i in 1..3) service.recordProgress(statusesAt(23_000_000L + 200L * i), service.registrationEpoch)

        assertEquals(23_000_000L, progressStore.rows[walletId to network.name]?.localSavedBlockNumber, "never raised")
        // K2: the proven record wins over the legacy saved point.
        fake.reset()
        fake.enqueue(
            "callRpc",
            com.rjnr.pocketnode.data.sync.state.SyncStateJson.response(
                com.rjnr.pocketnode.data.sync.state.SyncStateJson.entry(scriptArgs, floor = 100, syncedTo = 23_000_500L),
            ),
        )
        fake.enqueue("getScripts", scriptsAt(23_000_600L))
        val resume = coordinator.syncPositions.resumeStart(
            walletId, network,
            Script("0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8", "type", scriptArgs),
            modeStart = tip - 200_000L,
        )
        assertEquals(
            com.rjnr.pocketnode.data.sync.state.ResumeStart(
                23_000_500L, com.rjnr.pocketnode.data.sync.state.SyncPositions.REASON_RECORD,
            ),
            resume,
        )
    }

    @Test
    fun `a resync to a later start never raises the saved point`() = runTest {
        assertTrue(register(SyncMode.RECENT))
        val earlier = tip - 200_000L
        assertEquals(earlier, progressStore.rows[walletId to network.name]?.localSavedBlockNumber)

        fake.calls.clear()
        assertTrue(service.registerWallet(SyncMode.CUSTOM, tip - 100_000L, walletId) { true })

        val row = progressStore.rows[walletId to network.name]
        assertEquals(tip - 100_000L, row?.lightStartBlockNumber, "the start choice is the user's new pick")
        assertEquals(earlier, row?.localSavedBlockNumber, "K3: the saved point keeps the lower value")
    }

    @Test
    fun `the poll never rewinds the saved progress`() = runTest {
        progressStore.rows[walletId to network.name] = SyncProgressRecord(
            walletId = walletId,
            network = network.name,
            lightStartBlockNumber = 500L,
            localSavedBlockNumber = 500L,
            updatedAt = 1L,
        )
        // A script mid-rescan can report a block behind the saved one.
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", scriptsAt(400L))
        val polling = makeService(StandardTestDispatcher(testScheduler))
        activate(polling)
        registerFromSavedProgress(polling)
        polling.startPolling()
        advanceTimeBy(10)
        polling.stopPolling()

        assertEquals(500L, progressStore.rows[walletId to network.name]?.localSavedBlockNumber)
        polling.close()
    }

    // MARK: - Discovery reconciler

    private fun pendingCandidate() = SubAccountCandidateRecord(
        parentWalletId = walletId,
        derivationPath = "m/44'/309'/1'/0/0",
        accountIndex = 1,
        scriptArgs = scriptArgs,
        registeredFromBlock = 500L,
    )

    @Test
    fun `scriptCursor answers the live scan cursor of a registered script or null`() = runTest {
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", scriptsAt(120_000L))
        assertEquals(120_000L, service.scriptCursor(scriptArgs))
        assertEquals(120_000L, service.scriptCursor(scriptArgs.uppercase().replace("0X", "0x")), "case-insensitive")
        assertNull(service.scriptCursor("0x" + "99".repeat(20)), "not registered")
    }

    @Test
    fun `without a reconciler the poll leaves discovery alone`() = runTest {
        val candidates = FakeSubAccountCandidateStore(listOf(pendingCandidate()))
        var asked = 0
        // Built but never handed to the service: the default is no reconciler.
        SubAccountReconciler(candidates, NoopLogger, { asked++; true }, clock)
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", scriptsAt(900L))
        val polling = makeService(StandardTestDispatcher(testScheduler))
        activate(polling)
        registerFromSavedProgress(polling)
        polling.startPolling()
        advanceTimeBy(60_000)
        polling.stopPolling()

        assertEquals(0, asked)
        assertEquals(SubAccountCandidateRecord.STATE_PENDING, candidates.candidates.values.single().state)
        polling.close()
    }

    @Test
    fun `a poll hands the reconciler the scanned heights and it resolves a found candidate`() = runTest {
        val candidates = FakeSubAccountCandidateStore(listOf(pendingCandidate()))
        val reconciler = SubAccountReconciler(candidates, NoopLogger, { true }, clock)
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", scriptsAt(900L))
        val polling = makeService(StandardTestDispatcher(testScheduler), reconciler)
        activate(polling)
        registerFromSavedProgress(polling)
        polling.startPolling()
        advanceTimeBy(10)
        polling.stopPolling()

        assertEquals(SubAccountCandidateRecord.STATE_FOUND, candidates.candidates.values.single().state)
        polling.close()
    }

    @Test
    fun `the reconciler runs at most once per 30 seconds however often the poll ticks`() = runTest {
        val candidates = FakeSubAccountCandidateStore(listOf(pendingCandidate()))
        var asked = 0
        // Indeterminate, so the candidate stays PENDING and is asked about again.
        val reconciler = SubAccountReconciler(candidates, NoopLogger, { asked++; null }, clock)
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", scriptsAt(900L))
        val polling = makeService(StandardTestDispatcher(testScheduler), reconciler)
        activate(polling)
        registerFromSavedProgress(polling)
        polling.startPolling()
        advanceTimeBy(60_000)
        assertEquals(1, asked, "several ticks, one pass: the clock never moved")

        clock.advance(SubAccountReconciler.RUN_INTERVAL_MS)
        advanceTimeBy(60_000)
        assertEquals(2, asked, "the next pass runs once the interval has passed")
        polling.stopPolling()
        polling.close()
    }

    @Test
    fun `a failing reconciler never breaks the poll`() = runTest {
        val candidates = FakeSubAccountCandidateStore(listOf(pendingCandidate()))
        val reconciler = SubAccountReconciler(candidates, NoopLogger, { error("probe blew up") }, clock)
        progressStore.rows[walletId to network.name] = SyncProgressRecord(
            walletId = walletId,
            network = network.name,
            lightStartBlockNumber = 500L,
            localSavedBlockNumber = 500L,
            updatedAt = 1L,
        )
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", scriptsAt(900L))
        val polling = makeService(StandardTestDispatcher(testScheduler), reconciler)
        activate(polling)
        registerFromSavedProgress(polling)
        polling.startPolling()
        advanceTimeBy(60_000)
        polling.stopPolling()

        assertEquals(500L, progressStore.rows[walletId to network.name]?.localSavedBlockNumber, "the saved point is never advanced")
        assertTrue(fake.callsTo("getTipHeader").size > 1, "and the loop kept polling after the failure")
        polling.close()
    }

    @Test
    fun `close is terminal`() = runTest {
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", LightClientFixtures.GET_SCRIPTS)

        val polling = makeService(StandardTestDispatcher(testScheduler))
        activate(polling)
        polling.close()
        polling.startPolling()
        advanceTimeBy(60_000)

        assertTrue(
            fake.callsTo("getTipHeader").isEmpty(),
            "a poll started after close must never reach the node",
        )
    }

    @Test
    fun `the tip flow starts at zero`() {
        assertEquals(0L, service.tipFlow.value)
    }

    // MARK: - clearWallets (the iOS erase)

    @Test
    fun `clearWallets stops the poll and forgets the wallet and drops a tick read before it`() = runTest {
        val polling = makeService(StandardTestDispatcher(testScheduler))
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        fake.enqueue("getScripts", LightClientFixtures.GET_SCRIPTS)
        activate(polling)
        registerFromSavedProgress(polling)
        assertTrue(polling.isRegistered.value)
        polling.startPolling()
        advanceTimeBy(10)
        val epochBefore = polling.registrationEpoch

        fake.enqueueFlag("setScripts", true)
        polling.clearWallets { true }
        val callsAtClear = fake.callsTo("getTipHeader").size
        advanceTimeBy(60_000)

        assertEquals(callsAtClear, fake.callsTo("getTipHeader").size, "no polls after the erase")
        assertNull(polling.activeWalletAndNetworkOrNull(), "the active slot is gone")
        assertTrue(polling.registrationEpoch > epochBefore, "the epoch moved")
        assertTrue(registry.current().wallets.isEmpty(), "the directory is empty")
        assertFalse(polling.isRegistered.value)

        // A tick read before the erase lands after it: nothing is written.
        progressStore.rows.clear()
        polling.recordProgress(statusesAt(900L), epochBefore)
        assertTrue(progressStore.rows.isEmpty(), "a stale tick writes no row for an erased wallet")

        // The next list is a first activation.
        assertEquals(
            SetWalletsResult.ACTIVE_CHANGED,
            polling.setWallets(
                wallets = listOf(WalletRecord(walletId, mainnetAddress = "", testnetAddress = address, lastActiveAt = 0L)),
                activeWallet = ActiveWallet(address, scriptArgs),
                activeWalletId = walletId,
                network = network,
            ),
        )
        polling.close()
    }

    @Test
    fun `clearWallets hands the light client one empty set when the node is ready`() = runTest {
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        activate()
        registerFromSavedProgress(service)
        val before = fake.callsTo("setScripts").size

        fake.enqueueFlag("setScripts", true)
        service.clearWallets { true }

        val calls = fake.callsTo("setScripts").drop(before)
        assertEquals(1, calls.size, "exactly one set")
        assertEquals("[]", calls.single().args[0])
        assertEquals(SyncCoordinator.CMD_SET_SCRIPTS_ALL, calls.single().args[1])
        assertNull(coordinator.getWalletIdForScript(scriptArgs), "the args map is cleared")
        assertNull(coordinator.registeredActiveWalletId)
    }

    // MARK: - settleScriptClear (the erase's pending script clear)

    /** Registers the test wallet from saved progress, the way a launch does. */
    private suspend fun registerTheWallet() {
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        activate()
        registerFromSavedProgress(service)
    }

    private fun emptySetsSince(count: Int) =
        fake.callsTo("setScripts").drop(count).filter { it.args[0] == "[]" && it.args[1] == SyncCoordinator.CMD_SET_SCRIPTS_ALL }

    @Test
    fun `an erase while the node is down clears the scripts once the node is ready`() = runTest {
        registerTheWallet()
        val before = fake.callsTo("setScripts").size

        assertFalse(service.clearWallets { false }, "nothing landed on a node that is down")
        assertEquals(before, fake.callsTo("setScripts").size)

        // Still down: nothing sent, still pending.
        assertEquals(ScriptClearOutcome.PENDING, service.settleScriptClear { false })
        assertTrue(emptySetsSince(before).isEmpty())

        // The node is ready, no wallet: one empty set, and it is clean once it landed.
        fake.enqueueFlag("setScripts", true)
        assertEquals(ScriptClearOutcome.CLEARED, service.settleScriptClear { true })
        assertEquals(1, emptySetsSince(before).size)
    }

    @Test
    fun `an empty set the light client refuses stays pending`() = runTest {
        fake.enqueueFlag("setScripts", false)
        assertEquals(ScriptClearOutcome.PENDING, service.settleScriptClear { true })
        assertEquals(1, emptySetsSince(0).size, "it was tried")
    }

    /** A new wallet made before the node was ready, with no sync mode yet: nothing would register a set, so the empty one goes. */
    @Test
    fun `a new wallet with no sync mode yet still gets the stale set emptied`() = runTest {
        registerTheWallet()
        service.clearWallets { false }
        val before = fake.callsTo("setScripts").size
        preferences.setSyncMode(SyncMode.RECENT, walletId = walletId) // the erased wallet's mode...
        val freshId = "wallet-new"
        service.setWallets(
            wallets = listOf(WalletRecord(freshId, mainnetAddress = "", testnetAddress = address, lastActiveAt = 0L)),
            activeWallet = ActiveWallet(address, scriptArgs),
            activeWalletId = freshId,
            network = network,
        )

        fake.enqueueFlag("setScripts", true)
        assertEquals(ScriptClearOutcome.CLEARED, service.settleScriptClear { true })
        assertEquals(1, emptySetsSince(before).size)
    }

    /** A new wallet with a sync mode: its own CMD_SET_SCRIPTS_ALL replaces the set, and no empty set is sent. */
    @Test
    fun `a new wallet with a sync mode clears the stale set by registering`() = runTest {
        registerTheWallet()
        service.clearWallets { false }
        val before = fake.callsTo("setScripts").size
        activate()

        assertEquals(ScriptClearOutcome.PENDING, service.settleScriptClear { true }, "not until its registration lands")
        assertTrue(emptySetsSince(before).isEmpty(), "no empty set beside a wallet about to register")

        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        registerFromSavedProgress(service)
        assertEquals(ScriptClearOutcome.CLEARED, service.settleScriptClear { true })
        val sets = fake.callsTo("setScripts").drop(before)
        assertEquals(1, sets.size, "the one replacing set")
        assertEquals(SyncCoordinator.CMD_SET_SCRIPTS_ALL, sets.single().args[1])
    }

    @Test
    fun `clearWallets sends nothing to a node that is not ready but still forgets the registration`() = runTest {
        fake.enqueue("getTipHeader", LightClientFixtures.TIP_HEADER)
        activate()
        registerFromSavedProgress(service)
        val before = fake.callsTo("setScripts").size

        service.clearWallets { false }

        assertEquals(before, fake.callsTo("setScripts").size, "no set on a node that is not ready")
        assertNull(coordinator.getWalletIdForScript(scriptArgs))
        assertNull(coordinator.registeredActiveWalletId)
        assertNull(service.activeWalletAndNetworkOrNull())
    }

    /**
     * Register [target] from its saved row, the way a later launch does, so
     * the coordinator knows whose script is whose. Runs on the real default
     * dispatcher, outside the test scheduler the poll runs on.
     */
    private suspend fun registerFromSavedProgress(target: SingleWalletSyncService) {
        preferences.setSyncMode(SyncMode.RECENT, walletId = walletId)
        fake.enqueueFlag("setScripts", true)
        target.reregisterFromSavedProgress { true }
        assertEquals(walletId, coordinator.getWalletIdForScript(scriptArgs))
    }

    /** The light client's script list with this wallet's lock at [block]. */
    private fun statusesAt(block: Long): List<JniScriptStatus> =
        json.decodeFromString(scriptsAt(block))

    /** `getScripts` answering that this wallet's lock has scanned to [block]. */
    private fun scriptsAt(block: Long): String =
        """[{"script":{"args":"$scriptArgs",""" +
            """"code_hash":"0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",""" +
            """"hash_type":"type"},"script_type":"lock","block_number":"0x${block.toString(16)}"}]"""
}
