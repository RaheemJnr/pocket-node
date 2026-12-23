package com.rjnr.pocketnode.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.rjnr.pocketnode.data.database.entity.SyncProgressEntity

@Dao
interface SyncProgressDao {

    @Query("SELECT * FROM sync_progress WHERE walletId = :walletId AND network = :network LIMIT 1")
    suspend fun get(walletId: String, network: String): SyncProgressEntity?

    @Query("SELECT * FROM sync_progress WHERE network = :network")
    suspend fun getAllForNetwork(network: String): List<SyncProgressEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: SyncProgressEntity)

    /**
     * Lowers the saved point only (preserves lightStartBlockNumber), never
     * raising it: `MIN(localSavedBlockNumber, :block)`. Returns rows matched
     * (0 = no row; nothing is created). Sync diet step 4 (K3): the saved point
     * only ever stays put or falls until K4 removes it.
     */
    @Query("UPDATE sync_progress SET localSavedBlockNumber = MIN(localSavedBlockNumber, :block), updatedAt = :ts WHERE walletId = :walletId AND network = :network")
    suspend fun lowerLocalSaved(walletId: String, network: String, block: Long, ts: Long): Int

    /**
     * Atomic update of registration metadata only (preserves localSavedBlockNumber).
     * Returns rows affected (0 = no row, caller falls back to upsert).
     * Closes the get→upsert race window in setScriptsAndRecord vs a
     * concurrent lowering of the saved point.
     */
    @Query("UPDATE sync_progress SET lightStartBlockNumber = :lightStart, updatedAt = :ts WHERE walletId = :walletId AND network = :network")
    suspend fun updateLightStart(walletId: String, network: String, lightStart: Long, ts: Long): Int

    /**
     * [updateLightStart] that never raises the start: keeps
     * `MIN(lightStartBlockNumber, :lightStart)` (sync diet step 3a). Returns
     * rows matched (0 = no row, caller falls back to upsert).
     */
    @Query("UPDATE sync_progress SET lightStartBlockNumber = MIN(lightStartBlockNumber, :lightStart), updatedAt = :ts WHERE walletId = :walletId AND network = :network")
    suspend fun lowerLightStart(walletId: String, network: String, lightStart: Long, ts: Long): Int

    @Query("DELETE FROM sync_progress WHERE walletId = :walletId")
    suspend fun deleteForWallet(walletId: String)
}
