package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.DaoDeposit
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.send.SendContext
import com.rjnr.pocketnode.data.storage.DaoCellStore
import com.rjnr.pocketnode.data.storage.PendingBroadcastStore
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.PendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.wallet.WalletInfo
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext

/**
 * Who one DAO call is for, pinned once per call and never read live.
 *
 * [sendContext] must carry the wallet's lock script ([SendContext.activeScript]
 * non-null): it is what the deposit list is read for and what every
 * transaction is signed for. [address] is the same wallet's address on
 * [SendContext.network].
 */
class DaoTarget(val sendContext: SendContext, val address: String) {
    init {
        require(sendContext.activeScript != null) { "DaoTarget needs the wallet's lock script" }
        require(address.isNotBlank()) { "DaoTarget needs the wallet's address" }
    }

    internal val script: Script get() = sendContext.activeScript!!
    internal val walletId: String get() = sendContext.walletId
    internal val network: NetworkType get() = sendContext.network
}

/**
 * Something this device already has on record for an outpoint, which makes a
 * withdraw or unlock of it pointless or harmful. [message] is the user-facing
 * refusal; [txHash] is the transaction the user is waiting on, when known.
 */
class DaoConflict(val kind: Kind, val txHash: String?) {
    enum class Kind { WITHDRAW_MARKER, UNLOCK_MARKER, RESERVED, ALREADY_UNLOCKED }

    val message: String
        get() = when (kind) {
            Kind.WITHDRAW_MARKER -> DaoGateway.ALREADY_WITHDRAWING_MESSAGE
            Kind.UNLOCK_MARKER -> DaoGateway.alreadyUnlockingMessage(txHash)
            Kind.ALREADY_UNLOCKED -> DaoGateway.ALREADY_UNLOCKED_MESSAGE
            Kind.RESERVED -> RESERVED_MESSAGE
        }

    companion object {
        /** A broadcast that spends this outpoint is still waiting to confirm. */
        const val RESERVED_MESSAGE = "A transaction for this deposit is already waiting to confirm."
    }
}

/** A deposit this wallet broadcast that the live scan does not list yet. */
class PendingDepositView(val txHash: String, val amountShannons: Long, val createdAt: Long)

/**
 * One refresh of the DAO screen.
 *
 * [reservedOutPointKeys] are the [normalizedOutPointKey]s of every input an
 * active broadcast of this wallet reserved: an outpoint there is being spent
 * already, whatever the markers say. [scanComplete] is false when the live
 * walk stopped at its page cap.
 */
class DaoFeedSnapshot(
    val deposits: List<DaoDeposit>,
    val pendingDeposits: List<PendingDepositView>,
    val reservedOutPointKeys: Set<String>,
    val scanComplete: Boolean,
)

/**
 * The only DAO surface Swift sees.
 *
 * [DaoGateway]'s API returns Kotlin `Result`s and takes a [DaoGateway.DaoContext]
 * of suspend lambdas, neither of which Swift can use. This wraps it in
 * `@Throws` suspend functions over plain values, the same pattern as
 * [com.rjnr.pocketnode.data.history.ActivityFeed] and
 * `SendPipeline.prepareAndSendOrThrow`.
 *
 * Every call runs inside `withContext(queryContext)`: the DAO reads call the
 * blocking light-client bridge directly, and a Swift `await` starts on the
 * main actor, so without the hop they would freeze the UI.
 *
 * [mutex] serializes the snapshot reads and the operations, so a refresh's
 * write-through and marker deletes never interleave with an operation's
 * conflict re-check. The send-side cell selection is serialized separately by
 * the [com.rjnr.pocketnode.data.send.SendPipeline] the gateway was built with,
 * which must be the same instance the transfer path uses.
 *
 * The private key is always the caller's: this class never asks for one and
 * never zeroes the one it is handed. The caller owns its lifetime.
 */
class DaoFeed(
    private val gateway: DaoGateway,
    private val daoCells: DaoCellStore,
    private val pendingDaoWithdraws: PendingDaoWithdrawStore,
    private val pendingDaoUnlocks: PendingDaoUnlockStore,
    private val pendingBroadcasts: PendingBroadcastStore,
    private val transactionStore: TransactionStore,
    private val ledger: LedgerReader,
    private val coordinator: SyncCoordinator,
    private val transactionBuilder: TransactionBuilder,
    private val json: Json,
    /** Gates [localDeposits]: cached positions are chain claims, shown only once verified. */
    private val chainCacheGate: ChainCacheGate,
    private val clock: Clock = SystemClock,
    private val queryContext: CoroutineContext,
) {
    private val mutex = Mutex()

    /**
     * The deposit list for [t], the deposits it broadcast that have not
     * scanned live yet, and the outpoints its active broadcasts reserved.
     * Throws when the list cannot be read (an unreadable page) or the
     * reservations cannot be read: a screen that cannot see reservations must
     * not offer actions.
     */
    @Throws(Throwable::class)
    suspend fun snapshot(t: DaoTarget): DaoFeedSnapshot = mutex.withLock {
        withContext(queryContext) {
            val scan = gateway.getDaoDepositsScan(ctx(t)).getOrThrow()
            val liveTxHashes = scan.deposits.map { it.outPoint.txHash.lowercase() }.toSet()
            val now = clock.nowMs()
            val pending = daoCells.getActiveByWalletAndNetwork(t.walletId, t.network.name)
                .filter { it.status == DaoCellStatus.DEPOSITING.name }
                .filter { row ->
                    val status = runCatching { transactionStore.getStatus(row.txHash) }.getOrNull()
                    pendingDepositState(
                        txStatus = status,
                        ageMs = (now - row.depositTimestamp).coerceAtLeast(0L),
                        liveHasTx = row.txHash.lowercase() in liveTxHashes,
                    ) == PendingDepositState.SHOW
                }
                .map { PendingDepositView(it.txHash, it.capacity, it.depositTimestamp) }
            DaoFeedSnapshot(
                deposits = scan.deposits,
                pendingDeposits = pending,
                reservedOutPointKeys = reservedKeys(t),
                scanComplete = scan.complete,
            )
        }
    }

    /**
     * This device's own records for [t], for when the light client cannot be
     * read: every cached position except pending deposits. No gateway call
     * and no writes.
     *
     * Empty until this network's cache is verified for the current node run
     * (the [chainCacheGate] handoff), or when that changed during the read:
     * a cached position is a chain claim like any other. Withdrawal evidence
     * whose headers never resolved is dropped, as the gateway's own merge does.
     */
    @Throws(Throwable::class)
    suspend fun localDeposits(t: DaoTarget): List<DaoDeposit> = withContext(queryContext) {
        val network = t.network.name
        if (!chainCacheGate.isReady(network)) return@withContext emptyList()
        val revision = chainCacheGate.currentRevision()
        val rows = daoCells.getActiveByWalletAndNetwork(t.walletId, network)
        if (!chainCacheGate.isReady(network) || chainCacheGate.currentRevision() != revision) {
            return@withContext emptyList()
        }
        rows.filter { it.status != DaoCellStatus.DEPOSITING.name }
            .map { it.toUnverifiedCacheProjection().copy(outsideSyncWindow = false) }
    }

    /**
     * This device's saved positions for [t]'s wallet and network, for display
     * only while the network check is still running: every active cached
     * position except pending deposits, each marked
     * [DaoDeposit.savedUnverified].
     *
     * Unlike [localDeposits] this does not wait for the [chainCacheGate], so
     * the screen can say "Checking with the network" over the saved list
     * instead of an empty one. That is safe only because the result is never
     * a basis for a decision: nothing here may be offered an action, and the
     * gate is not relaxed anywhere else. Rows are scoped by wallet and
     * network, so another wallet's positions never appear. No gateway call
     * and no writes.
     */
    @Throws(Throwable::class)
    suspend fun savedDeposits(t: DaoTarget): List<DaoDeposit> = withContext(queryContext) {
        daoCells.getActiveByWalletAndNetwork(t.walletId, t.network.name)
            .filter { it.status != DaoCellStatus.DEPOSITING.name }
            .map { it.toUnverifiedCacheProjection().copy(outsideSyncWindow = false, savedUnverified = true) }
    }

    /**
     * What this device already has on record for [outPoint], read without any
     * prompt. Fails closed: a store that cannot be read throws, rather than
     * answering "nothing on record".
     */
    @Throws(Throwable::class)
    suspend fun conflict(t: DaoTarget, outPoint: OutPoint): DaoConflict? = withContext(queryContext) {
        conflictOf(t, outPoint)
    }

    /** The gateway's own prompt-free unlock check. Throws its refusal. */
    @Throws(Throwable::class)
    suspend fun unlockPreflight(t: DaoTarget, outPoint: OutPoint) {
        withContext(queryContext) { gateway.unlockPreflight(ctx(t), outPoint).getOrThrow() }
    }

    /**
     * The gateway's prompt-free deposit check: plans the deposit over the
     * spendable cells and throws the build's refusal (not enough balance,
     * dust change). Not under [mutex], so a snapshot read in flight does not
     * hold it up; the send-side selection lock is taken inside. Returns the
     * fee the planned transaction pays, in shannons.
     */
    @Throws(Throwable::class)
    suspend fun depositPreflight(t: DaoTarget, amountShannons: Long): Long =
        withContext(queryContext) { gateway.depositPreflight(ctx(t), amountShannons).getOrThrow() }

    /** Deposit [amountShannons] into the DAO, signed with [privateKey]. Returns the tx hash. */
    @Throws(Throwable::class)
    suspend fun deposit(t: DaoTarget, amountShannons: Long, privateKey: ByteArray): String = mutex.withLock {
        withContext(queryContext) {
            gateway.depositToDao(ctx(t), amountShannons, privateKey).getOrThrow()
        }
    }

    /**
     * Phase-1 withdraw of [outPoint]. The conflict check runs again inside the
     * lock, so two withdraws of one outpoint can never both broadcast.
     */
    @Throws(Throwable::class)
    suspend fun withdraw(t: DaoTarget, outPoint: OutPoint, privateKey: ByteArray): String = mutex.withLock {
        withContext(queryContext) {
            conflictOf(t, outPoint)?.let { throw Exception(it.message) }
            gateway.withdrawFromDao(ctx(t), outPoint, privateKey).getOrThrow()
        }
    }

    /** Phase-2 unlock of [outPoint], with the same in-lock conflict check. */
    @Throws(Throwable::class)
    suspend fun unlock(t: DaoTarget, outPoint: OutPoint, privateKey: ByteArray): String = mutex.withLock {
        withContext(queryContext) {
            conflictOf(t, outPoint)?.let { throw Exception(it.message) }
            gateway.unlockDao(ctx(t), outPoint, privateKey).getOrThrow()
        }
    }

    /**
     * The user-confirmed deep rescan for deposits older than the sync window.
     * Returns the block the script was rewound to.
     */
    @Throws(Throwable::class)
    suspend fun rescanForOlderDeposits(t: DaoTarget): Long = mutex.withLock {
        withContext(queryContext) { gateway.rescanForOlderDaoDeposits(ctx(t)).getOrThrow() }
    }

    /** The locally cached status of [txHash] ("PENDING", "CONFIRMED", "FAILED"), or null. */
    @Throws(Throwable::class)
    suspend fun transactionStatus(txHash: String): String? = withContext(queryContext) {
        transactionStore.getStatus(txHash)
    }

    /** The builder's fee estimate for a transaction of this shape. */
    fun estimateFee(inputCount: Int, outputCount: Int): Long =
        transactionBuilder.estimateTransferFee(inputCount = inputCount, outputCount = outputCount)

    // -- internals ---------------------------------------------------------------

    private suspend fun conflictOf(t: DaoTarget, outPoint: OutPoint): DaoConflict? {
        val key = normalizedOutPointKey(outPoint.txHash, outPoint.index)
        val network = t.network.name
        pendingDaoWithdraws.getByWalletAndNetwork(t.walletId, network)
            .firstOrNull { normalizedOutPointKey(it.depositTxHash, it.depositIndex) == key }
            ?.let { return DaoConflict(DaoConflict.Kind.WITHDRAW_MARKER, it.withdrawTxHash) }
        pendingDaoUnlocks.getByWalletAndNetwork(t.walletId, network)
            .firstOrNull { normalizedOutPointKey(it.withdrawingTxHash, it.withdrawingIndex) == key }
            ?.let { return DaoConflict(DaoConflict.Kind.UNLOCK_MARKER, it.unlockTxHash) }
        if (daoCells.getCompletedByWalletAndNetwork(t.walletId, network)
                .any { normalizedOutPointKey(it.txHash, it.index) == key }
        ) {
            return DaoConflict(DaoConflict.Kind.ALREADY_UNLOCKED, null)
        }
        pendingBroadcasts.getActive(t.walletId, network)
            .firstOrNull { record -> key in reservedKeysOf(record.reservedInputs) }
            ?.let { return DaoConflict(DaoConflict.Kind.RESERVED, it.txHash) }
        return null
    }

    private suspend fun reservedKeys(t: DaoTarget): Set<String> =
        pendingBroadcasts.getActive(t.walletId, t.network.name)
            .flatMap { reservedKeysOf(it.reservedInputs) }
            .toSet()

    /** A row's reserved inputs. A row that does not decode throws: fail closed. */
    private fun reservedKeysOf(reservedInputs: String): Set<String> =
        json.decodeFromString<List<OutPoint>>(reservedInputs)
            .map { normalizedOutPointKey(it.txHash, it.index) }
            .toSet()

    /**
     * The gateway's per-call context, every supplier answering from [t].
     *
     * `walletInfo` carries only what the gateway reads, the script: the public
     * key is left blank on purpose, the address sits in the field for [t]'s
     * network. `privateKey` is never asked for, because every operation here
     * passes the caller's key to the gateway's key-supplied overload.
     */
    private fun ctx(t: DaoTarget): DaoGateway.DaoContext {
        val network = t.network
        val info = WalletInfo(
            publicKey = "",
            script = t.script,
            testnetAddress = if (network == NetworkType.TESTNET) t.address else "",
            mainnetAddress = if (network == NetworkType.MAINNET) t.address else "",
        )
        return DaoGateway.DaoContext(
            network = { network },
            walletId = { t.walletId },
            walletInfo = { info },
            currentAddress = { t.address },
            existingScriptBlock = { ledger.existingScriptBlock(t.script.args) },
            privateKey = { error("DaoFeed signs only with a caller-supplied key") },
            sendContext = { t.sendContext },
            transactionStatus = { hash -> ledger.getTransactionStatus(hash) },
            setScriptsAndRecord = { statuses, walletIds, cmd, allowRewind ->
                coordinator.setScriptsAndRecord(statuses, walletIds, cmd, network, allowRewind)
            },
        )
    }
}
