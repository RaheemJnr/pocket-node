package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction

/** Chain evidence only. Pending broadcasts, user settings and keys are never touched. */
@Dao
interface VerificationCacheRoomDao : HistoryRecoveryRoomDao {
    @Query("DELETE FROM sync_progress WHERE network = :network")
    suspend fun clearProgress(network: String)

    @Query("DELETE FROM balance_cache WHERE network = :network")
    suspend fun clearBalances(network: String)

    @Query("DELETE FROM header_cache WHERE network = :network")
    suspend fun clearHeaders(network: String)

    /**
     * Every `dao_cells` row of [network] except a pending deposit this device
     * created: DEPOSITING with its transaction still a local row or a pending
     * broadcast. Same statement as Android's verification gate. The pending
     * DAO marker tables are separate durable intent and survive.
     */
    @Query(
        "DELETE FROM dao_cells WHERE network = :network AND NOT (status = 'DEPOSITING' AND " +
            "(txHash IN (SELECT txHash FROM transactions WHERE isLocal = 1 AND network = dao_cells.network) " +
            "OR txHash IN (SELECT txHash FROM pending_broadcasts WHERE network = dao_cells.network)))"
    )
    suspend fun clearDaoCells(network: String)

    @Query("UPDATE transactions SET status = 'UNVERIFIED', confirmations = 0, blockNumber = '0x0', blockHash = '', blockTimestampHex = NULL, balanceChange = '0', fee = '', fee_shannons = NULL WHERE network = :network AND NOT (isLocal = 1 AND status IN ('PENDING', 'FAILED'))")
    suspend fun quarantineHistory(network: String)

    /**
     * A real chain-cache handoff (a new verification generation). The
     * evidence is re-verified, so balances go and history is quarantined, but
     * each wallet keeps its position: progress is rebased to the wallet's own
     * start rather than deleted, and no recovery job is queued, so nothing
     * rescans from genesis. [modeStarts] is each wallet's mode-derived start
     * where the caller knows it.
     */
    @Throws(Exception::class)
    @Transaction
    suspend fun invalidate(network: String, generation: String, modeStarts: Map<String, Long>) {
        captureArchive(network)
        rebaseProgress(network, modeStarts, com.rjnr.pocketnode.core.time.SystemClock.nowMs())
        clearBalances(network)
        clearHeaders(network)
        clearDaoCells(network)
        quarantineHistory(network)
        recordEpoch(network, generation)
    }
}
