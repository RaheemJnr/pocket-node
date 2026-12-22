package com.rjnr.pocketnode.data.restorehint

import com.rjnr.pocketnode.data.storage.RoomSyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncProgressStartStore
import android.content.Context
import androidx.fragment.app.FragmentActivity
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.auth.AuthManager
import com.rjnr.pocketnode.data.crypto.KeystoreEncryptionManager
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.dao.KeyMaterialDao
import com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity
import com.rjnr.pocketnode.data.database.entity.SyncProgressEntity
import com.rjnr.pocketnode.data.database.entity.TransactionEntity
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import com.rjnr.pocketnode.data.gateway.LightClientReadOnly
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.sync.state.ScriptSyncState
import com.rjnr.pocketnode.data.sync.state.SyncRecordStarts
import com.rjnr.pocketnode.data.sync.state.SyncState
import com.rjnr.pocketnode.data.sync.state.SyncStateCache
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.WalletKeyReader
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.robolectric.Robolectric
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * #559: the export reads the right Room rows, and it is gated like the phrase
 * reveal. The phrase is the public BIP-39 test vector.
 */
@RunWith(RobolectricTestRunner::class)
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RestoreHintExporterTest {

    private val words = (List(11) { "abandon" } + "about")
    private val network = NetworkType.TESTNET
    private val tipJson =
        """{"hash":"0xabc","number":"0x1200000","epoch":"0x0","timestamp":"0x0","parent_hash":"0x0",""" +
            """"transactions_root":"0x0","proposals_hash":"0x0","extra_hash":"0x0","dao":"0x0","nonce":"0x0"}"""

    private lateinit var db: AppDatabase
    private lateinit var prefs: WalletPreferences
    private val lightClient = mockk<LightClientReadOnly>()
    private val walletKeyReader = mockk<WalletKeyReader>()
    private val keyMaterialDao = mockk<KeyMaterialDao>()
    private val authManager = mockk<AuthManager>()
    private val encryptionManager = mockk<KeystoreEncryptionManager>()
    private val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
    private val activity = controller.get()

    @Before
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
        prefs = WalletPreferences(context, NoopLogger)
        coEvery { lightClient.getTipHeader() } returns tipJson
    }

    @After
    fun tearDown() { db.close(); Dispatchers.resetMain() }

    private fun exporter() = RestoreHintExporter(
        walletDao = db.walletDao(),
        syncStartStore = SyncProgressStartStore(RoomSyncProgressStore(db.syncProgressDao())),
        transactionDao = db.transactionDao(),
        subAccountCandidateDao = db.subAccountCandidateDao(),
        syncPreferences = prefs,
        lightClient = lightClient,
        walletKeyReader = walletKeyReader,
        json = Json { ignoreUnknownKeys = true },
        logger = NoopLogger, verificationCacheGate = com.rjnr.pocketnode.data.gateway.readyVerificationGate(),
        recordStarts = recordStarts)

    private val syncStateCache = SyncStateCache()
    private val recordStarts = SyncRecordStarts(syncStateCache, NoopLogger)

    private val rawArgs = "0x" + "ab".repeat(20)
    private val rawAddress = AddressUtils.encode(
        Script("0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8", "type", rawArgs),
        network,
    )

    /** A clean sync record read for the lock script with [rawArgs], with [floor]. */
    private fun record(floor: Long) = syncStateCache.recordSuccess(
        SyncState(
            listOf(ScriptSyncState("0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8", "type", rawArgs, "lock", floor, floor, 0L, true, floor, floor)),
            emptyMap(),
        ),
        readAtMs = 0L,
    )

    private fun wallet(id: String, type: String = KeyManager.WALLET_TYPE_MNEMONIC, parent: String? = null, index: Int = 0, active: Boolean = false) =
        WalletEntity(
            walletId = id, name = id, type = type, derivationPath = null, parentWalletId = parent,
            accountIndex = index, isActive = active,
        )

    private fun tx(hash: String, walletId: String, block: Long, net: NetworkType = network) = TransactionEntity(
        txHash = hash, blockNumber = "0x" + block.toString(16), blockHash = "0x0", timestamp = 0L,
        balanceChange = "0x0", direction = "in", fee = "0x0", confirmations = 1, blockTimestampHex = null,
        network = net.name, status = "CONFIRMED", isLocal = false, cachedAt = 0L, walletId = walletId,
    )

    private suspend fun progress(walletId: String, lightStart: Long, net: NetworkType = network) =
        db.syncProgressDao().upsert(SyncProgressEntity(walletId, net.name, lightStart, lightStart + 10, 0L))

    private fun candidate(index: Int, state: String, registeredFrom: Long) = SubAccountCandidateEntity(
        parentWalletId = "root", derivationPath = "m/44'/309'/$index'/0/0", accountIndex = index,
        scriptArgs = "0x$index", state = state, createdAt = 0L, registeredFromBlock = registeredFrom,
    )

    @Test
    fun `a mnemonic wallet exports its root, sub-accounts and discovery`() = runTest {
        val root = wallet("root", active = true)
        db.walletDao().insert(root)
        db.walletDao().insert(wallet("sub2", parent = "root", index = 2))
        db.walletDao().insert(wallet("sub3", parent = "root", index = 3)) // never synced, no prefs
        progress("root", 18_000_000L)
        progress("root", 1L, NetworkType.MAINNET) // other network, ignored
        progress("sub2", 18_400_000L)
        db.transactionDao().insert(tx("0x01", "root", 18_300_000L))
        db.transactionDao().insert(tx("0x02", "root", 18_123_456L))
        db.transactionDao().insert(tx("0x03", "root", 5L, NetworkType.MAINNET)) // other network
        db.transactionDao().insert(tx("0x04", "root", 0L)) // pending, no block
        db.transactionDao().insert(tx("0x05", "sub2", 18_412_345L))
        prefs.setSyncMode(SyncMode.CUSTOM, network, "root")
        prefs.setCustomBlockHeight(17_505_000L, network, "root")
        prefs.setSyncMode(SyncMode.RECENT, network, "sub2")
        db.subAccountCandidateDao().insertAll(
            listOf(
                candidate(2, SubAccountCandidateEntity.STATE_RESTORED, 18_000_000L),
                candidate(4, SubAccountCandidateEntity.STATE_FOUND, 18_000_000L),
                candidate(6, SubAccountCandidateEntity.STATE_EMPTY, 18_000_000L),
                candidate(9, SubAccountCandidateEntity.STATE_PENDING, 0L), // never scanned
                // Chain-axis slot (account 0): not a sub-account.
                SubAccountCandidateEntity("root", "m/44'/309'/0'/1/3", 0, "0xc", SubAccountCandidateEntity.STATE_FOUND, 0L, 1L),
            )
        )

        val payload = exporter().buildPayload(root, network, 18_874_368L, "0xabc", 42L)

        assertEquals(
            RestoreHintPayload(
                network = "TESTNET",
                createdAtMs = 42L,
                tipHeight = 18_874_368L,
                tipHash = "0xabc",
                kind = RestoreHintKind.MNEMONIC,
                accounts = listOf(
                    // min(light start 18,000,000, CUSTOM 17,505,000), rounded down.
                    RestoreHintAccount(0, 17_500_000L, 18_120_000L, "CUSTOM"),
                    // RECENT from tip is 18,674,368, so the light start wins.
                    RestoreHintAccount(2, 18_400_000L, 18_410_000L, "RECENT"),
                    // No progress and no mode of its own: the root's mode-derived start.
                    RestoreHintAccount(3, 17_500_000L, null, "NEW_WALLET"),
                ),
                discovery = RestoreHintDiscovery(found = listOf(2, 4), highestScanned = 6),
            ),
            payload,
        )
    }

    @Test
    fun `coverage drops to the sync record when it starts below the saved light start`() = runTest {
        val root = wallet("raw", type = KeyManager.WALLET_TYPE_RAW_KEY, active = true).copy(testnetAddress = rawAddress)
        db.walletDao().insert(root)
        progress("raw", 18_000_000L) // climbed with each launch before sync diet 3a
        prefs.setSyncMode(SyncMode.RECENT, network, "raw")
        record(floor = 16_239_999L) // covers from 16,240,000

        val payload = exporter().buildPayload(root, network, 19_000_000L, "0x1", 0L)

        assertEquals(16_240_000L, payload.accounts.single().coverageStart)
    }

    @Test
    fun `coverage keeps the saved light start without a record and follows a known record`() = runTest {
        val root = wallet("raw", type = KeyManager.WALLET_TYPE_RAW_KEY, active = true).copy(testnetAddress = rawAddress)
        db.walletDao().insert(root)
        progress("raw", 17_000_000L)
        prefs.setSyncMode(SyncMode.RECENT, network, "raw")

        assertEquals(17_000_000L, exporter().buildPayload(root, network, 19_000_000L, "0x1", 0L).accounts.single().coverageStart)

        // A known record wins even above the saved start: the saved start is only the fallback.
        record(floor = 17_500_000L)
        assertEquals(17_500_000L, exporter().buildPayload(root, network, 19_000_000L, "0x1", 0L).accounts.single().coverageStart)
    }

    @Test
    fun `a raw key wallet exports only index 0 and no discovery`() = runTest {
        val root = wallet("raw", type = KeyManager.WALLET_TYPE_RAW_KEY, active = true)
        db.walletDao().insert(root)
        progress("raw", 17_000_000L)
        prefs.setSyncMode(SyncMode.RECENT, network, "raw")
        db.transactionDao().insert(tx("0x01", "raw", 16_500_000L))

        val payload = exporter().buildPayload(root, network, 19_000_000L, "0x1", 0L)

        assertEquals(RestoreHintKind.RAW_KEY, payload.kind)
        assertEquals(listOf(RestoreHintAccount(0, 17_000_000L, 16_500_000L, "RECENT")), payload.accounts)
        assertEquals(RestoreHintDiscovery(), payload.discovery)
    }

    @Test
    fun `coverage is the mode-derived start when registration rewrote the light start to the resume block`() = runTest {
        // #561 review F1: every registration rewrites lightStartBlockNumber to
        // the block it resumed from, so after a restart it sits near the tip.
        val root = wallet("root", active = true)
        db.walletDao().insert(root)
        db.walletDao().insert(wallet("sub1", parent = "root", index = 1))
        progress("root", 10_000_000L)
        progress("sub1", 11_990_000L) // never opened, empty tx cache
        prefs.setSyncMode(SyncMode.CUSTOM, network, "root")
        prefs.setCustomBlockHeight(5_000_000L, network, "root")
        prefs.setSyncMode(SyncMode.FULL_HISTORY, network, "sub1")

        val payload = exporter().buildPayload(root, network, 12_000_000L, "0x1", 0L)

        assertEquals(listOf(5_000_000L, 0L), payload.accounts.map { it.coverageStart })
    }

    @Test
    fun `exported heights are rounded down to the granularity`() = runTest {
        val root = wallet("root", active = true)
        db.walletDao().insert(root)
        progress("root", 18_123_456L)
        prefs.setSyncMode(SyncMode.NEW_WALLET, network, "root")
        db.transactionDao().insert(tx("0x01", "root", 18_129_999L))

        val account = exporter().buildPayload(root, network, 18_200_000L, "0x1", 0L).accounts.single()

        assertEquals(18_120_000L, account.coverageStart)
        assertEquals(18_120_000L, account.firstActivity)
    }

    @Test
    fun `a key that cannot be read fails the export with the message for its cause`() = runTest {
        db.walletDao().insert(wallet("root", active = true))
        coEvery { keyMaterialDao.getKdfVersion("root") } returns 2
        coEvery { walletKeyReader.readKeyMaterial(activity, "root", any(), any()) } returns
            WalletKeyReader.MaterialResult.NotAvailable(com.rjnr.pocketnode.data.vault.WalletAccessCause.WRONG_PASSPHRASE)

        val result = exporter().export(activity, network)

        assertEquals(RestoreHintExporter.ExportResult.Failed(activity.getString(com.rjnr.pocketnode.R.string.wallet_access_wrong_passphrase)), result)
    }

    @Test
    fun `a key read that throws fails the export with no internal text`() = runTest {
        db.walletDao().insert(wallet("root", active = true))
        coEvery { keyMaterialDao.getKdfVersion("root") } returns 2
        coEvery { walletKeyReader.readKeyMaterial(activity, "root", any(), any()) } throws
            IllegalStateException("no key_material row for root")

        val result = exporter().export(activity, network)

        assertTrue(result is RestoreHintExporter.ExportResult.Failed)
        assertFalse((result as RestoreHintExporter.ExportResult.Failed).reason.contains("key_material"))
    }

    @Test
    fun `a root with no progress row exports coverage 0`() = runTest {
        val root = wallet("root", active = true)
        db.walletDao().insert(root)
        val payload = exporter().buildPayload(root, network, 1L, "0x1", 0L)
        assertEquals(0L, payload.accounts.single().coverageStart)
    }

    @Test
    fun `a V2 export authenticates through the key reader and verifies with the phrase`() = runTest {
        db.walletDao().insert(wallet("root", active = true))
        db.walletDao().insert(wallet("sub1", parent = "root", index = 1, active = false))
        progress("root", 18_000_000L)
        coEvery { keyMaterialDao.getKdfVersion("root") } returns 2
        val key = ByteArray(32) { 5 }
        coEvery { walletKeyReader.readKeyMaterial(activity, "root", any(), any()) } returns
            WalletKeyReader.MaterialResult.Success(key, words.joinToString(" "), "mnemonic", true)

        val result = exporter().export(activity, network, nowMs = 7L)

        assertTrue(result is RestoreHintExporter.ExportResult.Ready)
        result as RestoreHintExporter.ExportResult.Ready
        assertEquals("pocket-node-restore-hint-testnet.json", result.fileName)
        val opened = RestoreHintCodec.open(result.text, RestoreHintSecret.fromMnemonic(words), network)
        assertTrue(opened is RestoreHintOpenResult.Valid)
        assertEquals(0x1200000L, (opened as RestoreHintOpenResult.Valid).payload.tipHeight)
        assertTrue("the private key copy is wiped", key.all { it == 0.toByte() })
        // V2: the BiometricPrompt inside the key reader is the gate; no extra prompt.
        coVerify(exactly = 0) { authManager.authenticateForCipher(any(), any(), any(), any()) }
    }

    @Test
    fun `an export from a sub-account covers its parent`() = runTest {
        db.walletDao().insert(wallet("root"))
        db.walletDao().insert(wallet("sub1", parent = "root", index = 1, active = true))
        progress("root", 18_000_000L)
        progress("sub1", 18_500_000L)
        coEvery { keyMaterialDao.getKdfVersion("root") } returns 2
        coEvery { walletKeyReader.readKeyMaterial(activity, "root", any(), any()) } returns
            WalletKeyReader.MaterialResult.Success(ByteArray(32), words.joinToString(" "), "mnemonic", true)

        val result = exporter().export(activity, network) as RestoreHintExporter.ExportResult.Ready
        val payload = (RestoreHintCodec.open(result.text, RestoreHintSecret.fromMnemonic(words), network)
            as RestoreHintOpenResult.Valid).payload
        assertEquals(listOf(0, 1), payload.accounts.map { it.index })
    }

    @Test
    fun `export uses central passphrase capable reader without device lock`() = runTest {
        db.walletDao().insert(wallet("root", active = true))
        every { authManager.isBiometricEnrolled() } returns false
        every { authManager.hasDeviceCredential() } returns false
        val key = ByteArray(32) { 5 }
        coEvery { walletKeyReader.readKeyMaterial(activity, "root", any(), any()) } returns
            WalletKeyReader.MaterialResult.Success(key, words.joinToString(" "), "mnemonic", true)
        val result = exporter().export(activity, network)
        assertTrue(result is RestoreHintExporter.ExportResult.Ready)
        assertTrue(key.all { it == 0.toByte() })
    }

    @Test
    fun `cancelled central authentication aborts export`() = runTest {
        db.walletDao().insert(wallet("root", active = true))
        coEvery { walletKeyReader.readKeyMaterial(activity, "root", any(), any()) } returns WalletKeyReader.MaterialResult.Cancelled
        assertEquals(RestoreHintExporter.ExportResult.Cancelled, exporter().export(activity, network))
    }

    @Test
    fun `wallet change during authentication discards export and owned key`() = runTest {
        db.walletDao().insert(wallet("root", active = true))
        coEvery { keyMaterialDao.getKdfVersion("root") } returns 2
        val key = ByteArray(32) { 5 }
        coEvery { walletKeyReader.readKeyMaterial(activity, "root", any(), any()) } coAnswers {
            db.walletDao().deactivateAll()
            db.walletDao().insert(wallet("other", active = true))
            WalletKeyReader.MaterialResult.Success(key, words.joinToString(" "), "mnemonic", true)
        }
        assertTrue(exporter().export(activity, network) is RestoreHintExporter.ExportResult.Failed)
        assertTrue(key.all { it == 0.toByte() })
    }

    @Test
    fun `no tip means no export`() = runTest {
        db.walletDao().insert(wallet("root", active = true))
        coEvery { lightClient.getTipHeader() } returns null
        assertEquals(RestoreHintExporter.ExportResult.NoTip, exporter().export(activity, network))
    }
    @Test fun `stop resume during authenticated identity read wipes key and cannot resume export`() = runTest {
        val wallets = mockk<com.rjnr.pocketnode.data.database.dao.WalletDao>()
        val root = wallet("raw", type = "raw_key", active = true)
        val key = ByteArray(32) { 1 }
        val entered = CompletableDeferred<Unit>()
        var reads = 0
        coEvery { wallets.getActive() } coAnswers {
            if (++reads > 1) { entered.complete(Unit); awaitCancellation() } else root
        }
        coEvery { walletKeyReader.readKeyMaterial(activity, "raw", any(), any()) } returns
            WalletKeyReader.MaterialResult.Success(key, null, "raw_key", false)
        val exporter = RestoreHintExporter(wallets, SyncProgressStartStore(RoomSyncProgressStore(db.syncProgressDao())), db.transactionDao(), db.subAccountCandidateDao(),
            prefs, lightClient, walletKeyReader, Json { ignoreUnknownKeys = true }, NoopLogger, verificationCacheGate = com.rjnr.pocketnode.data.gateway.readyVerificationGate(),
            recordStarts = recordStarts)
        val running = launch { exporter.export(activity, network) }
        entered.await(); controller.pause().stop(); controller.start().resume(); runCurrent()
        try { assertTrue(running.isCancelled); running.join(); assertTrue(key.all { it == 0.toByte() }) }
        finally { running.cancelAndJoin() }
    }

}
