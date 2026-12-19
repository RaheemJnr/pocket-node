package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * In-flight DAO phase-1 withdraw, keyed by the deposit cell's outpoint. The durable
 * marker that overlays the deposit's status as withdrawing until the transaction commits
 * or fails. Mirrors the Android app's `PendingDaoWithdrawEntity`.
 */
@Entity(
    tableName = "pending_dao_withdraws",
    primaryKeys = ["depositTxHash", "depositIndex"],
    indices = [Index(value = ["walletId", "network"], name = "idx_pending_withdraw_wallet_network")]
)
data class PendingDaoWithdrawRow(
    val depositTxHash: String,
    val depositIndex: String,
    val withdrawTxHash: String,
    val walletId: String,
    val network: String,
    val createdAt: Long,
)

/** Reads and writes [PendingDaoWithdrawRow]. Same statements as the Android `PendingDaoWithdrawDao`. */
@Dao
interface PendingDaoWithdrawRoomDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: PendingDaoWithdrawRow)

    @Query("SELECT * FROM pending_dao_withdraws WHERE walletId = :walletId AND network = :network")
    suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoWithdrawRow>

    @Query("DELETE FROM pending_dao_withdraws WHERE depositTxHash = :depositTxHash AND depositIndex = :depositIndex")
    suspend fun deleteByDeposit(depositTxHash: String, depositIndex: String)

    @Query("DELETE FROM pending_dao_withdraws WHERE walletId = :walletId AND network = :network")
    suspend fun deleteByWalletAndNetwork(walletId: String, network: String)

    @Query("DELETE FROM pending_dao_withdraws WHERE network = :network")
    suspend fun deleteByNetwork(network: String)

    @Query("DELETE FROM pending_dao_withdraws")
    suspend fun deleteAll()
}
