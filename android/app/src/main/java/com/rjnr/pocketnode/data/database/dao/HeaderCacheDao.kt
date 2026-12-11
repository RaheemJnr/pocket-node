package com.rjnr.pocketnode.data.database.dao

import androidx.room.*
import com.rjnr.pocketnode.data.database.entity.HeaderCacheEntity

@Dao
interface HeaderCacheDao {

    @Query("SELECT * FROM header_cache WHERE blockHash = :blockHash")
    suspend fun getByBlockHash(blockHash: String): HeaderCacheEntity?

    /**
     * The latest header stored for a height. Headers are written from the light client's own
     * answers, so the latest is the canonical one in practice; a cached orphan stored after the
     * canonical block could not be told apart cheaply. The caller fails closed (re-resolves)
     * on any mismatch or miss. Served by `idx_header_network_number`.
     */
    @Query("SELECT * FROM header_cache WHERE network = :network AND number = :number ORDER BY cachedAt DESC LIMIT 1")
    suspend fun getByNumber(number: String, network: String): HeaderCacheEntity?

    @Query("SELECT * FROM header_cache WHERE network = :network")
    suspend fun getByNetwork(network: String): List<HeaderCacheEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: HeaderCacheEntity)

    @Query("DELETE FROM header_cache WHERE network = :network")
    suspend fun deleteByNetwork(network: String)

    @Query("DELETE FROM header_cache")
    suspend fun deleteAll()
}
