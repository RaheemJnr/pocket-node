package com.rjnr.pocketnode.data.storage

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.entity.DaoCellEntity
import com.rjnr.pocketnode.data.database.entity.PendingDaoUnlockEntity
import com.rjnr.pocketnode.data.database.entity.PendingDaoWithdrawEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The Room bindings of the three DAO storage seams map every column to itself.
 *
 * The shared DAO read side writes through these, so a dropped or transposed column
 * would surface as a wrong compensation, a lost withdraw marker or a resurrected
 * claimed deposit, and rows written by older builds would read back wrong.
 *
 * The expected Entity and Row are written out as independent literals, never derived
 * from one another through the mapping, and every pair of same-typed columns holds a
 * distinct non-null value. A swap made symmetrically in both directions of the
 * mapping therefore still fails: the Row it produces differs from the Row literal.
 * Each table is checked four ways: entity to row, row to entity, store write read
 * back by the raw Android DAO, and raw DAO write read back through the store.
 */
@RunWith(RobolectricTestRunner::class)
class RoomDaoStoreAdaptersTest {

    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun teardown() {
        db.close()
    }

    // -- dao_cells --------------------------------------------------------------

    private val cellEntity = DaoCellEntity(
        txHash = "0xtx-hash",
        index = "0xindex",
        capacity = 1_000_00000000L,
        status = "LOCKED",
        depositBlockNumber = 101L,
        depositBlockHash = "0xdeposit-block-hash",
        depositEpochHex = "0xdeposit-epoch",
        withdrawBlockNumber = 202L,
        withdrawBlockHash = "0xwithdraw-block-hash",
        withdrawEpochHex = "0xwithdraw-epoch",
        compensation = 303L,
        unlockEpochHex = "0xunlock-epoch",
        depositTimestamp = 404L,
        network = "TESTNET",
        lastUpdatedAt = 505L,
        walletId = "wallet-id",
    )

    private val cellRow = DaoCellRow(
        txHash = "0xtx-hash",
        index = "0xindex",
        capacity = 1_000_00000000L,
        status = "LOCKED",
        depositBlockNumber = 101L,
        depositBlockHash = "0xdeposit-block-hash",
        depositEpochHex = "0xdeposit-epoch",
        withdrawBlockNumber = 202L,
        withdrawBlockHash = "0xwithdraw-block-hash",
        withdrawEpochHex = "0xwithdraw-epoch",
        compensation = 303L,
        unlockEpochHex = "0xunlock-epoch",
        depositTimestamp = 404L,
        network = "TESTNET",
        lastUpdatedAt = 505L,
        walletId = "wallet-id",
    )

    @Test
    fun `dao cell entity maps to the row literal`() {
        assertEquals(cellRow, cellEntity.toRow())
    }

    @Test
    fun `dao cell row maps to the entity literal`() {
        assertEquals(cellEntity, cellRow.toEntity())
    }

    @Test
    fun `dao cell written through the store reads back from the raw dao`() = runTest {
        RoomDaoCellStore(db.daoCellDao()).upsert(cellRow)
        assertEquals(cellEntity, db.daoCellDao().getByOutPoint(cellEntity.txHash, cellEntity.index))
    }

    @Test
    fun `dao cell written by the raw dao reads back through the store`() = runTest {
        db.daoCellDao().upsert(cellEntity)
        val store = RoomDaoCellStore(db.daoCellDao())
        assertEquals(cellRow, store.getByOutPoint(cellRow.txHash, cellRow.index))
        assertEquals(listOf(cellRow), store.getActiveByWalletAndNetwork(cellRow.walletId, cellRow.network))
    }

    @Test
    fun `dao cell store status compensation and delete reach the table`() = runTest {
        val store = RoomDaoCellStore(db.daoCellDao())
        store.upsert(cellRow)
        assertEquals(1, store.updateCompensation(cellRow.txHash, cellRow.index, cellRow.network, cellRow.walletId, 7L))
        store.updateStatus(cellRow.txHash, cellRow.index, "COMPLETED", updatedAt = 99L)

        assertEquals(
            cellEntity.copy(status = "COMPLETED", compensation = 7L, lastUpdatedAt = 99L),
            db.daoCellDao().getByOutPoint(cellRow.txHash, cellRow.index),
        )
        assertEquals(0, store.updateCompensation(cellRow.txHash, cellRow.index, cellRow.network, cellRow.walletId, 8L))

        store.deleteByNetwork(cellRow.network)
        assertNull(store.getByOutPoint(cellRow.txHash, cellRow.index))
    }

    // -- pending_dao_unlocks ----------------------------------------------------

    private val unlockEntity = PendingDaoUnlockEntity(
        withdrawingTxHash = "0xwithdrawing-tx",
        withdrawingIndex = "0xwithdrawing-index",
        unlockTxHash = "0xunlock-tx",
        walletId = "wallet-id",
        network = "TESTNET",
        createdAt = 606L,
    )

    private val unlockRow = PendingDaoUnlockRow(
        withdrawingTxHash = "0xwithdrawing-tx",
        withdrawingIndex = "0xwithdrawing-index",
        unlockTxHash = "0xunlock-tx",
        walletId = "wallet-id",
        network = "TESTNET",
        createdAt = 606L,
    )

    @Test
    fun `pending unlock entity maps to the row literal`() {
        assertEquals(unlockRow, unlockEntity.toRow())
    }

    @Test
    fun `pending unlock row maps to the entity literal`() {
        assertEquals(unlockEntity, unlockRow.toEntity())
    }

    @Test
    fun `pending unlock written through the store reads back from the raw dao`() = runTest {
        RoomPendingDaoUnlockStore(db.pendingDaoUnlockDao()).upsert(unlockRow)
        assertEquals(listOf(unlockEntity), db.pendingDaoUnlockDao().getByWalletAndNetwork("wallet-id", "TESTNET"))
    }

    @Test
    fun `pending unlock written by the raw dao reads back through the store`() = runTest {
        db.pendingDaoUnlockDao().upsert(unlockEntity)
        val store = RoomPendingDaoUnlockStore(db.pendingDaoUnlockDao())
        assertEquals(listOf(unlockRow), store.getByWalletAndNetwork("wallet-id", "TESTNET"))

        store.deleteByWithdrawingCell(unlockRow.withdrawingTxHash, unlockRow.withdrawingIndex)
        assertEquals(emptyList<PendingDaoUnlockRow>(), store.getByWalletAndNetwork("wallet-id", "TESTNET"))
    }

    // -- pending_dao_withdraws --------------------------------------------------

    private val withdrawEntity = PendingDaoWithdrawEntity(
        depositTxHash = "0xdeposit-tx",
        depositIndex = "0xdeposit-index",
        withdrawTxHash = "0xwithdraw-tx",
        walletId = "wallet-id",
        network = "TESTNET",
        createdAt = 707L,
    )

    private val withdrawRow = PendingDaoWithdrawRow(
        depositTxHash = "0xdeposit-tx",
        depositIndex = "0xdeposit-index",
        withdrawTxHash = "0xwithdraw-tx",
        walletId = "wallet-id",
        network = "TESTNET",
        createdAt = 707L,
    )

    @Test
    fun `pending withdraw entity maps to the row literal`() {
        assertEquals(withdrawRow, withdrawEntity.toRow())
    }

    @Test
    fun `pending withdraw row maps to the entity literal`() {
        assertEquals(withdrawEntity, withdrawRow.toEntity())
    }

    @Test
    fun `pending withdraw written through the store reads back from the raw dao`() = runTest {
        RoomPendingDaoWithdrawStore(db.pendingDaoWithdrawDao()).upsert(withdrawRow)
        assertEquals(listOf(withdrawEntity), db.pendingDaoWithdrawDao().getByWalletAndNetwork("wallet-id", "TESTNET"))
    }

    @Test
    fun `pending withdraw written by the raw dao reads back through the store`() = runTest {
        db.pendingDaoWithdrawDao().upsert(withdrawEntity)
        val store = RoomPendingDaoWithdrawStore(db.pendingDaoWithdrawDao())
        assertEquals(listOf(withdrawRow), store.getByWalletAndNetwork("wallet-id", "TESTNET"))

        store.deleteByDeposit(withdrawRow.depositTxHash, withdrawRow.depositIndex)
        assertEquals(emptyList<PendingDaoWithdrawRow>(), store.getByWalletAndNetwork("wallet-id", "TESTNET"))
    }
}
