package com.rjnr.pocketnode.data.sync.state

import com.rjnr.pocketnode.core.log.Logger

/** Every line a test's code logged, with its level. */
class RecordingLogger : Logger {
    data class Line(val level: Char, val tag: String, val msg: String)

    val lines: MutableList<Line> = mutableListOf()

    override fun d(tag: String, msg: String) { lines += Line('d', tag, msg) }
    override fun i(tag: String, msg: String) { lines += Line('i', tag, msg) }
    override fun w(tag: String, msg: String, t: Throwable?) { lines += Line('w', tag, msg) }
    override fun e(tag: String, msg: String, t: Throwable?) { lines += Line('e', tag, msg) }

    fun containing(text: String): List<Line> = lines.filter { text in it.msg }
}

/** JSON builders for the `get_sync_state`, `get_scripts` and tip header answers. */
object SyncStateJson {
    const val CODE_HASH = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8"
    const val ARGS_A = "0xda648442dbb7347e467d1d09da13e5cd3a0ef0e1"
    const val ARGS_B = "0x36c329ed630d6ce750712a477543672adab57f4c"
    const val ARGS_CANDIDATE = "0x0000000000000000000000000000000000000001"

    fun script(args: String) =
        """{"code_hash":"$CODE_HASH","hash_type":"type","args":"$args"}"""

    private fun hex(n: Long?) = if (n == null) "null" else "\"0x${n.toString(16)}\""

    fun entry(
        args: String,
        floor: Long? = 100,
        syncedTo: Long? = 1_000,
        tip: Long = 1_005,
        ready: Boolean? = true,
        legacyCursor: Long? = syncedTo,
        legacyFloor: Long? = floor,
        scriptType: String = "lock",
    ) = """{"script":${script(args)},"script_type":"$scriptType","floor":${hex(floor)},""" +
        """"synced_to":${hex(syncedTo)},"tip":${hex(tip)},"ready_for_send":${ready ?: "null"},""" +
        """"legacy_cursor":${hex(legacyCursor)},"legacy_floor":${hex(legacyFloor)}}"""

    fun response(
        vararg entries: String,
        divergences: Map<String, Long> = mapOf(
            "data_removed" to 0, "registration_gap" to 0, "rewind_kept" to 0, "stale_rebuilt" to 0,
        ),
    ) = """{"jsonrpc":"2.0","id":1,"result":{"scripts":[${entries.joinToString(",")}],""" +
        """"divergences":{${divergences.entries.joinToString(",") { "\"${it.key}\":${it.value}" }}}}}"""

    fun error(code: Int) =
        """{"jsonrpc":"2.0","id":1,"error":{"code":$code,"message":"boom"}}"""

    fun scripts(vararg pairs: Pair<String, Long>) = pairs.joinToString(",", "[", "]") { (args, block) ->
        """{"script":${script(args)},"script_type":"lock","block_number":"0x${block.toString(16)}"}"""
    }

    fun tipHeader(number: Long, timestampMs: Long) = """{"hash":"0x${"00".repeat(32)}",""" +
        """"number":"0x${number.toString(16)}","epoch":"0x0","timestamp":"0x${timestampMs.toString(16)}",""" +
        """"parent_hash":"0x${"00".repeat(32)}","transactions_root":"0x${"00".repeat(32)}",""" +
        """"proposals_hash":"0x${"00".repeat(32)}","extra_hash":"0x${"00".repeat(32)}",""" +
        """"dao":"0x${"00".repeat(32)}","nonce":"0x0"}"""
}
