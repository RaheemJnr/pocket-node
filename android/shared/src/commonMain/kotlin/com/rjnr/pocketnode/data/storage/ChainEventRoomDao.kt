package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/**
 * Reads and writes [EventWatchRow] and [EventClaimRow]. The Android app's `EventDao` carries the
 * same statements over its own entities.
 *
 * The two [Transaction] methods are the only multi-statement writes and hold the invariants the
 * detector relies on; see [ChainEventStore][com.rjnr.pocketnode.data.events.ChainEventStore].
 */
@Dao
interface ChainEventRoomDao {

    @Query("SELECT * FROM event_watch WHERE walletId = :walletId AND network = :network")
    suspend fun getWatch(walletId: String, network: String): EventWatchRow?

    @Query("SELECT * FROM event_watch WHERE network = :network AND retired = 0")
    suspend fun getActiveWatches(network: String): List<EventWatchRow>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertWatchIfAbsent(row: EventWatchRow): Long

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
    suspend fun insertClaims(claims: List<EventClaimRow>): List<Long>

    @Query("SELECT * FROM event_claims WHERE walletId = :walletId AND network = :network")
    suspend fun getClaims(walletId: String, network: String): List<EventClaimRow>

    /** Receipt claims only: a DAO claim is per cell and must outlive any age cutoff. */
    @Query("DELETE FROM event_claims WHERE kind = 'rx' AND claimedAt < :cutoffMs")
    suspend fun pruneReceiptClaims(cutoffMs: Long): Int

    /**
     * Insert-or-refresh one watch row. A new row starts with no baseline. An existing row keeps its
     * baseline and watermark untouched. A retired row is left exactly as it is (only [unretire]
     * brings it back), and a live row that now points at different lock args starts over. The
     * caller passes lock args already in the normalized spelling.
     */
    @Transaction
    suspend fun upsertWatch(walletId: String, network: String, lockArgs: String, now: Long) {
        val fresh = EventWatchRow(walletId, network, lockArgs, null, 0L, false, now)
        if (insertWatchIfAbsent(fresh) != -1L) return
        val existing = getWatch(walletId, network) ?: return
        if (!existing.retired && existing.lockArgs != lockArgs) resetWatch(walletId, network, lockArgs, now)
    }

    /**
     * Set the baseline and the watermark to [block] and land [claims], in one transaction, only
     * while the row is live and has no baseline. True when it did.
     */
    @Transaction
    suspend fun baseline(
        walletId: String,
        network: String,
        block: Long,
        claims: List<EventClaimRow>,
        now: Long,
    ): Boolean {
        if (setBaselineIfUnset(walletId, network, block, now) == 0) return false
        if (claims.isNotEmpty()) insertClaims(claims)
        return true
    }

    /**
     * Land [claims] and raise the watermark to [scannedBlock] (null leaves it) in one transaction,
     * and answer the claims that were new. A missing or retired row writes nothing and answers
     * empty, so a wallet removed mid-pass cannot notify.
     */
    @Transaction
    suspend fun commitScan(
        walletId: String,
        network: String,
        claims: List<EventClaimRow>,
        scannedBlock: Long?,
        now: Long,
    ): List<EventClaimRow> {
        val watch = getWatch(walletId, network) ?: return emptyList()
        if (watch.retired) return emptyList()
        val ids = if (claims.isEmpty()) emptyList() else insertClaims(claims)
        if (scannedBlock != null) raiseScanned(walletId, network, scannedBlock, now)
        return claims.filterIndexed { i, _ -> ids[i] != -1L }
    }
}
