package com.rjnr.pocketnode.data.database.dao

import androidx.room.Dao
import androidx.room.Query
import com.rjnr.pocketnode.data.storage.DaoHistoryArchiveRow
import com.rjnr.pocketnode.data.storage.HistoryRecoveryRoomDao
import kotlinx.coroutines.flow.Flow

/** App-owned Room implementation name; SQL and transactions stay in the shared contract. */
@Dao
interface AndroidHistoryRecoveryDao : HistoryRecoveryRoomDao {

    /**
     * Archived DAO hints that are not live: a hint whose deposit is still (or
     * again) a cell in `dao_cells` is verified, so it is not shown as
     * unverified history (review M1). This mirrors the transaction archive's
     * filter against verified rows. Rows are never deleted for this, only
     * hidden while the live cell exists. COMPLETED hints are hidden too (round 9, N2):
     * a finished deposit never returns to dao_cells, so it would stay forever. Android only: the shared database
     * has no `dao_cells` table.
     */
    @Query("SELECT * FROM dao_history_archive WHERE walletId = :walletId AND network = :network AND NOT EXISTS (SELECT 1 FROM dao_cells c WHERE c.walletId = dao_history_archive.walletId AND c.network = dao_history_archive.network AND c.txHash = dao_history_archive.txHash AND c.`index` = dao_history_archive.outputIndex) AND (statusHint IS NULL OR statusHint != 'COMPLETED') ORDER BY txHash, outputIndex LIMIT 20")
    override suspend fun displayDaoHints(walletId: String, network: String): List<DaoHistoryArchiveRow>

    @Query("SELECT * FROM dao_history_archive WHERE walletId = :walletId AND network = :network AND NOT EXISTS (SELECT 1 FROM dao_cells c WHERE c.walletId = dao_history_archive.walletId AND c.network = dao_history_archive.network AND c.txHash = dao_history_archive.txHash AND c.`index` = dao_history_archive.outputIndex) AND (statusHint IS NULL OR statusHint != 'COMPLETED') ORDER BY txHash, outputIndex LIMIT 20")
    override fun observeDisplayDaoHints(walletId: String, network: String): Flow<List<DaoHistoryArchiveRow>>
}
