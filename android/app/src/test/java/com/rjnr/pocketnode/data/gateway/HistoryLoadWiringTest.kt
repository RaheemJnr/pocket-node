package com.rjnr.pocketnode.data.gateway

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import com.rjnr.pocketnode.data.gateway.models.CellInput
import com.rjnr.pocketnode.data.gateway.models.CellOutput
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniTransactionView
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.MnemonicManager
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import com.rjnr.pocketnode.ui.screens.activity.ActivityViewModel
import com.rjnr.pocketnode.ui.util.UiMessage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The history load's wiring in [GatewayRepository.getTransactions] and the
 * Activity screen state that reads it (Home out-of-memory fix):
 * one shared load per wallet, a wallet switch never walks or caches the wrong
 * wallet, and a failed load shows fixed text.
 *
 * A real repository and ledger reader over a recording light client and a
 * recording transaction store.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class HistoryLoadWiringTest {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private lateinit var db: AppDatabase
    private lateinit var prefs: WalletPreferences
    private lateinit var gateway: GatewayRepository
    private val store = mockk<TransactionStore>(relaxed = true)
    private val api = mockk<LightClientApi>(relaxed = true)

    /** The search keys the light client was asked to walk, in order. */
    private val walked = CopyOnWriteArrayList<String>()
    private var walkGate: CountDownLatch? = null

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

    /** One history page holding a single transaction named after the wallet whose script was walked. */
    private fun pageFor(searchKeyJson: String): String {
        val owner = if (searchKeyJson.contains("aa".repeat(20))) "aa" else "bb"
        val lock = script(owner)
        val tx = JniTransactionView(
            hash = "0x" + owner.repeat(32), version = "0x0", cellDeps = emptyList(), headerDeps = emptyList(),
            inputs = listOf(CellInput("0x0", OutPoint("0x" + "01".repeat(32), "0x0"))),
            outputs = listOf(CellOutput("0x" + 6_100_000_000L.toString(16), lock)),
            outputsData = listOf("0x"), witnesses = listOf("0x"),
        )
        val page = JniPagination(
            listOf(JniTxWithCell(tx, "0x1", "0x0", "0x0", "output", "0x" + 6_100_000_000L.toString(16))),
            "",
        )
        return json.encodeToString(page)
    }

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        prefs = WalletPreferences(context, NoopLogger)
        prefs.setSyncStrategy(SyncStrategy.ALL_WALLETS)
        runBlocking {
            db.walletDao().insert(entity("A", "aa", true))
            db.walletDao().insert(entity("B", "bb", false))
        }
        prefs.setActiveWalletId("A")

        every { api.getTransactions(any(), any(), any(), any()) } answers {
            val key = firstArg<String>()
            walked += key
            walkGate?.let { check(it.await(10, TimeUnit.SECONDS)) { "walk gate never released" } }
            pageFor(key)
        }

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
        every { nodeLifecycle.isSwitchingNetwork } returns MutableStateFlow(false)
        coEvery { nodeLifecycle.awaitNodeReady() } returns true
        val startupReachedNode = CompletableDeferred<Unit>()
        coEvery { nodeLifecycle.initializeNode(any(), any()) } answers { startupReachedNode.complete(Unit) }
        val coordinator = mockk<SyncCoordinator>(relaxed = true)
        every { coordinator.registeredActiveWalletId } returns null
        val syncEngine = mockk<SyncEngine>(relaxed = true)
        every { syncEngine.syncProgress } returns MutableStateFlow(SyncProgress())
        val realCache = CacheManager(db.transactionDao(), db.balanceCacheDao(), NoopLogger, readyVerificationGate())
        gateway = testGatewayRepository(
            db = db, appDatabase = db, walletPreferences = prefs, cacheManager = realCache,
            nodeLifecycle = nodeLifecycle, keyManager = keyManager, syncCoordinator = coordinator,
            syncEngine = syncEngine, lightClient = mockk(relaxed = true),
            ledgerReader = LedgerReader(
                lightClient = api,
                balanceCache = com.rjnr.pocketnode.data.storage.RoomBalanceCache(realCache),
                transactionStore = store,
                headerCache = mockk(relaxed = true),
                walletRegistry = mockk(relaxed = true),
                candidates = mockk(relaxed = true),
                syncPreferences = prefs,
                uiPreferences = prefs,
                json = json,
                logger = NoopLogger,
            ),
        )
        runBlocking { withTimeout(10_000) { startupReachedNode.await() } }
        runBlocking { gateway.onActiveWalletChanged(entity("A", "aa", true)) }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        db.close()
    }

    private suspend fun switchToB() = gateway.onActiveWalletChanged(entity("B", "bb", true)).also { prefs.setActiveWalletId("B") }

    /** Home and Activity asking at once run ONE walk and cache once. */
    @Test
    fun `two concurrent history loads for one wallet run one walk`() = runBlocking {
        val gate = CountDownLatch(1)
        walkGate = gate
        val first = async(Dispatchers.Default) { gateway.getTransactions() }
        withTimeout(10_000) { while (walked.isEmpty()) delay(10) }
        val second = async(Dispatchers.Default) { gateway.getTransactions() }
        delay(300)
        gate.countDown()

        first.await()
        second.await()
        assertEquals("one walk for both callers", 1, walked.size)
        coVerify(exactly = 1) { store.cacheTransactions(any(), any(), walletId = "A") }
    }

    /** A switch between two asks must not hand wallet B the walk that was started for A. */
    @Test
    fun `a wallet switch between two loads walks each wallet with its own script`() = runBlocking {
        val gate = CountDownLatch(1)
        walkGate = gate
        val forA = async(Dispatchers.Default) { gateway.getTransactions() }
        withTimeout(10_000) { while (walked.isEmpty()) delay(10) }
        switchToB()
        val forB = async(Dispatchers.Default) { gateway.getTransactions() }
        withTimeout(10_000) { while (walked.size < 2) delay(10) }
        gate.countDown()

        forA.await()
        forB.await()
        assertEquals(2, walked.size)
        assertTrue("first walk is wallet A's script", walked[0].contains("aa".repeat(20)))
        assertTrue("second walk is wallet B's script", walked[1].contains("bb".repeat(20)))
    }

    /**
     * The dispatch gap: A's load is queued, the user switches to B, then it runs. It must
     * still walk A's script, and must never put B's rows (or anything) in A's cache.
     */
    @Test
    fun `a switch during an in-flight load leaves the first wallet's cache with its own rows only`() = runBlocking {
        val loadStarted = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        gateway.beforeHistoryLoad = { loadStarted.complete(Unit); release.await() }

        val forA = async(Dispatchers.Default) { gateway.getTransactions() }
        withTimeout(10_000) { loadStarted.await() }
        switchToB()
        release.complete(Unit)
        forA.await()

        assertEquals(1, walked.size)
        assertTrue("walked wallet A's script, not B's", walked[0].contains("aa".repeat(20)))
        // B's transaction is never written under A.
        coVerify(exactly = 0) {
            store.cacheTransactions(match { rows -> rows.any { it.txHash == "0x" + "bb".repeat(32) } }, any(), walletId = "A")
        }
        // A switched-away wallet's cache is not written after the fact at all.
        coVerify(exactly = 0) { store.cacheTransactions(any(), any(), walletId = "A") }
    }

    /** A failed Activity load is fixed text on its own field, never the exception message. */
    @Test
    fun `a failed Activity load shows fixed text and keeps action errors separate`() = runBlocking {
        // The reader has no wallet script to walk: its failure carries the message "No wallet".
        gateway.onActiveWalletChanged(entity("A", "aa", true))
        every { api.getTransactions(any(), any(), any(), any()) } returns null
        val vm = ActivityViewModel(
            repository = gateway,
            transactionDao = db.transactionDao(),
            pendingBroadcastDao = db.pendingBroadcastDao(),
            appStatePreferences = prefs,
            uiPreferences = prefs,
            logger = NoopLogger,
            walletRepository = mockk(relaxed = true),
            verificationCacheGate = readyVerificationGate(),
        )
        withTimeout(10_000) { while (vm.uiState.value.loadError == null) delay(10) }

        val loadError = vm.uiState.value.loadError as UiMessage.Resource
        assertEquals(R.string.vm_error_load_transactions_failed, loadError.id)
        assertTrue("no args, so no exception text can reach the screen", loadError.args.isEmpty())
        assertNull("a load failure is not an action error", vm.uiState.value.error)
    }
}
