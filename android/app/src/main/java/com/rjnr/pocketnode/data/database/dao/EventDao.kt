package com.rjnr.pocketnode.data.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import com.rjnr.pocketnode.data.database.entity.EventClaimEntity
import com.rjnr.pocketnode.data.database.entity.EventWatchEntity

/** Same statements as the shared module's `ChainEventRoomDao`, over the app's entities. */
@Dao
interface EventDao {

    @Query("SELECT * FROM event_watch WHERE walletId = :walletId AND network = :network")
    suspend fun getWatch(walletId: String, network: String): EventWatchEntity?

    @Query("SELECT * FROM event_watch WHERE network = :network AND retired = 0")
    suspend fun getActiveWatches(network: String): List<EventWatchEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertWatchIfAbsent(row: EventWatchEntity): Long

    /** Re-point a row at [lockArgs] with no baseline: it baselines afresh at the next fresh tip. */
    @Query(
        "UPDATE event_watch SET lockArgs = :lockArgs, baselineBlock = NULL, scannedBlock = 0, " +
            "retired = 0, updatedAt = :now WHERE walletId = :walletId AND network = :network"
    )
    suspend fun resetWatch(walletId: String, network: String, lockArgs: String, now: Long): Int

    @Query("UPDATE event_watch SET retired = 1, updatedAt = :now WHERE walletId = :walletId")
    suspend fun retire(walletId: String, now: Long): Int

    /** Brings a retired wallet back with no baseline; a live row is left alone. */
    @Query(
        "UPDATE event_watch SET retired = 0, baselineBlock = NULL, scannedBlock = 0, updatedAt = :now " +
            "WHERE walletId = :walletId AND retired = 1"
    )
    suspend fun unretire(walletId: String, now: Long): Int

    /** Sets the baseline and the watermark together, only while no baseline exists. */
    @Query(
        "UPDATE event_watch SET baselineBlock = :block, scannedBlock = :block, updatedAt = :now " +
            "WHERE walletId = :walletId AND network = :network AND retired = 0 AND baselineBlock IS NULL"
    )
    suspend fun setBaselineIfUnset(walletId: String, network: String, block: Long, now: Long): Int

    /** Raises the watermark to [block]; never lowers it. */
    @Query(
        "UPDATE event_watch SET scannedBlock = MAX(scannedBlock, :block), updatedAt = :now " +
            "WHERE walletId = :walletId AND network = :network AND retired = 0"
    )
    suspend fun raiseScanned(walletId: String, network: String, block: Long, now: Long): Int

    /** One id per claim, in order: the row id when it landed, -1 when the key already existed. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertClaims(claims: List<EventClaimEntity>): List<Long>

    @Query("SELECT * FROM event_claims WHERE walletId = :walletId AND network = :network")
    suspend fun getClaims(walletId: String, network: String): List<EventClaimEntity>

    /** Receipt claims only: a DAO claim is per cell and must outlive any age cutoff. */
    @Query("DELETE FROM event_claims WHERE kind = 'rx' AND claimedAt < :cutoffMs")
    suspend fun pruneReceiptClaims(cutoffMs: Long): Int

    @Query("DELETE FROM event_watch WHERE walletId = :walletId")
    suspend fun deleteWatchForWallet(walletId: String): Int

    @Query("DELETE FROM event_claims WHERE walletId = :walletId")
    suspend fun deleteClaimsForWallet(walletId: String): Int

    /** Insert-or-refresh one watch row; see the shared `ChainEventRoomDao.upsertWatch`. */
    @Transaction
    suspend fun upsertWatch(walletId: String, network: String, lockArgs: String, now: Long) {
        val fresh = EventWatchEntity(walletId, network, lockArgs, null, 0L, false, now)
        if (insertWatchIfAbsent(fresh) != -1L) return
        val existing = getWatch(walletId, network) ?: return
        if (!existing.retired && existing.lockArgs != lockArgs) resetWatch(walletId, network, lockArgs, now)
    }

    /** Baseline, watermark and claims in one transaction; see the shared `ChainEventRoomDao.baseline`. */
    @Transaction
    suspend fun baseline(
        walletId: String,
        network: String,
        block: Long,
        claims: List<EventClaimEntity>,
        now: Long,
    ): Boolean {
        if (setBaselineIfUnset(walletId, network, block, now) == 0) return false
        if (claims.isNotEmpty()) insertClaims(claims)
        return true
    }

    /** Land claims and raise the watermark atomically; see the shared `ChainEventRoomDao.commitScan`. */
    @Transaction
    suspend fun commitScan(
        walletId: String,
        network: String,
        claims: List<EventClaimEntity>,
        scannedBlock: Long?,
        now: Long,
    ): List<EventClaimEntity> {
        val watch = getWatch(walletId, network) ?: return emptyList()
        if (watch.retired) return emptyList()
        val ids = if (claims.isEmpty()) emptyList() else insertClaims(claims)
        if (scannedBlock != null) raiseScanned(walletId, network, scannedBlock, now)
        return claims.filterIndexed { i, _ -> ids[i] != -1L }
    }
}
