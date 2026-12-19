package com.rjnr.pocketnode.data.wallet

import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniSearchKey
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import com.rjnr.pocketnode.data.gateway.models.Script
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext

/**
 * [SubAccountActivityProbe] over the light client: one `getTransactions` call
 * (order "desc", limit 1) against the candidate's secp256k1-blake160 lock.
 *
 * - a non-empty page: `true` (the script has history);
 * - an empty page: `false`;
 * - no answer, an unreadable answer or any failure: `null`, "cannot say right
 *   now". The reconciler leaves such a candidate PENDING and asks again on a
 *   later pass. Reading an error as `false` would let a transient light-client
 *   hiccup retire a real sub-account as EMPTY.
 *
 * Same call Android's JNI probe makes. The call can block, so it runs on
 * [queryContext].
 */
class LightClientActivityProbe(
    private val api: LightClientApi,
    private val queryContext: CoroutineContext = Dispatchers.Default,
) : SubAccountActivityProbe {

    /**
     * Its own wire format, not the caller's: the search key's `script_type`
     * and `with_data` are defaults, and the node needs them on the wire.
     */
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override suspend fun hasActivity(scriptArgs: String): Boolean? {
        return try {
            val searchKey = JniSearchKey(
                script = Script(
                    codeHash = Script.SECP256K1_CODE_HASH,
                    hashType = "type",
                    args = scriptArgs,
                )
            )
            val raw = withContext(queryContext) {
                api.getTransactions(json.encodeToString(JniSearchKey.serializer(), searchKey), "desc", 1, null)
            } ?: return null
            json.decodeFromString<JniPagination<JniTxWithCell>>(raw).objects.isNotEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }
}
