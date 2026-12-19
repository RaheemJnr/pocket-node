package com.rjnr.pocketnode.data.storage

/**
 * The `dao_cells` table the DAO read side writes through to and merges back from.
 *
 * Exactly the statements `DaoSyncManager` and `DaoGateway` run on the table, with the
 * Android `DaoCellDao`'s semantics: [upsert] and [upsertAll] REPLACE on the
 * (`txHash`, `index`) key, the "active" reads exclude `COMPLETED` rows, and
 * [updateCompensation] skips a `COMPLETED` row and answers the rows changed.
 *
 * Implementations are pure passthroughs and propagate failures. Every caller in
 * `DaoSyncManager` already catches and logs, the way it did over the DAO directly.
 */
interface DaoCellStore {

    /** Rows for [walletId] on [network] whose status is not `COMPLETED`. */
    suspend fun getActiveByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow>

    /** Rows for [walletId] on [network] whose status is `COMPLETED`. */
    suspend fun getCompletedByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow>

    /** The row keyed by this outpoint, or null. */
    suspend fun getByOutPoint(txHash: String, index: String): DaoCellRow?

    /** Insert or replace one row. */
    suspend fun upsert(row: DaoCellRow)

    /** Insert or replace every row in [rows]. */
    suspend fun upsertAll(rows: List<DaoCellRow>)

    /** Set one row's status, stamping `lastUpdatedAt` with [updatedAt]. */
    suspend fun updateStatus(txHash: String, index: String, status: String, updatedAt: Long)

    /**
     * Rewrite only the compensation of one row, skipping a `COMPLETED` row.
     * Returns the rows changed.
     */
    suspend fun updateCompensation(
        txHash: String,
        index: String,
        network: String,
        walletId: String,
        compensation: Long,
    ): Int

    /** Drop every row on [network]. */
    suspend fun deleteByNetwork(network: String)

    /** Drop every row. */
    suspend fun deleteAll()
}
