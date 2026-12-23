package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** Display-only historical hints. Never convert this row to a transaction receipt. */
@Entity(tableName = "history_archive", primaryKeys = ["walletId", "network", "txHash"])
data class HistoryArchiveRow(
    val walletId: String, val network: String, val txHash: String,
    val blockNumberHint: String?, val timestampHint: Long?, val balanceChangeHint: String?,
    val directionHint: String?, val feeHint: String?,
)

/** Historical DAO locators only; not an inclusion, withdrawal or balance proof. */
@Entity(tableName = "dao_history_archive", primaryKeys = ["walletId", "network", "txHash", "outputIndex"])
data class DaoHistoryArchiveRow(
    val walletId: String, val network: String, val txHash: String, val outputIndex: String,
    val depositBlockHint: Long?, val withdrawBlockHint: Long?, val capacityHint: Long?, val statusHint: String?,
)

/** Legacy table, kept for the schema and the wipes. Nothing creates or reads rows any more. */
@Entity(tableName = "history_recovery_jobs", primaryKeys = ["walletId", "network"])
data class HistoryRecoveryJob(
    val walletId: String, val network: String, val generation: String,
    val startBlock: Long, val previousLightStart: Long?, val previousSavedBlock: Long?,
    val targetBlock: Long?, val scriptJson: String?, val status: String,
)

@Entity(tableName = "history_recovery_epochs", primaryKeys = ["network"])
data class HistoryRecoveryEpoch(val network: String, val generation: String)

/** Legacy table, kept for the schema and the wipes. Nothing creates or reads rows any more. */
@Entity(tableName = "history_script_recovery_jobs", primaryKeys = ["parentWalletId", "network", "scriptJson"])
data class HistoryScriptRecoveryJob(
    val parentWalletId: String, val network: String, val scriptJson: String,
    val generation: String, val targetBlock: Long?, val status: String,
)

/** A wallet's archived transaction block, as stored (hex, e.g. "0x1a2"). */
data class WalletBlockHint(val walletId: String, val block: String?)

/** A wallet and one block height. */
data class WalletHeight(val walletId: String, val height: Long)

/** Rescan margin below the earliest archived activity. */
const val OWN_START_MARGIN = 1_000L

/**
 * Each wallet's own start after a chain-cache handoff: the lowest of its
 * mode-derived start, its previous registration start ([progressStarts]), its
 * earliest archived transaction block and its earliest archived DAO deposit
 * (each archive hint minus [OWN_START_MARGIN]), clamped at 0. These are
 * positions, never evidence, so they are safe to keep across a wipe.
 *
 * The result maps wallets to the saved block to seed. A wallet whose own
 * start is 0 because its mode is Full history gets no entry: a missing row
 * registers from its mode start, which is genesis. Any other 0 is seeded as
 * 1, because a saved block of 0 means "no progress" and would register from
 * the mode start (the tip for New wallet). A wallet with nothing known gets
 * no entry and registers from its mode start.
 */
fun walletOwnStarts(
    /** Per wallet: the lower of its registration start and its saved progress. */
    progressStarts: Map<String, Long>,
    archiveHints: List<WalletBlockHint>,
    daoHints: Map<String, Long>,
    modeStarts: Map<String, Long>,
): Map<String, Long> {
    val txHints = archiveHints
        .mapNotNull { hint -> hint.block?.removePrefix("0x")?.toLongOrNull(16)?.takeIf { it > 0 }?.let { hint.walletId to it } }
        .groupBy({ it.first }, { it.second })
        .mapValues { (_, blocks) -> blocks.min() }
    val wallets = progressStarts.keys + txHints.keys + daoHints.keys + modeStarts.keys
    val result = mutableMapOf<String, Long>()
    for (walletId in wallets) {
        val candidates = listOfNotNull(
            modeStarts[walletId],
            progressStarts[walletId],
            txHints[walletId]?.let { it - OWN_START_MARGIN },
            daoHints[walletId]?.takeIf { it > 0 }?.let { it - OWN_START_MARGIN },
        ).map { it.coerceAtLeast(0L) }
        val start = candidates.minOrNull() ?: continue
        when {
            start > 0 -> result[walletId] = start
            modeStarts[walletId] == 0L -> Unit
            else -> result[walletId] = 1L
        }
    }
    return result
}

/** Shared SQL contract used by both databases. Capture runs before evidence erasure. */
@Dao
interface HistoryRecoveryRoomDao {
    @Query("SELECT * FROM dao_history_archive WHERE walletId = :walletId AND network = :network")
    suspend fun daoHints(walletId: String, network: String): List<DaoHistoryArchiveRow>

    // Bounded presentation reads. Existing recovery reconciliation reads stay unchanged.
    @Query("SELECT * FROM history_archive WHERE walletId = :walletId AND network = :network AND txHash NOT IN (SELECT txHash FROM transactions WHERE walletId = :walletId AND network = :network AND status != 'UNVERIFIED') ORDER BY timestampHint DESC, txHash LIMIT 100")
    suspend fun displayArchive(walletId: String, network: String): List<HistoryArchiveRow>

    @Query("SELECT * FROM history_archive WHERE walletId = :walletId AND network = :network AND txHash NOT IN (SELECT txHash FROM transactions WHERE walletId = :walletId AND network = :network AND status != 'UNVERIFIED') ORDER BY timestampHint DESC, txHash LIMIT 100")
    fun observeDisplayArchive(walletId: String, network: String): Flow<List<HistoryArchiveRow>>

    @Query("SELECT * FROM dao_history_archive WHERE walletId = :walletId AND network = :network AND (statusHint IS NULL OR statusHint != 'COMPLETED') ORDER BY txHash, outputIndex LIMIT 20")
    suspend fun displayDaoHints(walletId: String, network: String): List<DaoHistoryArchiveRow>

    @Query("SELECT * FROM dao_history_archive WHERE walletId = :walletId AND network = :network AND (statusHint IS NULL OR statusHint != 'COMPLETED') ORDER BY txHash, outputIndex LIMIT 20")
    fun observeDisplayDaoHints(walletId: String, network: String): Flow<List<DaoHistoryArchiveRow>>

    @Query("SELECT * FROM history_archive WHERE walletId = :walletId AND network = :network AND txHash NOT IN (SELECT txHash FROM transactions WHERE walletId = :walletId AND network = :network AND status != 'UNVERIFIED')")
    fun observeArchive(walletId: String, network: String): Flow<List<HistoryArchiveRow>>

    @Query("SELECT * FROM history_archive WHERE walletId = :walletId AND network = :network AND txHash NOT IN (SELECT txHash FROM transactions WHERE walletId = :walletId AND network = :network AND status != 'UNVERIFIED')")
    suspend fun archive(walletId: String, network: String): List<HistoryArchiveRow>

    @Query("SELECT generation FROM history_recovery_epochs WHERE network = :network")
    suspend fun generation(network: String): String?

    @Query("INSERT OR REPLACE INTO history_archive SELECT t.walletId, t.network, t.txHash, COALESCE(CASE WHEN t.status = 'UNVERIFIED' THEN NULL ELSE t.blockNumber END, a.blockNumberHint), COALESCE(CASE WHEN t.timestamp > 0 THEN t.timestamp ELSE NULL END, a.timestampHint), COALESCE(CASE WHEN t.status = 'UNVERIFIED' THEN NULL ELSE t.balanceChange END, a.balanceChangeHint), COALESCE(NULLIF(t.direction, ''), a.directionHint), COALESCE(CASE WHEN t.status = 'UNVERIFIED' THEN NULL ELSE t.fee END, a.feeHint) FROM transactions t LEFT JOIN history_archive a ON a.walletId = t.walletId AND a.network = t.network AND a.txHash = t.txHash WHERE t.network = :network AND NOT (t.isLocal = 1 AND t.status IN ('PENDING', 'FAILED'))")
    suspend fun captureArchive(network: String)

    @Query("INSERT OR REPLACE INTO history_recovery_epochs VALUES (:network, :generation)")
    suspend fun recordEpoch(network: String, generation: String)

    @Query("SELECT walletId, blockNumberHint AS block FROM history_archive WHERE network = :network AND blockNumberHint IS NOT NULL")
    suspend fun archiveBlockHints(network: String): List<WalletBlockHint>

    @Query("SELECT walletId, MIN(depositBlockHint) AS height FROM dao_history_archive WHERE network = :network AND depositBlockHint IS NOT NULL GROUP BY walletId")
    suspend fun daoDepositHints(network: String): List<WalletHeight>

    /**
     * The lower of each wallet's registration start and its saved progress. A
     * saved point of 0 means "unknown" (a resync zeroes it and, since K3,
     * nothing raises it again), so it falls back to the start rather than
     * pulling the wallet down to genesis. A bare NULLIF inside MIN would
     * return NULL in SQLite, hence the COALESCE.
     */
    @Query("SELECT walletId, MIN(lightStartBlockNumber, COALESCE(NULLIF(localSavedBlockNumber, 0), lightStartBlockNumber)) AS height FROM sync_progress WHERE network = :network")
    suspend fun progressStarts(network: String): List<WalletHeight>

    /**
     * Lowers a wallet's start choice and saved point to [start], each keeping
     * the lower of its value and [start]; never raises either. Returns rows
     * matched (0 = no row).
     */
    @Query("UPDATE sync_progress SET lightStartBlockNumber = MIN(lightStartBlockNumber, :start), localSavedBlockNumber = MIN(localSavedBlockNumber, :start), updatedAt = :now WHERE walletId = :walletId AND network = :network")
    suspend fun lowerProgress(walletId: String, network: String, start: Long, now: Long): Int

    /** Creates a wallet's row at [start]; an existing row is never replaced (lower it with [lowerProgress]). */
    @Query("INSERT OR IGNORE INTO sync_progress (walletId, network, lightStartBlockNumber, localSavedBlockNumber, updatedAt) VALUES (:walletId, :network, :start, :start, :now)")
    suspend fun seedProgress(walletId: String, network: String, start: Long, now: Long)

    /**
     * A chain-cache handoff (a new verification generation: a 1.8.6 store's
     * evidence was wiped, or a store was set aside) keeps each wallet's
     * POSITION while its evidence is re-verified: every wallet's progress is
     * lowered to its own start ([walletOwnStarts]) so it rescans from there,
     * never from the tip and never from genesis unless Full history. Call
     * after [captureArchive] so the archived hints are current. [modeStarts]
     * is each wallet's mode-derived start where known (0 for Full history).
     *
     * Sync diet step 4 (K3): no row is deleted and no value raised. A row is
     * lowered to its own start (to 0 for a Full history wallet whose own start
     * is genesis, which [walletOwnStarts] leaves out); a wallet with a start
     * and no row gets one. Running it twice changes nothing more.
     *
     * Limit (as in #631): this runs before the light client starts, so the
     * tip is usually unknown and tip-relative mode starts (New wallet,
     * Recent) are not available. Those wallets fall back to the lowest of
     * their registration start, saved progress and archived history; a wallet
     * with none of these gets no row and registers from its mode start once
     * the tip is known.
     */
    @Transaction
    suspend fun rebaseProgress(network: String, modeStarts: Map<String, Long>, now: Long) {
        val progress = progressStarts(network).associate { it.walletId to it.height }
        val starts = walletOwnStarts(
            progressStarts = progress,
            archiveHints = archiveBlockHints(network),
            daoHints = daoDepositHints(network).associate { it.walletId to it.height },
            modeStarts = modeStarts,
        )
        for (walletId in progress.keys) lowerProgress(walletId, network, starts[walletId] ?: 0L, now)
        for ((walletId, start) in starts) {
            if (walletId !in progress) seedProgress(walletId, network, start, now)
        }
    }
}
