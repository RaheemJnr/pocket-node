package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.crypto.Blake2b
import com.rjnr.pocketnode.core.crypto.hexToByteArray
import com.rjnr.pocketnode.core.crypto.toHexStringNoPrefix
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull

/**
 * One script's entry in the light client's `get_sync_state` answer
 * (`bridge_core/sync_state.rs`): the per-script sync record next to what the
 * older keys say.
 *
 * Block numbers come over the wire as `0x` hex and are decoded here. [floor]
 * and [syncedTo] are null when the script has no record the light client can
 * prove (unseeded, never registered, or a record the old keys no longer back).
 * [readyForSend] is null when the light client could not take its read guards.
 *
 * [toString] leaves out the script: an entry must never reach a log line with
 * its args.
 */
data class ScriptSyncState(
    val codeHash: String,
    val hashType: String,
    val args: String,
    /** `"lock"` or `"type"`. */
    val scriptType: String,
    val floor: Long?,
    val syncedTo: Long?,
    val tip: Long,
    val readyForSend: Boolean?,
    val legacyCursor: Long?,
    val legacyFloor: Long?,
) {
    override fun toString(): String =
        "ScriptSyncState(script=${scriptHashPrefix(codeHash, hashType, args) ?: "?"}, " +
            "scriptType=$scriptType, floor=$floor, syncedTo=$syncedTo, tip=$tip, " +
            "readyForSend=$readyForSend, legacyCursor=$legacyCursor, legacyFloor=$legacyFloor)"
}

/**
 * The whole `get_sync_state` result: every registered script, and the light
 * client's per-process divergence counters (`data_removed`, `rewind_kept`,
 * `registration_gap`, `stale_rebuilt`).
 */
data class SyncState(
    val scripts: List<ScriptSyncState>,
    val divergences: Map<String, Long>,
)

/** What one `get_sync_state` call came back as. */
sealed interface SyncStateResult {
    data class Ok(val state: SyncState) : SyncStateResult

    /** A JSON-RPC error envelope: -32603 (not initialized, read failed), -32601 (method missing), -32602, -32700. */
    data class RpcError(val code: Int) : SyncStateResult

    /** The bridge answered null, or something that is not a sync state. [reason] never quotes the input. */
    data class Unavailable(val reason: String) : SyncStateResult
}

/**
 * Decodes the `call_rpc` envelope `get_sync_state` answers with. Never throws:
 * anything it cannot read is a [SyncStateResult.Unavailable] (or
 * [SyncStateResult.RpcError] for an error envelope).
 */
object SyncStateParser {

    private val json = Json { ignoreUnknownKeys = true }

    /** The JSON-RPC request string `callRpc` takes for every registered script. */
    const val REQUEST_ALL: String = """{"method":"get_sync_state","params":[]}"""

    /** JSON-RPC "method not found": a native library older than `get_sync_state`. */
    const val METHOD_NOT_FOUND: Int = -32601

    fun parseEnvelope(raw: String?): SyncStateResult {
        if (raw == null) return SyncStateResult.Unavailable("null response")
        val root = try {
            json.parseToJsonElement(raw)
        } catch (e: Exception) {
            return SyncStateResult.Unavailable("not JSON")
        }
        if (root !is JsonObject) return SyncStateResult.Unavailable("envelope is not an object")
        val error = root["error"]
        if (error != null && error !is JsonNull) {
            val code = ((error as? JsonObject)?.get("code") as? JsonPrimitive)
                ?.takeIf { !it.isString }?.longOrNull
            return if (code != null && code in Int.MIN_VALUE..Int.MAX_VALUE) {
                SyncStateResult.RpcError(code.toInt())
            } else {
                SyncStateResult.Unavailable("error envelope without a code")
            }
        }
        val result = root["result"] ?: return SyncStateResult.Unavailable("no result")
        return parseResult(result)
    }

    /** The `result` member of the envelope. */
    fun parseResult(result: JsonElement): SyncStateResult {
        if (result !is JsonObject) return SyncStateResult.Unavailable("result is not an object")
        val list = result["scripts"] as? JsonArray
            ?: return SyncStateResult.Unavailable("scripts missing")
        val scripts = ArrayList<ScriptSyncState>(list.size)
        for ((index, item) in list.withIndex()) {
            scripts += parseScript(item)
                ?: return SyncStateResult.Unavailable("script $index malformed")
        }
        val divergences = when (val raw = result["divergences"]) {
            null, JsonNull -> emptyMap()
            is JsonObject -> raw.mapValues { (_, value) ->
                (value as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull?.takeIf { it >= 0 }
                    ?: return SyncStateResult.Unavailable("divergence count malformed")
            }
            else -> return SyncStateResult.Unavailable("divergences is not an object")
        }
        return SyncStateResult.Ok(SyncState(scripts, divergences))
    }

    private fun parseScript(item: JsonElement): ScriptSyncState? {
        if (item !is JsonObject) return null
        val script = item["script"] as? JsonObject ?: return null
        val codeHash = script.string("code_hash") ?: return null
        val hashType = script.string("hash_type") ?: return null
        val args = script.string("args") ?: return null
        val scriptType = item.string("script_type")?.takeIf { it == "lock" || it == "type" } ?: return null
        val tip = parseHex(item["tip"] ?: return null) ?: return null
        val ready = when (val raw = item["ready_for_send"]) {
            null, JsonNull -> null
            is JsonPrimitive -> if (raw.isString) return null else raw.booleanOrNull ?: return null
            else -> return null
        }
        val floor = nullableHex(item["floor"]) ?: return null
        val syncedTo = nullableHex(item["synced_to"]) ?: return null
        val legacyCursor = nullableHex(item["legacy_cursor"]) ?: return null
        val legacyFloor = nullableHex(item["legacy_floor"]) ?: return null
        return ScriptSyncState(
            codeHash = codeHash,
            hashType = hashType,
            args = args,
            scriptType = scriptType,
            floor = floor.value,
            syncedTo = syncedTo.value,
            tip = tip,
            readyForSend = ready,
            legacyCursor = legacyCursor.value,
            legacyFloor = legacyFloor.value,
        )
    }

    /** A decoded optional field: [value] is null for JSON null or an absent key. */
    private class Field(val value: Long?)

    /** An optional hex field, or null when it is present but malformed. */
    private fun nullableHex(element: JsonElement?): Field? = when (element) {
        null, JsonNull -> Field(null)
        else -> parseHex(element)?.let { Field(it) }
    }

    /** `0x`-prefixed hex of an unsigned 64-bit number that fits a Long, or null. */
    internal fun parseHex(element: JsonElement): Long? {
        val text = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        return parseHexText(text)
    }

    internal fun parseHexText(text: String): Long? {
        if (!text.startsWith("0x")) return null
        val digits = text.substring(2)
        if (digits.isEmpty() || digits.length > 16) return null
        if (!digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        val value = digits.toULongOrNull(16) ?: return null
        if (value > Long.MAX_VALUE.toULong()) return null
        return value.toLong()
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/**
 * The first 8 hex characters of the CKB script hash (Blake2b-256 of the
 * molecule `Script`), for log lines: enough to tell scripts apart, never the
 * address or the args. Null when the script does not decode.
 */
fun scriptHashPrefix(codeHash: String, hashType: String, args: String): String? = try {
    val code = codeHash.hexToByteArray()
    val argBytes = args.hexToByteArray()
    val type: Byte? = when (hashType) {
        "data" -> 0
        "type" -> 1
        "data1" -> 2
        "data2" -> 4
        else -> null
    }
    if (code.size != 32 || type == null) {
        null
    } else {
        // Molecule table: total size, three field offsets, then code_hash
        // (Byte32), hash_type (byte) and args (Bytes: u32 length + data).
        val header = 4 * 4
        val total = header + 32 + 1 + 4 + argBytes.size
        val out = ByteArray(total)
        var at = 0
        fun u32(v: Int) {
            out[at] = (v and 0xFF).toByte()
            out[at + 1] = ((v shr 8) and 0xFF).toByte()
            out[at + 2] = ((v shr 16) and 0xFF).toByte()
            out[at + 3] = ((v shr 24) and 0xFF).toByte()
            at += 4
        }
        u32(total)
        u32(header)
        u32(header + 32)
        u32(header + 33)
        code.copyInto(out, at); at += 32
        out[at] = type; at += 1
        u32(argBytes.size)
        argBytes.copyInto(out, at)
        Blake2b.digest(out).toHexStringNoPrefix().take(8)
    }
} catch (e: Exception) {
    null
}
