package com.rjnr.pocketnode.data.gateway

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.SyncPreferences
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.entity.DaoCellEntity
import com.rjnr.pocketnode.data.database.entity.SyncProgressEntity
import com.rjnr.pocketnode.data.database.entity.TransactionEntity
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import com.rjnr.pocketnode.data.gateway.models.CellInput
import com.rjnr.pocketnode.data.gateway.models.CellOutput
import com.rjnr.pocketnode.data.gateway.models.JniFetchTransactionResponse
import com.rjnr.pocketnode.data.gateway.models.JniTransactionView
import com.rjnr.pocketnode.data.gateway.models.JniTransactionWithStatus
import com.rjnr.pocketnode.data.gateway.models.JniTxStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.storage.SyncProgressStore
import com.rjnr.pocketnode.data.sync.state.ScriptSyncState
import com.rjnr.pocketnode.data.storage.EmptyTransactionStore
import com.rjnr.pocketnode.data.storage.RoomSyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncProgressStartStore
import com.rjnr.pocketnode.data.sync.state.SyncPositions
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.storage.WalletRegistry
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 1.8.7.1 hotfix: part B keeps each wallet's own start across a verification
 * handoff (the 1.8.6 -> 1.8.7.1 upgrade), part A offers a one-time scan to
 * wallets the 1.8.6 -> 1.8.7 upgrade already restarted at the tip.
 */
@RunWith(RobolectricTestRunner::class)
class UpgradeRescanTest {
    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private val modes = mutableMapOf<String, SyncMode>()
    private val heights = mutableMapOf<String, Long>()
    private val prefs: SyncPreferences = mockk(relaxed = true) {
        every { getSyncMode(any(), any()) } answers { modes[secondArg<String?>()] ?: SyncMode.NEW_WALLET }
        every { getCustomBlockHeight(any(), any()) } answers { heights[secondArg<String?>()] }
        every { getSyncStrategy() } returns SyncStrategy.ALL_WALLETS
    }

    private fun client(token: String = "a".repeat(32)): LightClientApi = mockk {
        every { callRpc("get_verification_epoch") } returns """{"result":{"version":1,"generation":"$token"}}"""
    }

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("verified_chain_cache", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(UpgradeRescanFlags.PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }

    @After fun close() = db.close()

    private fun script(byte: String) = Script(
        codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
        hashType = "type",
        args = "0x" + byte.repeat(20),
    )

    private suspend fun wallet(id: String, byte: String, mode: SyncMode, createdAt: Long = 0L) {
        val s = script(byte)
        db.walletDao().insert(
            WalletEntity(
                walletId = id, name = id, type = "mnemonic", derivationPath = null, parentWalletId = null,
                mainnetAddress = AddressUtils.encode(s, NetworkType.MAINNET),
                testnetAddress = AddressUtils.encode(s, NetworkType.TESTNET),
                createdAt = createdAt, lastActiveAt = 1L,
            )
        )
        modes[id] = mode
    }

    // Default cachedAt: a walk after 1.7.8 (the full history walk), as a 1.8.6 cache is.
    private suspend fun tx(hash: String, walletId: String, block: Long, status: String = "CONFIRMED", timestamp: Long = 0L, cachedAt: Long = UPGRADE_FULL_WALK_SINCE_MS + 86_400_000L) =
        db.transactionDao().insert(
            TransactionEntity(hash, "0x${block.toString(16)}", "0xhash", timestamp, "100", "in", "0x0", 10,
                "0x1", "TESTNET", status, false, cachedAt, walletId)
        )

    private fun hex(block: Long) = "\"block_number\":\"0x${block.toString(16)}\""

    // ---- Pure: part B own start ----

    @Test fun `own start is the earliest evidence minus the margin`() {
        assertEquals(4_000L, upgradeOwnStart(9_000L, 5_000L, null, SyncMode.NEW_WALLET, null))
        assertEquals(2_000L, upgradeOwnStart(9_000L, 5_000L, 3_000L, SyncMode.RECENT, null))
        assertEquals(800L, upgradeOwnStart(800L, 5_000L, null, SyncMode.NEW_WALLET, null))
    }

    @Test fun `own start floors at zero and honours tip-free mode starts`() {
        assertEquals(0L, upgradeOwnStart(9_000L, 400L, null, SyncMode.NEW_WALLET, null))
        assertEquals(0L, upgradeOwnStart(9_000L, 5_000L, null, SyncMode.FULL_HISTORY, null))
        assertEquals(1_500L, upgradeOwnStart(9_000L, 5_000L, null, SyncMode.CUSTOM, 1_500L))
    }

    @Test fun `own start is null without any evidence`() {
        assertNull(upgradeOwnStart(null, null, null, SyncMode.FULL_HISTORY, null))
        assertNull(upgradeOwnStart(null, null, null, SyncMode.CUSTOM, 1_500L))
    }

    @Test fun `genesis own start outside full history is saved as block 1`() {
        assertEquals(1L, ownStartSavedBlock(0L, SyncMode.NEW_WALLET))
        assertEquals(0L, ownStartSavedBlock(0L, SyncMode.FULL_HISTORY))
        assertEquals(4_000L, ownStartSavedBlock(4_000L, SyncMode.RECENT))
    }

    // ---- Part B: handoff keeps each wallet's own start ----

    /** DB as 1.8.6 left it (schema 20 after the Room migrations): no applied generation. */
    private suspend fun seed186() {
        wallet("new", "aa", SyncMode.NEW_WALLET)
        wallet("recent", "bb", SyncMode.RECENT)
        wallet("full", "cc", SyncMode.FULL_HISTORY)
        wallet("empty", "dd", SyncMode.NEW_WALLET)
        db.syncProgressDao().upsert(SyncProgressEntity("new", "TESTNET", 19_000_000, 19_100_000, 1))
        db.syncProgressDao().upsert(SyncProgressEntity("recent", "TESTNET", 18_900_000, 19_100_000, 1))
        db.syncProgressDao().upsert(SyncProgressEntity("full", "TESTNET", 19_050_000, 19_100_000, 1))
        tx("n1", "new", 18_500_000)
        tx("n2", "new", 18_700_000)
        tx("r1", "recent", 18_950_000)
        tx("f1", "full", 3_000_000)
        db.daoCellDao().upsert(
            DaoCellEntity(
                txHash = "d1", index = "0x0", capacity = 10_000_000_000, status = "DEPOSITED",
                depositBlockNumber = 18_800_000, depositBlockHash = "0xb", depositEpochHex = null,
                withdrawBlockNumber = null, withdrawBlockHash = null, withdrawEpochHex = null,
                compensation = 0, unlockEpochHex = null, depositTimestamp = 0, network = "TESTNET",
                lastUpdatedAt = 1, walletId = "recent",
            )
        )
    }

    @Test fun `handoff seeds every wallet's own start instead of dropping sync progress`() = runTest {
        seed186()
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(), NetworkType.TESTNET)
        val rows = db.syncProgressDao().getAllForNetwork("TESTNET").associateBy { it.walletId }
        assertEquals(18_499_000L, rows.getValue("new").localSavedBlockNumber)
        assertEquals(18_499_000L, rows.getValue("new").lightStartBlockNumber)
        // DAO deposit at 18.8M is older than the RECENT wallet's only tx.
        assertEquals(18_799_000L, rows.getValue("recent").localSavedBlockNumber)
        assertEquals(0L, rows.getValue("full").localSavedBlockNumber)
        // No history and no previous row: registration keeps using the mode start.
        assertNull(rows["empty"])
        // History is still quarantined: the native cells are re-verified, not trusted.
        assertEquals("UNVERIFIED", db.transactionDao().getByTxHash("n1")!!.status)
        assertEquals("0x0", db.transactionDao().getByTxHash("n1")!!.blockNumber)
        // Clean 1.8.6 data: the seeded wallets owe the background proof
        // (not done yet, no banner); genesis and no-history wallets are done.
        val flags = UpgradeRescanFlags(context)
        assertFalse(flags.isDone("new", "TESTNET"))
        assertEquals(18_499_000L, flags.proofSeed("new", "TESTNET"))
        assertEquals(18_799_000L, flags.proofSeed("recent", "TESTNET"))
        assertTrue(flags.isDone("full", "TESTNET"))
        assertTrue(flags.isDone("empty", "TESTNET"))
        // Caches written by a full walk keep the proof path.
        assertFalse(flags.needsFullHistory("new", "TESTNET"))
        assertFalse(flags.needsFullHistory("recent", "TESTNET"))
    }

    /**
     * Sync diet step 4 (K3): a resync zeroes the saved point and nothing raises
     * it again, so 0 means "unknown". The handoff keeps a New wallet or Recent
     * wallet at its start choice, never genesis; Full history stays at 0.
     */
    @Test fun `a zero saved point is unknown and never pulls the handoff to genesis`() = runTest {
        wallet("new", "aa", SyncMode.NEW_WALLET)
        wallet("recent", "bb", SyncMode.RECENT)
        wallet("full", "cc", SyncMode.FULL_HISTORY)
        db.syncProgressDao().upsert(SyncProgressEntity("new", "TESTNET", 19_000_000, 0, 1))
        db.syncProgressDao().upsert(SyncProgressEntity("recent", "TESTNET", 18_900_000, 0, 1))
        db.syncProgressDao().upsert(SyncProgressEntity("full", "TESTNET", 0, 0, 1))
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(), NetworkType.TESTNET)
        val rows = db.syncProgressDao().getAllForNetwork("TESTNET").associateBy { it.walletId }
        assertEquals(19_000_000L, rows.getValue("new").lightStartBlockNumber)
        assertEquals(18_900_000L, rows.getValue("recent").lightStartBlockNumber)
        assertEquals(0L, rows.getValue("full").lightStartBlockNumber)
        val flags = UpgradeRescanFlags(context)
        assertEquals(19_000_000L, flags.proofSeed("new", "TESTNET"))
        assertEquals(18_900_000L, flags.proofSeed("recent", "TESTNET"))
    }

    // Round 9 (N3): a handoff that crashed after the Room commit and before the
    // generation write is retried; the retry must not erase the first pass's proof seed.
    @Test fun `a crash retry of the handoff keeps the proof seed`() = runTest {
        seed186()
        val gate = VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs)
        val commit = gate.writeGeneration
        gate.writeGeneration = { _, _ -> false }
        try { gate.reconcile(client(), NetworkType.TESTNET); fail("accepted failed commit") } catch (_: IllegalStateException) { }
        val flags = UpgradeRescanFlags(context)
        assertEquals(18_499_000L, flags.proofSeed("new", "TESTNET"))
        gate.writeGeneration = commit
        gate.reconcile(client(), NetworkType.TESTNET)
        assertEquals(18_499_000L, flags.proofSeed("new", "TESTNET"))
        assertEquals(18_799_000L, flags.proofSeed("recent", "TESTNET"))
        assertFalse(flags.needsFullHistory("new", "TESTNET"))
        assertTrue(gate.isReady("TESTNET"))
    }

    @Test fun `a pre-1_7_8 cache at the handoff requires full history and is never marked done`() = runTest {
        seed186()
        // The new wallet's rows were last written before the full walk existed.
        for (hash in listOf("n1", "n2")) {
            db.transactionDao().updateStatusOnly(hash, "CONFIRMED", cachedAt = UPGRADE_FULL_WALK_SINCE_MS - 1)
        }
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(), NetworkType.TESTNET)
        val flags = UpgradeRescanFlags(context)
        assertTrue(flags.needsFullHistory("new", "TESTNET"))
        assertNull(flags.proofSeed("new", "TESTNET"))
        // The seeded rescan refreshes the rows; the background proof must not run on them.
        db.syncProgressDao().upsert(SyncProgressEntity("new", "TESTNET", tip - 50, tip, 1))
        db.transactionDao().updateStatusOnly("n1", "CONFIRMED", cachedAt = tipTs)
        every { light.fetchTransaction(any()) } answers { committed("0xb6") }
        every { light.fetchHeader("0xb6") } returns header(18_600_000L)
        advisor().runBackgroundChecks("new", NetworkType.TESTNET, tip)
        assertFalse(flags.isDone("new", "TESTNET"))
        assertTrue(offered("new"))
        assertEquals(UpgradeScanPlan.FullHistory, advisor().planScan("new", NetworkType.TESTNET))
        // The recent wallet's cache was a full walk: its proof is still owed.
        assertEquals(18_799_000L, flags.proofSeed("recent", "TESTNET"))
    }

    @Test fun `a second handoff over quarantined history neither moves the start up nor marks it done`() = runTest {
        wallet("new", "aa", SyncMode.NEW_WALLET)
        db.syncProgressDao().upsert(SyncProgressEntity("new", "TESTNET", 19_000_000, 19_100_000, 1))
        tx("n1", "new", 0, status = "UNVERIFIED")
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client("b".repeat(32)), NetworkType.TESTNET)
        assertEquals(19_000_000L, db.syncProgressDao().get("new", "TESTNET")!!.localSavedBlockNumber)
        assertFalse(UpgradeRescanFlags(context).isDone("new", "TESTNET"))
    }

    @Test fun `registration after the handoff requests each wallet's own start`() = runTest {
        seed186()
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(), NetworkType.TESTNET)

        val sent = mutableListOf<String>()
        val light = mockk<LightClientApi>(relaxed = true) {
            every { getTipHeader() } returns """{"hash":"0x1","number":"0x${19_200_000L.toString(16)}","epoch":"0x0",
                |"timestamp":"0x1","parent_hash":"0x0","transactions_root":"0x0","proposals_hash":"0x0",
                |"extra_hash":"0x0","dao":"0x0","nonce":"0x0"}""".trimMargin()
            every { getScripts() } returns "[]"
            every { setScripts(any(), any()) } answers { sent += firstArg<String>(); true }
        }
        val registry = object : WalletRegistry {
            override suspend fun allWallets() = db.walletDao().getAll()
                .filter { it.walletId != "empty" }
                .map { WalletRecord(it.walletId, it.mainnetAddress, it.testnetAddress, it.lastActiveAt) }
        }
        val coordinator = SyncCoordinator(
            walletRegistry = registry,
            // Reads the real rows (the legacy saved point is the resume
            // source here: no record, no cursor); writes stay no-ops.
            syncProgressStore = mockk<SyncProgressStore>(relaxed = true) {
                coEvery { updateLightStart(any(), any(), any(), any()) } returns 1
                coEvery { getAllForNetwork(any()) } coAnswers {
                    RoomSyncProgressStore(db.syncProgressDao()).getAllForNetwork(firstArg())
                }
            },
            subAccountCandidateStore = mockk(relaxed = true),
            transactionStore = mockk(relaxed = true),
            lightClient = light,
            syncPreferences = prefs,
            json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
            logger = NoopLogger,
        )
        coordinator.registerAllWalletScripts(
            SyncCoordinator.SyncContext(
                network = NetworkType.TESTNET,
                activeWalletId = "new",
                awaitNodeReady = { true },
                // GatewayRepository.getWalletSyncBlock: the saved row, else 0.
                getWalletSyncBlock = { db.syncProgressDao().get(it, "TESTNET")?.localSavedBlockNumber ?: 0L },
                onScriptsRegistered = {},
            )
        )
        val payload = sent.single()
        assertTrue(payload, payload.contains(hex(18_499_000L)))
        assertTrue(payload, payload.contains(hex(18_799_000L)))
        assertTrue(payload, payload.contains(hex(0L)))
        // The 1.8.7 behaviour this replaces: NEW_WALLET at the tip.
        assertFalse(payload, payload.contains(hex(19_200_000L)))
    }

    // ---- Part A: detection on a post-1.8.7 database ----

    private val tip = 19_200_000L
    private val tipTs = 1_800_000_000_000L
    private val day = 86_400_000L

    private val light = mockk<LightClientApi>(relaxed = true)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    /** The record a fresh `get_sync_state` read answers with; null: none. */
    private var freshRecord: ScriptSyncState? = null
    private val positionsLight = mockk<LightClientApi>(relaxed = true) {
        every { callRpc(any()) } answers { syncStateResponse(freshRecord) }
        every { getScripts() } returns "[]"
    }

    private fun positions(): SyncPositions {
        val store = RoomSyncProgressStore(db.syncProgressDao())
        return SyncPositions(
            positionsLight, store, SyncProgressStartStore(store), EmptyTransactionStore, null, NoopLogger,
            EmptyCoroutineContext,
        )
    }

    private fun jsonHex(n: Long?) = if (n == null) "null" else "\"0x${n.toString(16)}\""

    private fun syncStateResponse(r: ScriptSyncState?): String {
        val scripts = if (r == null) "" else
            """{"script":{"code_hash":"${r.codeHash}","hash_type":"${r.hashType}","args":"${r.args}"},""" +
                """"script_type":"${r.scriptType}","floor":${jsonHex(r.floor)},"synced_to":${jsonHex(r.syncedTo)},""" +
                """"tip":${jsonHex(r.tip)},"ready_for_send":null,"legacy_cursor":null,"legacy_floor":null}"""
        return """{"jsonrpc":"2.0","id":1,"result":{"scripts":[$scripts],"divergences":{}}}"""
    }

    private fun advisor() = UpgradeRescanAdvisor(context, db, prefs, light, json, positions()).apply {
        // Virtual time: delays and the budget run on the test scheduler.
        lookupContext = EmptyCoroutineContext
    }
    private suspend fun offered(walletId: String = "w") = advisor().shouldOffer(walletId, NetworkType.TESTNET, tip, tipTs)

    /** What the 1.8.7 reconcile plus a NEW_WALLET restart at the tip leave behind. */
    private suspend fun seed187(mode: SyncMode = SyncMode.NEW_WALLET) {
        wallet("w", "aa", mode, createdAt = tipTs - 90 * day)
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", tip - 50, tip, 1))
        tx("old", "w", 0, status = "UNVERIFIED", cachedAt = tipTs - 30 * day)
    }

    @Test fun `NEW_WALLET restarted at the tip with older unverified rows gets the banner`() = runTest {
        seed187()
        assertTrue(offered())
    }

    @Test fun `RECENT wallet with rows left below its window gets the banner`() = runTest {
        seed187(SyncMode.RECENT)
        assertTrue(offered())
    }

    @Test fun `completed full history rescan with a leftover unverified row gets no banner`() = runTest {
        seed187(SyncMode.FULL_HISTORY)
        // Synced from 0; the row is stale (e.g. no longer on chain), not hidden.
        assertFalse(offered())
    }

    @Test fun `custom start that covered the rows gets no banner, one above them does`() = runTest {
        wallet("w", "aa", SyncMode.CUSTOM, createdAt = tipTs - 90 * day)
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", tip - 50, tip, 1))
        // Last written by 1.8.6 five days ago: its block is at most ~14,400 below the tip.
        tx("old", "w", 0, status = "UNVERIFIED", cachedAt = tipTs - 5 * day)
        heights["w"] = tip - 1_000_000L
        assertFalse(offered())
        heights["w"] = tip - 100L
        assertTrue(offered())
    }

    @Test fun `leftover rule per mode`() {
        assertFalse(leftoverBelowStart(SyncMode.FULL_HISTORY, null, listOf(1L), listOf(1L), tip, tipTs))
        assertTrue(leftoverBelowStart(SyncMode.NEW_WALLET, null, emptyList(), emptyList(), tip, tipTs))
        assertTrue(leftoverBelowStart(SyncMode.CUSTOM, 5_000L, emptyList(), listOf(4_000L), tip, tipTs))
        assertFalse(leftoverBelowStart(SyncMode.CUSTOM, 5_000L, emptyList(), listOf(6_000L), tip, tipTs))
        // 30 s blocks: one day back is at most 2,880 blocks below the tip.
        assertEquals(tip - 2_880L, optimisticBlockAt(tip, tipTs, tipTs - day))
    }

    @Test fun `fresh install is never offered a scan`() = runTest {
        wallet("w", "aa", SyncMode.NEW_WALLET, createdAt = tipTs - day)
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", tip - 50, tip, 1))
        tx("new", "w", tip - 10)
        assertFalse(offered())
    }

    @Test fun `no offer while the scan is still catching up`() = runTest {
        seed187()
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", 18_000_000, 18_500_000, 1))
        assertFalse(offered())
    }

    // ---- Synced near the tip: the light client's record, else the saved block ----

    /** Makes a fresh sync record read answer with this record for [walletId]'s lock. */
    private suspend fun record(walletId: String, floor: Long? = 1L, syncedTo: Long? = tip) {
        val wallet = db.walletDao().getById(walletId)!!
        val args = WalletDerivation.lockScriptFromAddress(wallet.testnetAddress).args
        freshRecord = ScriptSyncState(Script.SECP256K1_CODE_HASH, "type", args, "lock", floor, syncedTo, tip, null, null, null)
    }

    @Test fun `banner offered when the record is near the tip even if the saved block is far behind`() = runTest {
        seed187()
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", 18_000_000, 18_500_000, 1))
        assertFalse(offered())
        record("w", syncedTo = tip - 50)
        assertTrue(offered())
    }

    @Test fun `banner not offered when the record is far behind even if the saved block is near the tip`() = runTest {
        seed187()
        assertTrue(offered())
        record("w", syncedTo = 18_500_000)
        assertFalse(offered())
    }

    @Test fun `banner falls back to the saved block with no record`() = runTest {
        seed187()
        assertTrue(offered())
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", 18_000_000, 18_500_000, 1))
        assertFalse(offered())
    }

    @Test fun `banner falls back to the saved block when the record has no floor or no synced to`() = runTest {
        seed187()
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", 18_000_000, 18_500_000, 1))
        record("w", floor = null, syncedTo = tip)
        assertFalse("a record without a floor is not proven", offered())
        record("w", floor = 1L, syncedTo = null)
        assertFalse("a record without a synced to is not proven", offered())
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", tip - 50, tip, 1))
        record("w", floor = null, syncedTo = 18_500_000)
        assertTrue("the saved block near the tip still counts", offered())
    }

    @Test fun `the done flag hides the offer`() = runTest {
        seed187()
        assertTrue(offered())
        UpgradeRescanFlags(context).markDone("w", "TESTNET")
        assertFalse(offered())
    }

    @Test fun `not now hides the offer across launches for a week, then it comes back`() = runTest {
        seed187()
        var now = 1_900_000_000_000L
        fun launch() = advisor().apply { nowMs = { now } }
        val first = launch()
        first.snooze("w", NetworkType.TESTNET)
        assertFalse(first.shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
        // A new launch (a new advisor) the next day: still hidden.
        now += day
        assertFalse(launch().shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
        // Just before the week is up, and just after.
        now += 6 * day - 1
        assertFalse(launch().shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
        now += 1
        assertTrue(launch().shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
    }

    @Test fun `not now on one wallet or network does not hide the offer on another`() = runTest {
        seed187()
        val advisor = advisor()
        advisor.snooze("other", NetworkType.TESTNET)
        advisor.snooze("w", NetworkType.MAINNET)
        assertTrue(advisor.shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
    }

    @Test fun `a clock set back never leaves the offer hidden for more than a week from then`() = runTest {
        seed187()
        var now = 1_900_000_000_000L
        fun launch() = advisor().apply { nowMs = { now } }
        launch().snooze("w", NetworkType.TESTNET)
        // The clock jumps back a year: the saved end is now far more than a week away.
        now -= 365 * day
        assertTrue(launch().shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
    }

    @Test fun `a pause ended by the clock check does not come back when the clock is fixed`() = runTest {
        seed187()
        var now = 1_900_000_000_000L
        fun launch() = advisor().apply { nowMs = { now } }
        launch().snooze("w", NetworkType.TESTNET)
        // Set back a day: the saved end is eight days away, so the pause is over.
        now -= day
        assertTrue(launch().shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
        // The clock is put right again: the old end would be seven days away. No new tap, still offered.
        now += day
        assertTrue(launch().shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
        assertEquals(0L, UpgradeRescanFlags(context).snoozedUntil("w", "TESTNET"))
    }

    @Test fun `a pause that ran out is removed and a new not now starts a new week`() = runTest {
        seed187()
        var now = 1_900_000_000_000L
        fun launch() = advisor().apply { nowMs = { now } }
        launch().snooze("w", NetworkType.TESTNET)
        now += 7 * day
        assertTrue(launch().shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
        assertEquals(0L, UpgradeRescanFlags(context).snoozedUntil("w", "TESTNET"))
        launch().snooze("w", NetworkType.TESTNET)
        now += 7 * day - 1
        assertFalse(launch().shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
    }

    @Test fun `a new verification handoff forgets not now`() = runTest {
        seed187()
        val advisor = advisor()
        advisor.snooze("w", NetworkType.TESTNET)
        assertFalse(advisor.shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
        UpgradeRescanFlags(context).resetForHandoff("w", "TESTNET")
        assertTrue(advisor.shouldOffer("w", NetworkType.TESTNET, tip, tipTs))
    }

    // ---- Part A: Scan looks up the hidden rows' real blocks ----

    /** A transaction body: [inputs] inputs and [ownOutputs] outputs to the wallet's lock, plus [otherOutputs]. */
    private fun body(hash: String, inputs: Int = 1, ownOutputs: Int = 1, otherOutputs: Int = 1) = JniTransactionView(
        hash = hash, version = "0x0", cellDeps = emptyList(), headerDeps = emptyList(),
        inputs = List(inputs) { CellInput(previousOutput = OutPoint("0x" + "11".repeat(32), "0x${it.toString(16)}")) },
        outputs = List(ownOutputs) { CellOutput("0x1", script("aa")) } +
            List(otherOutputs) { CellOutput("0x1", script("ee")) },
        outputsData = emptyList(), witnesses = emptyList(),
    )

    private fun committed(blockHash: String, hash: String = "0x00", inputs: Int = 1) = json.encodeToString(
        JniFetchTransactionResponse(
            status = "fetched",
            data = JniTransactionWithStatus(transaction = body(hash, inputs), txStatus = JniTxStatus("committed", blockHash)),
        )
    )

    private fun header(block: Long) =
        """{"status":"fetched","data":{"hash":"0x0","number":"0x${block.toString(16)}","epoch":"0x0","timestamp":"0x0",""" +
            """"parent_hash":"0x0","transactions_root":"0x0","proposals_hash":"0x0","extra_hash":"0x0","dao":"0x0","nonce":"0x0"}}"""

    /** Two leftover rows whose transactions sit in blocks 18,500,000 and 18,700,000. */
    private suspend fun seedLookup() {
        seed187()
        tx("older", "w", 0, status = "UNVERIFIED", cachedAt = tipTs - 30 * day)
        every { light.fetchTransaction("old") } returns committed("0xb2")
        every { light.fetchTransaction("older") } returns committed("0xb1")
        every { light.fetchHeader("0xb1") } returns header(18_500_000L)
        every { light.fetchHeader("0xb2") } returns header(18_700_000L)
    }

    private suspend fun plan() = advisor().planScan("w", NetworkType.TESTNET)

    @Test fun `all hashes resolve gives CUSTOM just below the oldest block`() = runTest {
        seedLookup()
        assertEquals(UpgradeScanPlan.FromBlock(18_499_000L), plan())
        assertEquals(18_499_000L, UpgradeRescanFlags(context).planned("w", "TESTNET"))
    }

    // Public #189: with the production lookup context, the native fetches never
    // run on the caller, which in the app is the ViewModel's Main thread.
    @Test fun `lookups never run on the caller thread`() {
        val main = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "fake-main") }
        val onMain = java.util.Collections.synchronizedList(mutableListOf<String>())
        val seen = java.util.concurrent.atomic.AtomicInteger()
        try {
            kotlinx.coroutines.runBlocking {
                seedLookup()
                fun record(name: String) {
                    seen.incrementAndGet()
                    if (Thread.currentThread().name.startsWith("fake-main")) onMain += name
                }
                every { light.fetchTransaction(any()) } answers {
                    record("fetchTransaction")
                    committed("0xb1")
                }
                every { light.fetchHeader(any()) } answers {
                    record("fetchHeader")
                    header(18_500_000L)
                }
                val production = UpgradeRescanAdvisor(context, db, prefs, light, json, positions())
                kotlinx.coroutines.withContext(main.asCoroutineDispatcher()) {
                    assertTrue(Thread.currentThread().name.startsWith("fake-main"))
                    production.planScan("w", NetworkType.TESTNET)
                }
            }
        } finally {
            main.shutdownNow()
        }
        assertTrue("the guard must exercise the native fetches", seen.get() > 0)
        assertEquals(emptyList<String>(), onMain.toList())
    }

    @Test fun `lookups still being fetched are polled until they resolve`() = runTest {
        seedLookup()
        every { light.fetchTransaction("older") } returnsMany listOf(
            """{"status":"added","timestamp":"0x1"}""",
            """{"status":"fetching","first_sent":"0x1"}""",
            committed("0xb1"),
        )
        every { light.fetchHeader("0xb1") } returnsMany listOf("""{"status":"added","timestamp":"0x1"}""", header(18_500_000L))
        assertEquals(UpgradeScanPlan.FromBlock(18_499_000L), plan())
    }

    @Test fun `one unresolved hash falls back to full history`() = runTest {
        seedLookup()
        every { light.fetchTransaction("older") } returns """{"status":"not_found"}"""
        assertEquals(UpgradeScanPlan.FullHistory, plan())
        assertNull(UpgradeRescanFlags(context).planned("w", "TESTNET"))
    }

    @Test fun `a transaction that is not committed falls back to full history`() = runTest {
        seedLookup()
        every { light.fetchTransaction("older") } returns
            """{"status":"fetched","data":{"transaction":null,"cycles":null,"tx_status":{"status":"pending","block_hash":null}}}"""
        assertEquals(UpgradeScanPlan.FullHistory, plan())
    }

    @Test fun `lookup timeout falls back to full history`() = runTest {
        seedLookup()
        every { light.fetchTransaction("older") } returns """{"status":"fetching","first_sent":"0x1"}"""
        assertEquals(UpgradeScanPlan.FullHistory, plan())
    }

    @Test fun `no leftover hashes falls back to full history`() = runTest {
        wallet("w", "aa", SyncMode.NEW_WALLET)
        assertEquals(UpgradeScanPlan.FullHistory, plan())
    }

    @Test fun `a transaction that cannot be read falls back to full history`() = runTest {
        seedLookup()
        every { light.fetchTransaction("older") } returns
            """{"status":"fetched","data":{"transaction":null,"cycles":null,"tx_status":{"status":"committed","block_hash":"0xb1"}}}"""
        assertEquals(UpgradeScanPlan.FullHistory, plan())
    }

    @Test fun `interaction bound at or over the 1_8_6 walk cap falls back to full history`() = runTest {
        seedLookup()
        // "old" holds 1 input and 1 own output (2); "older" brings the sum to the cap.
        every { light.fetchTransaction("older") } returns
            committed("0xb1", inputs = UPGRADE_WALK_CAP_INTERACTIONS - 3)
        assertEquals(UpgradeScanPlan.FullHistory, plan())
    }

    @Test fun `interaction bound just under the cap gives CUSTOM`() = runTest {
        seedLookup()
        every { light.fetchTransaction("older") } returns
            committed("0xb1", inputs = UPGRADE_WALK_CAP_INTERACTIONS - 4)
        assertEquals(UpgradeScanPlan.FromBlock(18_499_000L), plan())
    }

    @Test fun `rows cached under another wallet count toward the bound and the oldest block`() = runTest {
        seedLookup()
        // A transfer between two of the user's wallets, last walked by the other one.
        tx("shared", "other", 0, status = "UNVERIFIED", cachedAt = tipTs - 30 * day)
        every { light.fetchTransaction("shared") } returns committed("0xb0")
        every { light.fetchHeader("0xb0") } returns header(18_100_000L)
        assertEquals(UpgradeScanPlan.FromBlock(18_099_000L), plan())
    }

    @Test fun `the bound counts every input and only outputs the walk could match`() {
        val lock = script("aa")
        // 3 inputs (whoever's cells they spend) + 2 own outputs; 5 outputs to someone else do not count.
        assertEquals(5, interactionUpperBound(body("0x01", inputs = 3, ownOutputs = 2, otherOutputs = 5), lock))
        // The walk's prefix search also matches longer args that start with the wallet's.
        val longer = body("0x02", inputs = 0, ownOutputs = 0, otherOutputs = 0).copy(
            outputs = listOf(CellOutput("0x1", lock.copy(args = lock.args + "00")))
        )
        assertEquals(1, interactionUpperBound(longer, lock))
        val under = ResolvedTx(10_000L, body("0x03", inputs = UPGRADE_WALK_CAP_INTERACTIONS - 2, ownOutputs = 1))
        assertEquals(UpgradeScanPlan.FromBlock(9_000L), planUpgradeScan(listOf(under), lock, emptyList()))
        val at = ResolvedTx(10_000L, body("0x04", inputs = UPGRADE_WALK_CAP_INTERACTIONS - 1, ownOutputs = 1))
        assertEquals(UpgradeScanPlan.FullHistory, planUpgradeScan(listOf(at), lock, emptyList()))
    }

    @Test fun `a cache last written before the full history walk falls back to full history`() = runTest {
        seedLookup()
        db.transactionDao().updateStatusOnly("old", "UNVERIFIED", cachedAt = UPGRADE_FULL_WALK_SINCE_MS - 1)
        db.transactionDao().updateStatusOnly("older", "UNVERIFIED", cachedAt = UPGRADE_FULL_WALK_SINCE_MS - 1)
        assertEquals(UpgradeScanPlan.FullHistory, plan())
    }

    @Test fun `a DAO deposit older than every transaction sets the start`() = runTest {
        seedLookup()
        db.daoCellDao().upsert(
            DaoCellEntity(
                txHash = "d1", index = "0x0", capacity = 10_000_000_000, status = "DEPOSITING",
                depositBlockNumber = 18_000_000, depositBlockHash = "0xb", depositEpochHex = null,
                withdrawBlockNumber = null, withdrawBlockHash = null, withdrawEpochHex = null,
                compensation = 0, unlockEpochHex = null, depositTimestamp = 0, network = "TESTNET",
                lastUpdatedAt = 1, walletId = "w",
            )
        )
        assertEquals(UpgradeScanPlan.FromBlock(17_999_000L), plan())
    }

    @Test fun `plan floors at block 1 and needs every lookup`() {
        val lock = script("aa")
        assertEquals(UpgradeScanPlan.FromBlock(1L), planUpgradeScan(listOf(ResolvedTx(400L, body("0x05"))), lock, emptyList()))
        assertEquals(UpgradeScanPlan.FullHistory, planUpgradeScan(null, lock, listOf(5_000L)))
        assertEquals(UpgradeScanPlan.FullHistory, planUpgradeScan(emptyList(), lock, emptyList()))
    }

    @Test fun `done flag after CUSTOM landing at or below the planned start, not above`() = runTest {
        seedLookup()
        val advisor = advisor()
        assertEquals(UpgradeScanPlan.FromBlock(18_499_000L), advisor.planScan("w", NetworkType.TESTNET))
        advisor.recordResync("w", NetworkType.TESTNET, SyncMode.CUSTOM, 18_499_001L)
        assertFalse(advisor.isDone("w", NetworkType.TESTNET))
        advisor.recordResync("w", NetworkType.TESTNET, SyncMode.CUSTOM, 18_499_000L)
        assertTrue(advisor.isDone("w", NetworkType.TESTNET))
        assertFalse(offered())
        // A later start above the hidden rows clears it: the banner can return.
        advisor.recordResync("w", NetworkType.TESTNET, SyncMode.NEW_WALLET, null)
        assertFalse(advisor.isDone("w", NetworkType.TESTNET))
        assertTrue(offered())
    }

    @Test fun `a landed full history resync sets the done flag`() = runTest {
        seed187()
        val advisor = advisor()
        advisor.recordResync("w", NetworkType.TESTNET, SyncMode.CUSTOM, 5L)
        advisor.recordResync("w", NetworkType.TESTNET, SyncMode.RECENT, null)
        assertFalse(advisor.isDone("w", NetworkType.TESTNET))
        advisor.recordResync("w", NetworkType.TESTNET, SyncMode.FULL_HISTORY, null)
        assertTrue(advisor.isDone("w", NetworkType.TESTNET))
        assertFalse(offered())
    }

    // ---- Part B: the background proof that the old cache was complete ----

    /** seed186 after the handoff, with every wallet's rescan caught up to the tip. */
    private suspend fun handedOff() {
        seed186()
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(), NetworkType.TESTNET)
        for (id in listOf("new", "recent", "full")) {
            db.syncProgressDao().upsert(SyncProgressEntity(id, "TESTNET", tip - 50, tip, 1))
        }
        every { light.fetchTransaction(any()) } answers { committed("0xb6") }
        every { light.fetchHeader("0xb6") } returns header(18_600_000L)
    }

    private suspend fun background(walletId: String = "new", advisor: UpgradeRescanAdvisor = advisor()) =
        advisor.runBackgroundChecks(walletId, NetworkType.TESTNET, tip)

    @Test fun `part B proof under the cap marks the wallet done with no banner`() = runTest {
        handedOff()
        assertFalse(offered("new"))
        background()
        val flags = UpgradeRescanFlags(context)
        assertTrue(flags.isDone("new", "TESTNET"))
        assertNull(flags.proofSeed("new", "TESTNET"))
        assertFalse(offered("new"))
    }

    @Test fun `part B proof over the cap offers the banner with full history only`() = runTest {
        handedOff()
        every { light.fetchTransaction("n2") } returns committed("0xb6", inputs = UPGRADE_WALK_CAP_INTERACTIONS)
        background()
        assertFalse(UpgradeRescanFlags(context).isDone("new", "TESTNET"))
        assertTrue(offered("new"))
        // The lookups would succeed, but the rows sit above the seed: never CUSTOM.
        assertEquals(UpgradeScanPlan.FullHistory, advisor().planScan("new", NetworkType.TESTNET))
    }

    @Test fun `part B proof fails on an older payment cached under another wallet`() = runTest {
        handedOff()
        tx("s1", "other", 0, status = "UNVERIFIED", cachedAt = tipTs - 30 * day)
        every { light.fetchTransaction("s1") } returns committed("0xb0")
        every { light.fetchHeader("0xb0") } returns header(18_000_000L)
        background()
        assertTrue(offered("new"))
    }

    @Test fun `part B proof retries an unreadable body, then offers full history after the cap`() = runTest {
        handedOff()
        every { light.fetchTransaction("n1") } returns """{"status":"not_found"}"""
        val flags = UpgradeRescanFlags(context)
        val first = advisor()
        background(advisor = first)
        background(advisor = first) // same launch: not retried
        assertEquals(1, flags.proofAttempts("new", "TESTNET"))
        assertFalse(offered("new"))
        repeat(UPGRADE_PROOF_MAX_ATTEMPTS - 1) { background() } // later launches
        assertTrue(flags.needsFullHistory("new", "TESTNET"))
        assertNull(flags.proofSeed("new", "TESTNET"))
        assertTrue(offered("new"))
        assertEquals(UpgradeScanPlan.FullHistory, advisor().planScan("new", NetworkType.TESTNET))
    }

    @Test fun `part B proof waits until the wallet is synced`() = runTest {
        handedOff()
        db.syncProgressDao().upsert(SyncProgressEntity("new", "TESTNET", 18_499_000, 18_600_000, 1))
        background()
        io.mockk.verify(exactly = 0) { light.fetchTransaction(any()) }
        assertEquals(18_499_000L, UpgradeRescanFlags(context).proofSeed("new", "TESTNET"))
    }

    @Test fun `part B proof runs when the record is near the tip even if the saved block is far behind`() = runTest {
        handedOff()
        db.syncProgressDao().upsert(SyncProgressEntity("new", "TESTNET", 18_499_000, 18_600_000, 1))
        record("new", syncedTo = tip - 50)
        background()
        assertTrue(UpgradeRescanFlags(context).isDone("new", "TESTNET"))
    }

    @Test fun `part B proof does not run when the record is far behind even if the saved block is near the tip`() = runTest {
        handedOff()
        record("new", syncedTo = 18_500_000)
        background()
        io.mockk.verify(exactly = 0) { light.fetchTransaction(any()) }
        assertEquals(18_499_000L, UpgradeRescanFlags(context).proofSeed("new", "TESTNET"))
    }

    @Test fun `part B proof falls back to the saved block with no record or an unproven one`() = runTest {
        handedOff()
        db.syncProgressDao().upsert(SyncProgressEntity("new", "TESTNET", 18_499_000, 18_600_000, 1))
        background()
        io.mockk.verify(exactly = 0) { light.fetchTransaction(any()) }
        record("new", floor = null, syncedTo = tip)
        background()
        io.mockk.verify(exactly = 0) { light.fetchTransaction(any()) }
        db.syncProgressDao().upsert(SyncProgressEntity("new", "TESTNET", tip - 50, tip, 1))
        record("new", floor = 1L, syncedTo = null)
        background()
        assertTrue(UpgradeRescanFlags(context).isDone("new", "TESTNET"))
    }

    @Test fun `a fresh install never runs the proof`() = runTest {
        wallet("w", "aa", SyncMode.NEW_WALLET)
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(), NetworkType.TESTNET)
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", tip - 50, tip, 1))
        assertTrue(UpgradeRescanFlags(context).isDone("w", "TESTNET"))
        background("w")
        io.mockk.verify(exactly = 0) { light.fetchTransaction(any()) }
        assertFalse(offered("w"))
    }

    // ---- Part A: leftover rows cached under another wallet ----

    /** Wallet "w" restarted at the tip by 1.8.7; its only leftover row sits under "other". */
    private suspend fun sharedOnly(body: JniTransactionView) {
        wallet("w", "aa", SyncMode.NEW_WALLET, createdAt = tipTs - 90 * day)
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", tip - 50, tip, 1))
        tx("x", "other", 0, status = "UNVERIFIED", cachedAt = tipTs - 30 * day)
        every { light.fetchTransaction("x") } returns json.encodeToString(
            JniFetchTransactionResponse("fetched", JniTransactionWithStatus(transaction = body, txStatus = JniTxStatus("committed", "0xb1")))
        )
    }

    private fun creatorPaying(byte: String) = json.encodeToString(
        JniFetchTransactionResponse(
            "fetched",
            JniTransactionWithStatus(
                transaction = body("0x" + "11".repeat(32), inputs = 0, ownOutputs = 0, otherOutputs = 0)
                    .copy(outputs = listOf(CellOutput("0x1", script(byte)))),
                txStatus = JniTxStatus("committed", "0xb0"),
            ),
        )
    )

    @Test fun `a shared row paying this wallet offers the banner`() = runTest {
        sharedOnly(body("x", inputs = 0, ownOutputs = 1, otherOutputs = 1))
        assertFalse(offered("w")) // unknown until checked
        background("w")
        assertEquals(true, UpgradeRescanFlags(context).sharedInvolvement("w", "TESTNET"))
        assertTrue(offered("w"))
    }

    @Test fun `a shared row spending this wallet's cell offers the banner`() = runTest {
        sharedOnly(body("x", inputs = 1, ownOutputs = 0, otherOutputs = 1))
        every { light.fetchTransaction("0x" + "11".repeat(32)) } returns creatorPaying("aa")
        background("w")
        assertTrue(offered("w"))
    }

    @Test fun `a shared row not involving this wallet gives no banner and is not fetched again`() = runTest {
        sharedOnly(body("x", inputs = 1, ownOutputs = 0, otherOutputs = 1))
        every { light.fetchTransaction("0x" + "11".repeat(32)) } returns creatorPaying("ee")
        background("w")
        assertEquals(false, UpgradeRescanFlags(context).sharedInvolvement("w", "TESTNET"))
        assertFalse(offered("w"))
        background("w") // a later launch: the result is remembered
        io.mockk.verify(exactly = 1) { light.fetchTransaction("x") }
    }

    @Test fun `an unreadable shared row is retried on a later launch`() = runTest {
        sharedOnly(body("x"))
        every { light.fetchTransaction("x") } returns """{"status":"not_found"}"""
        background("w")
        assertNull(UpgradeRescanFlags(context).sharedInvolvement("w", "TESTNET"))
        assertFalse(offered("w"))
        every { light.fetchTransaction("x") } returns committed("0xb1")
        background("w")
        assertEquals(true, UpgradeRescanFlags(context).sharedInvolvement("w", "TESTNET"))
    }

    // ---- 1.8.8 (#627) upgrade paths ----

    private val applied = "a".repeat(32)

    /** The generation the old app already applied (1.8.7 and 1.8.7.1 had the gate). */
    private fun appliedGeneration() {
        context.getSharedPreferences("verified_chain_cache", Context.MODE_PRIVATE).edit().putString("TESTNET", applied).commit()
    }

    /**
     * 3a: 1.8.6 -> 1.8.8. The native wipe gives a new generation: the handoff
     * seeds the wallet's own start, the background proof is owed, and when it
     * passes the wallet is done with no banner.
     */
    @Test fun `path 3a 1_8_6 upgrade seeds the own start and a passing proof leaves no banner`() = runTest {
        wallet("w", "aa", SyncMode.NEW_WALLET)
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", 19_000_000, 19_100_000, 1))
        tx("t1", "w", 18_600_000)
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(), NetworkType.TESTNET)
        val flags = UpgradeRescanFlags(context)
        assertEquals(18_599_000L, db.syncProgressDao().get("w", "TESTNET")!!.localSavedBlockNumber)
        assertEquals(18_599_000L, flags.proofSeed("w", "TESTNET"))
        assertEquals("UNVERIFIED", db.transactionDao().getByTxHash("t1")!!.status)
        // The seeded rescan reaches the tip; the proof then runs and passes.
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", 18_599_000, tip, 1))
        every { light.fetchTransaction(any()) } answers { committed("0xb6") }
        every { light.fetchHeader("0xb6") } returns header(18_600_000L)
        advisor().runBackgroundChecks("w", NetworkType.TESTNET, tip)
        assertTrue(flags.isDone("w", "TESTNET"))
        assertFalse(offered("w"))
    }

    /**
     * 3b: 1.8.7 -> 1.8.8. Same generation (1.8.7 applied it), only the
     * recovery epoch is new: cursors and rows are kept, and the 1.8.7.1 banner
     * is still offered for the rows the 1.8.6 -> 1.8.7 wipe hid.
     */
    @Test fun `path 3b 1_8_7 upgrade keeps cursors and still offers the banner for hidden rows`() = runTest {
        seed187()
        appliedGeneration()
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(applied), NetworkType.TESTNET)
        assertEquals(tip, db.syncProgressDao().get("w", "TESTNET")!!.localSavedBlockNumber)
        assertEquals(applied, db.historyRecovery().generation("TESTNET"))
        assertNull(UpgradeRescanFlags(context).proofSeed("w", "TESTNET"))
        assertFalse(UpgradeRescanFlags(context).isDone("w", "TESTNET"))
        assertTrue("hidden rows still get the 1.8.7.1 banner", offered("w"))
    }

    /**
     * 3c: 1.8.7.1 -> 1.8.8. Done flags are respected: cursors kept, no banner,
     * and the proof is not run again even if a stale seed is left behind.
     */
    @Test fun `path 3c 1_8_7_1 upgrade keeps cursors and respects done flags`() = runTest {
        seed187()
        appliedGeneration()
        val flags = UpgradeRescanFlags(context)
        flags.markDone("w", "TESTNET")
        flags.setProofPending("w", "TESTNET", 18_000_000L)
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(applied), NetworkType.TESTNET)
        assertEquals(tip, db.syncProgressDao().get("w", "TESTNET")!!.localSavedBlockNumber)
        every { light.fetchTransaction(any()) } answers { committed("0xb6") }
        every { light.fetchHeader(any()) } returns header(17_000_000L)
        advisor().runBackgroundChecks("w", NetworkType.TESTNET, tip)
        io.mockk.verify(exactly = 0) { light.fetchTransaction(any()) }
        assertTrue(flags.isDone("w", "TESTNET"))
        assertFalse(flags.needsFullHistory("w", "TESTNET"))
        assertFalse(offered("w"))
    }

    /** 3d: a fresh 1.8.8 install: no banner and no proof. */
    @Test fun `path 3d fresh install gets no banner and no proof`() = runTest {
        wallet("w", "aa", SyncMode.NEW_WALLET)
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client(), NetworkType.TESTNET)
        val flags = UpgradeRescanFlags(context)
        assertNull(db.syncProgressDao().get("w", "TESTNET"))
        assertNull(flags.proofSeed("w", "TESTNET"))
        assertTrue(flags.isDone("w", "TESTNET"))
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", tip - 50, tip, 1))
        assertFalse(offered("w"))
    }

    /**
     * H1: a wallet already done (1.8.7.1, or a fresh install) whose store is
     * later set aside gets a real handoff with a new generation. The old done
     * flag must not win there: the proof runs, and when it fails the banner
     * is offered.
     */
    @Test fun `a new generation clears an old done flag so the proof runs and a failure offers the banner`() = runTest {
        wallet("w", "aa", SyncMode.NEW_WALLET)
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", 19_000_000, 19_100_000, 1))
        tx("t1", "w", 18_600_000)
        appliedGeneration()
        val flags = UpgradeRescanFlags(context)
        flags.markDone("w", "TESTNET")
        flags.recordPlanned("w", "TESTNET", 5L)
        VerificationCacheGate(context, db, DaoRecoveryLifetime(), prefs).reconcile(client("b".repeat(32)), NetworkType.TESTNET)
        assertFalse("the handoff clears the old done flag", flags.isDone("w", "TESTNET"))
        assertNull(flags.planned("w", "TESTNET"))
        assertEquals(18_599_000L, flags.proofSeed("w", "TESTNET"))
        // Synced; the proof finds a payment to this wallet below the seed.
        db.syncProgressDao().upsert(SyncProgressEntity("w", "TESTNET", 18_599_000, tip, 1))
        every { light.fetchTransaction(any()) } answers { committed("0xb1") }
        every { light.fetchHeader("0xb1") } returns header(1_000L)
        advisor().runBackgroundChecks("w", NetworkType.TESTNET, tip)
        io.mockk.verify(atLeast = 1) { light.fetchTransaction(any()) }
        assertTrue(flags.needsFullHistory("w", "TESTNET"))
        assertTrue("a failed proof offers the banner", offered("w"))
    }
}
