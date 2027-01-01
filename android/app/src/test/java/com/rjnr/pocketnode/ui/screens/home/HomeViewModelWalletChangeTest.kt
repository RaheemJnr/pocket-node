package com.rjnr.pocketnode.ui.screens.home

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.entity.PendingBroadcastEntity
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.LedgerReader
import com.rjnr.pocketnode.data.gateway.LightClientReadOnly
import com.rjnr.pocketnode.data.gateway.NodeLifecycle
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.SyncProgress
import com.rjnr.pocketnode.data.sync.SyncEngine
import kotlinx.coroutines.flow.MutableStateFlow
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.gateway.testGatewayRepository
import com.rjnr.pocketnode.data.price.PriceRepository
import com.rjnr.pocketnode.data.update.UpdateRepository
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.MnemonicManager
import com.rjnr.pocketnode.data.wallet.SubAccountDiscovery
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import com.rjnr.pocketnode.data.wallet.WalletRepository
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * #563 review F5: a wallet switch refreshes Home once, whether Home started
 * it (switchWallet, whose walletInfo change the external-change collector
 * also sees) or something else did (Wallet Manager, a delete).
 *
 * Real [GatewayRepository] and [WalletRepository] over in-memory Room; a
 * refresh is counted by its peer read on Home's own light-client handle.
 * The test dispatcher only runs what is queued now (runCurrent): Home has
 * endless timers, so virtual time never advances.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HomeViewModelWalletChangeTest {

    private val scheduler = TestCoroutineScheduler()
    private val testDispatcher = StandardTestDispatcher(scheduler)
    private lateinit var db: AppDatabase
    private lateinit var prefs: WalletPreferences
    private lateinit var gateway: GatewayRepository
    private lateinit var walletRepository: WalletRepository
    private val seedAuthorizer = mockk<com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer>()
    private var afterBalanceCacheRead: suspend () -> Unit = {}
    /** #638: every balance read passes the saved-balance lookup first, so this counts them. */
    private val balanceReads = AtomicInteger()
    private val syncProgressFlow = MutableStateFlow(SyncProgress())
    private val refreshes = AtomicInteger()
    /** The monotonic clock the ViewModel's retry backoff reads. */
    private var fakeNow = 1_000_000L
    /** The history walk's light client: counts walks and can hold one open. */
    private val historyWalks = AtomicInteger()
    private var historyWalkGate: java.util.concurrent.CountDownLatch? = null
    /** When set, a walk of that wallet's script (byte like "aa") returns one real row, held on [historyRowsGate]. */
    private var historyRowsFor: String? = null
    private var historyRowsGate: java.util.concurrent.CountDownLatch? = null
    private val rowsReturned = AtomicInteger()
    /** Holds a refresh open at its peer read, so a second refresh can arrive meanwhile. */
    private var peersGate: CompletableDeferred<Unit>? = null
    /** What the light client answers to a peer read; null (the default) leaves Home's count as it is. */
    private var peersJson: String? = null

    private fun historyPage(owner: String): String {
        val lock = script(owner)
        val tx = com.rjnr.pocketnode.data.gateway.models.JniTransactionView(
            hash = "0x" + owner.repeat(32), version = "0x0", cellDeps = emptyList(), headerDeps = emptyList(),
            inputs = listOf(com.rjnr.pocketnode.data.gateway.models.CellInput("0x0", com.rjnr.pocketnode.data.gateway.models.OutPoint("0x" + "01".repeat(32), "0x0"))),
            outputs = listOf(com.rjnr.pocketnode.data.gateway.models.CellOutput("0x" + 6_100_000_000L.toString(16), lock)),
            outputsData = listOf("0x"), witnesses = listOf("0x"),
        )
        val page = com.rjnr.pocketnode.data.gateway.models.JniPagination(
            listOf(com.rjnr.pocketnode.data.gateway.models.JniTxWithCell(tx, "0x1", "0x0", "0x0", "output", "0x" + 6_100_000_000L.toString(16))),
            "",
        )
        return Json.encodeToString(com.rjnr.pocketnode.data.gateway.models.JniPagination.serializer(com.rjnr.pocketnode.data.gateway.models.JniTxWithCell.serializer()), page)
    }

    private val ledgerLight = mockk<com.rjnr.pocketnode.data.gateway.LightClientApi>(relaxed = true)
    private val eventNotifier = mockk<com.rjnr.pocketnode.data.events.EventNotifier>(relaxed = true)
    private val recoveryLifetime = com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime()
    private val upgradeRescan = mockk<com.rjnr.pocketnode.data.gateway.UpgradeRescanAdvisor>(relaxed = true)
    private val gatewayLight = mockk<LightClientReadOnly>(relaxed = true)
    private val coordinator = mockk<SyncCoordinator>(relaxed = true)
    private val switching = MutableStateFlow(false)

    private fun script(byte: String) = Script(
        codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
        hashType = "type",
        args = "0x" + byte.repeat(20),
    )

    private fun entity(id: String, byte: String, active: Boolean) = script(byte).let { s ->
        WalletEntity(
            walletId = id, name = id, type = KeyManager.WALLET_TYPE_MNEMONIC,
            derivationPath = "m/44'/309'/0'/0/0", parentWalletId = null, accountIndex = 0,
            mainnetAddress = AddressUtils.encode(s, NetworkType.MAINNET),
            testnetAddress = AddressUtils.encode(s, NetworkType.TESTNET),
            isActive = active, createdAt = 0L, lastActiveAt = 0L,
        )
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        prefs = WalletPreferences(context, NoopLogger)
        prefs.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        prefs.setPriceServiceEnabled(false)
        prefs.setUpdateServiceEnabled(false)
        runBlocking {
            db.walletDao().insert(entity("A", "aa", true))
            db.walletDao().insert(entity("B", "bb", false))
        }
        prefs.setActiveWalletId("A")
        prefs.setSyncMode(SyncMode.RECENT, walletId = "A")
        prefs.setSyncMode(SyncMode.FULL_HISTORY, walletId = "B")

        val realKeyManager = KeyManager(context, MnemonicManager(), NoopLogger)
        val keyManager = mockk<KeyManager>(relaxed = true)
        coEvery { keyManager.hasWallet() } returns true
        every { keyManager.deriveWalletInfoFromEntity(any()) } answers {
            realKeyManager.deriveWalletInfoFromEntity(firstArg())
        }
        val nodeLifecycle = mockk<NodeLifecycle>(relaxed = true)
        every { nodeLifecycle.currentNetwork } returns NetworkType.TESTNET
        every { nodeLifecycle.network } returns MutableStateFlow(NetworkType.TESTNET)
        every { nodeLifecycle.storeReset } returns MutableStateFlow(false)
        every { nodeLifecycle.isSwitchingNetwork } returns switching
        coEvery { nodeLifecycle.awaitNodeReady() } returns true
        val startupReachedNode = CompletableDeferred<Unit>()
        coEvery { nodeLifecycle.initializeNode(any(), any()) } answers { startupReachedNode.complete(Unit) }
        coEvery { upgradeRescan.shouldOffer(any(), any(), any(), any()) } returns false
        coEvery { upgradeRescan.planScan(any(), any()) } returns com.rjnr.pocketnode.data.gateway.UpgradeScanPlan.FullHistory
        every { coordinator.registeredActiveWalletId } returns null
        val syncEngine = mockk<SyncEngine>(relaxed = true)
        every { syncEngine.syncProgress } returns syncProgressFlow
        val realCache = com.rjnr.pocketnode.data.gateway.CacheManager(db.transactionDao(), db.balanceCacheDao(), NoopLogger, com.rjnr.pocketnode.data.gateway.readyVerificationGate())
        gateway = testGatewayRepository(
            db = db, appDatabase = db, walletPreferences = prefs, recoveryLifetime = recoveryLifetime,
            cacheManager = realCache, nodeLifecycle = nodeLifecycle, keyManager = keyManager,
            syncCoordinator = coordinator, syncEngine = syncEngine,
            lightClient = gatewayLight, upgradeRescan = upgradeRescan,
            // A real reader over relaxed stores: its reads fail into a real
            // Result.failure, which a MockK stub cannot return.
            ledgerReader = LedgerReader(
                ledgerLight, object : com.rjnr.pocketnode.data.storage.BalanceCache by com.rjnr.pocketnode.data.storage.RoomBalanceCache(realCache) {
                    override suspend fun getCachedBalance(network: String, walletId: String): com.rjnr.pocketnode.data.gateway.models.BalanceResponse? {
                        val cached = realCache.getCachedBalance(network, walletId)
                        balanceReads.incrementAndGet()
                        afterBalanceCacheRead()
                        return cached
                    }
                }, mockk(relaxed = true), mockk(relaxed = true),
                mockk(relaxed = true), mockk(relaxed = true), prefs, prefs, Json, NoopLogger,
            ),
        )
        every { ledgerLight.getTransactions(any(), any(), any(), any()) } answers {
            historyWalks.incrementAndGet()
            val key = firstArg<String>()
            if (historyRowsFor != null && key.contains(historyRowsFor!!.repeat(20))) {
                historyRowsGate?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                rowsReturned.incrementAndGet()
                historyPage(historyRowsFor!!)
            } else {
                historyWalkGate?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                null // a failed read, as before
            }
        }
        runBlocking { withTimeout(10_000) { startupReachedNode.await() } }

        val mm = MnemonicManager()
        walletRepository = WalletRepository(
            db.walletDao(), keyManager, prefs, prefs, mm, db,
            db.transactionDao(), db.balanceCacheDao(), db.daoCellDao(),
            db.pendingDaoWithdrawDao(), db.pendingDaoUnlockDao(), db.keyMaterialDao(),
            db.subAccountCandidateDao(), SubAccountDiscovery(mm, keyManager), prefs, NoopLogger, recoveryLifetime,
        )
    }

    @After
    fun tearDown() {
        // Home's coroutines run outside runTest here; an exception they threw
        // would otherwise surface in whichever runTest test runs next in this
        // JVM. An empty runTest reports it against this test instead. Main is
        // reset first: runTest would otherwise drive Home's endless timers.
        Dispatchers.resetMain()
        kotlinx.coroutines.test.runTest { }
        db.close()
    }

    private fun newViewModel(
        priceRepository: PriceRepository = PriceRepository(
            mockk(relaxed = true), Json, ApplicationProvider.getApplicationContext(), NoopLogger, prefs,
        ),
    ): HomeViewModel {
        val homeLight = mockk<LightClientReadOnly>(relaxed = true)
        coEvery { homeLight.getPeers() } coAnswers {
            refreshes.incrementAndGet()
            // The answer is what the node knew when the read started, however long it takes.
            val answer = peersJson
            peersGate?.await()
            answer
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        return HomeViewModel(
            repository = gateway,
            priceRepository = priceRepository,
            walletRepository = walletRepository,
            // Real repositories with their services off: they answer with a
            // real Result.failure, which a MockK stub cannot return (#563).
            updateRepository = UpdateRepository(mockk(relaxed = true), Json, NoopLogger, prefs),
            updateDownloader = mockk(relaxed = true),
            pinManager = mockk(relaxed = true),
            authManager = mockk(relaxed = true),
            cacheManager = mockk(relaxed = true),
            lightClient = homeLight,
            walletPreferences = prefs,
            seedPhraseAuthorizer = seedAuthorizer,
            keyMaterialDao = db.keyMaterialDao(),
            pendingBroadcastDao = db.pendingBroadcastDao(),
            savedStateHandle = SavedStateHandle(),
            logger = NoopLogger,
            eventNotifier = eventNotifier,
        ).also { it.elapsedRealtime = { fakeNow } }
    }

    /** Runs Main's queue (never advancing virtual time) until [condition], then lets it settle. */
    private fun settle(condition: () -> Boolean = { true }) {
        repeat(300) {
            scheduler.runCurrent()
            if (condition()) return@repeat
            Thread.sleep(10)
        }
        assertTrue("condition not reached", condition())
        // Let any further queued work (a second refresh) run too.
        repeat(50) {
            scheduler.runCurrent()
            Thread.sleep(10)
        }
    }

    private fun HomeViewModel.started() = settle { uiState.value.walletInfo != null && refreshes.get() > 0 }

    private fun broadcast(hash: String, walletId: String) = runBlocking {
        db.pendingBroadcastDao().insert(
            PendingBroadcastEntity(
                txHash = hash, walletId = walletId, network = NetworkType.TESTNET.name,
                signedTxJson = "{}", reservedInputs = "[]", state = "BROADCAST",
                submittedAtTipBlock = 1L, nullCount = 0, createdAt = 0L, lastCheckedAt = 0L,
            )
        )
    }

    private fun HomeViewModel.broadcastHashes() = uiState.value.broadcastStates.keys

    /**
     * Codex P2 on #565: the broadcast rows were keyed on the network only and
     * read the active wallet id once, so after a wallet change Home kept the
     * old wallet's in-flight sends and never showed the new wallet's.
     */
    /**
     * Testnet shows no fiat value, so Home never asks CoinGecko or Binance there: not at
     * start, not on resume or the ticker, not when the price service is turned back on.
     */
    @Test
    fun `makes no price request on testnet even with the price service on`() {
        prefs.setPriceServiceEnabled(true)
        val requests = AtomicInteger()
        val client = HttpClient(MockEngine {
            requests.incrementAndGet()
            respond("""{"nervos-network":{"usd":0.005}}""", HttpStatusCode.OK)
        })
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vm = newViewModel(PriceRepository(client, Json, context, NoopLogger, prefs))
        // Seeded from the node's network, before any collector has run.
        assertEquals(NetworkType.TESTNET, vm.uiState.value.currentNetwork)

        vm.started()
        vm.refreshPriceIfStale()
        prefs.setPriceServiceEnabled(false)
        prefs.setPriceServiceEnabled(true)
        settle()

        assertEquals(0, requests.get())
        assertNull(vm.uiState.value.fiatCents)
        assertNull(vm.uiState.value.ckbUsdPrice)
    }

    private val TIP_HEADER = """{"hash":"0x1","number":"0x2000","epoch":"0x0","timestamp":"0x1000",
        |"parent_hash":"0x0","transactions_root":"0x0","proposals_hash":"0x0","extra_hash":"0x0",
        |"dao":"0x0","nonce":"0x0"}""".trimMargin()

    /** The resync's set lands: the coordinator runs the landing callback, as the real one does. */
    private fun setsLand() {
        coEvery { coordinator.registerAllWalletScripts(any(), any()) } answers {
            firstArg<SyncCoordinator.SyncContext>().onScriptsRegistered()
        }
    }

    /** 1.8.7.1: Scan resyncs CUSTOM from the start the lookup proved. */
    @Test
    fun `upgrade scan banner action resyncs CUSTOM from the looked-up start`() {
        coEvery { gatewayLight.getTipHeader() } returns TIP_HEADER
        setsLand()
        coEvery { upgradeRescan.shouldOffer("A", NetworkType.TESTNET, any(), any()) } returns true
        coEvery { upgradeRescan.planScan("A", NetworkType.TESTNET) } returns
            com.rjnr.pocketnode.data.gateway.UpgradeScanPlan.FromBlock(4_242L)
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.showUpgradeRescanBanner }
        vm.startUpgradeRescan()
        settle {
            runCatching {
                io.mockk.verify { upgradeRescan.recordResync("A", NetworkType.TESTNET, SyncMode.CUSTOM, 4_242L) }
            }.isSuccess
        }
        // The banner's return after a landed scan is the advisor's done flag,
        // covered in UpgradeRescanTest; this mock keeps offering.
        assertEquals(false, vm.uiState.value.upgradeRescanLookingUp)
        assertEquals(SyncMode.CUSTOM, vm.uiState.value.currentSyncMode)
        assertEquals(4_242L, vm.uiState.value.savedCustomBlockHeight)
    }

    /** 1.8.7.1: when the lookup cannot prove every row, Scan is the full-history resync. */
    @Test
    fun `upgrade scan banner action resyncs the wallet from full history`() {
        coEvery { gatewayLight.getTipHeader() } returns TIP_HEADER
        setsLand()
        coEvery { upgradeRescan.shouldOffer("A", NetworkType.TESTNET, 0x2000L, 0x1000L) } returns true
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.showUpgradeRescanBanner }
        vm.startUpgradeRescan()
        settle {
            runCatching {
                io.mockk.verify { upgradeRescan.recordResync("A", NetworkType.TESTNET, SyncMode.FULL_HISTORY, null) }
            }.isSuccess
        }
        assertEquals(SyncMode.FULL_HISTORY, vm.uiState.value.currentSyncMode)
    }

    /** #631 review: a plan computed before a network switch is dropped. */
    @Test
    fun `upgrade scan plan is dropped when the network switches during the lookup`() {
        coEvery { gatewayLight.getTipHeader() } returns TIP_HEADER
        setsLand()
        coEvery { upgradeRescan.shouldOffer("A", NetworkType.TESTNET, any(), any()) } returns true
        coEvery { upgradeRescan.planScan("A", NetworkType.TESTNET) } coAnswers {
            switching.value = true
            com.rjnr.pocketnode.data.gateway.UpgradeScanPlan.FromBlock(4_242L)
        }
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.showUpgradeRescanBanner }
        vm.startUpgradeRescan()
        settle { !vm.uiState.value.upgradeRescanLookingUp }
        // No resync ran: setsLand() would have recorded it.
        io.mockk.verify(exactly = 0) { upgradeRescan.recordResync(any(), any(), any(), any()) }
        assertEquals(false, vm.uiState.value.currentSyncMode == SyncMode.CUSTOM)
    }

    /** #631 review (Codex P2): a failed lookup leaves the banner actionable. */
    @Test
    fun `upgrade scan lookup failure leaves the banner actionable`() {
        coEvery { gatewayLight.getTipHeader() } returns TIP_HEADER
        setsLand()
        coEvery { upgradeRescan.shouldOffer("A", NetworkType.TESTNET, any(), any()) } returns true
        coEvery { upgradeRescan.planScan("A", NetworkType.TESTNET) } throws IllegalStateException("db closed")
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.showUpgradeRescanBanner }
        vm.startUpgradeRescan()
        settle { !vm.uiState.value.upgradeRescanLookingUp }
        assertEquals(true, vm.uiState.value.showUpgradeRescanBanner)
        io.mockk.verify(exactly = 0) { upgradeRescan.recordResync(any(), any(), any(), any()) }
    }

    /** #631 review: a lookup that finishes after "Not now" must not bring the banner back. */
    @Test
    fun `upgrade scan lookup that finishes after not now is discarded`() {
        coEvery { gatewayLight.getTipHeader() } returns TIP_HEADER
        setsLand()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        coEvery { upgradeRescan.shouldOffer("A", NetworkType.TESTNET, any(), any()) } coAnswers {
            entered.complete(Unit)
            release.await()
            true
        }
        val vm = newViewModel()
        settle { entered.isCompleted }
        vm.dismissUpgradeRescan()
        release.complete(Unit)
        settle()
        assertEquals(false, vm.uiState.value.showUpgradeRescanBanner)
    }

    @Test
    fun `upgrade scan banner not now hides it and puts the offer off`() {
        coEvery { gatewayLight.getTipHeader() } returns TIP_HEADER
        setsLand()
        coEvery { upgradeRescan.shouldOffer("A", NetworkType.TESTNET, any(), any()) } returns true
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.showUpgradeRescanBanner }
        vm.dismissUpgradeRescan()
        assertEquals(false, vm.uiState.value.showUpgradeRescanBanner)
        io.mockk.verify { upgradeRescan.snooze("A", NetworkType.TESTNET) }
    }

    @Test
    fun `scan and sweep require authenticated seed even without V2 metadata`() {
        coEvery { seedAuthorizer.authorize(any(), "A", any(), any()) } returns
            com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer.SeedResult.Failed("Protected seed required")
        val vm = newViewModel()
        // Initial Room wallet emissions can enqueue refresh(), which clears an old error.
        // Wait for startup before asserting the result of this explicit user operation.
        vm.started()
        vm.runGapLimitScan(com.rjnr.pocketnode.data.wallet.ForegroundTestHost().activity)
        scheduler.runCurrent()
        assertTrue(vm.uiState.value.error.toString().contains("Protected seed required"))
        vm.confirmGapLimitSweep(com.rjnr.pocketnode.data.wallet.ForegroundTestHost().activity)
        scheduler.runCurrent()
        assertTrue(vm.uiState.value.error.toString().contains("Protected seed required"))
        assertTrue(!vm.uiState.value.sweepInProgress)
    }

    @Test
    fun `card Turn on after a grant enables notifications and dismisses the card for good`() {
        every { eventNotifier.systemBlock() } returns com.rjnr.pocketnode.data.events.EventNotifier.SystemBlock.NONE
        val vm = newViewModel(); vm.started()

        assertTrue(vm.onEventNotificationsCardTurnOn(granted = true))

        assertTrue(prefs.isEventNotificationsEnabled())
        assertTrue(prefs.hasAskedEventNotifications())
        assertTrue(prefs.isEventNotificationsCardDismissed())
        assertTrue(!vm.uiState.value.eventNotificationsCardEligible)
    }

    @Test
    fun `card Turn on after a denial enables nothing but still dismisses the card`() {
        every { eventNotifier.systemBlock() } returns com.rjnr.pocketnode.data.events.EventNotifier.SystemBlock.NONE
        val vm = newViewModel(); vm.started()

        assertTrue(!vm.onEventNotificationsCardTurnOn(granted = false))

        assertTrue(!prefs.isEventNotificationsEnabled())
        assertTrue(prefs.hasAskedEventNotifications())
        assertTrue(prefs.isEventNotificationsCardDismissed())
    }

    @Test
    fun `card Turn on while Android would hide the notifications does not enable them`() {
        every { eventNotifier.systemBlock() } returns com.rjnr.pocketnode.data.events.EventNotifier.SystemBlock.APP_OFF
        val vm = newViewModel(); vm.started()

        assertTrue(!vm.onEventNotificationsCardTurnOn(granted = true))

        assertTrue(!prefs.isEventNotificationsEnabled())
        assertTrue(prefs.isEventNotificationsCardDismissed())
    }

    @Test
    fun `scan aborts when selected wallet changes during authentication`() {
        coEvery { seedAuthorizer.authorize(any(), "A", any(), any()) } answers {
            prefs.setActiveWalletId("B")
            com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer.SeedResult.Words(listOf("abandon"))
        }
        val vm = newViewModel(); vm.started()
        vm.runGapLimitScan(com.rjnr.pocketnode.data.wallet.ForegroundTestHost().activity); scheduler.runCurrent()
        assertTrue(vm.uiState.value.error.toString().contains("wallet_changed", ignoreCase = true))
    }

    @Test
    fun `after Home's own switch the new wallet's broadcasts show and the old one's do not`() {
        broadcast("0xa1", "A")
        broadcast("0xb1", "B")
        val vm = newViewModel()
        vm.started()
        settle { vm.broadcastHashes() == setOf("0xa1") }

        vm.switchWallet("B")

        settle { vm.broadcastHashes() == setOf("0xb1") }
    }

    @Test
    fun `after a switch made elsewhere the new wallet's broadcasts show and the old one's do not`() {
        broadcast("0xa1", "A")
        broadcast("0xb1", "B")
        val vm = newViewModel()
        vm.started()
        settle { vm.broadcastHashes() == setOf("0xa1") }

        runBlocking {
            walletRepository.switchActiveWallet("B")
            gateway.onActiveWalletChanged(db.walletDao().getById("B")!!)
        }

        settle { vm.broadcastHashes() == setOf("0xb1") }
    }

    @Test
    fun `retained history reacts to wallet and network without hiding unreconfirmed rows`() {
        fun seed(wallet: String, network: String, hash: String) {
            db.openHelper.writableDatabase.execSQL("INSERT INTO history_archive VALUES (?, ?, ?, NULL,NULL,NULL,'out',NULL)", arrayOf(wallet, network, hash))
        }
        seed("A", "TESTNET", "a-history")
        seed("B", "TESTNET", "b-history")
        seed("B", "MAINNET", "main-history")
        val activity = com.rjnr.pocketnode.ui.screens.activity.ActivityViewModel(gateway, db.transactionDao(), db.pendingBroadcastDao(),
            prefs, prefs, NoopLogger, walletRepository, com.rjnr.pocketnode.data.gateway.readyVerificationGate())
        val observation = kotlinx.coroutines.CoroutineScope(testDispatcher).launch { activity.recovery.collect { } }
        val vm = newViewModel(); vm.started()
        settle { vm.uiState.value.recovery.transactions.singleOrNull()?.txHash == "a-history" &&
            activity.recovery.value.transactions.singleOrNull()?.txHash == "a-history" }
        assertTrue(!vm.uiState.value.hasBalance)
        vm.switchWallet("B")
        settle { vm.uiState.value.recovery.transactions.singleOrNull()?.txHash == "b-history" &&
            activity.recovery.value.transactions.singleOrNull()?.txHash == "b-history" }
        assertEquals("b-history", vm.uiState.value.recovery.transactions.single().txHash)
        (gateway.network as MutableStateFlow).value = NetworkType.MAINNET
        settle { vm.uiState.value.recovery.transactions.singleOrNull()?.txHash == "main-history" &&
            activity.recovery.value.transactions.singleOrNull()?.txHash == "main-history" }
        db.openHelper.writableDatabase.execSQL("INSERT INTO history_archive VALUES ('A','TESTNET','late-old-wallet',NULL,NULL,NULL,NULL,NULL)")
        settle()
        assertEquals(listOf("main-history"), vm.uiState.value.recovery.transactions.map { it.txHash })
        assertEquals(listOf("main-history"), activity.recovery.value.transactions.map { it.txHash })
        observation.cancel()
        androidx.lifecycle.ViewModelStore().apply { put("test", vm); put("activity", activity); clear() }
        scheduler.runCurrent()
    }

    @Test
    fun `balance read suspended across a store reset cannot republish cached amount`() = runBlocking {
        db.balanceCacheDao().upsert(com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity(
            "A", "TESTNET", "address", "100000000", "1", "0x10", System.currentTimeMillis()))
        gateway.onActiveWalletChanged(db.walletDao().getById("A")!!)
        val readStarted = CompletableDeferred<Unit>()
        val resumeRead = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        afterBalanceCacheRead = { reads.incrementAndGet(); readStarted.complete(Unit); resumeRead.await() }
        val read = launch { gateway.refreshBalance() }
        withTimeout(10_000) { readStarted.await() }
        val nextRead = launch { gateway.refreshBalance() }
        kotlinx.coroutines.yield()
        assertEquals("Balance reads and cache writes must be serialized", 1, reads.get())
        recoveryLifetime.cacheReset("TESTNET")
        resumeRead.complete(Unit)
        read.join()
        nextRead.join()
        assertEquals(2, reads.get())
        assertEquals(null, gateway.balance.value)
    }

    @Test
    fun `ordinary invalidation keeps the saved balance and a store reset removes it`() {
        runBlocking {
            db.balanceCacheDao().upsert(com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity(
                "A", "TESTNET", "address", "100000000", "1", "0x10", System.currentTimeMillis()))
            gateway.onActiveWalletChanged(db.walletDao().getById("A")!!)
        }
        assertEquals("1", gateway.balance.value?.capacityCkb)
        recoveryLifetime.invalidate()
        assertEquals("Backgrounding keeps the saved balance", "1", gateway.balance.value?.capacityCkb)
        assertEquals(false, gateway.balanceIsLive.value)
        recoveryLifetime.cacheReset("TESTNET")
        assertEquals(null, gateway.balance.value)
        // A new read after revocation must not repaint old cached coverage.
        runBlocking { gateway.refreshBalance() }
        assertEquals(null, gateway.balance.value)
    }

    @Test
    fun `a store upgrade handoff keeps Home on the saved figure and never reports unavailable`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        saveAndPaintBalance()
        settle { vm.uiState.value.hasBalance }
        val shown = vm.uiState.value.balanceShannons
        assertTrue(shown > 0L)

        // The real gate on the same lifetime: the light client reports a new store generation.
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gate = com.rjnr.pocketnode.data.gateway.VerificationCacheGate(context, db, recoveryLifetime, prefs)
        val upgraded = mockk<com.rjnr.pocketnode.data.gateway.LightClientApi> {
            every { callRpc("get_verification_epoch") } returns """{"result":{"version":1,"generation":"${"c".repeat(32)}"}}"""
        }
        runBlocking { gate.reconcile(upgraded, NetworkType.TESTNET) }
        settle()

        assertTrue("Home still has the figure", vm.uiState.value.hasBalance)
        assertEquals("the same figure", shown, vm.uiState.value.balanceShannons)
        assertFalse("shown as updating, not live", vm.uiState.value.isBalanceLive)
        androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
        scheduler.runCurrent()
    }

    @Test
    fun `failed wallet switch retains current wallet history`() {
        db.openHelper.writableDatabase.execSQL("INSERT INTO history_archive VALUES ('A','TESTNET','a-history',NULL,NULL,NULL,'out',NULL)")
        val vm = newViewModel(); vm.started()
        settle { vm.uiState.value.recovery.transactions.singleOrNull()?.txHash == "a-history" }
        vm.switchWallet("missing-wallet")
        settle { vm.uiState.value.error != null }
        assertEquals("a-history", vm.uiState.value.recovery.transactions.single().txHash)
        androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
        scheduler.runCurrent()
    }

    @Test
    fun `switching wallets from Home refreshes once`() {
        val vm = newViewModel()
        vm.started()
        val before = refreshes.get()

        vm.switchWallet("B")
        settle { !vm.uiState.value.isSwitchingWallet && vm.uiState.value.walletInfo?.script == script("bb") }

        assertEquals(1, refreshes.get() - before)
        assertEquals(SyncMode.FULL_HISTORY, vm.uiState.value.currentSyncMode)
    }

    @Test
    fun `a switch made elsewhere refreshes once and updates the sync mode`() {
        val vm = newViewModel()
        vm.started()
        val before = refreshes.get()

        runBlocking {
            walletRepository.switchActiveWallet("B")
            gateway.onActiveWalletChanged(db.walletDao().getById("B")!!)
        }
        settle { vm.uiState.value.walletInfo?.script == script("bb") && refreshes.get() > before }

        assertEquals(1, refreshes.get() - before)
        assertEquals(SyncMode.FULL_HISTORY, vm.uiState.value.currentSyncMode)
    }

    @Test fun `scan and sweep suspended before derivation cancel and reset progress on stop resume`() {
        gateway = io.mockk.spyk(gateway)
        coEvery { seedAuthorizer.authorize(any(), "A", any(), any()) } returns
            com.rjnr.pocketnode.data.wallet.SeedPhraseAuthorizer.SeedResult.Words(listOf("abandon"))
        var entered = false; var cancelled = false
        coEvery { gateway.runGapLimitScan(any<List<String>>()) } coAnswers {
            entered = true; try { kotlinx.coroutines.awaitCancellation() } finally { cancelled = true }
        }
        coEvery { gateway.sweepGapLimitFunds(any<List<String>>()) } coAnswers {
            entered = true; try { kotlinx.coroutines.awaitCancellation() } finally { cancelled = true }
        }
        for (sweep in listOf(false, true)) {
            val host = com.rjnr.pocketnode.data.wallet.ForegroundTestHost()
            val vm = newViewModel(); scheduler.runCurrent(); entered = false; cancelled = false
            if (sweep) vm.confirmGapLimitSweep(host.activity) else vm.runGapLimitScan(host.activity)
            scheduler.runCurrent(); assertTrue(entered); host.stopResume(); scheduler.runCurrent()
            try {
                assertTrue(cancelled)
                assertTrue(!vm.uiState.value.sweepInProgress); assertTrue(!vm.uiState.value.gapLimitScanning)
            } finally { androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }; scheduler.runCurrent() }
        }
    }


    // --- #638: no figure during a sync ---

    /** A sync poll; the backoff clock moves [advanceMs] first (default: past any backoff). */
    private fun syncPoll(block: Long, advanceMs: Long = 200_000L) {
        fakeNow += advanceMs
        syncProgressFlow.value = SyncProgress(isSyncing = true, syncedToBlock = block, tipBlockNumber = 1_000_000L, percentage = 1.0)
        settle()
    }

    /** A poll of a synced node at the tip. */
    private fun syncedPoll(block: Long, advanceMs: Long = 200_000L) {
        fakeNow += advanceMs
        syncProgressFlow.value = SyncProgress(isSyncing = false, syncedToBlock = block, tipBlockNumber = 1_000_000L, percentage = 100.0)
        settle()
    }

    private fun saveAndPaintBalance() {
        runBlocking {
            db.balanceCacheDao().upsert(
                com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity(
                    "A", "TESTNET", entity("A", "aa", true).testnetAddress, "100000000", "1", "0x10", System.currentTimeMillis(),
                )
            )
            gateway.onActiveWalletChanged(entity("A", "aa", true))
        }
    }

    @Test
    fun `while syncing with no balance Home keeps retrying the read`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        assertFalse(vm.uiState.value.hasBalance)

        val before = balanceReads.get()
        syncPoll(10L)
        syncPoll(20L)
        syncPoll(30L)
        assertTrue(
            "each sync poll without a figure asks again (was $before, now ${balanceReads.get()})",
            balanceReads.get() >= before + 3,
        )
    }

    @Test
    fun `a saved figure that is not live keeps being retried during sync, in the foreground only`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        saveAndPaintBalance()
        settle { vm.uiState.value.hasBalance }
        assertFalse("the saved figure is not live", vm.uiState.value.isBalanceLive)

        val before = balanceReads.get()
        syncPoll(10L)
        syncPoll(20L)
        assertTrue("a non-live figure is retried too (was $before, now ${balanceReads.get()})", balanceReads.get() >= before + 2)

        recoveryLifetime.onStopped(changingConfigurations = false)
        settle()
        val backgrounded = balanceReads.get()
        syncPoll(30L)
        syncPoll(40L)
        assertEquals("no balance walk from the background", backgrounded, balanceReads.get())
    }

    /** Out-of-memory fix: a failed read is not re-run on the next tick, the wait doubles. */
    @Test
    fun `a failed balance retry backs off 15 s then 30 s instead of re-running every poll`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        assertFalse(vm.uiState.value.hasBalance)
        // The start-up refresh failed too: step past its backoff before measuring.
        fakeNow += 200_000L

        val before = balanceReads.get()
        syncPoll(10L, advanceMs = 0L)
        assertEquals("first retry runs", before + 1, balanceReads.get())
        // The start-up refresh and this retry both failed: 30 s, not 15 s.
        syncPoll(20L, advanceMs = 5_000L)
        syncPoll(30L, advanceMs = 5_000L)
        syncPoll(40L, advanceMs = 5_000L)
        syncPoll(50L, advanceMs = 10_000L)
        assertEquals("held back inside 30 s", before + 1, balanceReads.get())
        syncPoll(60L, advanceMs = 5_000L)
        assertEquals("30 s later it runs again", before + 2, balanceReads.get())
        // Third failure: 60 s.
        syncPoll(70L, advanceMs = 30_000L)
        assertEquals("the next wait doubles", before + 2, balanceReads.get())
        syncPoll(80L, advanceMs = 30_000L)
        assertEquals(before + 3, balanceReads.get())
    }

    /** Out-of-memory fix: no retry starts while a refresh is already running. */
    @Test
    fun `no balance retry starts while a refresh is in flight`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        fakeNow += 200_000L
        val gate = CompletableDeferred<Unit>()
        afterBalanceCacheRead = { gate.await() }
        vm.refresh()
        settle { balanceReads.get() > 0 }
        val reads = balanceReads.get()

        syncPoll(10L)
        syncPoll(20L)
        assertEquals("the in-flight refresh blocks retries", reads, balanceReads.get())
        gate.complete(Unit)
        afterBalanceCacheRead = {}
        settle()
    }

    /** Out-of-memory fix: one refresh at a time; calls that arrive meanwhile coalesce into ONE more. */
    @Test
    fun `refresh calls during a running refresh coalesce into one more`() {
        val vm = newViewModel()
        vm.started()
        val gate = CompletableDeferred<Unit>()
        val readsBefore = balanceReads.get()
        afterBalanceCacheRead = { gate.await() }
        val before = refreshes.get()
        vm.refresh()
        settle { balanceReads.get() > readsBefore }
        vm.refresh()
        vm.refresh()
        vm.refresh()
        gate.complete(Unit)
        afterBalanceCacheRead = {}
        settle { !vm.uiState.value.isRefreshing && refreshes.get() - before >= 2 }
        assertEquals("the running one plus one coalesced follow-up, not four", 2, refreshes.get() - before)

        vm.refresh()
        settle { refreshes.get() - before == 3 }
        assertEquals("a later refresh runs", 3, refreshes.get() - before)
    }

    /** Review probe (#643): a wallet switch while a refresh is in flight must still refresh the new wallet. */
    @Test
    fun `switching wallets during an in-flight refresh still refreshes the new wallet`() {
        val vm = newViewModel()
        vm.started()
        val gate = CompletableDeferred<Unit>()
        val readsBefore = balanceReads.get()
        afterBalanceCacheRead = { gate.await() }
        val before = refreshes.get()
        vm.refresh()
        settle { balanceReads.get() > readsBefore }

        vm.switchWallet("B")
        repeat(20) { scheduler.runCurrent(); Thread.sleep(10) }
        afterBalanceCacheRead = {}
        gate.complete(Unit)
        settle { !vm.uiState.value.isSwitchingWallet && vm.uiState.value.walletInfo?.script == script("bb") && !vm.uiState.value.isRefreshing }
        assertEquals("the in-flight refresh plus one for the switched-to wallet", 2, refreshes.get() - before)
    }

    /** S5: a synced poll refresh that failed is held back for 15 s, then runs again. */
    @Test
    fun `a failed poll refresh holds the next poll refresh for 15 s`() {
        val vm = newViewModel()
        vm.started()
        fakeNow += 200_000L
        val before = refreshes.get()
        syncedPoll(10L, advanceMs = 0L)
        assertEquals("first poll refresh runs (and fails)", before + 1, refreshes.get())
        syncedPoll(20L, advanceMs = 5_000L)
        syncedPoll(30L, advanceMs = 5_000L)
        assertEquals("held back inside the wait", before + 1, refreshes.get())
        syncedPoll(40L, advanceMs = 25_000L)
        assertEquals("runs again after the wait", before + 2, refreshes.get())
    }

    /** S2: a syncing history load that failed is not retried on the next tick. */
    @Test
    fun `a failed syncing history load backs off instead of retrying every poll`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        fakeNow += 200_000L
        val before = historyWalks.get()
        syncPoll(10L, advanceMs = 0L)
        assertEquals("first syncing load runs (and fails)", before + 1, historyWalks.get())
        syncPoll(20L, advanceMs = 12_000L)
        assertEquals("held back", before + 1, historyWalks.get())
        syncPoll(30L, advanceMs = 30_000L)
        assertEquals("runs again after the wait", before + 2, historyWalks.get())
    }

    /** A trailing history run scheduled before a load failed must not fire inside the wait that failure started. */
    @Test
    fun `a trailing history run waits out a backoff that started after it was scheduled`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        fakeNow += 200_000L
        val gate = java.util.concurrent.CountDownLatch(1)
        historyWalkGate = gate
        syncPoll(10L, advanceMs = 0L) // a walk starts and stays open
        settle { historyWalks.get() > 0 }
        syncPoll(20L, advanceMs = 10_000L) // walk still held: this trigger is skipped and a trailing run is scheduled
        gate.countDown() // the walk fails: backoff starts now
        historyWalkGate = null
        settle()
        val walks = historyWalks.get()

        scheduler.advanceTimeBy(30_000L) // the trailing run comes due
        settle()
        assertEquals("no walk inside the backoff", walks, historyWalks.get())
    }

    /** The old wallet's late history failure must not arm the new wallet's backoff. */
    @Test
    fun `a superseded wallet's late history failure does not hold the new wallet back`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        fakeNow += 200_000L
        val gate = java.util.concurrent.CountDownLatch(1)
        historyWalkGate = gate
        syncPoll(10L, advanceMs = 0L) // wallet A's walk starts and stays open
        settle { historyWalks.get() > 0 }

        vm.switchWallet("B")
        settle { !vm.uiState.value.isSwitchingWallet && vm.uiState.value.walletInfo?.script == script("bb") }
        gate.countDown() // A's walk fails now, after the switch
        historyWalkGate = null
        settle()
        val walks = historyWalks.get()

        syncPoll(20L, advanceMs = 10_000L) // inside what A's failure would have held back
        assertTrue("the new wallet's history load ran (was $walks, now ${historyWalks.get()})", historyWalks.get() > walks)
    }

    /** Round 3: a wallet A history load that finishes after a switch to B must not put A's rows on B's Home. */
    @Test
    fun `a superseded wallet's late history rows are not shown on the new wallet`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        fakeNow += 200_000L
        val gate = java.util.concurrent.CountDownLatch(1)
        historyRowsFor = "aa"
        historyRowsGate = gate
        syncPoll(10L, advanceMs = 0L) // wallet A's history load starts and stays open
        settle { historyWalks.get() > 0 }

        vm.switchWallet("B")
        settle { !vm.uiState.value.isSwitchingWallet && vm.uiState.value.walletInfo?.script == script("bb") }
        gate.countDown() // A's load now returns A's row
        historyRowsGate = null
        settle { rowsReturned.get() > 0 }
        settle()

        assertTrue("A's walk returned its row", rowsReturned.get() > 0)
        val shown = vm.uiState.value.transactions.map { it.txHash }
        assertTrue("B's Home must not show A's rows, shown: $shown", shown.none { it == "0x" + "aa".repeat(32) })
        historyRowsFor = null
    }

    /** S1: a history walk in flight must not starve the #638 balance retry. */
    @Test
    fun `a history walk in flight does not block the balance retry`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        fakeNow += 200_000L
        val gate = java.util.concurrent.CountDownLatch(1)
        historyWalkGate = gate
        syncPoll(10L, advanceMs = 0L) // starts a history walk that stays open
        settle { historyWalks.get() > 0 }

        val reads = balanceReads.get()
        syncPoll(20L) // the walk is still running
        assertTrue("the balance retry ran during the walk (was $reads, now ${balanceReads.get()})", balanceReads.get() > reads)
        gate.countDown()
        historyWalkGate = null
        settle()
    }

    /** Out-of-memory fix: the user never sees exception text for a failed history load. */
    @Test
    fun `a failed history load shows fixed text with no exception message`() {
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.error != null }
        val error = vm.uiState.value.error as com.rjnr.pocketnode.ui.util.UiMessage.Resource
        assertEquals(com.rjnr.pocketnode.R.string.vm_error_load_transactions_failed, error.id)
        assertTrue("no format args, so nothing from the exception can appear", error.args.isEmpty())
    }

    @Test
    fun `a missing figure after a failed read stays loading and the read is retried on a timer`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        assertFalse(vm.uiState.value.hasBalance)
        // The early read failed with nothing saved. No poll arrives (the sync
        // progress does not change), so only the timer can ask again.
        fakeNow += 200_000L
        val before = balanceReads.get()

        scheduler.advanceTimeBy(16_000L)
        settle()
        assertTrue("a retry ran with no sync poll (was $before, now ${balanceReads.get()})", balanceReads.get() > before)

        // That retry failed too: the backoff holds the next tick back.
        val afterRetry = balanceReads.get()
        scheduler.advanceTimeBy(16_000L)
        settle()
        assertEquals("inside the backoff nothing is read", afterRetry, balanceReads.get())

        fakeNow += 200_000L
        scheduler.advanceTimeBy(16_000L)
        settle()
        assertTrue("and it keeps trying after the backoff", balanceReads.get() > afterRetry)

        // A saved figure replaces the loading state.
        runBlocking {
            db.balanceCacheDao().upsert(
                com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity(
                    "A", "TESTNET", entity("A", "aa", true).testnetAddress, "100000000", "1", "0x10", System.currentTimeMillis(),
                )
            )
            gateway.onActiveWalletChanged(entity("A", "aa", true))
        }
        settle { vm.uiState.value.hasBalance }
        androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
        scheduler.runCurrent()
    }

    @Test
    fun `the timer retry runs in the foreground, stops in the background and resumes`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        fakeNow += 200_000L
        val first = balanceReads.get()

        scheduler.advanceTimeBy(16_000L)
        settle()
        assertTrue("foreground: the timer retries (was $first, now ${balanceReads.get()})", balanceReads.get() > first)

        recoveryLifetime.onStopped(changingConfigurations = false)
        settle()
        fakeNow += 200_000L
        val backgrounded = balanceReads.get()
        scheduler.advanceTimeBy(16_000L)
        settle()
        assertEquals("background: no read", backgrounded, balanceReads.get())

        recoveryLifetime.onStarted()
        settle()
        fakeNow += 200_000L
        scheduler.advanceTimeBy(16_000L)
        settle()
        assertTrue("foreground again: the timer resumes", balanceReads.get() > backgrounded)
        androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
        scheduler.runCurrent()
    }

    @Test
    fun `the timer does nothing once the figure is live`() {
        every { ledgerLight.getCellsCapacity(any()) } returns
            """{"block_hash":"0x${"11".repeat(32)}","block_number":"0x20","capacity":"0x5f5e100"}"""
        every { ledgerLight.getCells(any(), any(), any(), any()) } returns """{"objects":[],"last_cursor":""}"""
        every { ledgerLight.getTransactions(any(), any(), any(), any()) } returns """{"objects":[],"last_cursor":""}"""
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        val read = runBlocking { gateway.refreshBalance() }
        assertTrue("a live read succeeds: ${read.exceptionOrNull()}", read.isSuccess)
        settle { vm.uiState.value.isBalanceLive }
        assertTrue("the figure is live", vm.uiState.value.isBalanceLive)
        val reads = balanceReads.get()

        repeat(5) {
            fakeNow += 200_000L
            scheduler.advanceTimeBy(16_000L)
            settle()
        }

        assertEquals("a live figure is not re-read by the timer", reads, balanceReads.get())
        androidx.lifecycle.ViewModelStore().apply { put("test", vm); clear() }
        scheduler.runCurrent()
    }

    /**
     * Wallet B's history walk starts after the handoff but while the switch is still
     * refreshing balances. It belongs to B, so its rows must be published.
     */
    @Test
    fun `a history walk that starts during the switch's balance refresh keeps its rows`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        historyRowsFor = "bb"
        val switchHeld = holdSwitchInBalanceRefresh()
        vm.switchWallet("B")
        settle { switchHeld.reached.get() }

        val walkGate = java.util.concurrent.CountDownLatch(1)
        historyRowsGate = walkGate
        val walks = historyWalks.get()
        syncPoll(10L) // B's history walk starts and stays open
        settle { historyWalks.get() > walks }
        switchHeld.release.countDown() // the switch finishes while B's walk is still open
        settle { !vm.uiState.value.isSwitchingWallet && vm.uiState.value.walletInfo?.script == script("bb") }
        walkGate.countDown() // B's walk returns B's row
        historyRowsGate = null
        settle { rowsReturned.get() > 0 }
        settle()

        val shown = vm.uiState.value.transactions.map { it.txHash }
        assertTrue("B's row is published, shown: $shown", shown.contains("0x" + "bb".repeat(32)))
        historyRowsFor = null
    }

    /** The same walk failing: its outcome is B's own and arms B's history backoff. */
    @Test
    fun `a history walk that starts during the switch's balance refresh records its backoff outcome`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        val switchHeld = holdSwitchInBalanceRefresh()
        vm.switchWallet("B")
        settle { switchHeld.reached.get() }

        val walkGate = java.util.concurrent.CountDownLatch(1)
        historyWalkGate = walkGate
        val walks = historyWalks.get()
        syncPoll(10L) // B's history walk starts and stays open
        settle { historyWalks.get() > walks }
        switchHeld.release.countDown()
        settle { !vm.uiState.value.isSwitchingWallet && vm.uiState.value.walletInfo?.script == script("bb") }
        walkGate.countDown() // B's walk fails now
        historyWalkGate = null
        settle()
        val after = historyWalks.get()

        syncPoll(20L, advanceMs = 12_000L) // past the 10 s throttle, inside the 15 s wait that failure starts
        assertEquals("held back by B's own failure", after, historyWalks.get())
    }

    private class SwitchHold(val reached: java.util.concurrent.atomic.AtomicBoolean, val release: java.util.concurrent.CountDownLatch)

    /** Holds the next switch inside refreshWalletBalances: its first non-active wallet balance read waits. */
    private fun holdSwitchInBalanceRefresh(): SwitchHold {
        val hold = SwitchHold(java.util.concurrent.atomic.AtomicBoolean(false), java.util.concurrent.CountDownLatch(1))
        val first = java.util.concurrent.atomic.AtomicBoolean(true)
        every { ledgerLight.getCellsCapacity(any()) } answers {
            if (first.compareAndSet(true, false)) {
                hold.reached.set(true)
                hold.release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
            null
        }
        return hold
    }

    /** M12: a failed load that is not silent, with rows already on screen, shows no error. */
    @Test
    fun `a failed history load with rows already shown sets no error`() {
        historyRowsFor = "aa"
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.transactions.isNotEmpty() }
        historyRowsFor = null // loads fail from here
        vm.clearError()
        val walks = historyWalks.get()
        vm.refresh()
        settle { historyWalks.get() > walks }
        settle()

        assertTrue("the failing load ran", historyWalks.get() > walks)
        assertTrue("the rows stay", vm.uiState.value.transactions.isNotEmpty())
        assertEquals(null, vm.uiState.value.error)
    }

    /** M12: the old wallet's failed load, finishing after a switch, sets no error. */
    @Test
    fun `a superseded wallet's failed history load sets no error`() {
        historyRowsFor = "bb" // B's loads succeed; A's fail
        val vm = newViewModel()
        vm.started()
        vm.clearError()
        val errors = java.util.concurrent.CopyOnWriteArrayList<Any>()
        val watcher = kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined).launch {
            vm.uiState.collect { state -> state.error?.let { errors.add(it) } }
        }
        val gate = java.util.concurrent.CountDownLatch(1)
        historyWalkGate = gate
        val walks = historyWalks.get()
        vm.refresh() // A's non-silent load starts and stays open
        settle { historyWalks.get() > walks }

        vm.switchWallet("B")
        settle { !vm.uiState.value.isSwitchingWallet && vm.uiState.value.walletInfo?.script == script("bb") }
        gate.countDown() // A's load fails now, after the switch
        historyWalkGate = null
        settle { rowsReturned.get() > 0 }
        settle()
        watcher.cancel()

        assertTrue("no error was shown for the old wallet's failure: $errors", errors.isEmpty())
        historyRowsFor = null
    }

    /** M12: a failed non-silent load with nothing on screen sets the fixed message. */
    @Test
    fun `a failed history load with no rows sets the fixed message`() {
        val vm = newViewModel()
        vm.started()
        vm.clearError()
        val walks = historyWalks.get()
        vm.refresh()
        settle { historyWalks.get() > walks }
        settle { vm.uiState.value.error != null }

        assertTrue(vm.uiState.value.transactions.isEmpty())
        val error = vm.uiState.value.error as com.rjnr.pocketnode.ui.util.UiMessage.Resource
        assertEquals(com.rjnr.pocketnode.R.string.vm_error_load_transactions_failed, error.id)
    }

    /** M12: a silent (poll-driven) failed load with nothing on screen sets no error. */
    @Test
    fun `a failed silent history load sets no error`() {
        recoveryLifetime.onStarted()
        val vm = newViewModel()
        vm.started()
        vm.clearError()
        val walks = historyWalks.get()
        syncPoll(10L)
        settle { historyWalks.get() > walks }
        settle()

        assertTrue(vm.uiState.value.transactions.isEmpty())
        assertEquals(null, vm.uiState.value.error)
    }

    /**
     * Settings changes the sync mode on its own screen and never tells Home. The one-time
     * sync tip picks its text from the mode, so it follows the saved mode: when it turns
     * on, and when the mode changes while it is still on screen.
     */
    @Test
    fun `the sync tip follows the mode Settings saved, not the one Home loaded`() {
        val vm = newViewModel()
        vm.started()
        assertFalse(vm.uiState.value.syncCoachmarkLongScan)

        prefs.setSyncMode(SyncMode.FULL_HISTORY, walletId = "A")
        syncProgressFlow.value = SyncProgress(
            isSyncing = true, syncedToBlock = 10L, tipBlockNumber = 1_000_000L, percentage = 1.0,
            firstCatchingUpAtMs = 1L,
        )
        settle { vm.uiState.value.showSyncCoachmark }
        assertTrue(vm.uiState.value.syncCoachmarkLongScan)

        // The tip is still up when Settings saves another mode; the next sync poll carries it.
        prefs.setSyncMode(SyncMode.RECENT, walletId = "A")
        syncProgressFlow.value = SyncProgress(
            isSyncing = true, syncedToBlock = 900_000L, tipBlockNumber = 1_000_000L, percentage = 90.0,
            firstCatchingUpAtMs = 1L,
        )
        settle { !vm.uiState.value.syncCoachmarkLongScan }
        assertTrue(vm.uiState.value.showSyncCoachmark)
    }

    /**
     * A wallet imported from a private key has no recovery phrase, and its saved backup flag
     * stays false for good. Home must not ask it to back one up: the banner could never leave.
     */
    @Test
    fun `a private key wallet is not asked to back up a recovery phrase`() {
        val vm = newViewModel()
        vm.started()
        // The control: a phrase wallet whose flag is false is asked.
        assertFalse(vm.uiState.value.hasMnemonicBackup)

        runBlocking {
            db.walletDao().update(entity("A", "aa", true).copy(type = KeyManager.WALLET_TYPE_RAW_KEY, derivationPath = null))
        }
        vm.refreshSecurityState()
        settle { vm.uiState.value.hasMnemonicBackup }

        assertTrue(vm.uiState.value.hasMnemonicBackup)
    }

    private fun olderRecord(walletId: String, network: String = "TESTNET") {
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO history_archive VALUES (?,?,?,NULL,NULL,NULL,'in',NULL)", arrayOf(walletId, network, "old-$walletId"),
        )
    }

    /**
     * The older records card had no way to close it. "Don't show here" hides it on Home for that
     * wallet and network, across launches, and deletes nothing.
     */
    @Test
    fun `removing the older records card hides it on Home for good and keeps the records`() {
        olderRecord("A")
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.showRecoveryPanel }

        vm.onOlderRecordsRemovedFromHome(NetworkType.TESTNET, "A")

        assertFalse(vm.uiState.value.showRecoveryPanel)
        assertTrue(prefs.isOlderRecordsHiddenOnHome("A", NetworkType.TESTNET))
        // Nothing is deleted: the row is still saved and Activity still lists it.
        assertEquals("old-A", runBlocking { db.historyRecovery().archive("A", "TESTNET") }.single().txHash)
        assertTrue(vm.uiState.value.recovery.isVisible)

        // The next launch reads the saved choice.
        val relaunched = newViewModel()
        relaunched.started()
        settle { relaunched.uiState.value.recovery.isVisible }
        assertFalse(relaunched.uiState.value.showRecoveryPanel)
    }

    @Test
    fun `removing the older records card for one wallet leaves it on another wallet and network`() {
        olderRecord("A")
        olderRecord("B")
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.showRecoveryPanel }
        vm.onOlderRecordsRemovedFromHome(NetworkType.TESTNET, "A")
        assertFalse(vm.uiState.value.showRecoveryPanel)
        assertFalse(prefs.isOlderRecordsHiddenOnHome("B", NetworkType.TESTNET))
        assertFalse(prefs.isOlderRecordsHiddenOnHome("A", NetworkType.MAINNET))

        runBlocking {
            walletRepository.switchActiveWallet("B")
            gateway.onActiveWalletChanged(db.walletDao().getById("B")!!)
        }
        settle { vm.uiState.value.showRecoveryPanel }
        assertTrue(vm.uiState.value.showRecoveryPanel)

        // And back: A's choice is still in force.
        runBlocking {
            walletRepository.switchActiveWallet("A")
            gateway.onActiveWalletChanged(db.walletDao().getById("A")!!)
        }
        settle { !vm.uiState.value.showRecoveryPanel && vm.uiState.value.recovery.isVisible }
    }

    /**
     * A tap can land in the frame after a wallet switch, while the old wallet's card is still
     * drawn. It closes the card the user saw, not the card of the wallet that just became active.
     */
    @Test
    fun `a tap on the old wallet's card after a switch does not hide the new wallet's card`() {
        olderRecord("A")
        olderRecord("B")
        val vm = newViewModel()
        vm.started()
        settle { vm.uiState.value.showRecoveryPanel }
        runBlocking {
            walletRepository.switchActiveWallet("B")
            gateway.onActiveWalletChanged(db.walletDao().getById("B")!!)
        }
        settle { vm.uiState.value.recoveryWalletId == "B" && vm.uiState.value.showRecoveryPanel }

        // The card drawn for A hands back A.
        vm.onOlderRecordsRemovedFromHome(NetworkType.TESTNET, "A")

        assertTrue(vm.uiState.value.showRecoveryPanel)
        assertFalse(prefs.isOlderRecordsHiddenOnHome("B", NetworkType.TESTNET))
        assertTrue(prefs.isOlderRecordsHiddenOnHome("A", NetworkType.TESTNET))
    }

    /**
     * A scan runs no full refresh, and the peer count was read only there: a count of 0 read
     * at start, before any peer connected, stayed on Home for the whole scan.
     */
    @Test
    fun `the peer count is read while a scan is running`() {
        val vm = newViewModel()
        vm.started()
        assertEquals(0, vm.uiState.value.peerCount)

        peersJson = "[{},{},{}]"
        // In the background nothing is read.
        syncPoll(block = 10L)
        assertEquals(0, vm.uiState.value.peerCount)

        recoveryLifetime.onStarted()
        syncPoll(block = 20L)
        settle { vm.uiState.value.peerCount == 3 }

        assertEquals(3, vm.uiState.value.peerCount)
    }

    /**
     * A refresh and a poll can both read the count. A poll read that started first and
     * answers late must not put its older count over the newer one from the refresh.
     */
    @Test
    fun `a slow poll read of the peer count does not overwrite a newer one`() {
        val vm = newViewModel()
        vm.started()
        recoveryLifetime.onStarted()

        peersJson = "[{}]"
        val slow = CompletableDeferred<Unit>()
        peersGate = slow
        syncPoll(block = 10L) // the poll's read starts and waits in the light client

        peersGate = null
        peersJson = "[{},{},{}]"
        vm.refresh()
        settle()
        slow.complete(Unit)
        settle { vm.uiState.value.peerCount == 3 }

        assertEquals(3, vm.uiState.value.peerCount)
    }

    /**
     * #657: with no peers the tip stops moving, so the sync flow emits nothing more. The timer
     * still has to notice, or Home keeps saying "Synced" for the whole outage.
     */
    @Test
    fun `losing every peer after the tip stops moving marks Home offline`() {
        val vm = newViewModel()
        vm.started()
        recoveryLifetime.onStarted()
        assertFalse("no reading yet is not offline", vm.uiState.value.isOffline)

        peersJson = "[{}]"
        scheduler.advanceTimeBy(16_000L)
        settle { vm.uiState.value.peerCount == 1 }
        assertFalse(vm.uiState.value.isOffline)

        peersJson = "[]" // no syncPoll: nothing new to emit
        scheduler.advanceTimeBy(16_000L)
        settle { vm.uiState.value.isOffline }
        assertTrue(vm.uiState.value.isOffline)

        peersJson = "[{},{}]"
        scheduler.advanceTimeBy(16_000L)
        settle { !vm.uiState.value.isOffline }
        assertFalse(vm.uiState.value.isOffline)
    }

    /** #657: a refresh can sit in the history for a long time, and the peers can go away meanwhile. */
    @Test
    fun `losing every peer during a slow refresh marks Home offline`() {
        val vm = newViewModel()
        vm.started()
        recoveryLifetime.onStarted()
        peersJson = "[{}]"
        val walks = historyWalks.get()
        val gate = java.util.concurrent.CountDownLatch(1)
        historyWalkGate = gate
        try {
            vm.refresh()
            settle { vm.uiState.value.peerCount == 1 && historyWalks.get() > walks }

            peersJson = "[]"
            scheduler.advanceTimeBy(16_000L)
            settle { vm.uiState.value.isOffline }
            assertTrue("the refresh is still running", vm.uiState.value.isRefreshing)
        } finally {
            gate.countDown()
            historyWalkGate = null
        }
        settle()
    }

    /** #657: the light client starts with no peers, which must not flash "Offline" on a cold start. */
    @Test
    fun `no peers yet at startup is offline only after the grace period`() {
        gateway.peerOutage.elapsedRealtime = { fakeNow }
        peersJson = "[]"
        val vm = newViewModel()
        assertTrue("nothing is known before the first read", vm.uiState.value.isFindingPeers)
        vm.started()
        recoveryLifetime.onStarted()
        settle()
        assertFalse("the first empty read is not offline", vm.uiState.value.isOffline)
        assertTrue("but it is not synced either", vm.uiState.value.isFindingPeers)

        fakeNow += com.rjnr.pocketnode.data.gateway.PeerOutage.STARTUP_GRACE_MS
        // Read again within one short tick, not at the next 15 second balance retry.
        scheduler.advanceTimeBy(6_000L)
        settle { vm.uiState.value.isOffline }
        assertTrue(vm.uiState.value.isOffline)
        assertFalse(vm.uiState.value.isFindingPeers)
    }

    /** #657: the label names the block the balance was read at, not how far the sync has got. */
    @Test
    fun `the balance keeps its own block when the sync position is ahead`() {
        val vm = newViewModel()
        vm.started()
        saveAndPaintBalance() // read at block 0x10
        syncPoll(block = 500L)
        settle { vm.uiState.value.balanceAsOfBlock != null }

        assertEquals("500", vm.uiState.value.syncedToBlock)
        assertEquals(16L, vm.uiState.value.balanceAsOfBlock)
    }
}
