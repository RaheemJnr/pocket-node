package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * In-flight DAO phase-2 unlock, keyed by the withdrawing cell's outpoint. The durable
 * marker that overlays the cell's status as unlocking until the unlock commits or fails.
 * Mirrors the Android app's `PendingDaoUnlockEntity`.
 */
@Entity(
    tableName = "pending_dao_unlocks",
    primaryKeys = ["withdrawingTxHash", "withdrawingIndex"],
    indices = [Index(value = ["walletId", "network"], name = "idx_pending_unlock_wallet_network")]
)
data class PendingDaoUnlockRow(
    val withdrawingTxHash: String,
    val withdrawingIndex: String,
    val unlockTxHash: String,
    val walletId: String,
    val network: String,
    val createdAt: Long,
)

/** Reads and writes [PendingDaoUnlockRow]. Same statements as the Android `PendingDaoUnlockDao`. */
@Dao
interface PendingDaoUnlockRoomDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: PendingDaoUnlockRow)

    @Query("SELECT * FROM pending_dao_unlocks WHERE walletId = :walletId AND network = :network")
    suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoUnlockRow>

    @Query(
        "DELETE FROM pending_dao_unlocks " +
            "WHERE withdrawingTxHash = :withdrawingTxHash AND withdrawingIndex = :withdrawingIndex"
    )
    suspend fun deleteByWithdrawingCell(withdrawingTxHash: String, withdrawingIndex: String)

    @Query("DELETE FROM pending_dao_unlocks WHERE walletId = :walletId AND network = :network")
    suspend fun deleteByWalletAndNetwork(walletId: String, network: String)

    @Query("DELETE FROM pending_dao_unlocks WHERE network = :network")
    suspend fun deleteByNetwork(network: String)

    @Query("DELETE FROM pending_dao_unlocks")
    suspend fun deleteAll()
}
