package com.rjnr.pocketnode.data.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * One cached Nervos DAO cell. Column names, types, nullability, the `''` default on
 * `walletId`, the (`txHash`, `index`) key and the wallet and network index mirror the
 * Android app's `DaoCellEntity`.
 */
@Entity(
    tableName = "dao_cells",
    primaryKeys = ["txHash", "index"],
    indices = [
        Index(
            value = ["walletId", "network"],
            name = "idx_dao_wallet_network"
        )
    ]
)
data class DaoCellRow(
    val txHash: String,
    val index: String,
    val capacity: Long,
    val status: String,
    val depositBlockNumber: Long,
    val depositBlockHash: String,
    val depositEpochHex: String?,
    val withdrawBlockNumber: Long?,
    val withdrawBlockHash: String?,
    val withdrawEpochHex: String?,
    val compensation: Long,
    val unlockEpochHex: String?,
    val depositTimestamp: Long,
    val network: String,
    val lastUpdatedAt: Long,
    @ColumnInfo(defaultValue = "''") val walletId: String = "",
)

/** Reads and writes [DaoCellRow]. Same statements as the Android `DaoCellDao`. */
@Dao
interface DaoCellRoomDao {

    @Query("SELECT * FROM dao_cells WHERE network = :network AND status NOT IN ('COMPLETED')")
    suspend fun getActiveByNetwork(network: String): List<DaoCellRow>

    @Query("SELECT * FROM dao_cells WHERE network = :network AND status = 'COMPLETED'")
    suspend fun getCompletedByNetwork(network: String): List<DaoCellRow>

    @Query("SELECT * FROM dao_cells WHERE txHash = :txHash AND `index` = :index")
    suspend fun getByOutPoint(txHash: String, index: String): DaoCellRow?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: DaoCellRow)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAll(rows: List<DaoCellRow>)

    /** Android defaults [updatedAt] to the wall clock; common code has none, so callers pass it. */
    @Query("UPDATE dao_cells SET status = :status, lastUpdatedAt = :updatedAt WHERE txHash = :txHash AND `index` = :index")
    suspend fun updateStatus(txHash: String, index: String, status: String, updatedAt: Long)

    /**
     * Rewrites only the compensation of one row. Never touches status and skips a
     * COMPLETED row, so a write-back racing the retirement of a claimed deposit cannot
     * bring it back. Returns the rows changed.
     */
    @Query(
        "UPDATE dao_cells SET compensation = :compensation " +
            "WHERE txHash = :txHash AND `index` = :index AND network = :network " +
            "AND walletId = :walletId AND status != 'COMPLETED'"
    )
    suspend fun updateCompensation(
        txHash: String,
        index: String,
        network: String,
        walletId: String,
        compensation: Long,
    ): Int

    @Query("DELETE FROM dao_cells WHERE network = :network")
    suspend fun deleteByNetwork(network: String)

    @Query("DELETE FROM dao_cells")
    suspend fun deleteAll()

    @Query("SELECT * FROM dao_cells WHERE walletId = :walletId AND network = :network AND status NOT IN ('COMPLETED')")
    suspend fun getActiveByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow>

    @Query("SELECT * FROM dao_cells WHERE walletId = :walletId AND network = :network AND status = 'COMPLETED'")
    suspend fun getCompletedByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow>

    @Query("DELETE FROM dao_cells WHERE walletId = :walletId AND network = :network")
    suspend fun deleteByWalletAndNetwork(walletId: String, network: String)
}
