package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.gateway.LightClientApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext

/**
 * Reads the light client's per-script sync record through `get_sync_state`
 * (sync diet step 2b).
 *
 * Compare-only for now: nothing in the app acts on what this returns. The
 * [SyncStateShadowCheck] logs where it disagrees with the values the app
 * uses today, so field logs can show whether switching is safe.
 *
 * The bridge call is blocking, so it runs on [queryContext], the same
 * convention as [com.rjnr.pocketnode.data.sync.SyncEngine] and `LedgerReader`:
 * [Dispatchers.Default] by default (`Dispatchers.IO` is not visible from
 * `commonMain`), `Dispatchers.IO` passed in on Android.
 *
 * A native library older than `get_sync_state` answers -32601 (method not
 * found). The first such answer turns the reader off for the life of the
 * process: every later [read] answers the same error without calling the
 * bridge, because the library cannot change under a running process.
 */
class SyncStateReader(
    private val api: LightClientApi,
    private val logger: Logger,
    private val queryContext: CoroutineContext = Dispatchers.Default,
) {

    @Volatile
    private var methodMissing = false

    /** True once the native library answered "method not found". */
    val isDisabled: Boolean get() = methodMissing

    /** One `get_sync_state` read for every registered script. Never throws except cancellation. */
    suspend fun read(): SyncStateResult = call(SyncStateParser.REQUEST_ALL)

    /**
     * One `get_sync_state` read for the secp256k1-blake160 lock with [args],
     * registered or not. Never throws except cancellation.
     */
    suspend fun readLock(args: String): SyncStateResult = call(SyncStateParser.lockRequest(args))

    private suspend fun call(request: String): SyncStateResult {
        if (methodMissing) return SyncStateResult.RpcError(SyncStateParser.METHOD_NOT_FOUND)
        val raw = try {
            withContext(queryContext) { api.callRpc(request) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return SyncStateResult.Unavailable("bridge threw ${e::class.simpleName}")
        }
        val result = SyncStateParser.parseEnvelope(raw)
        if (result is SyncStateResult.RpcError && result.code == SyncStateParser.METHOD_NOT_FOUND) {
            methodMissing = true
            logger.i(TAG, "get_sync_state is not in this light client build; sync state check off for this run")
        }
        return result
    }

    companion object {
        private const val TAG = "SyncStateReader"
    }
}
