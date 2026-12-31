package com.rjnr.pocketnode.data.database.dao

import androidx.room.Dao
import androidx.room.Query
import com.rjnr.pocketnode.data.storage.SyncStartRoomDao

/**
 * App-owned Room implementation of the shared `sync_start` contract. The
 * statements the start choice is read and written with stay in
 * [SyncStartRoomDao]; this adds only the per-wallet delete the app's wallet
 * removal paths run (each with its own second signal).
 */
@Dao
interface SyncStartDao : SyncStartRoomDao {

    @Query("DELETE FROM sync_start WHERE walletId = :walletId")
    suspend fun deleteForWallet(walletId: String)
}
