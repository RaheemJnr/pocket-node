package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.gateway.models.EpochInfo
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext

/**
 * Read-only light-client passthroughs (#106 phase 4).
 *
 * The NodeStatus / diagnostic surfaces and the DAO + sync paths all
 * read a small set of values straight off the light client: peers,
 * tip header, registered scripts, raw RPC, the parsed tip block
 * number, and the current epoch. None of these mutate repository
 * state — they're pure reads.
 *
 * Pulling them out frees GatewayRepository of ~50 lines of
 * boilerplate and gives tests a focused seam: NodeStatusViewModel
 * (and friends) can take this directly instead of the full
 * GatewayRepository to exercise diagnostic flows.
 *
 * Reads go through [LightClientApi] rather than the JNI object
 * directly, so the same values are reachable from shared code on
 * iOS. The Android binding of that interface is a pure passthrough
 * to the JNI bridge, so behaviour here is unchanged.
 *
 * All methods are `suspend` and hop to [queryContext] because the
 * bridge calls block the caller's thread; the original code wrapped
 * each call in `withContext(Dispatchers.IO)` for the same reason.
 * `commonMain` cannot name `Dispatchers.IO`, so the caller passes the
 * context in. It is required on purpose: a default would let an Android
 * caller run the blocking bridge reads on `Dispatchers.Default` unnoticed.
 */
class LightClientReadOnly(
    private val lightClient: LightClientApi,
    private val json: Json,
    private val logger: Logger,
    private val queryContext: CoroutineContext,
) {

    suspend fun getPeers(): String? = withContext(queryContext) {
        lightClient.getPeers()
    }

    suspend fun getTipHeader(): String? = withContext(queryContext) {
        lightClient.getTipHeader()
    }

    suspend fun getScripts(): String? = withContext(queryContext) {
        lightClient.getScripts()
    }

    suspend fun callRpc(method: String): String? = withContext(queryContext) {
        lightClient.callRpc(method)
    }

    /**
     * Parsed tip block number, or 0L if the light client hasn't
     * reported a header yet (cold start) or the header failed to
     * decode (transient JNI error).
     */
    suspend fun currentTipNumberOrZero(): Long = withContext(queryContext) {
        try {
            val tipStr = lightClient.getTipHeader() ?: return@withContext 0L
            val tip = json.decodeFromString<JniHeaderView>(tipStr)
            tip.number.removePrefix("0x").toLong(16)
        } catch (e: Exception) {
            logger.w(TAG, "currentTipNumberOrZero failed: ${e.message}")
            0L
        }
    }

    /**
     * Tip epoch (epoch index + per-epoch fraction). Wrapped in
     * `Result` because DAO flows want explicit failure rather than a
     * sentinel value — without a tip header we can't compute
     * `lockRemainingHours` accurately.
     */
    suspend fun getCurrentEpoch(): Result<EpochInfo> = withContext(queryContext) {
        runCatching {
            val headerJson = lightClient.getTipHeader()
                ?: throw Exception("Failed to get tip header")
            val header = json.decodeFromString<JniHeaderView>(headerJson)
            EpochInfo.fromHex(header.epoch)
        }
    }

    companion object {
        private const val TAG = "LightClientReadOnly"
    }
}
