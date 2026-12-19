package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.cellsJson
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositedCell
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.GATEWAY_NOW_MS
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.KEY
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.NETWORK
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.WALLET
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.feeCell
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.send.SendContext
import com.rjnr.pocketnode.data.storage.RoomKmpDaoCellStore
import com.rjnr.pocketnode.data.storage.RoomKmpHeaderCache
import com.rjnr.pocketnode.data.storage.RoomKmpPendingBroadcastStore
import com.rjnr.pocketnode.data.storage.RoomKmpPendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.RoomKmpPendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.RoomKmpTransactionStore
import com.rjnr.pocketnode.data.storage.createIosPocketNodeCoreDatabase
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [DaoFeed] over the Room KMP stores iOS ships. The behaviour is covered on
 * fakes by `DaoFeedTest`; this checks the part that needs the real tables: a
 * withdraw leaves BOTH persisted guards, the marker and the broadcast's input
 * reservation, and the reservation alone still refuses a second withdraw.
 */
class DaoFeedIosTest {

    private val path = NSTemporaryDirectory() + "m4-dao-feed-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    @Test
    fun `a withdraw is guarded by its reservation even without its marker`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val clock = { GATEWAY_NOW_MS }
            val readClock = { DaoReadFixture.NOW_MS }
            val transactions = RoomKmpTransactionStore(db.transactions(), NoopLogger, clock)
            val withdraws = RoomKmpPendingDaoWithdrawStore(db.pendingDaoWithdraws())
            val unlocks = RoomKmpPendingDaoUnlockStore(db.pendingDaoUnlocks())
            val cells = RoomKmpDaoCellStore(db.daoCells())
            val broadcasts = RoomKmpPendingBroadcastStore(db.pendingBroadcasts())
            val h = DaoSendHarness(
                api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell())),
                withdraws = withdraws,
                unlocks = unlocks,
                transactions = transactions,
                daoCells = cells,
                headerCache = RoomKmpHeaderCache(db.headerCache(), readClock),
                pendingBroadcasts = broadcasts,
                clock = clock,
                readClock = readClock,
            )
            val feed = DaoFeed(
                gateway = h.gateway,
                daoCells = cells,
                pendingDaoWithdraws = withdraws,
                pendingDaoUnlocks = unlocks,
                pendingBroadcasts = broadcasts,
                transactionStore = transactions,
                ledger = h.ledger,
                coordinator = h.coordinator,
                transactionBuilder = h.builder,
                json = DaoReadFixture.json,
                chainCacheGate = h.chainCacheGate,
                clock = readClock,
                queryContext = EmptyCoroutineContext,
            )
            val target = DaoTarget(
                SendContext(NetworkType.TESTNET, WALLET, DaoSendFixture.script, { false }, backgroundScope),
                DaoSendFixture.address,
            )
            val depositOutPoint = OutPoint(depositTx, "0x0")

            val hash = feed.withdraw(target, depositOutPoint, KEY)

            assertEquals(hash, db.pendingDaoWithdraws().getByWalletAndNetwork(WALLET, NETWORK).single().withdrawTxHash)
            val reserved = broadcasts.getActive(WALLET, NETWORK).single()
            assertEquals(hash, reserved.txHash)
            val snapshot = feed.snapshot(target)
            assertEquals(DaoCellStatus.WITHDRAWING, snapshot.deposits.single { it.outPoint == depositOutPoint }.status)
            assertTrue(normalizedOutPointKey(depositTx, "0x0") in snapshot.reservedOutPointKeys)

            // The marker write is the one that can fail after a broadcast. Without it
            // the reservation alone still refuses a second withdraw.
            withdraws.deleteByDeposit(depositTx, "0x0")
            val conflict = feed.conflict(target, depositOutPoint)
            assertEquals(DaoConflict.Kind.RESERVED, conflict?.kind)
            assertTrue(normalizedOutPointKey(depositTx, "0x0") in feed.snapshot(target).reservedOutPointKeys)
            val refused = runCatching { feed.withdraw(target, depositOutPoint, KEY) }
            assertEquals(DaoConflict.RESERVED_MESSAGE, refused.exceptionOrNull()?.message)
        } finally {
            db.close()
        }
    }
}
