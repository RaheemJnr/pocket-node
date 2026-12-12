package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.database.dao.BalanceCacheDao
import com.rjnr.pocketnode.data.database.dao.TransactionDao
import com.rjnr.pocketnode.data.database.entity.BalanceCacheEntity
import com.rjnr.pocketnode.data.database.entity.TransactionEntity
import com.rjnr.pocketnode.data.gateway.models.BalanceResponse
import com.rjnr.pocketnode.data.gateway.models.TransactionRecord
import kotlinx.coroutines.CancellationException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CacheManager @Inject constructor(
    private val transactionDao: TransactionDao,
    private val balanceCacheDao: BalanceCacheDao,
    private val logger: Logger,
    private val verificationCacheGate: VerificationCacheGate,
) {
    // --- Balance cache ---

    suspend fun getCachedBalance(network: String, walletId: String = ""): BalanceResponse? {
        val revision = verificationCacheGate.currentRevision()
        if (!verificationCacheGate.isReady(network)) return null
        return try {
            balanceCacheDao.getByWalletAndNetwork(walletId, network)?.toBalanceResponse()
                // Older reset reads could persist a false zero balance at genesis.
                ?.takeIf { (it.asOfBlock.removePrefix("0x").toULongOrNull(16) ?: 0uL) > 0uL }
                ?.takeIf { verificationCacheGate.isReady(network) && verificationCacheGate.currentRevision() == revision }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to read balance cache", e)
            null
        }
    }

    /**
     * The saved balance for painting on Home before the verification handshake
     * is ready (#638). Display only: never feed it to a send. Before ready it
     * answers only when [VerificationCacheGate.isCachePaintSafe]; once ready it
     * is [getCachedBalance]. Callers must publish through a revision check
     * taken before this read, so a handoff that starts meanwhile drops it.
     */
    suspend fun getCachedBalanceForDisplay(network: String, walletId: String): BalanceResponse? {
        if (verificationCacheGate.isReady(network)) return getCachedBalance(network, walletId)
        if (!verificationCacheGate.isCachePaintSafe(network)) return null
        return try {
            balanceCacheDao.getByWalletAndNetwork(walletId, network)?.toBalanceResponse()
                ?.takeIf { (it.asOfBlock.removePrefix("0x").toULongOrNull(16) ?: 0uL) > 0uL }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to read balance cache for display", e)
            null
        }
    }

    suspend fun cacheBalance(response: BalanceResponse, network: String, walletId: String = "") {
        try {
            balanceCacheDao.upsert(BalanceCacheEntity.from(response, network, walletId))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to write balance cache", e)
        }
    }

    /**
     * Removes one wallet's cached balance, e.g. one written across a chain-cache
     * handoff. Returns false, after logging, when the delete failed.
     */
    suspend fun deleteBalance(network: String, walletId: String = ""): Boolean {
        return try {
            balanceCacheDao.deleteByWalletAndNetwork(walletId, network)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.e(TAG, "Failed to delete balance cache", e)
            false
        }
    }

    /** Changes only when the verification gate closes for a chain-cache handoff. */
    fun handoffTicket(): Long = verificationCacheGate.lifecycleRevision()

    // --- Transaction cache ---

    suspend fun cacheTransactions(records: List<TransactionRecord>, network: String, walletId: String = "") {
        try {
            // A confirmed row that could not resolve its own fee must not
            // erase the planned fee we wrote when the user sent it — the
            // insert below is REPLACE, so carry the cached value forward.
            val knownFees = if (records.any { it.feeShannons == null }) {
                knownFeesFor(records.map { it.txHash })
            } else {
                emptyMap()
            }
            val entities = records.map { record ->
                TransactionEntity.fromTransactionRecord(
                    txHash = record.txHash,
                    blockNumber = record.blockNumber,
                    blockHash = record.blockHash,
                    timestamp = record.timestamp,
                    balanceChange = record.balanceChange,
                    direction = record.direction,
                    fee = record.fee,
                    confirmations = record.confirmations,
                    blockTimestampHex = record.blockTimestampHex,
                    network = network,
                    walletId = walletId,
                    feeShannons = record.feeShannons ?: knownFees[record.txHash]
                )
            }
            transactionDao.insertAll(entities)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to write transaction cache", e)
        }
    }

    suspend fun insertPendingTransaction(
        txHash: String,
        network: String,
        walletId: String = "",
        balanceChange: String = "0x0",
        direction: String = "out",
        fee: String = "0x0",
        feeShannons: Long? = null
    ) {
        try {
            transactionDao.insert(
                TransactionEntity(
                    txHash = txHash,
                    blockNumber = "",
                    blockHash = "",
                    timestamp = System.currentTimeMillis(),
                    balanceChange = balanceChange,
                    direction = direction,
                    fee = fee,
                    confirmations = 0,
                    blockTimestampHex = null,
                    network = network,
                    status = "PENDING",
                    isLocal = true,
                    cachedAt = System.currentTimeMillis(),
                    walletId = walletId,
                    feeShannons = feeShannons
                )
            )
            logger.d(TAG, "Pending transaction cached in Room: $txHash")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to cache pending tx", e)
        }
    }

    /**
     * Fees already cached for [hashes], chunked under SQLite's limit on bound
     * variables (999 by default). A complete history walk hands
     * [cacheTransactions] every transaction the wallet has ever made, so an
     * unchunked `IN (:hashes)` throws on any wallet past ~1,000 transactions —
     * and the catch around the caller would swallow that and skip `insertAll`,
     * silently stopping history caching altogether.
     */
    private suspend fun knownFeesFor(hashes: List<String>): Map<String, Long> =
        hashes.chunked(SQLITE_VARIABLE_CHUNK)
            .flatMap { transactionDao.getKnownFees(it) }
            .associate { it.txHash to it.feeShannons }

    suspend fun updateTransactionStatus(hash: String, status: String) {
        // Propagate failures — BroadcastWatchdog runs this BEFORE the terminal
        // CAS specifically so a DB hiccup leaves the pending row recoverable.
        // Swallowing here would silently break that contract.
        transactionDao.updateStatusOnly(hash, status)
    }

    /** Legacy PENDING `transactions` rows with no `pending_broadcasts` entry (#115). */
    suspend fun getOrphanPendingHashes(walletId: String, network: String): List<String> =
        transactionDao.getOrphanPendingHashes(walletId, network)

    suspend fun deleteTransaction(txHash: String) {
        try {
            transactionDao.deleteByHash(txHash)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to delete transaction $txHash", e)
        }
    }

    /**
     * Returns local PENDING + FAILED rows not present in [excludeHashes]. Used
     * by `GatewayRepository.getTransactions` to merge non-confirmed activity
     * into the JNI-derived (confirmed-only) feed. FAILED rows are written by
     * `BroadcastWatchdog` after the timeout ladder fires.
     */
    suspend fun getPendingNotIn(network: String, excludeHashes: Set<String>, walletId: String = ""): List<TransactionRecord> {
        return try {
            transactionDao.getNonConfirmedByWallet(walletId, network)
                .filter { it.isLocal && it.txHash !in excludeHashes }
                .map { it.toTransactionRecord() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to read pending transactions", e)
            emptyList()
        }
    }

    // --- Cleanup ---

    suspend fun clearAll() {
        try {
            transactionDao.deleteAll()
            balanceCacheDao.deleteAll()
            logger.d(TAG, "All caches cleared")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to clear caches", e)
        }
    }

    companion object {
        /** SQLite binds at most 999 variables per statement; stay clear of it. */
        private const val SQLITE_VARIABLE_CHUNK = 900

        private const val TAG = "CacheManager"
    }
}
