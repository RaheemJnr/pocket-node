package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.gateway.models.JniSearchKey
import com.rjnr.pocketnode.data.gateway.models.Script
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext

/**
 * Decides whether a read still needs the app's own spent-outpoint walk.
 *
 * The light client now never serves a spent cell from `get_cells`, but its
 * one-off repair of old rows is bounded per launch, so a large wallet can still
 * hold unrepaired rows for a launch or two after an upgrade. `get_scripts`
 * reports `repair_pending` per script. The walk is skipped only when the script
 * reports `repair_pending == false`. It still runs when the repair is pending
 * and whenever the status is unknown: an older library without the field, a
 * read that returned null or failed, or a script that is not listed.
 *
 * Repair only goes pending to done, so a done answer is cached for the process
 * and costs no native call afterwards. A pending or unknown answer is never
 * cached, so the next read asks again.
 *
 * [json] must ignore unknown keys: `get_scripts` carries fields this class does
 * not read (both apps' injected Json already does).
 */
class SpentFilterPolicy(
    private val lightClient: LightClientApi,
    private val json: Json,
    private val logger: Logger,
    private val queryContext: CoroutineContext = Dispatchers.Default,
) {
    private val lock = Mutex()
    private val done = HashSet<String>()

    @Serializable
    private data class ScriptRepair(
        val script: Script,
        @SerialName("script_type") val scriptType: String = "lock",
        @SerialName("repair_pending") val repairPending: Boolean? = null,
    )

    /** True when the caller must still walk history for spent outpoints. */
    suspend fun needsSpentWalk(searchKey: JniSearchKey): Boolean {
        val id = idOf(searchKey)
        if (lock.withLock { id in done }) return false
        val repaired = try {
            val raw = withContext(queryContext) { lightClient.getScripts() }
            raw?.let { repairedFrom(it, searchKey) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "repair status unreadable, keeping the spent walk: ${e.message}")
            null
        }
        if (repaired == true) {
            lock.withLock { done += id }
            return false
        }
        return true
    }

    private fun repairedFrom(raw: String, searchKey: JniSearchKey): Boolean? {
        val entry = json.decodeFromString<List<ScriptRepair>>(raw).firstOrNull {
            it.scriptType == searchKey.scriptType && sameScript(it.script, searchKey.script)
        } ?: return null
        return entry.repairPending?.not()
    }

    private fun sameScript(a: Script, b: Script) =
        a.codeHash.equals(b.codeHash, ignoreCase = true) &&
            a.hashType == b.hashType &&
            a.args.equals(b.args, ignoreCase = true)

    private fun idOf(key: JniSearchKey) =
        "${key.scriptType}:${key.script.codeHash.lowercase()}:${key.script.hashType}:${key.script.args.lowercase()}"

    private companion object {
        const val TAG = "SpentFilterPolicy"
    }
}
