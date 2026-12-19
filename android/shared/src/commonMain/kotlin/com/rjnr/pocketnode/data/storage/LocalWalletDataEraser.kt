package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction

/**
 * Bulk deletes for the iOS erase (Forgot PIN). DELETE statements only: no
 * table, column or index changes, so they never move the schema's identity hash.
 *
 * One statement per wallet-scoped table. `contacts` is deliberately absent:
 * the address book is kept across an erase.
 */
@Dao
interface WalletDataMaintenanceDao {
    @Query("DELETE FROM transactions")
    suspend fun deleteTransactions(): Int

    @Query("DELETE FROM balance_cache")
    suspend fun deleteBalanceCache(): Int

    @Query("DELETE FROM sync_progress")
    suspend fun deleteSyncProgress(): Int

    @Query("DELETE FROM pending_broadcasts")
    suspend fun deletePendingBroadcasts(): Int

    @Query("DELETE FROM dao_cells")
    suspend fun deleteDaoCells(): Int

    @Query("DELETE FROM pending_dao_unlocks")
    suspend fun deletePendingDaoUnlocks(): Int

    @Query("DELETE FROM pending_dao_withdraws")
    suspend fun deletePendingDaoWithdraws(): Int

    @Query("DELETE FROM wallets")
    suspend fun deleteWallets(): Int

    @Query("DELETE FROM sub_account_candidates")
    suspend fun deleteSubAccountCandidates(): Int

    @Query("DELETE FROM header_cache")
    suspend fun deleteHeaderCache(): Int

    @Query("DELETE FROM event_watch")
    suspend fun deleteEventWatch(): Int

    @Query("DELETE FROM event_claims")
    suspend fun deleteEventClaims(): Int

    @Query("DELETE FROM history_archive")
    suspend fun deleteHistoryArchive(): Int

    @Query("DELETE FROM dao_history_archive")
    suspend fun deleteDaoHistoryArchive(): Int

    @Query("DELETE FROM history_recovery_jobs")
    suspend fun deleteHistoryRecoveryJobs(): Int

    @Query("DELETE FROM history_script_recovery_jobs")
    suspend fun deleteHistoryScriptRecoveryJobs(): Int

    @Query("DELETE FROM history_recovery_epochs")
    suspend fun deleteHistoryRecoveryEpochs(): Int

    @Query("DELETE FROM history_archive WHERE walletId = :walletId")
    suspend fun deleteHistoryArchiveFor(walletId: String): Int

    @Query("DELETE FROM dao_history_archive WHERE walletId = :walletId")
    suspend fun deleteDaoHistoryArchiveFor(walletId: String): Int

    @Query("DELETE FROM history_recovery_jobs WHERE walletId = :walletId")
    suspend fun deleteHistoryRecoveryJobsFor(walletId: String): Int

    @Query("DELETE FROM history_script_recovery_jobs WHERE parentWalletId = :walletId")
    suspend fun deleteHistoryScriptRecoveryJobsFor(walletId: String): Int

    @Query("DELETE FROM transactions WHERE walletId = :walletId")
    suspend fun deleteTransactionsFor(walletId: String): Int

    @Query("DELETE FROM balance_cache WHERE walletId = :walletId")
    suspend fun deleteBalanceCacheFor(walletId: String): Int

    @Query("DELETE FROM sync_progress WHERE walletId = :walletId")
    suspend fun deleteSyncProgressFor(walletId: String): Int

    @Query("DELETE FROM pending_broadcasts WHERE walletId = :walletId")
    suspend fun deletePendingBroadcastsFor(walletId: String): Int

    @Query("DELETE FROM dao_cells WHERE walletId = :walletId")
    suspend fun deleteDaoCellsFor(walletId: String): Int

    @Query("DELETE FROM pending_dao_unlocks WHERE walletId = :walletId")
    suspend fun deletePendingDaoUnlocksFor(walletId: String): Int

    @Query("DELETE FROM pending_dao_withdraws WHERE walletId = :walletId")
    suspend fun deletePendingDaoWithdrawsFor(walletId: String): Int

    @Query("DELETE FROM wallets WHERE walletId = :walletId")
    suspend fun deleteWalletRowFor(walletId: String): Int

    @Query("DELETE FROM sub_account_candidates WHERE parentWalletId = :walletId")
    suspend fun deleteSubAccountCandidatesFor(walletId: String): Int

    @Query("DELETE FROM event_watch WHERE walletId = :walletId")
    suspend fun deleteEventWatchFor(walletId: String): Int

    @Query("DELETE FROM event_claims WHERE walletId = :walletId")
    suspend fun deleteEventClaimsFor(walletId: String): Int

    /**
     * Every delete scoped to [walletId], in one transaction. Never touches
     * `header_cache` or `contacts`.
     */
    @Transaction
    suspend fun deleteWalletData(walletId: String) {
        deleteTransactionsFor(walletId)
        deleteBalanceCacheFor(walletId)
        deleteSyncProgressFor(walletId)
        deletePendingBroadcastsFor(walletId)
        deleteDaoCellsFor(walletId)
        deletePendingDaoUnlocksFor(walletId)
        deletePendingDaoWithdrawsFor(walletId)
        deleteWalletRowFor(walletId)
        deleteSubAccountCandidatesFor(walletId)
        // The event_watch row stays: removal retired it, and a retired row is what keeps a later
        // stale seed from reviving the wallet. Only its claims go. (Forgot PIN erases the table.)
        deleteEventClaimsFor(walletId)
        // The history archive keeps a wallet's transaction hints; they go with the wallet.
        deleteHistoryArchiveFor(walletId)
        deleteDaoHistoryArchiveFor(walletId)
        deleteHistoryRecoveryJobsFor(walletId)
        deleteHistoryScriptRecoveryJobsFor(walletId)
    }

    /** Every delete above, in one transaction. */
    @Transaction
    suspend fun deleteAllWalletData() {
        deleteTransactions()
        deleteBalanceCache()
        deleteSyncProgress()
        deletePendingBroadcasts()
        deleteDaoCells()
        deletePendingDaoUnlocks()
        deletePendingDaoWithdraws()
        deleteWallets()
        deleteSubAccountCandidates()
        deleteHeaderCache()
        deleteEventWatch()
        deleteEventClaims()
        deleteHistoryArchive()
        deleteDaoHistoryArchive()
        deleteHistoryRecoveryJobs()
        deleteHistoryScriptRecoveryJobs()
        deleteHistoryRecoveryEpochs()
    }
}

/**
 * Empties every wallet-scoped table of the shared database, for the iOS
 * Forgot PIN erase: the wallets those rows belong to are gone, and their ids
 * never return.
 *
 * Kept: `contacts` (the address book outlives the wallets). Android never
 * calls this; its own `AppDatabase` is a different file.
 *
 * Every table the schema has is either in [ERASED_TABLES] or in
 * [KEPT_TABLES]; the iOS test pins that, so a new wallet-scoped table cannot
 * be added without deciding which list it belongs to.
 */
class LocalWalletDataEraser(private val database: PocketNodeCoreDatabase) {

    /** Deletes every row in [ERASED_TABLES], in one transaction. */
    @Throws(Throwable::class)
    suspend fun eraseAll() {
        database.walletDataMaintenance().deleteAllWalletData()
    }

    /**
     * Deletes one removed wallet's rows from every wallet-scoped table, in
     * one transaction. DELETE statements only. Kept: `header_cache` (chain
     * headers, shared by every wallet) and `contacts` (the address book).
     * Other wallets' rows are untouched. A blank [walletId] deletes nothing.
     */
    @Throws(Throwable::class)
    suspend fun eraseWallet(walletId: String) {
        if (walletId.isBlank()) return
        database.walletDataMaintenance().deleteWalletData(walletId)
    }

    companion object {
        /** The tables [eraseAll] empties. */
        val ERASED_TABLES: List<String> = listOf(
            "transactions",
            "balance_cache",
            "sync_progress",
            "pending_broadcasts",
            "dao_cells",
            "pending_dao_unlocks",
            "pending_dao_withdraws",
            "wallets",
            "sub_account_candidates",
            "header_cache",
            "event_watch",
            "event_claims",
            "history_archive",
            "dao_history_archive",
            "history_recovery_jobs",
            "history_script_recovery_jobs",
            "history_recovery_epochs",
        )

        /** The tables an erase keeps. */
        val KEPT_TABLES: List<String> = listOf("contacts")

        /** The tables [eraseWallet] deletes one wallet's rows from: [ERASED_TABLES] minus `header_cache`. */
        val WALLET_SCOPED_TABLES: List<String> = ERASED_TABLES - "header_cache" - "history_recovery_epochs"
    }
}
