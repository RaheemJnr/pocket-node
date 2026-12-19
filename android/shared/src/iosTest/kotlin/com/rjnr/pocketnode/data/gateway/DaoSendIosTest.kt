package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.gateway.DaoReadFixture.cellsJson
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositTx
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositedCell
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.GATEWAY_NOW_MS
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.KEY
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.NETWORK
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.WALLET
import com.rjnr.pocketnode.data.gateway.DaoSendFixture.feeCell
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawRow
import com.rjnr.pocketnode.data.storage.RoomKmpDaoCellStore
import com.rjnr.pocketnode.data.storage.RoomKmpHeaderCache
import com.rjnr.pocketnode.data.storage.RoomKmpPendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.RoomKmpPendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.RoomKmpTransactionStore
import com.rjnr.pocketnode.data.storage.createIosPocketNodeCoreDatabase
import com.rjnr.pocketnode.core.log.NoopLogger
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The shared DAO send side over the Room KMP stores, the binding iOS ships.
 *
 * The behaviour itself is covered on fakes by `DaoGatewaySendTest` in commonTest,
 * which runs on the JVM host too. This suite checks only what needs the real
 * database: a phase-1 withdraw's marker lands in the shared `pending_dao_withdraws`
 * table, overlays the deposit on the next refresh, and is cleared once the
 * withdraw's own row in the shared `transactions` table reads FAILED.
 */
class DaoSendIosTest {

    private val path = NSTemporaryDirectory() + "m4-dao-send-${Random.nextLong()}.db"

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    @Test
    fun `a withdraw marker round trips through the shared tables`() = runTest {
        val db = createIosPocketNodeCoreDatabase(path)
        try {
            val clock = { GATEWAY_NOW_MS }
            val readClock = { DaoReadFixture.NOW_MS }
            val transactions = RoomKmpTransactionStore(db.transactions(), NoopLogger, clock)
            val h = DaoSendHarness(
                api = BroadcastingDaoLightClient(cellsJson(depositedCell(), feeCell())),
                withdraws = RoomKmpPendingDaoWithdrawStore(db.pendingDaoWithdraws()),
                unlocks = RoomKmpPendingDaoUnlockStore(db.pendingDaoUnlocks()),
                transactions = transactions,
                daoCells = RoomKmpDaoCellStore(db.daoCells()),
                headerCache = RoomKmpHeaderCache(db.headerCache(), readClock),
                clock = clock,
                readClock = readClock,
            )
            val depositOutPoint = OutPoint(depositTx, "0x0")

            val hash = h.gateway.withdrawFromDao(h.ctx(backgroundScope), depositOutPoint, KEY).getOrThrow()

            assertEquals(
                listOf(
                    PendingDaoWithdrawRow(
                        depositTxHash = depositTx,
                        depositIndex = "0x0",
                        withdrawTxHash = hash,
                        walletId = WALLET,
                        network = NETWORK,
                        createdAt = GATEWAY_NOW_MS,
                    )
                ),
                db.pendingDaoWithdraws().getByWalletAndNetwork(WALLET, NETWORK),
            )
            assertEquals("PENDING", transactions.getStatus(hash))
            assertEquals(listOf(depositOutPoint), h.gateway.getInFlightWithdrawOutPoints(h.ctx(backgroundScope)))

            // Still pending: the deposit reads WITHDRAWING and the marker stays.
            val inFlight = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
            assertEquals(DaoCellStatus.WITHDRAWING, inFlight.single { it.outPoint == depositOutPoint }.status)
            assertEquals(1, db.pendingDaoWithdraws().getByWalletAndNetwork(WALLET, NETWORK).size)

            // The withdraw failed: the marker is cleared and the deposit offered again.
            transactions.updateTransactionStatus(hash, "FAILED")
            val handedBack = h.gateway.getDaoDeposits(h.ctx(backgroundScope)).getOrThrow()
            assertEquals(DaoCellStatus.DEPOSITED, handedBack.single { it.outPoint == depositOutPoint }.status)
            assertTrue(db.pendingDaoWithdraws().getByWalletAndNetwork(WALLET, NETWORK).isEmpty())
        } finally {
            db.close()
        }
    }
}
