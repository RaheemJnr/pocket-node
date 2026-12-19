package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.gateway.models.CellOutput
import com.rjnr.pocketnode.data.gateway.models.DaoConstants
import com.rjnr.pocketnode.data.gateway.models.JniCell
import com.rjnr.pocketnode.data.gateway.models.JniFetchHeaderResponse
import com.rjnr.pocketnode.data.gateway.models.JniFetchTransactionResponse
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniTransactionView
import com.rjnr.pocketnode.data.gateway.models.JniTransactionWithStatus
import com.rjnr.pocketnode.data.gateway.models.JniTxStatus
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import com.rjnr.pocketnode.data.gateway.models.CellInput
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * The DAO read-side fixture, shared by the host/simulator suite and the Room KMP
 * suite on iOS.
 *
 * Value for value the Android `DaoDepositReaderCompensationTest`'s: a 1,000 CKB
 * deposit, the same block hashes and DAO fields, and a bridge that answers
 * max-withdraw as deposit plus [FIXED_COMPENSATION]. So every platform has to read
 * the same compensation and pass the same occupied capacity to the bridge.
 */
object DaoReadFixture {

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val walletScript = Script(
        codeHash = Script.SECP256K1_CODE_HASH,
        hashType = "type",
        args = "0x" + "11".repeat(20),
    )
    private val daoType = Script(codeHash = DaoConstants.DAO_CODE_HASH, hashType = "type", args = "0x")

    val depositTx = "0x" + "aa".repeat(32)
    val withdrawTx = "0x" + "bb".repeat(32)
    val depositBlockHash = "0x" + "d1".repeat(32)
    val withdrawBlockHash = "0x" + "d2".repeat(32)
    val tipBlockHash = "0x" + "d3".repeat(32)

    const val DEPOSIT_DAO = "0x0000000000000001"
    const val WITHDRAW_DAO = "0x0000000000000002"
    const val TIP_DAO = "0x0000000000000003"

    const val CAPACITY = 1_000_00000000L

    /** The bridge's answer for max-withdraw is deposit plus this, as the Android shadow does. */
    const val FIXED_COMPENSATION = 1_000L

    /** The wall clock every fixture component reads. */
    const val NOW_MS = 1_700_000_000_000L

    fun header(hash: String, dao: String, number: String = "0x64") = JniHeaderView(
        hash = hash,
        number = number,
        epoch = "0x708000000000c8",
        timestamp = "0x18c8d0a7a00",
        parentHash = "0x" + "ef".repeat(32),
        transactionsRoot = "0x" + "e0".repeat(32),
        proposalsHash = "0x" + "e1".repeat(32),
        extraHash = "0x" + "e2".repeat(32),
        dao = dao,
        nonce = "0x0",
    )

    val headersByHash: Map<String, JniHeaderView> = mapOf(
        depositBlockHash to header(depositBlockHash, DEPOSIT_DAO),
        // The withdraw block sits at the withdrawing cell's height, 200.
        withdrawBlockHash to header(withdrawBlockHash, WITHDRAW_DAO, number = "0xc8"),
        tipBlockHash to header(tipBlockHash, TIP_DAO),
    )

    fun daoCell(txHash: String, data: String, blockNumber: String) = JniCell(
        output = CellOutput(capacity = "0x" + CAPACITY.toString(16), lock = walletScript, type = daoType),
        outputData = data,
        outPoint = OutPoint(txHash = txHash, index = "0x0"),
        blockNumber = blockNumber,
        txIndex = "0x1",
    )

    /** A deposited cell in the deposit block. */
    fun depositedCell() = daoCell(depositTx, data = "0x0000000000000000", blockNumber = "0x64")

    /** A withdrawing cell in the withdraw block; its data is the deposit block, 8 bytes little-endian. */
    fun withdrawingCell() = daoCell(withdrawTx, data = "0x6400000000000000", blockNumber = "0xc8")

    fun cellsJson(vararg cells: JniCell): String =
        json.encodeToString(JniPagination(objects = cells.toList(), lastCursor = null))

    /** A successful, empty transactions page: "this wallet spent nothing". */
    val emptyTransactionsPage: String =
        json.encodeToString(JniPagination<JniTxWithCell>(objects = emptyList(), lastCursor = null))

    /**
     * An older deposit outside the fixture: what the plain phase-1 withdraw
     * spends, so it carries a real phase-1 input without consuming
     * [depositedCell].
     */
    val olderDepositTx = "0x" + "cc".repeat(32)

    fun committedTx(
        hash: String,
        blockHash: String,
        headerDeps: List<String> = emptyList(),
        inputs: List<OutPoint> = emptyList(),
        outputs: List<CellOutput> = emptyList(),
        outputsData: List<String> = emptyList(),
    ) =
        JniTransactionWithStatus(
            transaction = JniTransactionView(
                hash = hash,
                version = "0x0",
                cellDeps = emptyList(),
                headerDeps = headerDeps,
                inputs = inputs.map { CellInput(previousOutput = it, since = "0x0") },
                outputs = outputs,
                outputsData = outputsData,
                witnesses = emptyList(),
            ),
            txStatus = JniTxStatus(status = "committed", blockHash = blockHash),
        )

    /** The transactions the light client knows locally, for a deposited and a withdrawing cell. */
    val localTransactions: Map<String, String> = mapOf(
        depositTx to json.encodeToString(
            committedTx(
                depositTx,
                depositBlockHash,
                outputs = listOf(depositedCell().output),
                outputsData = listOf(depositedCell().outputData!!),
            )
        ),
        withdrawTx to json.encodeToString(
            committedTx(
                withdrawTx,
                withdrawBlockHash,
                headerDeps = listOf(depositBlockHash),
                inputs = listOf(OutPoint(txHash = olderDepositTx, index = "0x0")),
                outputs = listOf(withdrawingCell().output),
                outputsData = listOf(withdrawingCell().outputData!!),
            )
        ),
    )

    /**
     * [localTransactions] with the withdraw transaction spending the deposit
     * cell, the way a real phase-1 withdraw does: the structural proof that
     * the deposit is gone because it was withdrawn.
     */
    val localTransactionsWithConsumingWithdraw: Map<String, String> = localTransactions + (
        withdrawTx to json.encodeToString(
            committedTx(
                withdrawTx,
                withdrawBlockHash,
                headerDeps = listOf(depositBlockHash),
                inputs = listOf(OutPoint(txHash = depositTx, index = "0x0")),
                outputs = listOf(withdrawingCell().output),
                outputsData = listOf(withdrawingCell().outputData!!),
            )
        )
    )

    /** One max-withdraw request: the two DAO fields and the occupied capacity. */
    data class MaxWithdrawCall(val depositDao: String, val endDao: String, val occupied: Long)
}

/**
 * The light client the DAO read side sees in the fixture.
 *
 * [localHeaders] answers `getHeader` (the node's own store) and [peerHeaders]
 * answers `fetchHeader` as `fetched` (the peer path); a hash in neither is
 * unknown. [localTransactions] and [peerTransactions] do the same for
 * `getTransaction` and `fetchTransaction`. [transactionsPage] answers the
 * spent-set walk (`getTransactions`); null is the bridge failing to answer.
 * Max-withdraw is deposit plus [DaoReadFixture.FIXED_COMPENSATION], and every
 * call is recorded.
 *
 * Open so the DAO send suites can add a broadcast answer on top of the same reads.
 */
open class ScriptedDaoLightClient(
    private val cellsPage: String,
    private val localHeaders: Map<String, JniHeaderView> = DaoReadFixture.headersByHash,
    private val peerHeaders: Map<String, JniHeaderView> = emptyMap(),
    private val localTransactions: Map<String, String> = DaoReadFixture.localTransactions,
    private val peerTransactions: Map<String, JniTransactionWithStatus> = emptyMap(),
    private val transactionsPage: String? = DaoReadFixture.emptyTransactionsPage,
) : FakeLightClientApi() {

    private val json = DaoReadFixture.json

    val maxWithdrawCalls = mutableListOf<DaoReadFixture.MaxWithdrawCall>()

    override fun getCells(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
        calls += Call("getCells", listOf(searchKeyJson, order, limit, cursor))
        return cellsPage
    }

    override fun getTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
        calls += Call("getTransactions", listOf(searchKeyJson, order, limit, cursor))
        return transactionsPage
    }

    override fun getTipHeader(): String? {
        calls += Call("getTipHeader", emptyList())
        return json.encodeToString(DaoReadFixture.headersByHash.getValue(DaoReadFixture.tipBlockHash))
    }

    override fun getHeaderByNumber(blockNumber: String): String? {
        calls += Call("getHeaderByNumber", listOf(blockNumber))
        // The canonical header at a height is the node's own one at that height (the tip aside).
        return localHeaders.values
            .firstOrNull { it.number == blockNumber && it.hash != DaoReadFixture.tipBlockHash }
            ?.let { json.encodeToString(it) }
    }

    override fun getHeader(hash: String): String? {
        calls += Call("getHeader", listOf(hash))
        return localHeaders[hash]?.let { json.encodeToString(it) }
    }

    override fun fetchHeader(hash: String): String? {
        calls += Call("fetchHeader", listOf(hash))
        val header = peerHeaders[hash] ?: return json.encodeToString(JniFetchHeaderResponse(status = "not_found"))
        return json.encodeToString(JniFetchHeaderResponse(status = "fetched", data = header))
    }

    override fun getTransaction(hash: String): String? {
        calls += Call("getTransaction", listOf(hash))
        return localTransactions[hash]
    }

    override fun fetchTransaction(hash: String): String? {
        calls += Call("fetchTransaction", listOf(hash))
        val tx = peerTransactions[hash]
            ?: return json.encodeToString(JniFetchTransactionResponse(status = "not_found"))
        return json.encodeToString(JniFetchTransactionResponse(status = "fetched", data = tx))
    }

    override fun calculateMaxWithdraw(
        depositHeaderDaoHex: String,
        withdrawHeaderDaoHex: String,
        depositCapacity: Long,
        occupiedCapacity: Long,
    ): Long {
        maxWithdrawCalls += DaoReadFixture.MaxWithdrawCall(depositHeaderDaoHex, withdrawHeaderDaoHex, occupiedCapacity)
        return depositCapacity + DaoReadFixture.FIXED_COMPENSATION
    }

    override fun calculateUnlockEpoch(depositEpochHex: String, withdrawEpochHex: String): String? {
        calls += Call("calculateUnlockEpoch", listOf(depositEpochHex, withdrawEpochHex))
        return "0x20000000000000"
    }
}
