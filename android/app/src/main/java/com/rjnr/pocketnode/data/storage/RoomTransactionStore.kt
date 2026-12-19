package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.database.dao.TransactionDao
import com.rjnr.pocketnode.data.gateway.CacheManager
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Room binding for the shared [TransactionStore] seam, widened for the read path.
 *
 * Every member but [getBlockNumbers] forwards to [CacheManager] rather than
 * reimplement its fee-carry-forward, its swallow-and-log reads and writes, and
 * its deliberately propagating [updateTransactionStatus]. The one query
 * `SyncCoordinator` needs goes straight to the DAO, as it always has.
 */
@Singleton
class RoomTransactionStore @Inject constructor(
    private val dao: TransactionDao,
    private val cacheManager: CacheManager,
) : TransactionStore {

    override suspend fun reconcileCanonicalHistory(snapshot: com.rjnr.pocketnode.data.gateway.CanonicalHistorySnapshot, walletId: String, network: String, isCurrent: suspend () -> Boolean) =
        dao.reconcileCanonicalHistory(snapshot, walletId, network, isCurrent)

    override suspend fun getBlockNumbers(walletId: String, network: String): List<String> =
        dao.getBlockNumbers(walletId, network)

    override suspend fun getKnownBlocks(walletId: String, network: String): List<KnownBlockRow> =
        dao.getKnownBlocks(walletId, network)

    override suspend fun cacheTransactions(
        records: List<TransactionRecord>,
        network: String,
        walletId: String,
    ) = cacheManager.cacheTransactions(records, network, walletId = walletId)

    override suspend fun getPendingNotIn(
        network: String,
        excludeHashes: Set<String>,
        walletId: String,
    ): List<TransactionRecord> =
        cacheManager.getPendingNotIn(network, excludeHashes, walletId = walletId)

    override suspend fun getOrphanPendingHashes(walletId: String, network: String): List<String> =
        cacheManager.getOrphanPendingHashes(walletId, network)

    override suspend fun reconcileOrphan(hash: String, walletId: String, network: String, status: String) =
        dao.reconcileOrphan(hash, walletId, network, status, com.rjnr.pocketnode.core.time.SystemClock.nowMs())

    override suspend fun updateTransactionStatus(hash: String, status: String) =
        cacheManager.updateTransactionStatus(hash, status)

    override suspend fun insertPendingTransaction(
        txHash: String,
        network: String,
        walletId: String,
        balanceChange: String,
        direction: String,
        fee: String,
        feeShannons: Long?,
    ) = cacheManager.insertPendingTransaction(
        txHash = txHash,
        network = network,
        walletId = walletId,
        balanceChange = balanceChange,
        direction = direction,
        fee = fee,
        feeShannons = feeShannons,
    )

    override suspend fun deleteTransaction(txHash: String) =
        cacheManager.deleteTransaction(txHash)

    // Any network, as public main's retryBroadcast read it: txHash is unique
    // across networks in practice, and deleteTransaction is unscoped too.
    override suspend fun cachedDirectionAndFee(txHash: String, network: String): Pair<String, Long?>? =
        dao.getByTxHash(txHash)?.let { it.direction to it.feeShannons }

    // Unscoped like the query itself: the DAO overlays always read it this way.
    override suspend fun getStatus(txHash: String): String? =
        dao.getByTxHash(txHash)?.status

    // Unscoped like getStatus: the DAO overlays read the row by hash and then
    // check its network themselves.
    override suspend fun cachedInclusion(txHash: String): CachedInclusion? =
        dao.getByTxHash(txHash)?.let {
            CachedInclusion(it.status, it.confirmations, it.blockHash, it.blockNumber, it.network)
        }
}
