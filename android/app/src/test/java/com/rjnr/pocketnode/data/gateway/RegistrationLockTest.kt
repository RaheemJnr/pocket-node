package com.rjnr.pocketnode.data.gateway

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.dao.SyncProgressDao
import com.rjnr.pocketnode.data.database.entity.SyncProgressEntity
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import com.rjnr.pocketnode.data.gateway.models.AccountStatusResponse
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.migration.WalletMigrationHelper
import com.rjnr.pocketnode.data.storage.RoomSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.RoomSyncProgressStore
import com.rjnr.pocketnode.data.storage.RoomTransactionStore
import com.rjnr.pocketnode.data.storage.RoomWalletRegistry
import com.rjnr.pocketnode.data.storage.SyncProgressStore
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.sync.state.ScriptSyncState
import com.rjnr.pocketnode.data.sync.state.SyncState
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.MnemonicManager
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Collections

/**
 * #539: the rest of script registration runs under the registration lock.
 *
 * Real [GatewayRepository] + real [SyncCoordinator] over Room in-memory and
 * real [WalletPreferences]; only the light-client surface ([LightClientApi],
 * [LightClientReadOnly]) and unrelated collaborators are faked. Every race
 * is forced with hooks inside the fake light client and deferreds, never
 * with sleeps.
 *
 * ios/m3 port: the coordinator lives in the shared core behind
 * [LightClientApi], whose calls are blocking, so the fake runs its suspend
 * hooks under runBlocking, and the coordinator runs on Dispatchers.IO as
 * SharedModule wires it. The sync poll reads the node through the shared
 * [SyncEngine], built here over the same fake so a poll tick sees
 * [reportedScripts].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RegistrationLockTest {

    private lateinit var db: AppDatabase
    private lateinit var walletPreferences: WalletPreferences
    private lateinit var bridge: FakeBridge
    private lateinit var nodeLifecycle: NodeLifecycle
    private lateinit var lightClient: LightClientReadOnly
    private lateinit var keyManager: KeyManager
    private lateinit var coordinator: SyncCoordinator
    private lateinit var repository: GatewayRepository

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val network = NetworkType.TESTNET
    private val tip = 20_000_000L

    /** What the fake light client reports from getScripts (null = nothing registered). */
    @Volatile
    private var reportedScripts: String? = null

    private class FakeBridge(
        private val tipJson: String,
        private val base: LightClientApi = mockk(relaxed = true),
        private val scripts: () -> String?,
    ) : LightClientApi by base {
        /** Answers `callRpc` (the sync record) when set; otherwise the relaxed mock does. */
        @Volatile var rpc: ((String) -> String?)? = null
        override fun callRpc(method: String): String? = rpc?.invoke(method) ?: base.callRpc(method)

        val setScriptsCalls: MutableList<Pair<String, Int>> = Collections.synchronizedList(mutableListOf())
        /** Payloads of the sets the light client accepted. */
        val landed: MutableList<String> = Collections.synchronizedList(mutableListOf())
        /** Results for the next setScripts calls, then true. */
        val results = ArrayDeque<Boolean>()
        @Volatile var onTipRead: suspend () -> Unit = {}
        @Volatile var onSetScripts: suspend () -> Unit = {}

        override fun setScripts(scriptsJson: String, command: Int): Boolean {
            runBlocking { onSetScripts() }
            val ok = synchronized(results) { results.removeFirstOrNull() } ?: true
            setScriptsCalls += scriptsJson to command
            if (ok) landed += scriptsJson
            return ok
        }

        override fun getTipHeader(): String {
            runBlocking { onTipRead() }
            return tipJson
        }

        @Volatile var onScriptsRead: () -> Unit = {}
        override fun getScripts(): String? {
            onScriptsRead()
            return scripts()
        }
    }

    private class SignalLogger : Logger {
        @Volatile
        var onDebug: (String) -> Unit = {}
        override fun d(tag: String, msg: String) = onDebug(msg)
        override fun i(tag: String, msg: String) {}
        override fun w(tag: String, msg: String, t: Throwable?) {}
        override fun e(tag: String, msg: String, t: Throwable?) {}
    }

    private val coordinatorLogger = SignalLogger()

    private fun script(byte: String) = Script(
        codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
        hashType = "type",
        args = "0x" + byte.repeat(20),
    )

    private val activeScript = script("aa")
    private val otherScript = script("bb")
    private val thirdScript = script("cc")

    private fun tipJson(n: Long) =
        """{"hash":"0x00","number":"0x${n.toString(16)}","epoch":"0x0","timestamp":"0x0",""" +
            """"parent_hash":"0x00","transactions_root":"0x00","proposals_hash":"0x00",""" +
            """"extra_hash":"0x00","dao":"0x00","nonce":"0x0"}"""

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        walletPreferences = WalletPreferences(ctx, NoopLogger)
        walletPreferences.setActiveWalletId(ACTIVE)
        bridge = FakeBridge(tipJson(tip)) { reportedScripts }

        nodeLifecycle = mockk(relaxed = true)
        every { nodeLifecycle.currentNetwork } returns network
        coEvery { nodeLifecycle.awaitNodeReady() } returns true

        val realKeyManager = KeyManager(ctx, MnemonicManager(), NoopLogger)
        keyManager = mockk(relaxed = true)
        coEvery { keyManager.hasWallet() } returns true
        every { keyManager.deriveWalletInfoFromEntity(any()) } answers {
            realKeyManager.deriveWalletInfoFromEntity(firstArg())
        }
        lightClient = mockk(relaxed = true)
        coEvery { lightClient.getTipHeader() } returns tipJson(tip)
        coEvery { lightClient.getScripts() } answers { reportedScripts }

        runBlocking {
            seedWallet(ACTIVE, activeScript, lastActiveAt = 2L)
            seedWallet(OTHER, otherScript, lastActiveAt = 1L)
            seedProgress(ACTIVE, ACTIVE_PROGRESS)
            seedProgress(OTHER, OTHER_PROGRESS)
        }
        walletPreferences.setSyncMode(SyncMode.RECENT, walletId = ACTIVE)
        walletPreferences.setSyncMode(SyncMode.RECENT, walletId = OTHER)
        walletPreferences.setSyncMode(SyncMode.RECENT, walletId = THIRD)
    }

    @After
    fun tearDown() {
        db.close()
    }

    /**
     * Builds the coordinator and the repository and waits for the
     * repository's startup sequence to reach node init, so its own
     * active-wallet assignment never races the test.
     */
    private fun build(
        coordinatorDao: SyncProgressDao = db.syncProgressDao(),
        repositoryDao: SyncProgressDao = db.syncProgressDao(),
        walletMigrationHelper: WalletMigrationHelper = mockk(relaxed = true),
        awaitStartup: Boolean = true,
        decorateCoordinator: (SyncCoordinator) -> SyncCoordinator = { it },
        syncEngine: SyncEngine = SyncEngine(bridge, walletPreferences, json, NoopLogger, queryContext = Dispatchers.IO),
    ): CompletableDeferred<Unit> {
        coordinator = decorateCoordinator(newCoordinator(RoomSyncProgressStore(coordinatorDao), coordinatorLogger))
        val startupReachedNode = CompletableDeferred<Unit>()
        coEvery { nodeLifecycle.initializeNode(any(), any()) } answers { startupReachedNode.complete(Unit) }
        repository = testGatewayRepository(
            db = db,
            walletPreferences = walletPreferences,
            nodeLifecycle = nodeLifecycle,
            syncCoordinator = coordinator,
            keyManager = keyManager,
            lightClient = lightClient,
            syncEngine = syncEngine,
            json = json,
            syncProgressDao = repositoryDao,
            walletMigrationHelper = walletMigrationHelper,
        )
        runBlocking {
            if (awaitStartup) withTimeout(10_000) { startupReachedNode.await() }
            repository.initializeWallet().getOrThrow()
        }
        return startupReachedNode
    }

    private fun newCoordinator(store: SyncProgressStore, logger: Logger) = SyncCoordinator(
        RoomWalletRegistry(db.walletDao()),
        store,
        RoomSubAccountCandidateStore(db.subAccountCandidateDao()),
        RoomTransactionStore(
            db.transactionDao(),
            CacheManager(db.transactionDao(), db.balanceCacheDao(), NoopLogger, verificationCacheGate = com.rjnr.pocketnode.data.gateway.readyVerificationGate()),
        ),
        bridge,
        walletPreferences,
        json,
        logger,
        queryContext = Dispatchers.IO,
    )

    private suspend fun seedWallet(id: String, script: Script, lastActiveAt: Long) {
        db.walletDao().insert(
            WalletEntity(
                walletId = id, name = id, type = KeyManager.WALLET_TYPE_MNEMONIC,
                derivationPath = "m/44'/309'/0'/0/0", parentWalletId = null, accountIndex = 0,
                mainnetAddress = AddressUtils.encode(script, NetworkType.MAINNET),
                testnetAddress = AddressUtils.encode(script, NetworkType.TESTNET),
                isActive = id == ACTIVE, createdAt = 0L, lastActiveAt = lastActiveAt,
            )
        )
    }

    private suspend fun seedProgress(id: String, block: Long) {
        db.syncProgressDao().upsert(
            SyncProgressEntity(
                walletId = id, network = network.name,
                lightStartBlockNumber = block, localSavedBlockNumber = block, updatedAt = 0L,
            )
        )
    }

    private fun statusesJson(vararg pairs: Pair<Script, Long>): String = json.encodeToString(
        pairs.map { (s, block) -> JniScriptStatus(script = s, scriptType = "lock", blockNumber = "0x${block.toString(16)}") }
    )

    private fun argsOf(payload: String): Set<String> =
        json.decodeFromString<List<JniScriptStatus>>(payload).map { it.script.args }.toSet()

    @Test
    fun `cell count readiness requires landed registration and a fresh complete exact-script poll`() = runBlocking {
        build()
        assertNotNull("wallet initialization publishes its epoch", repository.cellCountReadiness.value)
        assertEquals(CellCountStage.WAITING, repository.cellCountReadiness.value!!.stage)
        reportedScripts = statusesJson(activeScript to tip)
        repository.getAccountStatus().getOrThrow()
        assertEquals(CellCountStage.WAITING, repository.cellCountReadiness.value!!.stage)
        walletPreferences.setSyncStrategy(SyncStrategy.ACTIVE_ONLY)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        assertEquals(CellCountStage.REGISTERED, repository.cellCountReadiness.value!!.stage)
        reportedScripts = statusesJson(activeScript to tip - 1)
        repository.getAccountStatus().getOrThrow()
        assertEquals(CellCountStage.REGISTERED, repository.cellCountReadiness.value!!.stage)
        reportedScripts = statusesJson(activeScript to tip)
        repository.getAccountStatus().getOrThrow()
        assertEquals(CellCountStage.CAUGHT_UP, repository.cellCountReadiness.value!!.stage)

        // ALL registration uses a different callback and must own the next activation.
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        val other = db.walletDao().getById(OTHER)!!
        repository.onActiveWalletChanged(other)
        assertEquals(OTHER, repository.cellCountReadiness.value!!.walletId)
        assertEquals(CellCountStage.REGISTERED, repository.cellCountReadiness.value!!.stage)
        repository.getAccountStatus().getOrThrow() // Old wallet's complete script cannot complete OTHER.
        assertEquals(CellCountStage.REGISTERED, repository.cellCountReadiness.value!!.stage)
        reportedScripts = statusesJson(otherScript to tip)
        repository.getAccountStatus().getOrThrow()
        assertEquals(CellCountStage.CAUGHT_UP, repository.cellCountReadiness.value!!.stage)
    }

    @Test
    fun `cell count readiness adopts a set landed before walletInfo without another registration`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        db.walletDao().deactivateAll()
        db.walletDao().activate(OTHER)
        repository.needsMnemonicBackup() // Reassigns and registers before walletInfo adoption.
        withTimeout(10_000) { assertNotNullJob().join() }
        assertEquals(OTHER, coordinator.registeredActiveWalletId)
        assertEquals(activeScript, repository.walletInfo.value!!.script)
        repository.initializeWallet().getOrThrow()
        assertEquals(CellCountStage.WAITING, repository.cellCountReadiness.value!!.stage)
        reportedScripts = statusesJson(otherScript to tip)
        repository.getAccountStatus().getOrThrow()
        assertEquals(OTHER, repository.cellCountReadiness.value!!.walletId)
        assertEquals(CellCountStage.CAUGHT_UP, repository.cellCountReadiness.value!!.stage)
        assertEquals("readiness must not re-register", 2, bridge.landed.size)
    }

    @Test
    fun `cell count readiness ignores complete fallback reads while registration lock is busy`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ACTIVE_ONLY)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        reportedScripts = statusesJson(activeScript to tip)
        bridge.onSetScripts = {
            assertTrue(coordinator.isRegistrationLocked)
            repository.getAccountStatus().getOrThrow()
            assertEquals(CellCountStage.REGISTERED, repository.cellCountReadiness.value!!.stage)
        }
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        bridge.onSetScripts = {}
        repository.getAccountStatus().getOrThrow()
        assertEquals(CellCountStage.CAUGHT_UP, repository.cellCountReadiness.value!!.stage)
    }

    @Test
    fun `cell count readiness discards a poll suspended across wallet activation`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        val original = repository.cellCountReadiness.value!!
        reportedScripts = statusesJson(activeScript to tip)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        bridge.onScriptsRead = {
            entered.complete(Unit)
            runBlocking { release.await() }
        }
        val poll = launch(Dispatchers.IO) { repository.getAccountStatus().getOrThrow() }
        var switch: kotlinx.coroutines.Job? = null
        try {
            withTimeout(10_000) { entered.await() }
            val other = db.walletDao().getById(OTHER)!!
            switch = launch(Dispatchers.IO) { repository.onActiveWalletChanged(other) }
            val pending = withTimeout(10_000) { repository.cellCountReadiness.first { it?.walletId == OTHER } }!!
            assertTrue(pending.epoch > original.epoch)
            assertEquals(CellCountStage.WAITING, pending.stage)
            bridge.onScriptsRead = {}
            release.complete(Unit)
            withTimeout(10_000) { poll.join(); switch.join() }
            assertEquals(OTHER, repository.cellCountReadiness.value!!.walletId)
            assertEquals(CellCountStage.REGISTERED, repository.cellCountReadiness.value!!.stage)
            reportedScripts = statusesJson(otherScript to tip)
            repository.getAccountStatus().getOrThrow()
            assertEquals(CellCountStage.CAUGHT_UP, repository.cellCountReadiness.value!!.stage)
        } finally {
            bridge.onScriptsRead = {}; release.complete(Unit)
            poll.cancel(); switch?.cancel()
        }
    }

    private suspend fun prepareCaughtUp(strategy: SyncStrategy): CellCountReadiness {
        walletPreferences.setSyncStrategy(strategy)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        reportedScripts = statusesJson(activeScript to tip)
        repository.getAccountStatus().getOrThrow()
        return repository.cellCountReadiness.value!!.also { assertEquals(CellCountStage.CAUGHT_UP, it.stage) }
    }

    private fun assertExplicitResyncEpochs(strategy: SyncStrategy) = runBlocking {
        build()
        val original = prepareCaughtUp(strategy)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        assertEquals("ordinary registration does not rearm", original, repository.cellCountReadiness.value)
        // The policy includes earlier, equal and later starts, not inferred native undo.
        for ((cursor, start) in listOf(tip to CUSTOM_HEIGHT, tip to tip, (tip - 100) to (tip - 50))) {
            reportedScripts = statusesJson(activeScript to cursor)
            val previous = repository.cellCountReadiness.value!!
            repository.resyncAccount(SyncMode.CUSTOM, start).getOrThrow()
            val pending = repository.cellCountReadiness.value!!
            assertEquals(previous.epoch + 1, pending.epoch)
            assertEquals(CellCountStage.REGISTERED, pending.stage)
            assertEquals(previous.walletId, pending.walletId)
            reportedScripts = statusesJson(activeScript to tip - 1)
            repository.getAccountStatus().getOrThrow()
            assertEquals(pending, repository.cellCountReadiness.value)
            reportedScripts = statusesJson(activeScript to tip)
            repository.getAccountStatus().getOrThrow()
            assertEquals(CellCountStage.CAUGHT_UP, repository.cellCountReadiness.value!!.stage)
            assertEquals(pending.epoch, repository.cellCountReadiness.value!!.epoch)
        }
    }

    @Test fun `explicit resync readiness rearms once for each ACTIVE_ONLY landed intent`() = assertExplicitResyncEpochs(SyncStrategy.ACTIVE_ONLY)
    @Test fun `explicit resync readiness rearms once for each ALL_WALLETS landed intent`() = assertExplicitResyncEpochs(SyncStrategy.ALL_WALLETS)
    @Test fun `explicit resync readiness rearms once for each BALANCED landed intent`() = assertExplicitResyncEpochs(SyncStrategy.BALANCED)

    private fun assertFailedResyncEpoch(strategy: SyncStrategy, afterLanding: Boolean, cancellation: Boolean) = runBlocking {
        var fail = false
        val real = db.syncProgressDao()
        val fault = object : SyncProgressDao by real {
            override suspend fun updateLightStart(walletId: String, network: String, lightStart: Long, ts: Long): Int {
                if (fail && afterLanding) {
                    if (cancellation) throw CancellationException("cancelled after landing")
                    throw IllegalStateException("bookkeeping failed after landing")
                }
                return real.updateLightStart(walletId, network, lightStart, ts)
            }
            override suspend fun lowerLocalSaved(walletId: String, network: String, block: Long, ts: Long): Int {
                val updated = real.lowerLocalSaved(walletId, network, block, ts)
                if (fail && !afterLanding && block == 0L && cancellation) throw CancellationException("cancelled before landing")
                return updated
            }
        }
        build(coordinatorDao = fault, repositoryDao = fault)
        val original = prepareCaughtUp(strategy)
        val landedBefore = bridge.landed.size
        fail = true
        if (!afterLanding && !cancellation) bridge.results.addLast(false)
        assertTrue(repository.resyncAccount(SyncMode.CUSTOM, CUSTOM_HEIGHT).isFailure)
        val current = repository.cellCountReadiness.value!!
        if (afterLanding) {
            assertEquals(original.epoch + 1, current.epoch)
            assertEquals(CellCountStage.REGISTERED, current.stage)
            assertEquals(landedBefore + 1, bridge.landed.size)
            assertEquals(0L, repository.getWalletSyncBlock(ACTIVE))
        } else {
            assertEquals(original, current)
            assertEquals(landedBefore, bridge.landed.size)
            // K3: the zero stands; it was put back up to the poll's `tip` before.
            assertEquals(0L, repository.getWalletSyncBlock(ACTIVE))
        }
    }

    @Test fun `explicit resync readiness preserves ACTIVE_ONLY state when native refuses`() = assertFailedResyncEpoch(SyncStrategy.ACTIVE_ONLY, false, false)
    @Test fun `explicit resync readiness preserves ALL state when native refuses`() = assertFailedResyncEpoch(SyncStrategy.ALL_WALLETS, false, false)
    @Test fun `explicit resync readiness preserves ACTIVE_ONLY state when cancelled before landing`() = assertFailedResyncEpoch(SyncStrategy.ACTIVE_ONLY, false, true)
    @Test fun `explicit resync readiness preserves ALL state when cancelled before landing`() = assertFailedResyncEpoch(SyncStrategy.ALL_WALLETS, false, true)
    @Test fun `explicit resync readiness keeps ACTIVE_ONLY new epoch after bookkeeping failure`() = assertFailedResyncEpoch(SyncStrategy.ACTIVE_ONLY, true, false)
    @Test fun `explicit resync readiness keeps ALL new epoch after bookkeeping failure`() = assertFailedResyncEpoch(SyncStrategy.ALL_WALLETS, true, false)
    @Test fun `explicit resync readiness keeps ACTIVE_ONLY new epoch after post-land cancellation`() = assertFailedResyncEpoch(SyncStrategy.ACTIVE_ONLY, true, true)
    @Test fun `explicit resync readiness keeps ALL new epoch after post-land cancellation`() = assertFailedResyncEpoch(SyncStrategy.ALL_WALLETS, true, true)

    private fun assertQueuedResyncsEachRenew(strategy: SyncStrategy) = runBlocking {
        build()
        val original = prepareCaughtUp(strategy)
        val firstInSet = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondAtLock = CompletableDeferred<Unit>()
        var tipReads = 0
        coEvery { lightClient.getTipHeader() } answers {
            if (++tipReads == 2) secondAtLock.complete(Unit)
            tipJson(tip)
        }
        var registrations = 0
        coordinatorLogger.onDebug = { msg -> if (msg.startsWith("Registering") && ++registrations == 2) secondAtLock.complete(Unit) }
        bridge.onSetScripts = {
            bridge.onSetScripts = {}
            firstInSet.complete(Unit)
            releaseFirst.await()
        }
        val first = launch(Dispatchers.IO) { repository.resyncAccount(SyncMode.CUSTOM, CUSTOM_HEIGHT).getOrThrow() }
        var second: kotlinx.coroutines.Job? = null
        try {
            withTimeout(10_000) { firstInSet.await() }
            second = launch(Dispatchers.IO) { repository.resyncAccount(SyncMode.CUSTOM, CUSTOM_HEIGHT + 1).getOrThrow() }
            withTimeout(10_000) { secondAtLock.await() }
            assertEquals(original, repository.cellCountReadiness.value)
            releaseFirst.complete(Unit)
            withTimeout(10_000) { first.join(); second.join() }
            assertEquals(original.epoch + 2, repository.cellCountReadiness.value!!.epoch)
            assertEquals(CellCountStage.REGISTERED, repository.cellCountReadiness.value!!.stage)
        } finally { releaseFirst.complete(Unit); first.cancel(); second?.cancel(); coordinatorLogger.onDebug = {} }
    }

    @Test fun `explicit resync readiness binds each queued ALL intent at its serialized set boundary`() = assertQueuedResyncsEachRenew(SyncStrategy.ALL_WALLETS)
    @Test fun `explicit resync readiness binds each queued ACTIVE_ONLY intent at its serialized set boundary`() = assertQueuedResyncsEachRenew(SyncStrategy.ACTIVE_ONLY)

    private fun assertQueuedResyncCannotRebind(strategy: SyncStrategy, returnToOriginal: Boolean) = runBlocking {
        build()
        val original = prepareCaughtUp(strategy)
        val locked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val resyncAtLock = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.IO) {
            coordinator.withRegistrationLock { locked.complete(Unit); release.await() }
        }
        withTimeout(10_000) { locked.await() }
        coordinatorLogger.onDebug = { msg -> if (msg.startsWith("Registering")) resyncAtLock.complete(Unit) }
        coEvery { lightClient.getTipHeader() } answers { resyncAtLock.complete(Unit); tipJson(tip) }
        val resync = launch(Dispatchers.IO) { repository.resyncAccount(SyncMode.CUSTOM, CUSTOM_HEIGHT) }
        val switches = mutableListOf<kotlinx.coroutines.Job>()
        try {
            withTimeout(10_000) { resyncAtLock.await() }
            val other = db.walletDao().getById(OTHER)!!
            switches += launch(Dispatchers.IO) { runCatching { repository.onActiveWalletChanged(other) } }
            var replacement = withTimeout(10_000) { repository.cellCountReadiness.first { it?.walletId == OTHER } }!!
            if (returnToOriginal) {
                val active = db.walletDao().getById(ACTIVE)!!
                switches += launch(Dispatchers.IO) { repository.onActiveWalletChanged(active) }
                replacement = withTimeout(10_000) {
                    repository.cellCountReadiness.first { it?.walletId == ACTIVE && it.epoch > original.epoch }
                }!!
            }
            release.complete(Unit)
            withTimeout(10_000) { holder.join(); resync.join(); switches.forEach { it.join() } }
            assertEquals("old intent cannot renew the replacement activation", replacement.epoch, repository.cellCountReadiness.value!!.epoch)
            assertEquals(replacement.walletId, repository.cellCountReadiness.value!!.walletId)
        } finally {
            release.complete(Unit); holder.cancel(); resync.cancel(); switches.forEach { it.cancel() }
            coordinatorLogger.onDebug = {}
        }
    }

    @Test fun `explicit resync readiness rejects queued ACTIVE_ONLY intent after A to B`() = assertQueuedResyncCannotRebind(SyncStrategy.ACTIVE_ONLY, false)
    @Test fun `explicit resync readiness rejects queued ALL intent after A to B`() = assertQueuedResyncCannotRebind(SyncStrategy.ALL_WALLETS, false)
    @Test fun `explicit resync readiness rejects queued ACTIVE_ONLY intent after A to B to A`() = assertQueuedResyncCannotRebind(SyncStrategy.ACTIVE_ONLY, true)
    @Test fun `explicit resync readiness rejects queued ALL intent after A to B to A`() = assertQueuedResyncCannotRebind(SyncStrategy.ALL_WALLETS, true)

    // ------------------------------------------------------------------
    // S-A: the sync poll vs a resync
    // ------------------------------------------------------------------

    /**
     * The poll read the light client's scripts before the resync's set
     * landed (old block) and wrote that block over the progress the resync
     * had just reset, quietly undoing it on the next registration. The
     * poll tick here runs while the resync holds the lock (inside its set):
     * it must neither block nor write.
     */
    @Test
    fun `a poll tick racing a resync does not write the old block over the reset progress`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        // A first registration, so the poll knows which wallet each script is.
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        // The light client still reports the pre-resync block for both wallets.
        reportedScripts = statusesJson(activeScript to ACTIVE_PROGRESS + 10, otherScript to OTHER_PROGRESS + 10)
        var poll: Result<AccountStatusResponse>? = null
        bridge.onSetScripts = {
            bridge.onSetScripts = {}
            poll = repository.getAccountStatus()
        }

        repository.resyncAccount(SyncMode.CUSTOM, CUSTOM_HEIGHT).getOrThrow()

        assertTrue("the poll must not block or fail: ${poll?.exceptionOrNull()}", poll!!.isSuccess)
        assertEquals("the resync's reset stands", 0L, repository.getWalletSyncBlock(ACTIVE))
        assertEquals("nothing saved for the other wallet either", OTHER_PROGRESS, repository.getWalletSyncBlock(OTHER))

        // With the lock free again the next tick still writes no saved point
        // (K3: before, it raised them to CUSTOM_HEIGHT + 5 and OTHER_PROGRESS + 10).
        reportedScripts = statusesJson(activeScript to CUSTOM_HEIGHT + 5, otherScript to OTHER_PROGRESS + 10)
        repository.getAccountStatus().getOrThrow()
        assertEquals(0L, repository.getWalletSyncBlock(ACTIVE))
        assertEquals(OTHER_PROGRESS, repository.getWalletSyncBlock(OTHER))
    }

    /**
     * Sync diet step 3a: `lightStartBlockNumber` is the wallet's start intent.
     * Before 3a every registration rewrote it to the block it resumed from
     * (#561 review F1), so it climbed on each launch. Now a re-registration
     * from the saved point leaves it where the explicit resync put it.
     */
    @Test
    fun `a re-registration keeps lightStartBlockNumber at the resync start`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        repository.resyncAccount(SyncMode.CUSTOM, 5_000_000L).getOrThrow()
        reportedScripts = statusesJson(activeScript to 10_000_000L, otherScript to OTHER_PROGRESS)
        repository.getAccountStatus().getOrThrow() // K3: the poll writes no saved point

        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()

        assertEquals(5_000_000L, db.syncProgressDao().get(ACTIVE, network.name)!!.lightStartBlockNumber)
        assertEquals("the saved point is never advanced", 0L, repository.getWalletSyncBlock(ACTIVE))
        assertEquals(5_000_000L, walletPreferences.getCustomBlockHeight(walletId = ACTIVE))
        // With no record, the second set resumes from the cursor the poll saw.
        val requested = json.decodeFromString<List<JniScriptStatus>>(bridge.setScriptsCalls.last().first)
            .first { it.script.args == activeScript.args }.blockNumber
        assertEquals("0x${10_000_000L.toString(16)}", requested)
    }

    /**
     * K3 upgrade: a 1.8.10 row whose saved point is 23_000_000 is never raised
     * by polls, and the wallet resumes from its sync record (K2), not from it.
     */
    @Test
    fun `a 1_8_10 row keeps its saved point across polls and resumes from the record`() = runBlocking {
        db.syncProgressDao().upsert(
            SyncProgressEntity(
                walletId = ACTIVE, network = network.name,
                lightStartBlockNumber = 22_000_000L, localSavedBlockNumber = 23_000_000L, updatedAt = 0L,
            )
        )
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        for (i in 1..3) {
            reportedScripts = statusesJson(activeScript to 23_000_000L + 200L * i, otherScript to OTHER_PROGRESS)
            repository.getAccountStatus().getOrThrow()
        }
        assertEquals("never raised by the poll", 23_000_000L, repository.getWalletSyncBlock(ACTIVE))

        val entry = """{"script":{"code_hash":"${activeScript.codeHash}","hash_type":"type","args":"${activeScript.args}"},""" +
            """"script_type":"lock","floor":"0x64","synced_to":"0x${23_000_500L.toString(16)}","tip":"0x${tip.toString(16)}",""" +
            """"ready_for_send":true,"legacy_cursor":"0x${23_000_600L.toString(16)}","legacy_floor":"0x64"}"""
        bridge.rpc = { method ->
            if ("get_sync_state" in method) {
                """{"jsonrpc":"2.0","id":1,"result":{"scripts":[$entry],"divergences":{}}}"""
            } else {
                null
            }
        }
        reportedScripts = statusesJson(activeScript to 23_000_600L, otherScript to OTHER_PROGRESS)
        val resume = coordinator.syncPositions.resumeStart(ACTIVE, network, activeScript, modeStart = 1L)
        assertEquals(23_000_500L, resume.block)
        assertEquals(com.rjnr.pocketnode.data.sync.state.SyncPositions.REASON_RECORD, resume.reason)
    }

    @Test
    fun `an ACTIVE_ONLY resync to a later start still raises lightStartBlockNumber`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ACTIVE_ONLY)
        repository.resyncAccount(SyncMode.CUSTOM, 5_000_000L).getOrThrow()
        reportedScripts = statusesJson(activeScript to 6_000_000L)
        repository.getAccountStatus().getOrThrow()
        // The light client reads back the new start (no clamp to the old scan).
        reportedScripts = statusesJson(activeScript to 15_000_000L)

        repository.resyncAccount(SyncMode.CUSTOM, 15_000_000L).getOrThrow()

        assertEquals(15_000_000L, db.syncProgressDao().get(ACTIVE, network.name)!!.lightStartBlockNumber)
    }

    @Test
    fun `an ALL_WALLETS resync to a later start still raises lightStartBlockNumber`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.resyncAccount(SyncMode.CUSTOM, 5_000_000L).getOrThrow()

        repository.resyncAccount(SyncMode.CUSTOM, 15_000_000L).getOrThrow()

        assertEquals(15_000_000L, db.syncProgressDao().get(ACTIVE, network.name)!!.lightStartBlockNumber)
        assertEquals(OTHER_PROGRESS, db.syncProgressDao().get(OTHER, network.name)!!.lightStartBlockNumber)
    }

    private fun recordFor(engine: SyncEngine, script: Script, floor: Long) =
        engine.syncStateCache.recordSuccess(
            SyncState(
                scripts = listOf(
                    ScriptSyncState(script.codeHash, script.hashType, script.args, "lock", floor, floor, tip, true, floor, floor),
                ),
                divergences = emptyMap(),
            ),
            readAtMs = 0L,
        )

    @Test
    fun `a wallet switch seeds the progress baseline from a lower sync record`() = runBlocking {
        val engine = spyk(SyncEngine(bridge, walletPreferences, json, NoopLogger, queryContext = Dispatchers.IO))
        build(syncEngine = engine)
        recordFor(engine, otherScript, floor = 4_999_999L)

        repository.onActiveWalletChanged(db.walletDao().getById(OTHER)!!)

        verify { engine.seedStartHeight(5_000_000L) }
        verify(exactly = 0) { engine.seedStartHeight(OTHER_PROGRESS) }
    }

    @Test
    fun `a wallet switch seeds the record when known and the saved start otherwise`() = runBlocking {
        val engine = spyk(SyncEngine(bridge, walletPreferences, json, NoopLogger, queryContext = Dispatchers.IO))
        build(syncEngine = engine)

        repository.onActiveWalletChanged(db.walletDao().getById(OTHER)!!)
        verify(exactly = 1) { engine.seedStartHeight(OTHER_PROGRESS) }

        recordFor(engine, otherScript, floor = OTHER_PROGRESS + 100)
        repository.onActiveWalletChanged(db.walletDao().getById(ACTIVE)!!)
        repository.onActiveWalletChanged(db.walletDao().getById(OTHER)!!)
        // The known record wins even above the saved start (coveredFrom = floor + 1).
        verify(exactly = 1) { engine.seedStartHeight(OTHER_PROGRESS + 101) }
    }

    // ------------------------------------------------------------------
    // Rollback: under the lock, and never after a landed set
    // ------------------------------------------------------------------

    /**
     * K3: the only saved-point write of a resync is the zero, under the lock.
     * A refused set puts the prefs back but never raises the saved point.
     */
    private fun assertRollbackRunsUnderLock(strategy: SyncStrategy) = runBlocking {
        val writes = Collections.synchronizedList(mutableListOf<Pair<Long, Boolean>>())
        val real = db.syncProgressDao()
        val observing = object : SyncProgressDao by real {
            override suspend fun lowerLocalSaved(walletId: String, network: String, block: Long, ts: Long): Int {
                if (walletId == ACTIVE) writes += block to coordinator.isRegistrationLocked
                return real.lowerLocalSaved(walletId, network, block, ts)
            }
        }
        build(repositoryDao = observing)
        walletPreferences.setSyncStrategy(strategy)
        bridge.results.addLast(false)

        assertTrue(repository.resyncAccount(SyncMode.CUSTOM, CUSTOM_HEIGHT).isFailure)

        assertEquals("zeroed once, under the registration lock, never put back", listOf(0L to true), writes.toList())
        assertEquals(0L, repository.getWalletSyncBlock(ACTIVE))
        assertEquals(SyncMode.RECENT, walletPreferences.getSyncModeOrNull(walletId = ACTIVE))
    }

    @Test
    fun `a refused ALL_WALLETS resync rolls back under the registration lock`() =
        assertRollbackRunsUnderLock(SyncStrategy.ALL_WALLETS)

    @Test
    fun `a refused ACTIVE_ONLY resync rolls back under the registration lock`() =
        assertRollbackRunsUnderLock(SyncStrategy.ACTIVE_ONLY)

    /** The light client took the set; the bookkeeping write right after it fails. */
    private fun failingAfterLandingDao(
        failure: () -> Throwable = { IllegalStateException("disk full") },
    ): SyncProgressDao {
        val real = db.syncProgressDao()
        return object : SyncProgressDao by real {
            override suspend fun updateLightStart(walletId: String, network: String, lightStart: Long, ts: Long): Int =
                throw failure()
        }
    }

    @Test
    fun `an ALL_WALLETS resync whose set landed is not rolled back when a later write fails`() = runBlocking {
        build(coordinatorDao = failingAfterLandingDao())
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)

        val result = repository.resyncAccount(SyncMode.CUSTOM, CUSTOM_HEIGHT)

        assertEquals("disk full", result.exceptionOrNull()?.message)
        assertEquals("the set landed", 1, bridge.landed.size)
        // The light client runs the new start, so the prefs and progress keep it.
        assertEquals(SyncMode.CUSTOM, walletPreferences.getSyncModeOrNull(walletId = ACTIVE))
        assertEquals(CUSTOM_HEIGHT, walletPreferences.getCustomBlockHeight(walletId = ACTIVE))
        assertEquals(0L, repository.getWalletSyncBlock(ACTIVE))
        assertTrue("a landed set counts as registered", repository.isRegistered.value)
    }

    private fun assertActiveOnlyLandedResyncKeepsNewMode(failure: () -> Throwable) = runBlocking {
        build(coordinatorDao = failingAfterLandingDao(failure))
        walletPreferences.setSyncStrategy(SyncStrategy.ACTIVE_ONLY)

        val result = repository.resyncAccount(SyncMode.CUSTOM, CUSTOM_HEIGHT)

        assertTrue(result.isFailure)
        assertEquals("the set landed", 1, bridge.landed.size)
        assertEquals("the reset progress stays reset", 0L, repository.getWalletSyncBlock(ACTIVE))
        // The light client runs the CUSTOM start: the prefs must say so (#539 S1).
        assertEquals(SyncMode.CUSTOM, walletPreferences.getSyncModeOrNull(walletId = ACTIVE))
        assertEquals(CUSTOM_HEIGHT, walletPreferences.getCustomBlockHeight(walletId = ACTIVE))
        assertTrue("a landed set counts as registered", repository.isRegistered.value)
    }

    @Test
    fun `an ACTIVE_ONLY resync whose set landed is not rolled back when a later write fails`() =
        assertActiveOnlyLandedResyncKeepsNewMode { IllegalStateException("disk full") }

    @Test
    fun `an ACTIVE_ONLY resync whose set landed keeps the new mode when cancelled during bookkeeping`() =
        assertActiveOnlyLandedResyncKeepsNewMode { CancellationException("user left Settings") }

    // ------------------------------------------------------------------
    // S2: a write cancelled midway is still undone
    // ------------------------------------------------------------------

    /** Zeroing the progress commits, then the caller is cancelled. */
    private fun cancelledZeroingDao(): SyncProgressDao {
        val real = db.syncProgressDao()
        return object : SyncProgressDao by real {
            override suspend fun lowerLocalSaved(walletId: String, network: String, block: Long, ts: Long): Int {
                val rows = real.lowerLocalSaved(walletId, network, block, ts)
                if (walletId == ACTIVE && block == 0L) throw CancellationException("user left Settings")
                return rows
            }
        }
    }

    private fun assertCancelledZeroingIsUndone(strategy: SyncStrategy) = runBlocking {
        build(repositoryDao = cancelledZeroingDao())
        walletPreferences.setSyncStrategy(strategy)

        assertTrue(repository.resyncAccount(SyncMode.CUSTOM, CUSTOM_HEIGHT).isFailure)

        assertTrue("nothing reached the light client", bridge.setScriptsCalls.isEmpty())
        // K3: the zero stands (it was put back to ACTIVE_PROGRESS before); the prefs are undone.
        assertEquals("the zero stands", 0L, repository.getWalletSyncBlock(ACTIVE))
        assertEquals(SyncMode.RECENT, walletPreferences.getSyncModeOrNull(walletId = ACTIVE))
    }

    @Test
    fun `an ALL_WALLETS resync cancelled after zeroing the progress undoes the prefs`() =
        assertCancelledZeroingIsUndone(SyncStrategy.ALL_WALLETS)

    @Test
    fun `an ACTIVE_ONLY resync cancelled after zeroing the progress undoes the prefs`() =
        assertCancelledZeroingIsUndone(SyncStrategy.ACTIVE_ONLY)

    // ------------------------------------------------------------------
    // Inputs computed under the lock
    // ------------------------------------------------------------------

    /**
     * R2 queues behind R1 (which holds the lock inside its set). A wallet
     * added while R2 waits must be in R2's set: R2 computes it only once it
     * holds the lock.
     */
    @Test
    fun `a registration queued behind another recomputes its set when it gets the lock`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        val r1InSet = CompletableDeferred<Unit>()
        val releaseR1 = CompletableDeferred<Unit>()
        val r2AtLock = CompletableDeferred<Unit>()
        var registeringLogs = 0
        coordinatorLogger.onDebug = { msg ->
            // "Registering ..." is each registration's last step before the lock.
            if (msg.startsWith("Registering") && ++registeringLogs == 2) r2AtLock.complete(Unit)
        }
        bridge.onSetScripts = {
            bridge.onSetScripts = {}
            r1InSet.complete(Unit)
            releaseR1.await()
        }

        val r1 = launch(Dispatchers.IO) { repository.registerAccountWithStrategy(savePreference = false).getOrThrow() }
        withTimeout(10_000) { r1InSet.await() }
        val r2 = launch(Dispatchers.IO) { repository.registerAccountWithStrategy(savePreference = false).getOrThrow() }
        withTimeout(10_000) { r2AtLock.await() }
        // Added while R2 waits for the lock.
        seedWallet(THIRD, thirdScript, lastActiveAt = 3L)
        releaseR1.complete(Unit)
        r1.join()
        r2.join()

        assertEquals(2, bridge.landed.size)
        assertTrue("R1 ran before the wallet existed", thirdScript.args !in argsOf(bridge.landed[0]))
        assertTrue("R2 must see the wallet added while it queued", thirdScript.args in argsOf(bridge.landed[1]))
    }

    /** The bulk sync_progress read is dead work when the caller supplies the progress. */
    @Test
    fun `applyBalancedFilter skips the bulk progress read when progressOf is supplied`() = runBlocking {
        val store = mockk<SyncProgressStore>(relaxed = true)
        val c = newCoordinator(store, NoopLogger)
        val wallets = RoomWalletRegistry(db.walletDao()).allWallets()

        val kept = c.applyBalancedFilter(wallets, ACTIVE, network, progressOf = { id ->
            if (id == ACTIVE) ACTIVE_PROGRESS else 1_000L
        })

        coVerify(exactly = 0) { store.getAllForNetwork(any()) }
        assertEquals("OTHER lags far beyond the threshold", listOf(ACTIVE), kept.map { it.walletId })

        c.applyBalancedFilter(wallets, ACTIVE, network)
        coVerify(exactly = 1) { store.getAllForNetwork(network.name) }
    }

    // ------------------------------------------------------------------
    // The active wallet always ends up registered
    // ------------------------------------------------------------------

    /**
     * Switch to B; while B's registration waits for the tip, switch to C,
     * whose own set the light client refuses. B's registration is
     * superseded. The wallet on screen (C) must still end up registered.
     */
    @Test
    fun `a superseded switch whose registration fails still leaves the active wallet registered`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        seedWallet(THIRD, thirdScript, lastActiveAt = 3L)
        val b = db.walletDao().getById(OTHER)!!
        val c = db.walletDao().getById(THIRD)!!
        bridge.onTipRead = {
            bridge.onTipRead = {}
            synchronized(bridge.results) { bridge.results.addLast(false) }
            runCatching { repository.onActiveWalletChanged(c) }
        }

        runCatching { repository.onActiveWalletChanged(b) }

        assertEquals(THIRD, coordinator.registeredActiveWalletId)
        assertTrue("C's set landed", thirdScript.args in argsOf(bridge.landed.last()))
        assertTrue(repository.isRegistered.value)
    }

    /** A switch whose own set is refused is retried once for the active wallet. */
    @Test
    fun `a switch whose registration is refused is retried for the active wallet`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        val b = db.walletDao().getById(OTHER)!!
        bridge.results.addLast(false)

        // Codex P2 on 7faee4c8: the retry landed, so the switch succeeded and
        // must not surface the first attempt's error to the caller.
        val result = runCatching { repository.onActiveWalletChanged(b) }

        assertTrue("switch reported as failed: ${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("refused, then the retry", 2, bridge.setScriptsCalls.size)
        assertEquals(1, bridge.landed.size)
        assertEquals(OTHER, coordinator.registeredActiveWalletId)
    }

    @Test
    fun `a switch whose registration and retry are both refused reports the failure`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        val b = db.walletDao().getById(OTHER)!!
        bridge.results.addLast(false)
        bridge.results.addLast(false)

        val result = runCatching { repository.onActiveWalletChanged(b) }

        assertEquals("Failed to set scripts for all wallets", result.exceptionOrNull()?.message)
        assertEquals(2, bridge.setScriptsCalls.size)
        assertTrue(bridge.landed.isEmpty())
    }

    /** ACTIVE_ONLY: same guarantee through the single-wallet path. */
    @Test
    fun `an ACTIVE_ONLY switch whose registration is refused is retried for the active wallet`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ACTIVE_ONLY)
        val b = db.walletDao().getById(OTHER)!!
        bridge.results.addLast(false)

        repository.onActiveWalletChanged(b)

        assertEquals(2, bridge.setScriptsCalls.size)
        assertEquals(setOf(otherScript.args), argsOf(bridge.landed.single()))
        assertEquals(OTHER, coordinator.registeredActiveWalletId)
    }

    /**
     * S3: the user leaves the screen while the switch's registration waits
     * for the tip. The cancelled caller cannot register, so the repository
     * must, or the wallet on screen stays unregistered.
     */
    @Test
    fun `a switch cancelled mid-registration still registers the active wallet`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        val b = db.walletDao().getById(OTHER)!!
        val atTip = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        bridge.onTipRead = {
            bridge.onTipRead = {}
            atTip.complete(Unit)
            // The bridge call blocks, so it cannot see the cancellation
            // itself: wait for it, then surface it as a cancellable read would.
            cancelled.await()
            throw CancellationException("user left the screen")
        }

        val switch = launch(Dispatchers.IO) { repository.onActiveWalletChanged(b) }
        withTimeout(10_000) { atTip.await() }
        switch.cancel()
        cancelled.complete(Unit)
        switch.join()
        val ensure = repository.ensureRegistration
        assertNotNull("the cancelled switch must hand the registration to the repository", ensure)
        ensure!!.join()

        assertEquals(OTHER, coordinator.registeredActiveWalletId)
        assertEquals(setOf(activeScript.args, otherScript.args), argsOf(bridge.landed.single()))
    }

    /**
     * S4 + Codex P2 on 7faee4c8: under ACTIVE_ONLY the single-wallet path
     * registers _walletInfo's script under activeWalletId. A reassignment
     * outside a switch leaves _walletInfo on the previous wallet, so the
     * follow-up adopts the active wallet (switch path): B's own script is
     * registered under B, and _walletInfo describes B.
     */
    @Test
    fun `an ACTIVE_ONLY reassignment adopts the active wallet and registers its own script`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ACTIVE_ONLY)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        assertEquals(ACTIVE, coordinator.registeredActiveWalletId)
        db.walletDao().deactivateAll()
        db.walletDao().activate(OTHER)

        repository.needsMnemonicBackup()
        assertNotNullJob().join()

        assertEquals("one follow-up set", 2, bridge.landed.size)
        assertEquals("B's own script, never A's under B", setOf(otherScript.args), argsOf(bridge.landed.last()))
        assertEquals(OTHER, coordinator.registeredActiveWalletId)
        assertEquals(otherScript, repository.walletInfo.value?.script)
        assertTrue(repository.isRegistered.value)
    }

    @Test
    fun `resolveActiveWalletType reassigning the active wallet triggers exactly one registration`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        assertEquals(ACTIVE, coordinator.registeredActiveWalletId)
        // Another component flipped the active wallet in Room without a switch.
        db.walletDao().deactivateAll()
        db.walletDao().activate(OTHER)

        repository.needsMnemonicBackup()
        val job = assertNotNullJob()
        job.join()

        assertEquals(2, bridge.landed.size)
        assertEquals(OTHER, coordinator.registeredActiveWalletId)

        // Resolving again with nothing changed registers nothing more.
        repository.needsMnemonicBackup()
        assertSame(job, repository.ensureRegistration)
        assertEquals(2, bridge.landed.size)
    }

    @Test
    fun `startup reassigning the active wallet after a set landed triggers exactly one registration`() = runBlocking {
        val migrationGate = CompletableDeferred<Unit>()
        val migration = mockk<WalletMigrationHelper>(relaxed = true)
        coEvery { migration.migrateIfNeeded() } coAnswers { migrationGate.await() }
        val startupReachedNode = build(walletMigrationHelper = migration, awaitStartup = false)
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        // A set lands for ACTIVE while startup is still migrating.
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        assertEquals(ACTIVE, coordinator.registeredActiveWalletId)
        // The migration ends up naming another active wallet.
        walletPreferences.setActiveWalletId(OTHER)

        migrationGate.complete(Unit)
        withTimeout(10_000) { startupReachedNode.await() }
        assertNotNullJob().join()

        assertEquals(2, bridge.landed.size)
        assertEquals(OTHER, coordinator.registeredActiveWalletId)
        assertTrue(otherScript.args in argsOf(bridge.landed.last()))
    }

    @Test
    fun `startup assigning the same active wallet triggers no registration`() = runBlocking {
        build()
        assertEquals(null, repository.ensureRegistration)
        assertTrue(bridge.setScriptsCalls.isEmpty())
    }

    // ------------------------------------------------------------------
    // #563: a wallet deletion re-registers once, without the deleted wallet
    // ------------------------------------------------------------------

    /** What WalletRepository leaves behind: [deleted] gone, [nowActive] active in Room and prefs. */
    private suspend fun deleteInRoom(deleted: String, nowActive: String) {
        db.walletDao().deactivateAll()
        db.walletDao().activate(nowActive)
        walletPreferences.setActiveWalletId(nowActive)
        db.walletDao().delete(deleted)
    }

    @Test
    fun `deleting the loaded wallet switches to the active one and lands one set without it`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        deleteInRoom(deleted = ACTIVE, nowActive = OTHER)

        repository.onWalletDeleted(ACTIVE)

        assertEquals("one set for the delete", 2, bridge.landed.size)
        assertEquals(setOf(otherScript.args), argsOf(bridge.landed.last()))
        assertEquals(OTHER, coordinator.registeredActiveWalletId)
        assertEquals(otherScript, repository.walletInfo.value?.script)
        assertEquals(null, repository.ensureRegistration)
    }

    @Test
    fun `deleting the loaded wallet under ACTIVE_ONLY registers the new active wallet's own script`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ACTIVE_ONLY)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        deleteInRoom(deleted = ACTIVE, nowActive = OTHER)

        repository.onWalletDeleted(ACTIVE)

        assertEquals(2, bridge.landed.size)
        assertEquals(setOf(otherScript.args), argsOf(bridge.landed.last()))
        assertEquals(OTHER, coordinator.registeredActiveWalletId)
        assertEquals(otherScript, repository.walletInfo.value?.script)
    }

    @Test
    fun `deleting another wallet keeps the loaded one and lands one set without the deleted script`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        assertEquals(setOf(activeScript.args, otherScript.args), argsOf(bridge.landed.single()))
        db.walletDao().delete(OTHER)

        repository.onWalletDeleted(OTHER)

        assertEquals(2, bridge.landed.size)
        assertEquals(setOf(activeScript.args), argsOf(bridge.landed.last()))
        assertEquals(ACTIVE, coordinator.registeredActiveWalletId)
        assertEquals(activeScript, repository.walletInfo.value?.script)
    }

    @Test
    fun `deleting another wallet under ACTIVE_ONLY registers nothing`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ACTIVE_ONLY)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        db.walletDao().delete(OTHER)

        repository.onWalletDeleted(OTHER)

        assertEquals(1, bridge.landed.size)
        assertEquals(activeScript, repository.walletInfo.value?.script)
    }

    /**
     * #563 review F1: a poll tick between the Room delete and the new set
     * landing still sees the old set, so it wrote the deleted wallet's
     * progress back (an upsert recreating the row WalletRepository removed).
     */
    @Test
    fun `a poll tick between the delete and the new set does not recreate the deleted wallet's progress`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        deleteInRoom(deleted = OTHER, nowActive = ACTIVE)
        db.syncProgressDao().deleteForWallet(OTHER)
        reportedScripts = statusesJson(activeScript to ACTIVE_PROGRESS + 10, otherScript to OTHER_PROGRESS + 10)
        repository.getAccountStatus().getOrThrow()

        repository.onWalletDeleted(OTHER)

        assertEquals(null, db.syncProgressDao().get(OTHER, network.name))
        assertEquals("K3: never advanced by the poll", ACTIVE_PROGRESS, repository.getWalletSyncBlock(ACTIVE))
    }

    /** F1, the poll guard: the new set was refused, the old one is still registered, ticks keep coming. */
    @Test
    fun `while the old set is still registered the poll never recreates a deleted wallet's progress`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        deleteInRoom(deleted = OTHER, nowActive = ACTIVE)
        db.syncProgressDao().deleteForWallet(OTHER)
        synchronized(bridge.results) { bridge.results.addLast(false); bridge.results.addLast(false) }
        runCatching { repository.onWalletDeleted(OTHER) }
        reportedScripts = statusesJson(activeScript to ACTIVE_PROGRESS + 10, otherScript to OTHER_PROGRESS + 10)

        repository.getAccountStatus().getOrThrow()

        assertEquals(null, db.syncProgressDao().get(OTHER, network.name))
        assertEquals("K3: never advanced by the poll", ACTIVE_PROGRESS, repository.getWalletSyncBlock(ACTIVE))
    }

    /** F1, the clean-up under the lock: whatever progress the deleted wallet still has is gone afterwards. */
    @Test
    fun `onWalletDeleted removes the deleted wallet's progress`() = runBlocking {
        build()
        walletPreferences.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
        deleteInRoom(deleted = OTHER, nowActive = ACTIVE)

        repository.onWalletDeleted(OTHER)

        assertEquals(null, db.syncProgressDao().get(OTHER, network.name))
        assertEquals(ACTIVE_PROGRESS, repository.getWalletSyncBlock(ACTIVE))
    }

    private suspend fun seedChainCandidate(byte: String, state: String, registeredFrom: Long = 0L) {
        db.subAccountCandidateDao().insertAll(listOf(
            com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity(
                parentWalletId = ACTIVE, derivationPath = "m/44'/309'/0'/1/$byte", accountIndex = 0,
                scriptArgs = script(byte).args, state = state, createdAt = 1L, registeredFromBlock = registeredFrom,
            )
        ))
    }

    @Test
    fun `FOUND candidate cursor survives both ALL registration callers while discovery keeps history`() = runBlocking {
        build()
        seedChainCandidate("dd", "FOUND", registeredFrom = 1_234L)
        seedChainCandidate("ee", "FOUND")
        seedChainCandidate("ff", "PENDING")
        reportedScripts = statusesJson(script("dd") to 19_950_000L, script("ff") to 19_960_000L)
        var cursorReads = 0
        bridge.onScriptsRead = {
            assertTrue("candidate cursor snapshot must be inside the registration lock", coordinator.isRegistrationLocked)
            cursorReads++
        }
        for (strategy in listOf(SyncStrategy.ACTIVE_ONLY, SyncStrategy.ALL_WALLETS)) {
            walletPreferences.setSyncStrategy(strategy)
            bridge.setScriptsCalls.clear()
            repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
            val (payload, command) = bridge.setScriptsCalls.single()
            assertEquals(SyncCoordinator.CMD_SET_SCRIPTS_ALL, command)
            val statuses = json.decodeFromString<List<JniScriptStatus>>(payload)
            fun start(byte: String) = statuses.single { it.script == script(byte) && it.scriptType == "lock" }
                .blockNumber.removePrefix("0x").toLong(16)
            assertEquals("$strategy preserves FOUND", 19_950_000L, start("dd"))
            assertEquals("$strategy starts absent FOUND historically", 19_800_000L, start("ee"))
            assertEquals("$strategy does not clamp PENDING discovery", 19_800_000L, start("ff"))
            assertEquals(1_234L, db.subAccountCandidateDao().getForParent(ACTIVE).single { it.scriptArgs == script("dd").args }.registeredFromBlock)
        }
        // Per registration: the candidate cursor snapshot, the unseeded-script
        // check, and the read-back of the start the light client really runs
        // from, all inside the lock.
        assertEquals(6, cursorReads)
    }

    @Test
    fun `FOUND candidate does not borrow cursor from another full script or script type`() = runBlocking {
        build()
        seedChainCandidate("dd", "FOUND")
        val expected = script("dd")
        val collisions = listOf(
            JniScriptStatus(expected.copy(codeHash = "0x" + "11".repeat(32)), "lock", "0x1306950"),
            JniScriptStatus(expected.copy(hashType = "data"), "lock", "0x1306950"),
            JniScriptStatus(expected, "type", "0x1306950"),
        )
        for (strategy in listOf(SyncStrategy.ACTIVE_ONLY, SyncStrategy.ALL_WALLETS)) {
            walletPreferences.setSyncStrategy(strategy)
            for (collision in collisions) {
                reportedScripts = json.encodeToString(listOf(collision))
                bridge.setScriptsCalls.clear()
                repository.registerAccountWithStrategy(savePreference = false).getOrThrow()
                val sent = json.decodeFromString<List<JniScriptStatus>>(bridge.setScriptsCalls.single().first)
                val found = sent.single { it.script == expected && it.scriptType == "lock" }
                assertEquals("$strategy $collision", 19_800_000L, found.blockNumber.removePrefix("0x").toLong(16))
            }
        }
    }

    @Test
    fun `FOUND candidate unreadable snapshot aborts both ALL callers without recording registration`() = runBlocking {
        build()
        seedChainCandidate("dd", "FOUND", registeredFrom = 1_234L)
        val valid = JniScriptStatus(script("dd"), "lock", "0x1306950")
        val unreadable = listOf(
            null, "not json", "{}",
            json.encodeToString(listOf(valid)).replace("\"script_type\":\"lock\",", ""),
            json.encodeToString(listOf(valid.copy(scriptType = "unknown"))),
            json.encodeToString(listOf(valid.copy(script = script("dd").copy(codeHash = "bad")))),
            json.encodeToString(listOf(valid.copy(blockNumber = "not-hex"))),
            json.encodeToString(listOf(valid.copy(blockNumber = "0x-1"))),
            json.encodeToString(listOf(valid.copy(blockNumber = "0xffffffffffffffff"))),
            json.encodeToString(listOf(valid, valid.copy(blockNumber = "0x100"))),
        )
        for (strategy in listOf(SyncStrategy.ACTIVE_ONLY, SyncStrategy.ALL_WALLETS)) {
            walletPreferences.setSyncStrategy(strategy)
            for (snapshot in unreadable) {
                reportedScripts = snapshot
                bridge.setScriptsCalls.clear()
                val result = repository.registerAccountWithStrategy(savePreference = false)
                assertTrue("$strategy must refuse unreadable cursor snapshot: $snapshot", result.isFailure)
                assertTrue("no ALL set may land on snapshot failure", bridge.setScriptsCalls.isEmpty())
                assertEquals(1_234L, db.subAccountCandidateDao().getForParent(ACTIVE).single().registeredFromBlock)
            }
        }
    }

    private fun assertNotNullJob(): kotlinx.coroutines.Job {
        val job = repository.ensureRegistration
        assertNotNull("the reassignment must launch a registration", job)
        return job!!
    }

    private companion object {
        const val ACTIVE = "wallet-active"
        const val OTHER = "wallet-other"
        const val THIRD = "wallet-third"
        const val ACTIVE_PROGRESS = 19_500_000L
        const val OTHER_PROGRESS = 19_000_000L
        const val CUSTOM_HEIGHT = 5_000_000L
    }
}
