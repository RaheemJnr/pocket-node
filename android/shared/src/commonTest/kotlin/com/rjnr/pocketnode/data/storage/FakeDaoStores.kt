package com.rjnr.pocketnode.data.storage

/**
 * In-memory `dao_cells` with the Android `DaoCellDao`'s semantics: keyed by
 * (`txHash`, `index`) so upserts REPLACE, the active reads exclude `COMPLETED`,
 * and [updateCompensation] skips a `COMPLETED` row and answers the rows changed.
 *
 * [failReads] makes every read throw, for the swallow-and-log paths.
 */
class FakeDaoCellStore : DaoCellStore {

    val rows: MutableMap<Pair<String, String>, DaoCellRow> = linkedMapOf()

    var failReads: Boolean = false

    /** Every write, in call order: "upsert" or "updateStatus". A failed read must leave this empty. */
    val writes: MutableList<String> = mutableListOf()

    private fun checkReads() {
        if (failReads) throw IllegalStateException("dao_cells read failed")
    }

    override suspend fun getActiveByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow> {
        checkReads()
        return rows.values.filter { it.walletId == walletId && it.network == network && it.status != "COMPLETED" }
    }

    override suspend fun getCompletedByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow> {
        checkReads()
        return rows.values.filter { it.walletId == walletId && it.network == network && it.status == "COMPLETED" }
    }

    override suspend fun getByOutPoint(txHash: String, index: String): DaoCellRow? {
        checkReads()
        return rows[txHash to index]
    }

    override suspend fun upsert(row: DaoCellRow) {
        writes += "upsert"
        rows[row.txHash to row.index] = row
    }

    override suspend fun upsertAll(rows: List<DaoCellRow>) = rows.forEach { upsert(it) }

    override suspend fun updateStatus(txHash: String, index: String, status: String, updatedAt: Long) {
        writes += "updateStatus"
        val row = rows[txHash to index] ?: return
        rows[txHash to index] = row.copy(status = status, lastUpdatedAt = updatedAt)
    }

    override suspend fun updateCompensation(
        txHash: String,
        index: String,
        network: String,
        walletId: String,
        compensation: Long,
    ): Int {
        val row = rows[txHash to index] ?: return 0
        if (row.network != network || row.walletId != walletId || row.status == "COMPLETED") return 0
        rows[txHash to index] = row.copy(compensation = compensation)
        return 1
    }

    override suspend fun deleteByNetwork(network: String) {
        rows.values.removeAll { it.network == network }
    }

    override suspend fun deleteAll() = rows.clear()
}

/** In-memory `pending_dao_unlocks`, keyed by the withdrawing cell's outpoint. */
class FakePendingDaoUnlockStore : PendingDaoUnlockStore {

    val rows: MutableMap<Pair<String, String>, PendingDaoUnlockRow> = linkedMapOf()

    override suspend fun upsert(row: PendingDaoUnlockRow) {
        rows[row.withdrawingTxHash to row.withdrawingIndex] = row
    }

    override suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoUnlockRow> =
        rows.values.filter { it.walletId == walletId && it.network == network }

    override suspend fun deleteByWithdrawingCell(withdrawingTxHash: String, withdrawingIndex: String) {
        rows.remove(withdrawingTxHash to withdrawingIndex)
    }

    override suspend fun deleteByNetwork(network: String) {
        rows.values.removeAll { it.network == network }
    }

    override suspend fun deleteAll() = rows.clear()
}

/** In-memory `pending_dao_withdraws`, keyed by the deposit cell's outpoint. */
class FakePendingDaoWithdrawStore : PendingDaoWithdrawStore {

    val rows: MutableMap<Pair<String, String>, PendingDaoWithdrawRow> = linkedMapOf()

    override suspend fun upsert(row: PendingDaoWithdrawRow) {
        rows[row.depositTxHash to row.depositIndex] = row
    }

    override suspend fun getByWalletAndNetwork(walletId: String, network: String): List<PendingDaoWithdrawRow> =
        rows.values.filter { it.walletId == walletId && it.network == network }

    override suspend fun deleteByDeposit(depositTxHash: String, depositIndex: String) {
        rows.remove(depositTxHash to depositIndex)
    }

    override suspend fun deleteByNetwork(network: String) {
        rows.values.removeAll { it.network == network }
    }

    override suspend fun deleteAll() = rows.clear()
}
