package com.rjnr.pocketnode.data.storage

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.*

class VerificationCacheIosTest {
    private val path = NSTemporaryDirectory() + "verification-${Random.nextLong()}.db"
    private val db = createIosPocketNodeCoreDatabase(path)

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest fun cleanup() {
        db.close()
        listOf(path, "$path-wal", "$path-shm").forEach {
            NSFileManager.defaultManager.removeItemAtPath(it, null)
        }
    }

    @Test fun allWalletStartsAreRebasedAndLocalPendingSurvives() = runTest {
        for (wallet in listOf("active", "inactive")) {
            db.syncStart().seed(wallet, "MAINNET", 100, 1)
        }
        db.syncStart().seed("inactive", "TESTNET", 100, 1)
        val remote = TransactionRow("remote", "0x64", "old-block", 1, "123", "in", "1", 5,
            "0x1", "MAINNET", "PENDING", false, 1, "inactive", 1)
        db.transactions().insert(remote)
        db.transactions().insert(remote.copy(txHash = "local", status = "PENDING", isLocal = true))
        db.transactions().insert(remote.copy(txHash = "failed", status = "FAILED", isLocal = true))
        val pending = PendingBroadcastRow("local", "inactive", "MAINNET", "{}", "[]", "BROADCAST", 100, 0, 1, 1)
        db.pendingBroadcasts().insert(pending)
        repeat(2) { db.verificationCache().invalidate("MAINNET", "g".repeat(32), emptyMap()) }
        // A real handoff rebases each start to the own start.
        assertEquals("g".repeat(32), db.historyRecovery().generation("MAINNET"))
        assertEquals("123", db.historyRecovery().archive("inactive", "MAINNET").single().balanceChangeHint)
        // Own start: the active wallet's previous registration start (100);
        // the inactive wallet's archived history (block 100 minus the margin)
        // reaches genesis, which is stored as 1 outside Full history.
        assertEquals(100L, db.syncStart().get("active", "MAINNET")!!.startBlock)
        assertEquals(1L, db.syncStart().get("inactive", "MAINNET")!!.startBlock)
        assertEquals(100L, db.syncStart().get("inactive", "TESTNET")!!.startBlock, "the other network is untouched")
        val quarantined = db.transactions().getByHash("remote", "MAINNET")!!
        assertEquals("UNVERIFIED", quarantined.status)
        assertEquals("0", quarantined.balanceChange)
        assertFailsWith<IllegalStateException> { quarantined.toRecord() }
        assertEquals(setOf("local", "failed"), db.transactions().pageAll("inactive", "MAINNET", 20, 0).map { it.txHash }.toSet())
        assertEquals(listOf(pending), db.pendingBroadcasts().getActive("inactive", "MAINNET"))
    }

    @Test fun aHandoffLowersStartsAndNeverRaisesOrDeletesThem() = runTest {
        // A genesis start outside Full history keeps its lower 0.
        db.syncStart().seed("genesis", "MAINNET", 0, 1)
        // A Full history wallet whose own start is genesis keeps its row, lowered to 0.
        db.syncStart().seed("full", "MAINNET", 100, 1)
        // An ordinary wallet keeps its own start.
        db.syncStart().seed("plain", "MAINNET", 300, 1)
        // A mode start above the recorded start never raises it.
        db.syncStart().seed("high", "MAINNET", 400, 1)

        repeat(2) {
            db.verificationCache().invalidate("MAINNET", "g".repeat(32), mapOf("full" to 0L, "high" to 9_000L))
        }

        assertEquals(0L, db.syncStart().get("genesis", "MAINNET")!!.startBlock)
        assertEquals(0L, assertNotNull(db.syncStart().get("full", "MAINNET"), "no row is deleted").startBlock)
        assertEquals(300L, db.syncStart().get("plain", "MAINNET")!!.startBlock)
        assertEquals(400L, db.syncStart().get("high", "MAINNET")!!.startBlock, "only ever lowered")
        assertEquals(4, db.syncStart().all().size, "a retry adds and deletes nothing")
    }

    @Test fun aRetriedRebaseIsANoOp() = runTest {
        db.syncStart().seed("recent", "MAINNET", 18_900_000, 1)
        db.syncStart().seed("full", "MAINNET", 0, 1)

        db.historyRecovery().rebaseStarts("MAINNET", mapOf("full" to 0L), now = 2)
        val first = db.syncStart().all()
        db.historyRecovery().rebaseStarts("MAINNET", mapOf("full" to 0L), now = 2)

        assertEquals(first, db.syncStart().all())
        assertEquals(18_900_000L, db.syncStart().get("recent", "MAINNET")!!.startBlock, "the start choice, never genesis")
        assertEquals(0L, db.syncStart().get("full", "MAINNET")!!.startBlock)
    }

    @Test fun seedStartNeverReplacesARow() = runTest {
        db.syncStart().seed("w", "MAINNET", 100, 1)
        db.historyRecovery().seedStart("w", "MAINNET", 900, 2)
        assertEquals(SyncStartRow("w", "MAINNET", 100, 1), db.syncStart().get("w", "MAINNET"))
        db.historyRecovery().seedStart("w", "MAINNET", 50, 3)
        assertEquals(SyncStartRow("w", "MAINNET", 100, 1), db.syncStart().get("w", "MAINNET"), "nor lowers it")
    }

    private fun cell(txHash: String, status: String, network: String = "MAINNET") = DaoCellRow(
        txHash = txHash, index = "0x0", capacity = 10_200_000_000L, status = status,
        depositBlockNumber = 100L, depositBlockHash = "0xdb", depositEpochHex = "0xe1",
        withdrawBlockNumber = null, withdrawBlockHash = null, withdrawEpochHex = null,
        compensation = 5L, unlockEpochHex = null, depositTimestamp = 7L,
        network = network, lastUpdatedAt = 9L, walletId = "w1",
    )

    @Test fun headersAndDaoCellsAreClearedExceptThisDevicesPendingDeposits() = runTest {
        db.headerCache().upsert(HeaderCacheRow("0xh1", "0x1", "0xe", "0x0", "0xd", "MAINNET", 1))
        db.headerCache().upsert(HeaderCacheRow("0xh2", "0x2", "0xe", "0x0", "0xd", "TESTNET", 1))
        val local = TransactionRow("0xlocal", "0x0", "", 1, "0", "dao_deposit", "1", 0,
            null, "MAINNET", "PENDING", true, 1, "w1", 1)
        db.transactions().insert(local)
        db.pendingBroadcasts().insert(
            PendingBroadcastRow("0xbroadcast", "w1", "MAINNET", "{}", "[]", "BROADCAST", 100, 0, 1, 1)
        )
        db.daoCells().upsert(cell("0xchain", "DEPOSITED"))
        db.daoCells().upsert(cell("0xstale", "DEPOSITING"))
        db.daoCells().upsert(cell("0xlocal", "DEPOSITING"))
        db.daoCells().upsert(cell("0xbroadcast", "DEPOSITING"))
        db.daoCells().upsert(cell("0xother", "DEPOSITED", network = "TESTNET"))

        db.verificationCache().invalidate("MAINNET", "g".repeat(32), emptyMap())

        assertNull(db.headerCache().getByBlockHash("0xh1"))
        assertNotNull(db.headerCache().getByBlockHash("0xh2"), "the other network's headers survive")
        assertNull(db.daoCells().getByOutPoint("0xchain", "0x0"))
        assertNull(db.daoCells().getByOutPoint("0xstale", "0x0"), "a pending deposit no local intent backs is chain state")
        assertNotNull(db.daoCells().getByOutPoint("0xlocal", "0x0"), "a local pending deposit survives")
        assertNotNull(db.daoCells().getByOutPoint("0xbroadcast", "0x0"), "a broadcast pending deposit survives")
        assertNotNull(db.daoCells().getByOutPoint("0xother", "0x0"), "the other network's rows survive")
    }

    @Test fun gateCommitIsOneTransactionAndAClosedGateRollsItBack() = runTest {
        val gate = RoomKmpChainCacheGate.forDatabase(db)
        assertFailsWith<IllegalStateException> { gate.requireReadyRevision("MAINNET") }
        assertTrue(gate.markVerified("MAINNET"))
        val ticket = gate.requireReadyRevision("MAINNET")
        gate.commitIfCurrent("MAINNET", ticket) { db.daoCells().upsert(cell("0xkept", "DEPOSITED")) }
        assertNotNull(db.daoCells().getByOutPoint("0xkept", "0x0"))

        // A close that arrives mid-commit waits for it: the commit lands, then
        // the gate closes (Android's close holds the same mutex a commit does).
        val second = gate.requireReadyRevision("MAINNET")
        var closer: Job? = null
        gate.commitIfCurrent("MAINNET", second) {
            db.daoCells().upsert(cell("0xlanded", "DEPOSITED"))
            closer = launch { gate.close() }
            assertTrue(gate.isReady("MAINNET"), "the gate is not closed under a commit in flight")
        }
        closer!!.join()
        assertNotNull(db.daoCells().getByOutPoint("0xlanded", "0x0"))
        assertFalse(gate.isReady("MAINNET"))
        // A stale ticket is refused before anything runs.
        assertTrue(gate.markVerified("MAINNET"))
        assertFailsWith<IllegalStateException> { gate.commitIfCurrent("MAINNET", second) { error("must not run") } }
    }

    /**
     * The DAO handback clears a marker and deletes a watchdog row in one gated
     * commit. On the real database a batch that fails part way, or whose gate
     * state changed, leaves BOTH untouched.
     */
    @Test fun markerClearAndBroadcastDeleteRollBackTogether() = runTest {
        val gate = RoomKmpChainCacheGate.forDatabase(db)
        val withdraws = RoomKmpPendingDaoWithdrawStore(db.pendingDaoWithdraws())
        val broadcasts = RoomKmpPendingBroadcastStore(db.pendingBroadcasts())
        withdraws.upsert(PendingDaoWithdrawRow("0xdep", "0x0", "0xw1", "w1", "MAINNET", createdAt = 1L))
        broadcasts.insert(
            PendingBroadcastRecord(
                txHash = "0xw1", state = PendingBroadcastRecord.STATE_BROADCAST, reservedInputs = "[]",
                signedTxJson = "{}", walletId = "w1", network = "MAINNET", submittedAtTipBlock = 5L,
                nullCount = 0, createdAt = 1L, lastCheckedAt = 1L,
            )
        )
        assertTrue(gate.markVerified("MAINNET"))
        val ticket = gate.requireReadyRevision("MAINNET")

        assertFails {
            gate.commitIfCurrent("MAINNET", ticket) {
                withdraws.deleteByDeposit("0xdep", "0x0")
                broadcasts.delete("0xw1")
                error("the batch fails after both writes")
            }
        }

        assertEquals(1, withdraws.getByWalletAndNetwork("w1", "MAINNET").size, "the marker is still there")
        assertEquals(1, broadcasts.getActive("w1", "MAINNET").size, "and so is the watchdog row")

        // Both go together when the batch completes.
        gate.commitIfCurrent("MAINNET", ticket) {
            withdraws.deleteByDeposit("0xdep", "0x0")
            broadcasts.delete("0xw1")
        }
        assertTrue(withdraws.getByWalletAndNetwork("w1", "MAINNET").isEmpty())
        assertTrue(broadcasts.getActive("w1", "MAINNET").isEmpty())
    }
}
