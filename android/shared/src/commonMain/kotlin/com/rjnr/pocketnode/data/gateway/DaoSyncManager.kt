package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.storage.DaoCellRow
import com.rjnr.pocketnode.data.storage.DaoCellStore
import com.rjnr.pocketnode.data.storage.HeaderCache
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * The DAO caches: block headers, `dao_cells` rows and the two pending-marker tables.
 *
 * Every member swallows and logs a storage failure (rethrowing cancellation), so a
 * broken cache degrades the DAO screen to the live scan instead of failing it. The
 * stores themselves propagate; the tolerance lives here, where it always has. The one
 * exception is [requireActiveDepositHistory], a proof-sensitive read that throws.
 *
 * Every cached chain read is bracketed by [verificationCacheGate]: a header or a
 * `dao_cells` row is returned only while its network's cache is verified and the
 * gate's revision did not move during the read. Otherwise the read answers as a
 * miss (null or empty).
 *
 * [clock] stamps the rows this class creates or updates, in place of the wall-clock
 * reads the Android DAO and entity used to make.
 */
class DaoSyncManager(
    private val daoCells: DaoCellStore,
    private val headerCache: HeaderCache,
    private val pendingDaoUnlocks: PendingDaoUnlockStore,
    private val pendingDaoWithdraws: PendingDaoWithdrawStore,
    private val logger: Logger,
    private val verificationCacheGate: ChainCacheGate,
    private val clock: Clock = SystemClock,
) {
    // --- Header cache (permanent — block headers are immutable) ---

    suspend fun getCachedHeader(blockHash: String): JniHeaderView? {
        val revision = verificationCacheGate.currentRevision()
        return try {
            headerCache.getWithNetwork(blockHash)?.takeIf { (_, network) ->
                network != null && verificationCacheGate.isReady(network) &&
                    verificationCacheGate.currentRevision() == revision
            }?.first
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to read header cache", e)
            null
        }
    }

    suspend fun cacheHeader(header: JniHeaderView, network: String) {
        try {
            headerCache.put(header, network)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to write header cache", e)
        }
    }

    // --- DAO cell lifecycle ---

    /**
     * Proof-sensitive history read: absence is meaningful only after a successful
     * database read under one ready revision. UI readers below remain tolerant.
     */
    suspend fun requireActiveDepositHistory(network: String, walletId: String): List<DaoCellRow> {
        require(walletId.isNotBlank()) { "walletId is required" }
        currentCoroutineContext().ensureActive()
        val ticket = verificationCacheGate.requireReadyRevision(network)
        val rows = daoCells.getActiveByWalletAndNetwork(walletId, network)
        currentCoroutineContext().ensureActive()
        verificationCacheGate.requireCurrent(network, ticket)
        return rows
    }

    suspend fun getActiveDeposits(network: String, walletId: String): List<DaoCellRow> {
        val revision = verificationCacheGate.currentRevision()
        require(walletId.isNotBlank()) { "walletId is required" }
        return try {
            if (verificationCacheGate.isReady(network)) {
                daoCells.getActiveByWalletAndNetwork(walletId, network)
                    .takeIf { verificationCacheGate.isReady(network) && verificationCacheGate.currentRevision() == revision }
                    ?: emptyList()
            } else emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to read active deposits", e)
            emptyList()
        }
    }

    suspend fun getCompletedDeposits(network: String, walletId: String): List<DaoCellRow> {
        val revision = verificationCacheGate.currentRevision()
        require(walletId.isNotBlank()) { "walletId is required" }
        return try {
            if (verificationCacheGate.isReady(network)) {
                daoCells.getCompletedByWalletAndNetwork(walletId, network)
                    .takeIf { verificationCacheGate.isReady(network) && verificationCacheGate.currentRevision() == revision }
                    ?: emptyList()
            } else emptyList()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to read completed deposits", e)
            emptyList()
        }
    }

    suspend fun getByOutPoint(txHash: String, index: String): DaoCellRow? {
        val revision = verificationCacheGate.currentRevision()
        return try {
            daoCells.getByOutPoint(txHash, index)?.takeIf {
                verificationCacheGate.isReady(it.network) && verificationCacheGate.currentRevision() == revision
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to read DAO cell", e)
            null
        }
    }

    suspend fun upsertDaoCell(row: DaoCellRow) {
        try {
            daoCells.upsert(row)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to upsert DAO cell", e)
        }
    }

    suspend fun upsertDaoCells(rows: List<DaoCellRow>) {
        try {
            daoCells.upsertAll(rows)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to upsert DAO cells", e)
        }
    }

    suspend fun updateStatus(txHash: String, index: String, status: String) {
        try {
            daoCells.updateStatus(txHash, index, status, clock.nowMs())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to update DAO cell status", e)
        }
    }

    suspend fun insertPendingDeposit(txHash: String, capacity: Long, network: String, index: String = "0x0", walletId: String) {
        require(walletId.isNotBlank()) { "walletId is required" }
        try {
            daoCells.upsert(
                DaoCellRow(
                    txHash = txHash,
                    index = index,
                    capacity = capacity,
                    status = "DEPOSITING",
                    depositBlockNumber = 0L,
                    depositBlockHash = "",
                    depositEpochHex = null,
                    withdrawBlockNumber = null,
                    withdrawBlockHash = null,
                    withdrawEpochHex = null,
                    compensation = 0L,
                    unlockEpochHex = null,
                    depositTimestamp = clock.nowMs(),
                    network = network,
                    lastUpdatedAt = clock.nowMs(),
                    walletId = walletId
                )
            )
            logger.d(TAG, "Pending DAO deposit cached: $txHash")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to cache pending deposit", e)
        }
    }

    // --- Cleanup ---

    suspend fun clearForNetwork(network: String) {
        try {
            headerCache.deleteByNetwork(network)
            daoCells.deleteByNetwork(network)
            pendingDaoWithdraws.deleteByNetwork(network)
            pendingDaoUnlocks.deleteByNetwork(network)
            logger.d(TAG, "DAO caches cleared for $network")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to clear DAO caches", e)
        }
    }

    suspend fun clearAll() {
        try {
            headerCache.deleteAll()
            daoCells.deleteAll()
            pendingDaoWithdraws.deleteAll()
            pendingDaoUnlocks.deleteAll()
            logger.d(TAG, "All DAO caches cleared")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Failed to clear DAO caches", e)
        }
    }

    companion object {
        private const val TAG = "DaoSyncManager"
    }
}
