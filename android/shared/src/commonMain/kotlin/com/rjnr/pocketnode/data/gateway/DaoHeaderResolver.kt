package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.gateway.models.JniFetchHeaderResponse
import com.rjnr.pocketnode.data.gateway.models.JniFetchTransactionResponse
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniTransactionWithStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json

/**
 * Chain-state lookups the Nervos DAO flows need (#106 phase 2).
 *
 * The DAO deposit/withdraw/unlock paths in [GatewayRepository] depend on
 * resolving block hashes for DAO cells and fetching the block headers
 * those cells were committed in. None of that requires light-client
 * registration state, since it's all read-only light-client + cache plumbing, so
 * it lives in its own class (one per process) with three responsibilities:
 *
 *  1. `getBlockHashForCell(txHash)` — light client returns null
 *     `block_hash` on transactions it hasn't fully indexed yet; we
 *     escalate to `LightClientApi.fetchTransaction` (peer fetch) with retries.
 *  2. `fetchHeaderWithRetry(blockHash)` — direct peer-fetch with retry
 *     loop, used when the local light client doesn't have a header for
 *     an older block.
 *  3. `getOrFetchHeader(blockHash, network)`: a three-tier read, header
 *     cache → local light client → peer fetch. Caches positive results in the header cache
 *     because headers are immutable.
 *
 * The retry loops are tuned for the light-client's `fetching`/`added`
 * intermediate states (peer request enqueued but not yet returned);
 * three attempts with 2-second delays is the same tuning the original
 * GatewayRepository code used.
 */
class DaoHeaderResolver(
    private val json: Json,
    private val daoSyncManager: DaoSyncManager,
    private val lightClient: LightClientApi,
    private val logger: Logger,
) {

    /**
     * Resolve the block hash for the transaction that produced [txHash].
     *
     * Tries the local light-client cache first (`LightClientApi.getTransaction`),
     * then falls back to a peer-driven fetch with retries. Returns null
     * if the transaction is unknown to the network or the peer fetch
     * keeps returning `fetching` after three retries.
     */
    suspend fun getBlockHashForCell(txHash: String): String? {
        // Try local cache first
        val txJson = lightClient.getTransaction(txHash)
        if (txJson != null) {
            val txWithStatus = json.decodeFromString<JniTransactionWithStatus>(txJson)
            if (txWithStatus.txStatus.blockHash != null) {
                return txWithStatus.txStatus.blockHash
            }
            logger.d(TAG, "  get_transaction found tx but no block_hash, trying fetch_transaction...")
        } else {
            logger.d(TAG, "  get_transaction returned null, trying fetch_transaction...")
        }

        // Fallback: fetch from peers (may need retries as it's async)
        for (attempt in 1..3) {
            val fetchJson = lightClient.fetchTransaction(txHash)
            if (fetchJson == null) {
                logger.w(TAG, "  fetch_transaction returned null on attempt $attempt")
                break
            }
            val fetchResp = json.decodeFromString<JniFetchTransactionResponse>(fetchJson)
            logger.d(TAG, "  fetch_transaction attempt $attempt: status=${fetchResp.status}")
            val fetched = fetchResp.data
            if (fetchResp.status == "fetched" && fetched != null) {
                return fetched.txStatus.blockHash
            }
            // "fetching" or "added" — wait and retry
            if (fetchResp.status == "fetching" || fetchResp.status == "added") {
                delay(2000)
            } else {
                break // unknown status, don't retry
            }
        }
        return null
    }

    /**
     * Fetch a block header from peers via `LightClientApi.fetchHeader` with
     * retries. The light client only stores headers for blocks it has
     * processed locally; older blocks come from the peer network.
     */
    suspend fun fetchHeaderWithRetry(blockHash: String): JniHeaderView? {
        for (attempt in 1..3) {
            val fetchJson = lightClient.fetchHeader(blockHash)
            if (fetchJson == null) {
                logger.w(TAG, "  fetch_header returned null on attempt $attempt")
                break
            }
            val fetchResp = json.decodeFromString<JniFetchHeaderResponse>(fetchJson)
            logger.d(TAG, "  fetch_header attempt $attempt: status=${fetchResp.status}")
            if (fetchResp.status == "fetched" && fetchResp.data != null) {
                return fetchResp.data
            }
            if (fetchResp.status == "fetching" || fetchResp.status == "added") {
                delay(2000)
            } else {
                break
            }
        }
        return null
    }

    /**
     * Cache-first header lookup: cache → local light client → peer fetch.
     * Block headers are immutable, so cached results are always valid.
     *
     * Positive results from the local light-client path and peer fetch are
     * persisted into the header cache so subsequent DAO ops on
     * the same block skip both bridge and network round-trips.
     */
    suspend fun getOrFetchHeader(blockHash: String, network: NetworkType, cacheResult: Boolean = true): JniHeaderView? {
        // 1. Check the header cache
        val cached = daoSyncManager.getCachedHeader(blockHash)
        if (cached != null) {
            return cached
        }

        // 2. Try the local light client (light client may have it in memory)
        val localJson = lightClient.getHeader(blockHash)
        if (localJson != null) {
            val header = json.decodeFromString<JniHeaderView>(localJson)
            if (cacheResult) daoSyncManager.cacheHeader(header, network.name)
            return header
        }

        // 3. Fetch from peers
        val fetched = fetchHeaderWithRetry(blockHash)
        if (fetched != null) {
            if (cacheResult) daoSyncManager.cacheHeader(fetched, network.name)
        }
        return fetched
    }

    companion object {
        private const val TAG = "DaoHeaderResolver"
    }
}
