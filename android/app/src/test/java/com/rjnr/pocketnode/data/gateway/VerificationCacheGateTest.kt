package com.rjnr.pocketnode.data.gateway

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.database.entity.SyncProgressEntity
import com.rjnr.pocketnode.data.database.entity.PendingBroadcastEntity
import com.rjnr.pocketnode.data.database.entity.TransactionEntity
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VerificationCacheGateTest {
    private lateinit var db: AppDatabase
    private lateinit var context: Context
    private fun client(token: String = "a".repeat(32)): LightClientApi = mockk {
        every { callRpc("get_verification_epoch") } returns """{"result":{"version":1,"generation":"$token"}}"""
    }
    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("verified_chain_cache", Context.MODE_PRIVATE).edit().clear().commit()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).allowMainThreadQueries().build()
    }
    @After fun close() = db.close()
    private suspend fun seed() {
        for (wallet in listOf("active", "inactive")) db.syncProgressDao().upsert(SyncProgressEntity(wallet, "MAINNET", 100, 900, 1))
        db.syncProgressDao().upsert(SyncProgressEntity("other", "TESTNET", 200, 800, 1))
        for ((hash, local, status) in listOf(Triple("confirmed", false, "CONFIRMED"), Triple("outgoing", true, "PENDING"), Triple("failed-local", true, "FAILED"), Triple("remote-pending", false, "PENDING"))) {
            db.transactionDao().insert(TransactionEntity(hash, "0x384", "old-block", 1, "100", "out", "2", 10, "0x1", "MAINNET", status, local, 1, "active", 2))
        }
    }
    @Test fun `later verified hints refresh archive and survive repeated quarantine`() = runTest {
        seed()
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        db.openHelper.writableDatabase.execSQL("UPDATE transactions SET status='CONFIRMED', blockNumber='0x999', balanceChange='123', fee='9' WHERE txHash='confirmed'")
        gate.reconcile(client("b".repeat(32)), NetworkType.MAINNET)
        gate.reconcile(client("c".repeat(32)), NetworkType.MAINNET)
        val row = db.historyRecovery().archive("active", "MAINNET").single { it.txHash == "confirmed" }
        assertEquals("0x999", row.blockNumberHint)
        assertEquals("123", row.balanceChangeHint)
        assertEquals("9", row.feeHint)
    }

    @Test fun `later withdrawal refreshes existing DAO archive locator`() = runTest {
        val cell = com.rjnr.pocketnode.data.database.entity.DaoCellEntity(
            txHash = "deposit", index = "0x0", capacity = 1000, status = "DEPOSITED",
            depositBlockNumber = 10, depositBlockHash = "deposit-block", depositEpochHex = null,
            withdrawBlockNumber = null, withdrawBlockHash = null, withdrawEpochHex = null,
            compensation = 0, unlockEpochHex = null, depositTimestamp = 1, network = "MAINNET", lastUpdatedAt = 1, walletId = "active")
        db.daoCellDao().upsert(cell)
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        db.daoCellDao().upsert(cell.copy(withdrawBlockNumber = 20, status = "WITHDRAWING"))
        gate.reconcile(client("b".repeat(32)), NetworkType.MAINNET)
        assertEquals(20L, db.historyRecovery().daoHints("active", "MAINNET").single().withdrawBlockHint)
    }

    @Test fun `pre checkpoint history and inactive recovery survive verification erasure`() = runTest {
        seed()
        db.transactionDao().insert(TransactionEntity("historic", "0x1036640", "old", 123, "42", "in", "1", 9, "0x7b", "MAINNET", "CONFIRMED", false, 1, "inactive"))
        VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger)).reconcile(client(), NetworkType.MAINNET)
        val sql = db.openHelper.writableDatabase
        sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name='history_archive'").use {
            assertTrue("Verification erases pre-18.3M history without a durable archive", it.moveToFirst())
        }
        sql.query("SELECT blockNumberHint, balanceChangeHint FROM history_archive WHERE txHash='historic'").use {
            assertTrue(it.moveToFirst()); assertEquals("0x1036640", it.getString(0)); assertEquals("42", it.getString(1))
        }
        // The wallet keeps its position (its previous
        // registration start, below its archived history).
        assertEquals(100L, db.syncProgressDao().get("inactive", "MAINNET")!!.localSavedBlockNumber)
        assertEquals("UNVERIFIED", db.transactionDao().getByTxHash("historic")!!.status)
    }
    /**
     * The first launch after the database upgrade over a 1.8.7 store: the
     * generation is the one already applied and only the epoch row is new.
     * It is recorded; nothing is wiped, quarantined, queued or rebased.
     */
    @Test fun `same generation with only the epoch missing records it and wipes nothing`() = runTest {
        seed()
        val generation = "a".repeat(32)
        context.getSharedPreferences("verified_chain_cache", Context.MODE_PRIVATE).edit().putString("MAINNET", generation).commit()
        db.balanceCacheDao().upsert(com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity(
            "active", "MAINNET", "ckb1a", "100000000", "1", "0x10", 1L))
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        assertTrue(gate.isReady("MAINNET"))
        assertEquals(generation, db.historyRecovery().generation("MAINNET"))
        assertEquals(900L, db.syncProgressDao().get("inactive", "MAINNET")!!.localSavedBlockNumber)
        assertEquals(900L, db.syncProgressDao().get("active", "MAINNET")!!.localSavedBlockNumber)
        assertNotNull(db.balanceCacheDao().getByWalletAndNetwork("active", "MAINNET"))
        assertEquals("CONFIRMED", db.transactionDao().getByTxHash("confirmed")!!.status)
    }
    @Test fun `handoff covers inactive wallets preserves settings and local outgoing records`() = runTest {
        seed()
        val prefs = context.getSharedPreferences("wallet_prefs", Context.MODE_PRIVATE)
        prefs.edit().putString("sync_mode", "CUSTOM").putLong("custom_height", 100).commit()
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        assertFalse(gate.isReady("MAINNET"))
        gate.reconcile(client(), NetworkType.MAINNET)
        assertTrue(gate.isReady("MAINNET"))
        // Progress is rebased to each wallet's own start, not deleted: the
        // inactive wallet keeps its previous registration start (100); the
        // active wallet's archived history (block 900, minus the margin)
        // reaches below 0, which is seeded as block 1, never the tip.
        assertEquals(100L, db.syncProgressDao().get("inactive", "MAINNET")!!.localSavedBlockNumber)
        assertEquals(1L, db.syncProgressDao().get("active", "MAINNET")!!.localSavedBlockNumber)
        assertEquals(800L, db.syncProgressDao().get("other", "TESTNET")!!.localSavedBlockNumber)
        assertEquals("UNVERIFIED", db.transactionDao().getByTxHash("confirmed")!!.status)
        assertEquals("UNVERIFIED", db.transactionDao().getByTxHash("remote-pending")!!.status)
        assertEquals(setOf("outgoing", "failed-local"), db.transactionDao().getAllByWalletAndNetwork("active", "MAINNET").map { it.txHash }.toSet())
        assertEquals("CUSTOM", prefs.getString("sync_mode", null))
        assertEquals(100L, prefs.getLong("custom_height", -1))
        gate.close()
        assertFalse(gate.isReady("MAINNET"))
    }
    /**
     * A saved balance is a display-only last known figure, never evidence. A new
     * store generation re-verifies chain data (headers, positions) but does not
     * make the figure any less "last known", so the handoff keeps it.
     */
    @Test fun `handoff to a new generation keeps balances and still resets headers and progress`() = runTest {
        seed()
        for ((wallet, network) in listOf("active" to "MAINNET", "inactive" to "MAINNET", "other" to "TESTNET")) {
            db.balanceCacheDao().upsert(com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity(
                wallet, network, "addr-$wallet", "100000000", "1", "0x10", 1L))
        }
        val sql = db.openHelper.writableDatabase
        for ((hash, network) in listOf("h-main" to "MAINNET", "h-test" to "TESTNET")) {
            sql.execSQL("INSERT INTO header_cache (blockHash, number, epoch, timestamp, dao, network, cachedAt) VALUES (?, '0x1', '0x1', '0x1', '0x1', ?, 1)", arrayOf(hash, network))
        }
        val gate = VerificationCacheGate(context, db, DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, NoopLogger))

        gate.reconcile(client(), NetworkType.MAINNET)

        assertNotNull("active keeps its saved balance", db.balanceCacheDao().getByWalletAndNetwork("active", "MAINNET"))
        assertNotNull("inactive keeps its saved balance", db.balanceCacheDao().getByWalletAndNetwork("inactive", "MAINNET"))
        assertNotNull("the other network is untouched", db.balanceCacheDao().getByWalletAndNetwork("other", "TESTNET"))
        sql.query("SELECT network FROM header_cache").use { c ->
            val left = mutableListOf<String>()
            while (c.moveToNext()) left += c.getString(0)
            assertEquals("headers of the handed-off network go, the other network keeps its own", listOf("TESTNET"), left)
        }
        // Each wallet is reseeded at its own start (see the handoff test above).
        assertEquals(100L, db.syncProgressDao().get("inactive", "MAINNET")!!.localSavedBlockNumber)
        assertEquals(1L, db.syncProgressDao().get("active", "MAINNET")!!.localSavedBlockNumber)
        assertEquals(800L, db.syncProgressDao().get("other", "TESTNET")!!.localSavedBlockNumber)
    }
    /** The reset signal clears a saved balance, so only a failed handshake sends it; a handoff keeps the figure. */
    @Test fun `a new store generation does not signal a cache reset`() = runTest {
        val lifetime = com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime()
        val resets = mutableListOf<String>()
        lifetime.observeCacheReset { resets += it }
        val gate = VerificationCacheGate(context, db, lifetime, com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        assertEquals("A handoff keeps the saved balance on screen", emptyList<String>(), resets)
        gate.reconcile(client(), NetworkType.MAINNET)
        gate.close()
        gate.reconcile(client("b".repeat(32)), NetworkType.MAINNET)
        assertEquals(emptyList<String>(), resets)
    }
    @Test fun `a same generation reconcile and an ordinary close keep the saved balance rows`() = runTest {
        val gate = VerificationCacheGate(context, db, DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        db.balanceCacheDao().upsert(com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity(
            "active", "MAINNET", "ckb1a", "100000000", "1", "0x10", 1L))
        gate.reconcile(client(), NetworkType.MAINNET)
        gate.close()
        assertNotNull("Same generation and an ordinary close keep saved balances", db.balanceCacheDao().getByWalletAndNetwork("active", "MAINNET"))
    }
    @Test fun `same generation is idempotent but new generation invalidates again`() = runTest {
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        db.syncProgressDao().upsert(SyncProgressEntity("inactive", "MAINNET", 100, 400, 1))
        gate.reconcile(client(), NetworkType.MAINNET)
        assertEquals(400L, db.syncProgressDao().get("inactive", "MAINNET")!!.localSavedBlockNumber)
        gate.reconcile(client("b".repeat(32)), NetworkType.MAINNET)
        // A new generation re-verifies from the wallet's own start (its
        // registration start), not from saved progress, tip or genesis.
        assertEquals(100L, db.syncProgressDao().get("inactive", "MAINNET")!!.localSavedBlockNumber)
    }
    /**
     * The light client sets aside a store it cannot use and starts a fresh one,
     * which gets a new verification generation. The next reconcile must treat
     * that as a handoff: cached chain claims go, and every wallet's history
     * recovery is due again even if it had completed on the old store.
     */
    @Test fun `fresh store generation after a set aside re-fences caches and rescans from the own start`() = runTest {
        db.walletDao().insert(com.rjnr.pocketnode.data.database.entity.WalletEntity(
            walletId = "active", name = "active", type = "mnemonic", derivationPath = "m/44'/309'/0'/0/0",
            parentWalletId = null, accountIndex = 0, mainnetAddress = "ckb1a", testnetAddress = "ckt1a",
            isActive = true, createdAt = 0L, lastActiveAt = 0L))
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client("a".repeat(32)), NetworkType.MAINNET)
        val sql = db.openHelper.writableDatabase
        db.balanceCacheDao().upsert(com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity(
            "active", "MAINNET", "ckb1a", "100000000", "1", "0x10", 1L))
        db.syncProgressDao().upsert(SyncProgressEntity("active", "MAINNET", 100, 900, 1))

        gate.reconcile(client("f".repeat(32)), NetworkType.MAINNET)

        assertTrue(gate.isReady("MAINNET"))
        assertNotNull("the saved balance is kept as a last known figure", db.balanceCacheDao().getByWalletAndNetwork("active", "MAINNET"))
        // P5: progress is the wallet's own start (its registration start),
        // not 0, not the tip, and no recovery job resets it to genesis.
        val progress = db.syncProgressDao().get("active", "MAINNET")!!
        assertEquals(100L, progress.localSavedBlockNumber)
        assertEquals(100L, progress.lightStartBlockNumber)
        assertEquals("f".repeat(32), db.historyRecovery().generation("MAINNET"))
    }
    /**
     * Codex P1: a real handoff sends EMPTY candidate verdicts back to discovery
     * (rescanned from their own start); FOUND and RESTORED candidates and a
     * same-generation upgrade are left alone.
     */
    @Test fun `handoff requeues empty candidate verdicts for rediscovery`() = runTest {
        val dao = db.subAccountCandidateDao()
        dao.insertAll(listOf(
            com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity("p", "a1", 1, "0xa1", "EMPTY", 1, 100),
            com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity("p", "a2", 2, "0xa2", "FOUND", 1, 100),
            com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity("p", "a3", 3, "0xa3", "RESTORED", 1, 100),
        ))
        val prefs = context.getSharedPreferences("verified_chain_cache", Context.MODE_PRIVATE)
        prefs.edit().putString("MAINNET", "a".repeat(32)).commit()
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        assertEquals(listOf("EMPTY", "FOUND", "RESTORED"), dao.getForParent("p").map { it.state })

        gate.reconcile(client("b".repeat(32)), NetworkType.MAINNET)
        val after = dao.getForParent("p")
        // FOUND stays: candidates have no network column, and a FOUND reset on
        // another network's handoff could be judged EMPTY there and lose its
        // restore prompt (Codex review).
        assertEquals(listOf("PENDING", "FOUND", "RESTORED"), after.map { it.state })
        assertEquals(listOf(0L, 100L, 100L), after.map { it.registeredFromBlock })
    }
    /** F3: the own start takes the lower of the registration start and the saved progress (as #631). */
    @Test fun `handoff own start uses the lower of registration start and saved progress`() = runTest {
        db.syncProgressDao().upsert(SyncProgressEntity("rewound", "MAINNET", 5_000, 3_000, 1))
        VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
            .reconcile(client(), NetworkType.MAINNET)
        val progress = db.syncProgressDao().get("rewound", "MAINNET")!!
        assertEquals(3_000L, progress.localSavedBlockNumber)
        assertEquals(3_000L, progress.lightStartBlockNumber)
    }
    /**
     * Sync diet step 4 (K3): the handoff lowers each row and never raises or
     * deletes one. A genesis row outside Full history was rewritten as (1, 1)
     * before; it now keeps (0, 0). Running it twice changes nothing more.
     */
    @Test fun `handoff lowers rows and never raises or deletes them`() = runTest {
        db.syncProgressDao().upsert(SyncProgressEntity("genesis", "MAINNET", 0, 0, 1))
        db.syncProgressDao().upsert(SyncProgressEntity("ahead", "MAINNET", 300, 23_000_000, 1))
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        gate.reconcile(client("b".repeat(32)), NetworkType.MAINNET)

        val genesis = db.syncProgressDao().get("genesis", "MAINNET")!!
        assertEquals(0L, genesis.lightStartBlockNumber)
        assertEquals(0L, genesis.localSavedBlockNumber)
        val ahead = db.syncProgressDao().get("ahead", "MAINNET")!!
        assertEquals(300L, ahead.lightStartBlockNumber)
        assertEquals(300L, ahead.localSavedBlockNumber)
        assertEquals(2, db.syncProgressDao().getAllForNetwork("MAINNET").size)
    }
    @Test fun `malformed epoch leaves gate closed and data untouched`() = runTest {
        seed()
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        try { gate.reconcile(client("bad"), NetworkType.MAINNET); fail("accepted bad epoch") } catch (_: IllegalArgumentException) { }
        assertFalse(gate.isReady("MAINNET"))
        assertEquals(2, db.syncProgressDao().getAllForNetwork("MAINNET").size)
        assertEquals("CONFIRMED", db.transactionDao().getByTxHash("confirmed")!!.status)
    }
    @Test fun `failed marker commit keeps gate closed and cleanup repeats before retry opens it`() = runTest {
        seed()
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        val commit = gate.writeGeneration
        gate.writeGeneration = { _, _ -> false }
        try { gate.reconcile(client(), NetworkType.MAINNET); fail("accepted failed commit") } catch (_: IllegalStateException) { }
        assertFalse(gate.isReady("MAINNET"))
        assertEquals(100L, db.syncProgressDao().get("inactive", "MAINNET")!!.localSavedBlockNumber)
        db.syncProgressDao().upsert(SyncProgressEntity("inactive", "MAINNET", 100, 400, 1))
        gate.writeGeneration = commit
        gate.reconcile(client(), NetworkType.MAINNET)
        assertTrue(gate.isReady("MAINNET"))
        // The cleanup repeated: progress made before the marker landed is
        // rebased to the own start again.
        assertEquals(100L, db.syncProgressDao().get("inactive", "MAINNET")!!.localSavedBlockNumber)
    }
    @Test fun `network switch during reconciliation cannot reopen stale gate`() = runTest {
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        val commit = gate.writeGeneration
        gate.writeGeneration = { network, generation ->
            val saved = commit(network, generation)
            gate.close()
            saved
        }
        try { gate.reconcile(client(), NetworkType.MAINNET); fail("stale gate reopened") } catch (_: IllegalStateException) { }
        assertFalse(gate.isReady("MAINNET"))
        assertTrue(gate.readyNetworks.value.isEmpty())
    }

    @Test fun `DAO pending preservation requires local provenance on the same network`() = runTest {
        seed()
        db.transactionDao().insert(TransactionEntity("other-network", "0x0", "", 1, "1", "out", "", 0, null, "TESTNET", "PENDING", true, 1, "active"))
        for ((hash, network) in listOf("broadcast-only" to "MAINNET", "broadcast-other" to "TESTNET")) {
            db.pendingBroadcastDao().insert(PendingBroadcastEntity(hash, "active", network,
                "{}", "[]", "BROADCAST", 1, 0, 1, 1))
        }
        val writer = DaoSyncManager(db.headerCacheDao(), db.daoCellDao(),
            db.pendingDaoWithdrawDao(), db.pendingDaoUnlockDao(), NoopLogger, readyVerificationGate())
        for (hash in listOf("outgoing", "remote-pending", "other-network", "broadcast-only", "broadcast-other")) {
            writer.insertPendingDeposit(hash, 100, "MAINNET", walletId = "active")
            assertEquals("DEPOSITING", db.daoCellDao().getByOutPoint(hash, "0x0")!!.status)
        }
        VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger)).reconcile(client(), NetworkType.MAINNET)
        assertNotNull(db.daoCellDao().getByOutPoint("outgoing", "0x0"))
        assertNull(db.daoCellDao().getByOutPoint("remote-pending", "0x0"))
        assertNull(db.daoCellDao().getByOutPoint("other-network", "0x0"))
        assertNotNull(db.daoCellDao().getByOutPoint("broadcast-only", "0x0"))
        assertNull(db.daoCellDao().getByOutPoint("broadcast-other", "0x0"))
    }

    @Test fun `failed marker after memory publication retries until a checked durable write succeeds`() = runTest {
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        val preferences = context.getSharedPreferences("verified_chain_cache", Context.MODE_PRIVATE)
        var attempts = 0
        gate.writeGeneration = { network, generation ->
            // Model SharedPreferences publishing its memory map before reporting disk failure.
            preferences.edit().putString(network, generation).commit()
            ++attempts >= 3
        }
        repeat(2) {
            db.syncProgressDao().upsert(SyncProgressEntity("inactive", "MAINNET", 100, 400, 1))
            try { gate.reconcile(client(), NetworkType.MAINNET); fail("accepted failed commit") }
            catch (_: IllegalStateException) { }
            assertFalse(gate.isReady("MAINNET"))
            assertEquals("a".repeat(32), preferences.getString("MAINNET", null))
            assertEquals(100L, db.syncProgressDao().get("inactive", "MAINNET")!!.localSavedBlockNumber)
        }
        gate.reconcile(client(), NetworkType.MAINNET)
        assertEquals(3, attempts)
        assertTrue(gate.isReady("MAINNET"))
    }

    @Test fun `close serializes with transaction commit and superseded mutations are rejected`() = runTest {
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        val ticket = gate.requireReadyRevision("MAINNET")
        val entered = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val mutation = async {
            gate.commitIfCurrent("MAINNET", ticket) {
                db.syncProgressDao().upsert(SyncProgressEntity("active", "MAINNET", 100, 400, 1))
                entered.complete(Unit)
                finish.await()
            }
        }
        entered.await()
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) {
            gate.commitIfCurrent("MAINNET", ticket) {
                db.syncProgressDao().upsert(SyncProgressEntity("cancelled", "MAINNET", 100, 400, 1))
            }
        }
        cancelled.cancel()
        val closing = async(start = CoroutineStart.UNDISPATCHED) { gate.close() }
        assertFalse(closing.isCompleted)
        finish.complete(Unit)
        mutation.await()
        closing.await()
        cancelled.join()
        assertNull(db.syncProgressDao().get("cancelled", "MAINNET"))
        assertFalse(gate.isReady("MAINNET"))
        assertEquals(400L, db.syncProgressDao().get("active", "MAINNET")!!.localSavedBlockNumber)
        try {
            gate.commitIfCurrent("MAINNET", ticket) { db.syncProgressDao().upsert(SyncProgressEntity("active", "MAINNET", 100, 900, 1)) }
            fail("superseded mutation ran")
        } catch (_: IllegalStateException) { }
        assertEquals(400L, db.syncProgressDao().get("active", "MAINNET")!!.localSavedBlockNumber)
    }

    @Test fun `mutation failure rolls back the whole staged transaction`() = runTest {
        val gate = VerificationCacheGate(context, db, com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime(), com.rjnr.pocketnode.data.wallet.WalletPreferences(context, com.rjnr.pocketnode.core.log.NoopLogger))
        gate.reconcile(client(), NetworkType.MAINNET)
        val ticket = gate.requireReadyRevision("MAINNET")
        try {
            gate.commitIfCurrent("MAINNET", ticket) {
                db.syncProgressDao().upsert(SyncProgressEntity("active", "MAINNET", 100, 400, 1))
                error("injected write failure")
            }
            fail("accepted write failure")
        } catch (_: IllegalStateException) { }
        assertNull(db.syncProgressDao().get("active", "MAINNET"))
    }

    // --- #638 S5: a failed handshake fails closed ---

    @Test fun `a failed epoch read resets the cache signal so no saved figure stays painted`() = runTest {
        val lifetime = DaoRecoveryLifetime()
        val resets = mutableListOf<String>()
        lifetime.observeCacheReset { resets += it }
        val gate = VerificationCacheGate(context, db, lifetime, com.rjnr.pocketnode.data.wallet.WalletPreferences(context, NoopLogger))
        val broken: LightClientApi = mockk {
            every { callRpc("get_verification_epoch") } throws IllegalStateException("bridge down")
        }
        try {
            gate.reconcile(broken, NetworkType.TESTNET)
            fail("reconcile must propagate the failure")
        } catch (_: IllegalStateException) { }
        assertEquals(listOf("TESTNET"), resets)
        assertFalse(gate.isReady("TESTNET"))
    }

    @Test fun `a cancelled handshake does not reset the cache signal`() = runTest {
        val lifetime = DaoRecoveryLifetime()
        val resets = mutableListOf<String>()
        lifetime.observeCacheReset { resets += it }
        val gate = VerificationCacheGate(context, db, lifetime, com.rjnr.pocketnode.data.wallet.WalletPreferences(context, NoopLogger))
        val cancelled: LightClientApi = mockk {
            every { callRpc("get_verification_epoch") } throws kotlinx.coroutines.CancellationException("cancel")
        }
        try {
            gate.reconcile(cancelled, NetworkType.TESTNET)
            fail("cancellation must propagate")
        } catch (_: kotlinx.coroutines.CancellationException) { }
        assertTrue(resets.isEmpty())
    }
}
