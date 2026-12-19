package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.prefs.FakeSyncPreferences
import com.rjnr.pocketnode.core.prefs.FakeUiPreferences
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.DEPOSIT_DAO
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.TIP_DAO
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.WITHDRAW_DAO
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.depositBlockHash
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.header
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.json
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.tipBlockHash
import com.rjnr.pocketnode.data.gateway.DaoReadFixture.withdrawBlockHash
import com.rjnr.pocketnode.data.gateway.models.CellOutput
import com.rjnr.pocketnode.data.gateway.models.JniCell
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.Transaction
import com.rjnr.pocketnode.data.gateway.models.TransactionStatusResponse
import com.rjnr.pocketnode.data.send.SendContext
import com.rjnr.pocketnode.data.send.SendPipeline
import com.rjnr.pocketnode.data.storage.DaoCellStore
import com.rjnr.pocketnode.data.storage.FakeBalanceCache
import com.rjnr.pocketnode.data.storage.FakeDaoCellStore
import com.rjnr.pocketnode.data.storage.FakeHeaderCache
import com.rjnr.pocketnode.data.storage.FakePendingBroadcastStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.FakePendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.FakeSyncProgressStore
import com.rjnr.pocketnode.data.storage.FakeTransactionStore
import com.rjnr.pocketnode.data.storage.FakeWalletRegistry
import com.rjnr.pocketnode.data.storage.HeaderCache
import com.rjnr.pocketnode.data.storage.PendingBroadcastStore
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.sync.SyncEngine
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.validation.NetworkValidator
import com.rjnr.pocketnode.data.wallet.AddressUtils
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import com.rjnr.pocketnode.data.wallet.WalletInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The DAO send side's fixture, shared by the host/simulator suite and the Room KMP
 * suite on iOS.
 *
 * The cells and headers are [DaoReadFixture]'s, with one change: the deposit and
 * withdraw blocks sit in different epochs, so an unlock that swapped the two
 * epochs it hands the bridge would be caught. The wallet is the all-`0x01`
 * secp256k1 scalar, a public test vector; nothing is funded at its address and no
 * key material is asserted on.
 */
object DaoSendFixture {

    val KEY: ByteArray get() = ByteArray(32) { 1 }

    val script: Script = WalletDerivation.lockScript(WalletDerivation.publicKey(KEY))
    val address: String = AddressUtils.encode(script, NetworkType.TESTNET)

    const val WALLET = "wallet-1"
    const val NETWORK = "TESTNET"

    /**
     * The gateway's (and its send pipeline's) clock. The read side runs on
     * [DaoReadFixture.NOW_MS] instead, so a marker stamped with this value can
     * only have taken its time from the gateway.
     */
    const val GATEWAY_NOW_MS = 1_800_000_000_000L

    /** The script's sync head. Every fixture deposit predates it. */
    const val SYNC_HEAD = 10_000L

    /** Epoch 200 and epoch 300, both of length 1800. */
    const val DEPOSIT_EPOCH = "0x708000000000c8"
    const val WITHDRAW_EPOCH = "0x7080000000012c"

    /** The planned unlock transaction, for markers seeded by hand. */
    val unlockTx = "0x" + "cd".repeat(32)

    val headers: Map<String, JniHeaderView> = mapOf(
        depositBlockHash to header(depositBlockHash, DEPOSIT_DAO).copy(epoch = DEPOSIT_EPOCH),
        withdrawBlockHash to header(withdrawBlockHash, WITHDRAW_DAO, number = "0xc8").copy(epoch = WITHDRAW_EPOCH),
        tipBlockHash to header(tipBlockHash, TIP_DAO),
    )

    /** A plain 500 CKB cell of the wallet's, the only thing a deposit or withdraw fee can spend. */
    fun feeCell() = JniCell(
        output = CellOutput(capacity = "0x" + 500_00000000L.toString(16), lock = script),
        outputData = "0x",
        outPoint = OutPoint(txHash = "0x" + "fe".repeat(32), index = "0x0"),
        blockNumber = "0x50",
        txIndex = "0x0",
    )

    val emptyTransactionsPage: String = DaoReadFixture.emptyTransactionsPage
}

/**
 * [ScriptedDaoLightClient] that also accepts a broadcast, answering with the hash
 * of exactly what it was handed, which is the equality the real bridge guarantees.
 *
 * [cellsOverride] replaces the live cell page from then on (a cell spent between
 * two refreshes), and [cancelCellReads] makes the cell read throw a
 * [CancellationException], the way a cancelled caller's read unwinds.
 */
open class BroadcastingDaoLightClient(
    cellsPage: String,
    localTransactions: Map<String, String> = DaoReadFixture.localTransactions,
) : ScriptedDaoLightClient(
    cellsPage = cellsPage,
    localHeaders = DaoSendFixture.headers,
    localTransactions = localTransactions,
) {

    private val hasher = TransactionBuilder(NetworkValidator())

    /** Every transaction broadcast, oldest first. */
    val broadcasts = mutableListOf<Transaction>()

    var cellsOverride: String? = null

    /**
     * Cell pages by request cursor (null for the first page), used instead of
     * [cellsOverride] when set. A missing key, or a null value, is the bridge
     * failing to answer that page.
     */
    var cellPages: Map<String?, String?>? = null

    /** The same for the spent-set walk. */
    var transactionPages: Map<String?, String?>? = null

    override fun getTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
        val pages = transactionPages ?: return super.getTransactions(searchKeyJson, order, limit, cursor)
        calls += Call("getTransactions", listOf(searchKeyJson, order, limit, cursor))
        return pages[cursor]
    }

    var cancelCellReads: Boolean = false

    /** The deposit capacity of every max-withdraw request, in call order, beside [maxWithdrawCalls]. */
    val maxWithdrawCapacities = mutableListOf<Long>()

    override fun calculateMaxWithdraw(
        depositHeaderDaoHex: String,
        withdrawHeaderDaoHex: String,
        depositCapacity: Long,
        occupiedCapacity: Long,
    ): Long {
        maxWithdrawCapacities += depositCapacity
        return super.calculateMaxWithdraw(depositHeaderDaoHex, withdrawHeaderDaoHex, depositCapacity, occupiedCapacity)
    }

    /** Runs on every cell read, before it answers: a test's hook into the middle of a refresh. */
    var cellPagesHook: () -> Unit = {}

    override fun getCells(searchKeyJson: String, order: String, limit: Int, cursor: String?): String? {
        cellPagesHook()
        if (cancelCellReads) throw CancellationException("cell read cancelled")
        cellPages?.let { pages ->
            calls += Call("getCells", listOf(searchKeyJson, order, limit, cursor))
            return pages[cursor]
        }
        val override = cellsOverride ?: return super.getCells(searchKeyJson, order, limit, cursor)
        calls += Call("getCells", listOf(searchKeyJson, order, limit, cursor))
        return override
    }

    override fun sendTransaction(txJson: String): String? {
        calls += Call("sendTransaction", listOf(txJson))
        val tx = DaoReadFixture.json.decodeFromString<Transaction>(txJson)
        broadcasts += tx
        return "\"${hasher.computeTxHash(tx)}\""
    }
}

/**
 * A [DaoGateway] wired the way production wires it, over [api] and whichever
 * stores the suite hands in: fakes on the host, the Room KMP stores on iOS.
 */
class DaoSendHarness(
    val api: BroadcastingDaoLightClient,
    val withdraws: PendingDaoWithdrawStore = FakePendingDaoWithdrawStore(),
    val unlocks: PendingDaoUnlockStore = FakePendingDaoUnlockStore(),
    val transactions: TransactionStore = FakeTransactionStore(),
    val daoCells: DaoCellStore = FakeDaoCellStore(),
    headerCache: HeaderCache = FakeHeaderCache(),
    /** The pipeline's reservation table, which [DaoFeed] reads too. */
    val pendingBroadcasts: PendingBroadcastStore = FakePendingBroadcastStore(),
    val clock: Clock = Clock { DaoSendFixture.GATEWAY_NOW_MS },
    /** The read side's clock (sync manager and deposit reader), apart from the gateway's on purpose. */
    readClock: Clock = Clock { DaoReadFixture.NOW_MS },
    /** The deposit reader's page cap per walk. */
    maxPages: Int = DaoDepositReader.MAX_PAGES,
) {
    private val json = DaoReadFixture.json
    val builder = TransactionBuilder(NetworkValidator())

    /** The verified-chain-cache gate; every network is ready unless a test closes it. */
    val chainCacheGate = FakeChainCacheGate()

    val syncManager = DaoSyncManager(daoCells, headerCache, unlocks, withdraws, NoopLogger, chainCacheGate, readClock)

    private val resolver = DaoHeaderResolver(json, syncManager, api, NoopLogger)
    private val reader = DaoDepositReader(json, resolver, api, NoopLogger, NoDaoRecovery, daoTestLedger(api), readClock, maxPages)

    private val syncPreferences = FakeSyncPreferences()
    private val uiPreferences = FakeUiPreferences()

    /** The sync-progress table the coordinator records registrations in. */
    val progressStore = FakeSyncProgressStore()

    val ledger = LedgerReader(
        lightClient = api,
        balanceCache = FakeBalanceCache(),
        transactionStore = transactions,
        headerCache = FakeHeaderCache(),
        walletRegistry = FakeWalletRegistry(),
        candidates = FakeSubAccountCandidateStore(),
        syncPreferences = syncPreferences,
        uiPreferences = uiPreferences,
        json = json,
        logger = NoopLogger,
    )

    val coordinator = SyncCoordinator(
        walletRegistry = FakeWalletRegistry(),
        syncProgressStore = progressStore,
        subAccountCandidateStore = FakeSubAccountCandidateStore(),
        transactionStore = transactions,
        lightClient = api,
        syncPreferences = syncPreferences,
        json = json,
        logger = NoopLogger,
        queryContext = EmptyCoroutineContext,
    )

    private val pipeline: SendPipeline = run {
        SendPipeline(
            lightClient = api,
            transactionBuilder = builder,
            ledger = ledger,
            pendingBroadcasts = pendingBroadcasts,
            transactions = transactions,
            syncEngine = SyncEngine(api, syncPreferences, json, NoopLogger),
            syncCoordinator = coordinator,
            uiPreferences = uiPreferences,
            json = json,
            logger = NoopLogger,
            inputAuthorizer = com.rjnr.pocketnode.data.send.NoDaoRecoveryAdoption,
            clock = clock,
            queryContext = EmptyCoroutineContext,
        )
    }

    val gateway = DaoGateway(
        pendingDaoWithdraws = withdraws,
        pendingDaoUnlocks = unlocks,
        transactionStore = transactions,
        daoSyncManager = syncManager,
        daoDepositReader = reader,
        daoHeaderResolver = resolver,
        lightClient = LightClientReadOnly(api, json, NoopLogger, EmptyCoroutineContext),
        lightClientApi = api,
        transactionBuilder = builder,
        sendPipeline = pipeline,
        logger = NoopLogger,
        daoCells = daoCells,
        headerCache = headerCache,
        verificationCacheGate = chainCacheGate,
        recovery = NoDaoRecovery,
        pendingBroadcasts = pendingBroadcasts,
        clock = clock,
    )

    /**
     * What the chain says when an aged unlock marker is checked. The default is
     * "no answer", the case that must never be read as a spend.
     */
    var chainStatus: suspend (String) -> Result<TransactionStatusResponse> =
        { Result.failure(Exception("node unavailable")) }

    /** Every transaction the gateway asked the chain about. */
    val chainQueries = mutableListOf<String>()

    /** Every private key the gateway asked the wallet for, so a test can check it was zeroed. */
    val issuedKeys = mutableListOf<ByteArray>()

    /** What `existingScriptBlock` answers: the script's sync head. 0 is "could not read it". */
    var syncHead: Long = DaoSendFixture.SYNC_HEAD

    /** One script registration the gateway asked for. */
    data class SetScriptsCall(val blockNumbers: List<String>, val walletIds: List<String>, val cmd: Int, val allowRewind: Boolean)

    /** Every script registration the gateway asked for (the deep rescan's rewind). */
    val setScriptsCalls = mutableListOf<SetScriptsCall>()

    fun ctx(scope: CoroutineScope, walletId: () -> String = { DaoSendFixture.WALLET }) = DaoGateway.DaoContext(
        network = { NetworkType.TESTNET },
        walletId = walletId,
        walletInfo = {
            WalletInfo("0xpub", DaoSendFixture.script, DaoSendFixture.address, "ckb1...")
        },
        currentAddress = { DaoSendFixture.address },
        existingScriptBlock = { syncHead },
        privateKey = { DaoSendFixture.KEY.also { issuedKeys += it } },
        sendContext = {
            SendContext(
                network = NetworkType.TESTNET,
                walletId = walletId(),
                activeScript = DaoSendFixture.script,
                isSyncing = { false },
                scope = scope,
            )
        },
        transactionStatus = { hash ->
            chainQueries += hash
            chainStatus(hash)
        },
        setScriptsAndRecord = { statuses, ids, cmd, rewind ->
            setScriptsCalls += SetScriptsCall(statuses.map { it.blockNumber }, ids, cmd, rewind)
            true
        },
    )
}
