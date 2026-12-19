package com.rjnr.pocketnode.data.events

import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.FakeLightClientApi
import com.rjnr.pocketnode.data.gateway.models.CellInput
import com.rjnr.pocketnode.data.gateway.models.CellOutput
import com.rjnr.pocketnode.data.gateway.models.DaoConstants
import com.rjnr.pocketnode.data.gateway.models.JniCell
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniSearchKey
import com.rjnr.pocketnode.data.gateway.models.JniTransactionView
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** A settable wall clock. */
class EventTestClock(var now: Long) : Clock {
    override fun nowMs(): Long = now
}

val EVENT_ARGS_A = "0x" + "aa".repeat(20)
val EVENT_ARGS_B = "0x" + "bb".repeat(20)
val EVENT_ARGS_C = "0x" + "cc".repeat(20)

/** An epoch hex with [number], index 0 and length 1000, the packing `EpochInfo.fromHex` reads. */
fun eventEpochHex(number: Long): String = "0x" + ((1000L shl 40) or number).toString(16)

/**
 * A node whose chain, scripts, indexed rows and live cells the test controls. Forbidden calls
 * (send, register scripts, start, stop) fail the test by throwing an Error.
 */
class EventTestNode(private val clock: EventTestClock, private val json: Json) : FakeLightClientApi() {
    var tipNumber = 1_000L
    var tipAgeMs = 0L
    var tipEpochHex = eventEpochHex(500)
    val scripts: MutableMap<String, Long> = linkedMapOf()
    val rows: MutableMap<String, MutableList<JniTxWithCell>> = linkedMapOf()
    val liveCells: MutableMap<String, MutableList<OutPoint>> = linkedMapOf()
    var onTxRead: (() -> Unit)? = null
    var cellReadsFail = false

    /** Off for tests that call the node from several threads at once (the call log is not thread safe). */
    var recordCalls = true

    private fun record(function: String, args: List<Any?>) {
        if (recordCalls) calls += Call(function, args)
    }

    override fun sendTransaction(txJson: String): String? = throw AssertionError("sendTransaction must never be called")
    override fun setScripts(scriptsJson: String, command: Int): Boolean = throw AssertionError("setScripts must never be called")
    override fun stop(): Boolean = throw AssertionError("stop must never be called")
    override fun start(): Boolean = throw AssertionError("start must never be called")

    override fun getTipHeader(): String? {
        record("getTipHeader", emptyList())
        return """{"hash":"0x00","number":"0x${tipNumber.toString(16)}","epoch":"$tipEpochHex",
            "timestamp":"0x${(clock.now - tipAgeMs).toString(16)}","parent_hash":"0x00",
            "transactions_root":"0x00","proposals_hash":"0x00","extra_hash":"0x00","dao":"0x00","nonce":"0x0"}"""
    }

    override fun getScripts(): String? {
        record("getScripts", emptyList())
        return scripts.entries.joinToString(prefix = "[", postfix = "]") { (args, block) ->
            """{"script":{"code_hash":"${Script.SECP256K1_CODE_HASH}","hash_type":"type","args":"$args"},
                "script_type":"lock","block_number":"0x${block.toString(16)}"}"""
        }
    }

    override fun getTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
        record("getTransactions", listOf(searchKeyJson, order, limit, cursor))
        onTxRead?.invoke()
        val args = json.decodeFromString<JniSearchKey>(searchKeyJson).script.args.lowercase()
        val sorted = (rows[args] ?: emptyList<JniTxWithCell>()).sortedWith(
            compareByDescending<JniTxWithCell> { hex(it.blockNumber) }
                .thenByDescending { hex(it.txIndex) }
                .thenByDescending { hex(it.ioIndex) }
        )
        val from = cursor?.toInt() ?: 0
        val page = sorted.drop(from).take(limit)
        return json.encodeToString(JniPagination(page, (from + page.size).toString()))
    }

    override fun getCells(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
        record("getCells", listOf(searchKeyJson, order, limit, cursor))
        if (cellReadsFail) return null
        val key = json.decodeFromString<JniSearchKey>(searchKeyJson)
        val live = (liveCells[key.script.args.lowercase()] ?: emptyList<OutPoint>()).map {
            JniCell(
                output = CellOutput("0x1", key.script, Script(DaoConstants.DAO_CODE_HASH, "type", "0x")),
                outPoint = it, blockNumber = "0x1", txIndex = "0x0",
            )
        }
        val from = cursor?.toInt() ?: 0
        val page = live.drop(from).take(limit)
        return json.encodeToString(JniPagination(page, (from + page.size).toString()))
    }

    fun addRows(args: String, vararg added: JniTxWithCell) {
        rows.getOrPut(args.lowercase()) { mutableListOf() }.addAll(added)
    }

    private fun hex(h: String) = h.removePrefix("0x").toLongOrNull(16) ?: 0L
}

/**
 * The interaction row for one cell of a transaction. The transaction's output list has the wallet's
 * cell at [ioIndex] (earlier slots are plain filler), carrying [typeScript] when given.
 */
fun eventIo(
    hash: String,
    block: Long,
    ioType: String,
    capacity: Long,
    args: String = EVENT_ARGS_A,
    txIndex: Int = 0,
    ioIndex: Int = 0,
    daoOutput: Boolean = false,
    typeScript: Script? = null,
    headerDeps: List<String> = emptyList(),
    blockHex: String = "0x${block.toString(16)}",
): JniTxWithCell {
    val lock = Script(Script.SECP256K1_CODE_HASH, "type", args)
    val type = typeScript ?: if (daoOutput) DaoConstants.DAO_TYPE_SCRIPT else null
    val outputs = List(ioIndex + 1) { i ->
        if (i == ioIndex) CellOutput("0x${capacity.toString(16)}", lock, type) else CellOutput("0x1", lock, null)
    }
    val view = JniTransactionView(
        hash = hash, version = "0x0", cellDeps = emptyList(), headerDeps = headerDeps,
        inputs = listOf(CellInput(previousOutput = OutPoint("0xprev$hash", "0x0"))),
        outputs = outputs, outputsData = emptyList(), witnesses = emptyList(),
    )
    return JniTxWithCell(
        transaction = view, blockNumber = blockHex, txIndex = "0x${txIndex.toString(16)}",
        ioIndex = "0x${ioIndex.toString(16)}", ioType = ioType, ioCapacity = "0x${capacity.toString(16)}",
    )
}

fun eventReceipt(hash: String, block: Long, capacity: Long, args: String = EVENT_ARGS_A) =
    eventIo(hash, block, "output", capacity, args)

/** One transaction paying the wallet several outputs: a row per output, all sharing one transaction view. */
fun eventTxRows(
    hash: String,
    block: Long,
    outputs: List<Pair<Long, Script?>>,
    args: String = EVENT_ARGS_A,
): List<JniTxWithCell> {
    val lock = Script(Script.SECP256K1_CODE_HASH, "type", args)
    val view = JniTransactionView(
        hash = hash, version = "0x0", cellDeps = emptyList(), headerDeps = emptyList(),
        inputs = listOf(CellInput(previousOutput = OutPoint("0xprev$hash", "0x0"))),
        outputs = outputs.map { (capacity, type) -> CellOutput("0x${capacity.toString(16)}", lock, type) },
        outputsData = emptyList(), witnesses = emptyList(),
    )
    return outputs.mapIndexed { i, (capacity, _) ->
        JniTxWithCell(
            transaction = view, blockNumber = "0x${block.toString(16)}", txIndex = "0x0",
            ioIndex = "0x${i.toString(16)}", ioType = "output", ioCapacity = "0x${capacity.toString(16)}",
        )
    }
}
