package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Query

/**
 * Reads and writes [SyncStartRow]. Shared by both databases: the Android app's
 * `SyncStartDao` extends it, the shared-core database exposes it directly.
 *
 * No statement here raises a start except [setExact], the user's own change
 * of sync start. There is deliberately no delete: removing a wallet's row
 * needs a second, independent signal and stays with the erasers.
 */
@Dao
interface SyncStartRoomDao {

    @Query("SELECT * FROM sync_start WHERE walletId = :walletId AND network = :network")
    suspend fun get(walletId: String, network: String): SyncStartRow?

    @Query("SELECT * FROM sync_start ORDER BY walletId, network")
    suspend fun all(): List<SyncStartRow>

    /** Every row recorded for [network], in no particular order. */
    @Query("SELECT * FROM sync_start WHERE network = :network")
    suspend fun getAllForNetwork(network: String): List<SyncStartRow>

    /** Creates the row at [startBlock]; an existing row is never replaced. */
    @Query("INSERT OR IGNORE INTO sync_start (walletId, network, startBlock, updatedAt) VALUES (:walletId, :network, :startBlock, :ts)")
    suspend fun seed(walletId: String, network: String, startBlock: Long, ts: Long)

    /** Keeps the lower of the stored start and [startBlock]. Returns rows matched (0 = no row). */
    @Query("UPDATE sync_start SET startBlock = MIN(startBlock, :startBlock), updatedAt = :ts WHERE walletId = :walletId AND network = :network")
    suspend fun lower(walletId: String, network: String, startBlock: Long, ts: Long): Int

    /** Sets the start to exactly [startBlock] (the user changed it). Returns rows matched (0 = no row). */
    @Query("UPDATE sync_start SET startBlock = :startBlock, updatedAt = :ts WHERE walletId = :walletId AND network = :network")
    suspend fun setExact(walletId: String, network: String, startBlock: Long, ts: Long): Int
}
