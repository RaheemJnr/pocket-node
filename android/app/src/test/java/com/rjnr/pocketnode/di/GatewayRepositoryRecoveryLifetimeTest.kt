package com.rjnr.pocketnode.di

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import com.rjnr.pocketnode.data.gateway.CacheManager
import com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.LedgerReader
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.NodeLifecycle
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.SyncProgress
import com.rjnr.pocketnode.data.gateway.VerificationCacheGate
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.RoomBalanceCache
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.MnemonicManager
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The production [GatewayRepository] comes from [AppModule.provideGatewayRepository].
 * It must observe the same [DaoRecoveryLifetime] singleton that
 * [VerificationCacheGate] and WalletRepository invalidate; a private instance
 * would leave the published balance and cache fencing inert in the app.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class GatewayRepositoryRecoveryLifetimeTest {

    private lateinit var db: AppDatabase
    private lateinit var prefs: WalletPreferences
    private lateinit var cacheManager: CacheManager
    private val lifetime = DaoRecoveryLifetime()
    /** The verification gate's handoff counter; bumped when the gate closes. */
    @Volatile private var gateLifecycle = 0L
    /** Runs after each balance cache write; a test can invalidate coverage here. */
    private var afterBalanceWrite: () -> Unit = {}
    /** #638: networks whose verification handshake has completed. */
    private val readyFlow = MutableStateFlow(setOf("MAINNET", "TESTNET"))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val script = Script(
        codeHash = Script.SECP256K1_CODE_HASH,
        hashType = "type",
        args = "0x" + "aa".repeat(20),
    )
    private val testnetAddress = AddressUtils.encode(script, NetworkType.TESTNET)

    private val wallet = WalletEntity(
        walletId = "A", name = "A", type = KeyManager.WALLET_TYPE_MNEMONIC,
        derivationPath = "m/44'/309'/0'/0/0", parentWalletId = null, accountIndex = 0,
        mainnetAddress = AddressUtils.encode(script, NetworkType.MAINNET),
        testnetAddress = testnetAddress,
        isActive = true, createdAt = 0L, lastActiveAt = 0L,
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = WalletPreferences(context, NoopLogger)
        prefs.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        prefs.setActiveWalletId("A")
        runBlocking { db.walletDao().insert(wallet) }
        // A real DAO with a hook after each balance write. Not a MockK spy with
        // coAnswers + callOriginal: that double-resumed the suspend call under
        // Robolectric and leaked a fatal coroutine error into later tests (F9).
        val dao = db.balanceCacheDao()
        val hooked = object : com.rjnr.pocketnode.data.database.dao.BalanceCacheDao by dao {
            override suspend fun upsert(entity: com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity) {
                dao.upsert(entity)
                afterBalanceWrite()
            }
        }
        val gate = mockk<VerificationCacheGate>(relaxed = true) {
            every { isReady(any()) } answers { firstArg<String>() in readyFlow.value }
            every { currentRevision() } returns 0L
            every { lifecycleRevision() } answers { gateLifecycle }
            every { readyNetworks } returns readyFlow
        }
        cacheManager = CacheManager(db.transactionDao(), hooked, NoopLogger, gate)
    }

    @After
    fun tearDown() {
        db.close()
    }

    /** Light client answering a fixed capacity (null: offline) and no cells or transactions. */
    private fun lightClient(online: Boolean = true): LightClientApi = mockk(relaxed = true) {
        every { getCellsCapacity(any()) } returns
            if (online) """{"block_hash":"0x${"11".repeat(32)}","block_number":"0x20","capacity":"0x5f5e100"}""" else null
        every { getCells(any(), any(), any(), any()) } returns """{"objects":[],"last_cursor":""}"""
        every { getTransactions(any(), any(), any(), any()) } returns """{"objects":[],"last_cursor":""}"""
    }

    /** Builds the repository exactly as the app does, through the Hilt provider. */
    private fun provided(online: Boolean = true): GatewayRepository {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val realKeyManager = KeyManager(context, MnemonicManager(), NoopLogger)
        val keyManager = mockk<KeyManager>(relaxed = true)
        coEvery { keyManager.hasWallet() } returns true
        every { keyManager.deriveWalletInfoFromEntity(any()) } answers {
            realKeyManager.deriveWalletInfoFromEntity(firstArg())
        }
        val nodeLifecycle = mockk<NodeLifecycle>(relaxed = true)
        every { nodeLifecycle.currentNetwork } returns NetworkType.TESTNET
        every { nodeLifecycle.network } returns MutableStateFlow(NetworkType.TESTNET)
        every { nodeLifecycle.isSwitchingNetwork } returns MutableStateFlow(false)
        coEvery { nodeLifecycle.awaitNodeReady() } returns true
        val startupReachedNode = CompletableDeferred<Unit>()
        coEvery { nodeLifecycle.initializeNode(any(), any()) } answers { startupReachedNode.complete(Unit) }
        val coordinator = mockk<SyncCoordinator>(relaxed = true)
        every { coordinator.registeredActiveWalletId } returns null
        val syncEngine = mockk<SyncEngine>(relaxed = true)
        every { syncEngine.syncProgress } returns MutableStateFlow(SyncProgress())
        val ledgerReader = LedgerReader(
            lightClient(online), RoomBalanceCache(cacheManager), mockk(relaxed = true), mockk(relaxed = true),
            mockk(relaxed = true), mockk(relaxed = true), prefs, prefs, json, NoopLogger,
        )
        val repository = AppModule.provideGatewayRepository(
            keyManager = keyManager,
            walletPreferences = prefs,
            json = json,
            cacheManager = cacheManager,
            walletMigrationHelper = mockk(relaxed = true),
            walletDao = db.walletDao(),
            appDatabase = db,
            syncProgressDao = db.syncProgressDao(),
            sendPipeline = mockk(relaxed = true),
            syncCoordinator = coordinator,
            daoGateway = mockk(relaxed = true),
            gapLimitGateway = mockk(relaxed = true),
            lightClient = mockk(relaxed = true),
            ledgerReader = ledgerReader,
            subAccountReconciler = mockk(relaxed = true),
            syncServiceCommands = mockk(relaxed = true),
            nodeLifecycle = nodeLifecycle,
            syncEngine = syncEngine,
            startupReconciler = mockk(relaxed = true),
            eventPassRunner = mockk(relaxed = true),
            logger = NoopLogger,
            recoveryLifetime = lifetime,
            upgradeRescan = mockk(relaxed = true),
            syncStartStore = com.rjnr.pocketnode.data.storage.SyncProgressStartStore(
                com.rjnr.pocketnode.data.storage.RoomSyncProgressStore(db.syncProgressDao()),
            ),
        )
        runBlocking { withTimeout(10_000) { startupReachedNode.await() } }
        return repository
    }

    private fun saveBalance(walletId: String, ckb: String) = runBlocking {
        db.balanceCacheDao().upsert(BalanceCacheEntity(
            walletId, "TESTNET", testnetAddress, "100000000", ckb, "0x10", System.currentTimeMillis()))
    }

    @Test
    fun `ordinary relaunch shows the saved balance as updating before any live read`() {
        val repository = provided()
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        assertEquals("1", repository.balance.value?.capacityCkb)
        assertFalse("Saved balance is not live", repository.balanceIsLive.value)

        // The production invalidator: an ordinary launch-time gate close, no handoff.
        val gate = VerificationCacheGate(ApplicationProvider.getApplicationContext(), db, lifetime, com.rjnr.pocketnode.data.wallet.WalletPreferences(ApplicationProvider.getApplicationContext(), com.rjnr.pocketnode.core.log.NoopLogger))
        runBlocking { gate.close() }

        assertEquals("An ordinary close keeps the saved balance", "1", repository.balance.value?.capacityCkb)
        assertFalse(repository.balanceIsLive.value)

        runBlocking { repository.refreshBalance(testnetAddress) }
        assertTrue("A live read replaces it", repository.balanceIsLive.value)
        assertEquals("The live value (no cells) replaces the saved one", "0x0", repository.balance.value?.capacity)
    }

    private fun awaitBalance(repository: GatewayRepository, expected: String?) = runBlocking {
        withTimeout(10_000) {
            while (repository.balance.value?.capacityCkb != expected) kotlinx.coroutines.delay(20)
        }
    }

    @Test
    fun `before the handshake is ready nothing is painted`() {
        val repository = provided(online = false)
        readyFlow.value = emptySet()
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        assertNull("No figure before the node handshake", repository.balance.value)
    }

    @Test
    fun `cold start paints the saved balance when the handshake completes`() {
        val repository = provided(online = false)
        readyFlow.value = emptySet()
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        assertNull(repository.balance.value)

        readyFlow.value = setOf("TESTNET") // reconcile finished right after nativeInit

        awaitBalance(repository, "1")
        assertFalse("Saved balance is never live", repository.balanceIsLive.value)
    }

    @Test
    fun `a ready signal for the other network paints nothing`() {
        val repository = provided(online = false)
        readyFlow.value = emptySet()
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        readyFlow.value = setOf("MAINNET")
        runBlocking { kotlinx.coroutines.delay(300) }
        assertNull(repository.balance.value)
    }

    @Test
    fun `a failed handshake clears a painted figure`() {
        val repository = provided(online = false)
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        assertEquals("1", repository.balance.value?.capacityCkb)

        // The real gate, sharing the repository's lifetime: its epoch read throws.
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gate = VerificationCacheGate(context, db, lifetime, WalletPreferences(context, NoopLogger))
        val broken = mockk<com.rjnr.pocketnode.data.gateway.LightClientApi> {
            every { callRpc("get_verification_epoch") } throws IllegalStateException("bridge down")
        }
        try {
            runBlocking { gate.reconcile(broken, NetworkType.TESTNET) }
            org.junit.Assert.fail("reconcile must propagate the failure")
        } catch (_: IllegalStateException) { }

        assertNull("Fail closed: the figure is dropped", repository.balance.value)
        assertFalse(repository.balanceIsLive.value)
    }

    private fun newGenerationGate(): VerificationCacheGate {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("verified_chain_cache", Context.MODE_PRIVATE).edit().clear().commit()
        return VerificationCacheGate(context, db, lifetime, WalletPreferences(context, NoopLogger))
    }

    private fun epochClient(generation: String) = mockk<LightClientApi> {
        every { callRpc("get_verification_epoch") } returns """{"result":{"version":1,"generation":"$generation"}}"""
    }

    @Test
    fun `a new store generation keeps the saved balance on screen as updating`() {
        val repository = provided(online = false)
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        assertEquals("1", repository.balance.value?.capacityCkb)

        // The real gate, sharing the repository's lifetime, hands off to a new generation.
        runBlocking { newGenerationGate().reconcile(epochClient("b".repeat(32)), NetworkType.TESTNET) }

        assertEquals("The figure the user had stays", "1", repository.balance.value?.capacityCkb)
        assertFalse("It is last known, not live", repository.balanceIsLive.value)
        assertNotNull("The row is kept", runBlocking { db.balanceCacheDao().getByWalletAndNetwork("A", "TESTNET") })
        runBlocking { repository.refreshBalance(testnetAddress) }
        assertEquals("Offline: no live read, the saved figure is still there", "1", repository.balance.value?.capacityCkb)
    }

    @Test
    fun `cold start after a new store generation paints the kept balance when the handshake completes`() {
        val repository = provided(online = false)
        readyFlow.value = emptySet()
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        assertNull(repository.balance.value)

        runBlocking { newGenerationGate().reconcile(epochClient("b".repeat(32)), NetworkType.TESTNET) }
        readyFlow.value = setOf("TESTNET") // reconcile finished right after nativeInit

        awaitBalance(repository, "1")
        assertFalse("Saved balance is never live", repository.balanceIsLive.value)
    }

    @Test
    fun `offline the saved balance stays on screen`() {
        val repository = provided(online = false)
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        lifetime.invalidate() // backgrounding

        val result = runBlocking { repository.refreshBalance(testnetAddress) }

        assertTrue("No live data offline", result.isFailure)
        assertEquals("1", repository.balance.value?.capacityCkb)
        assertFalse(repository.balanceIsLive.value)
    }

    @Test
    fun `a native store reset clears the saved balance until a live read`() {
        val repository = provided(online = false)
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        assertEquals("1", repository.balance.value?.capacityCkb)

        // VerificationCacheGate's handoff signal (a new store generation).
        lifetime.cacheReset("TESTNET")

        assertNull("A reset store's saved balance is untrusted", repository.balance.value)
        // Even a row that survived the handoff delete is not repainted.
        runBlocking { repository.refreshBalance(testnetAddress) }
        assertNull(repository.balance.value)
        assertFalse(repository.balanceIsLive.value)
    }

    @Test
    fun `a reset on the other network leaves this network's saved balance`() {
        val repository = provided()
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        lifetime.cacheReset("MAINNET")
        assertEquals("1", repository.balance.value?.capacityCkb)
    }

    @Test
    fun `a wallet switch never shows the other wallet's saved balance`() {
        val repository = provided(online = false)
        val other = wallet.copy(walletId = "B", name = "B", isActive = false)
        runBlocking { db.walletDao().insert(other) }
        saveBalance("A", "1")
        runBlocking { repository.onActiveWalletChanged(wallet) }
        assertEquals("1", repository.balance.value?.capacityCkb)

        lifetime.invalidate() // WalletRepository.switchActiveWallet invalidates first
        runBlocking { repository.onActiveWalletChanged(other) }
        assertNull("B has no saved balance; A's must not show", repository.balance.value)
        runBlocking { repository.refreshBalance(testnetAddress) }
        assertNull(repository.balance.value)

        saveBalance("B", "2")
        lifetime.invalidate()
        runBlocking { repository.onActiveWalletChanged(other) }
        assertEquals("2", repository.balance.value?.capacityCkb)
    }

    @Test
    fun `balance written across a chain-cache handoff is kept but never published`() {
        val repository = provided()
        afterBalanceWrite = {
            // A handoff landing while the cache write runs, after the
            // repository's own pre-write revision check: the gate closes
            // (its lifecycle moves) and invalidates the lifetime.
            gateLifecycle += 1
            lifetime.invalidate()
        }

        val result = runBlocking { repository.refreshBalanceForWallet("A", testnetAddress) }

        assertTrue("Read under revoked coverage must fail", result.isFailure)
        assertNotNull(
            "A saved balance is a last known figure, so the row stays like the one the handoff keeps",
            runBlocking { db.balanceCacheDao().getByWalletAndNetwork("A", "TESTNET") },
        )
    }

    @Test
    fun `wallet switch or backgrounding mid write keeps the last good cached balance`() {
        val repository = provided()
        afterBalanceWrite = {
            // A wallet switch or onStopped: the lifetime moves, the gate does not.
            lifetime.invalidate()
        }

        val result = runBlocking { repository.refreshBalanceForWallet("A", testnetAddress) }

        assertTrue("The read is not published under revoked coverage", result.isFailure)
        assertNotNull(
            "The chain did not change, so the cached balance stays",
            runBlocking { db.balanceCacheDao().getByWalletAndNetwork("A", "TESTNET") },
        )
    }

    @Test
    fun `balance written under current coverage is cached`() {
        val repository = provided()

        val result = runBlocking { repository.refreshBalanceForWallet("A", testnetAddress) }

        assertTrue(result.exceptionOrNull()?.toString(), result.isSuccess)
        assertNotNull(runBlocking { db.balanceCacheDao().getByWalletAndNetwork("A", "TESTNET") })
    }
}
