package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * One cached block header, keyed by block hash. Column names and types and the
 * network and number index mirror the Android app's `HeaderCacheEntity`.
 */
@Entity(
    tableName = "header_cache",
    indices = [
        Index(
            value = ["network", "number"],
            name = "idx_header_network_number"
        )
    ]
)
data class HeaderCacheRow(
    @PrimaryKey val blockHash: String,
    val number: String,
    val epoch: String,
    val timestamp: String,
    val dao: String,
    val network: String,
    val cachedAt: Long,
)

/** Reads and writes [HeaderCacheRow]. Same statements as the Android `HeaderCacheDao`. */
@Dao
interface HeaderCacheRoomDao {

    @Query("SELECT * FROM header_cache WHERE blockHash = :blockHash")
    suspend fun getByBlockHash(blockHash: String): HeaderCacheRow?

    @Query("SELECT * FROM header_cache WHERE network = :network")
    suspend fun getByNetwork(network: String): List<HeaderCacheRow>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(row: HeaderCacheRow)

    @Query("DELETE FROM header_cache WHERE network = :network")
    suspend fun deleteByNetwork(network: String)

    @Query("DELETE FROM header_cache")
    suspend fun deleteAll()
}
