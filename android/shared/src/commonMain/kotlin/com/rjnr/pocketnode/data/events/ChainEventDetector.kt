package com.rjnr.pocketnode.data.events

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.gateway.models.DaoCellStatus
import com.rjnr.pocketnode.data.gateway.models.DaoConstants
import com.rjnr.pocketnode.data.gateway.models.EpochInfo
import com.rjnr.pocketnode.data.gateway.models.JniCell
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniPagination
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.JniSearchKey
import com.rjnr.pocketnode.data.gateway.models.JniTxWithCell
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.normalizedOutPointKey
import com.rjnr.pocketnode.data.gateway.walkUntil
import com.rjnr.pocketnode.data.storage.DaoCellRow
import com.rjnr.pocketnode.data.storage.DaoCellStore
import com.rjnr.pocketnode.data.storage.EventClaimRow
import com.rjnr.pocketnode.data.storage.EventWatchRow
import com.rjnr.pocketnode.data.storage.PendingDaoUnlockStore
import com.rjnr.pocketnode.data.sync.CatchUp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.coroutines.CoroutineContext

/**
 * Finds the events worth telling the user about while the app is closed: CKB received, and a Nervos
 * DAO withdrawal that can now be unlocked. It is read-only: it reads the node and its own store and
 * never starts, stops, registers scripts, signs or sends. Background code must not hold anything
 * that can move funds, and a source guard test keeps this file honest about it.
 *
 * ## One pass
 *
 * [pass] answers the events to post, and every event it answers has already been claimed in the
 * store. A notification is therefore at-most-once: a crash between the claim and the post loses
 * that notification, and that is the only way a notification is never posted twice.
 *
 * - **Fresh tip or nothing.** The chain tip's header timestamp must be within 10 minutes of the
 *   wall clock (the same rule as [CatchUp]); otherwise the pass answers empty and writes nothing.
 * - **Baseline.** A watched wallet with no baseline gets one, equal to the fresh tip, and reports
 *   nothing. Only interactions in blocks above its watermark ever count, and the watermark only
 *   moves up, so a rescan from an old height or a freshly restored wallet never reports history.
 * - **Receipts.** The wallet's interactions are walked newest-first down to the watermark. A
 *   transaction is a receipt when it pays the wallet CKB in cells that carry no type script (token
 *   cells and DAO cells never count), spends none of the wallet's own cells (so it is not the
 *   wallet's own send) and is not DAO related (no DAO-typed output and fewer than two header deps,
 *   so an unlock is not announced as a payment). A transfer from another of the user's own accounts
 *   is a receipt. The new receipts of a wallet fold into one [ChainEvent.Received].
 *
 *   Known limit: "spends none of the wallet's own cells" rests on the light client recording an
 *   input row, which it does only when it has the transaction that created the spent cell. If the
 *   wallet spends a cell created before its sync window began (a Recent, New wallet or Custom
 *   start, for instance the same seed used on another device), only the change output is indexed,
 *   it nets positive, and it is reported as a receipt. This is the same pre-window limit as the
 *   activity amounts, and it is accepted rather than guessed around.
 * - **Unlock ready.** A cached withdrawing DAO cell (withdrawing, locked or already unlockable)
 *   whose unlock epoch has been reached, with no unlock in flight, and which a live read still lists
 *   as unspent.
 * - **Bounded.** A wallet whose walk was cut short (the deadline, a failed page, an unreadable block
 *   number) gets no claims and no watermark change; the next pass walks it again. A walk that hits
 *   the page cap means a backlog bigger than the cap holds: the watermark skips ahead to the
 *   script's synced block with no event, so the wallet's next payment notifies again instead of the
 *   wallet going quiet for good.
 * - **Fair.** Wallets are scanned least recently finished first, so one slow wallet cannot starve
 *   the others when the deadline cuts a pass short. Wallets that share lock args count once.
 * - **Foreground.** While the app is in the foreground the pass claims and advances exactly the
 *   same way but answers empty, so going to the background later never replays what the user saw.
 *
 * A pass holds one mutex. Claims are unique keys as well, so a second process still posts once.
 */
class ChainEventDetector(
    private val store: ChainEventStore,
    private val lightClient: LightClientApi,
    private val daoCells: DaoCellStore,
    private val pendingUnlocks: PendingDaoUnlockStore,
    private val json: Json,
    private val logger: Logger,
    private val clock: Clock,
    private val queryContext: CoroutineContext = Dispatchers.Default,
) {
    private val mutex = Mutex()

    /**
     * Make sure each of [wallets] has a watch row on [network]. An existing row keeps its baseline
     * and watermark, and a retired row stays retired. Safe to call as often as the list is read.
     */
    suspend fun watch(wallets: List<WatchedWallet>, network: NetworkType) {
        store.upsertWatch(wallets, network.name, clock.nowMs())
    }

    /** Retire [walletId] on every network in the store. A retired wallet never notifies again. */
    suspend fun retire(walletId: String) {
        store.retire(walletId, clock.nowMs())
    }

    /**
     * Bring a retired wallet back. It baselines afresh at the next fresh tip. [watch] never does
     * this, so a stale wallet list cannot revive a wallet that was just removed.
     */
    suspend fun unretire(walletId: String) {
        store.unretire(walletId, clock.nowMs())
    }

    /**
     * One detection pass for [network].
     *
     * A wallet is scanned only when it has a live (not retired) watch row on [network], its lock
     * args are among the node's registered scripts, and [listFilter] is null or contains its id.
     * Returns the events to post, empty while [appInForeground]. [deadlineEpochMs] is soft: a
     * blocking bridge read cannot be interrupted.
     */
    suspend fun pass(
        network: NetworkType,
        deadlineEpochMs: Long,
        appInForeground: Boolean,
        listFilter: Set<String>?,
    ): List<ChainEvent> = mutex.withLock {
        val net = network.name
        val tip = readTip() ?: return@withLock emptyList()
        if (!CatchUp.isTipFresh(clock.nowMs(), tip.timestampMs)) {
            logger.d(TAG, "Tip is not fresh; nothing to do")
            return@withLock emptyList()
        }
        val registered = readRegisteredScripts() ?: return@withLock emptyList()

        try {
            store.pruneReceiptClaims(clock.nowMs() - CLAIM_RETENTION_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Pruning old claims failed (${e::class.simpleName})")
        }

        val watches = try {
            store.activeWatches(net)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Reading the watch list failed (${e::class.simpleName})")
            return@withLock emptyList()
        }
        val candidates = watches.filter { watch ->
            !watch.retired && watch.network == net &&
                (listFilter == null || watch.walletId in listFilter) &&
                normalizeLockArgs(watch.lockArgs) in registered
        }
        // Two wallet ids on one script would report one payment twice: the first id (by walletId) wins.
        val distinct = candidates
            .groupBy { normalizeLockArgs(it.lockArgs) }
            .values.map { group -> group.minBy { it.walletId } }
        // Least recently finished first: a wallet the deadline cut off goes to the front next time.
        val ordered = distinct.sortedWith(compareBy<EventWatchRow> { it.updatedAt }.thenBy { it.walletId })

        val events = mutableListOf<ChainEvent>()
        for (watch in ordered) {
            if (clock.nowMs() >= deadlineEpochMs) {
                logger.d(TAG, "Deadline reached; remaining wallets wait for the next pass")
                break
            }
            val scriptBlock = registered.getValue(normalizeLockArgs(watch.lockArgs))
            try {
                events += scanWallet(watch, network, tip, scriptBlock, deadlineEpochMs)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(TAG, "Scanning a wallet failed (${e::class.simpleName})")
            }
        }
        if (appInForeground) emptyList() else events
    }

    // -- one wallet --------------------------------------------------------------------------

    private suspend fun scanWallet(
        watch: EventWatchRow,
        network: NetworkType,
        tip: Tip,
        scriptBlock: Long,
        deadlineEpochMs: Long,
    ): List<ChainEvent> {
        val net = network.name
        if (watch.baselineBlock == null) {
            // Cells that are already unlockable when watching begins are not news: claim them in the
            // same transaction as the baseline, silently, so only a withdrawal that becomes ready
            // later notifies. If the cells cannot be read the exception ends this wallet's scan with
            // nothing written, and the baseline waits for the next pass.
            val claims = readyDaoCells(watch, tip).map { daoClaim(watch, net, it) }
            store.setBaselineIfUnset(watch.walletId, net, tip.number, claims, clock.nowMs())
            return emptyList()
        }

        val events = mutableListOf<ChainEvent>()
        scanReceipts(watch, network, scriptBlock, deadlineEpochMs)?.let { events += it }
        // The receipts above are already claimed: a failure on the DAO side must not lose them.
        try {
            events += scanDaoUnlocks(watch, network, tip, deadlineEpochMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Checking DAO unlocks failed (${e::class.simpleName})")
        }
        return events
    }

    private class Receipt(val txHash: String, val block: Long, val amountShannons: Long)

    /** The receipt event for this wallet, or null for none. A walk that did not finish changes nothing. */
    private suspend fun scanReceipts(
        watch: EventWatchRow,
        network: NetworkType,
        scriptBlock: Long,
        deadlineEpochMs: Long,
    ): ChainEvent? {
        val net = network.name
        val searchKeyJson = json.encodeToString(JniSearchKey(script = lockScript(watch)))
        val walk = walkUntil<JniTxWithCell>(
            pageLimit = PAGE_LIMIT,
            maxPages = MAX_TX_PAGES,
            watermark = watch.scannedBlock,
            blockOf = { rowBlock(it.blockNumber) },
        ) { cursor ->
            if (clock.nowMs() >= deadlineEpochMs) {
                null
            } else {
                val text = withContext(queryContext) {
                    lightClient.getTransactions(searchKeyJson, "desc", PAGE_LIMIT, cursor)
                }
                text?.let { decodeOrNull<JniPagination<JniTxWithCell>>(it) }
            }
        }
        if (walk.hitCap) {
            // More rows above the watermark than a pass can read. Skip the backlog silently up to the
            // script's synced block: staying put would hit the cap on every pass, forever.
            logger.w(TAG, "Page cap reached; skipping the watermark ahead to the synced block without events")
            store.commitScan(watch.walletId, net, emptyList(), maxOf(watch.scannedBlock, scriptBlock), clock.nowMs())
            return null
        }
        if (!walk.complete) {
            logger.d(TAG, "Walk did not finish (pages=${walk.pagesWalked}); watermark left as is")
            // Stamp the row as attempted without moving the watermark (it stays where it was, so the
            // next walk resumes there and no receipt is skipped). Otherwise a wallet that always runs
            // out of budget stays first in the fair ordering and starves every wallet behind it.
            store.commitScan(watch.walletId, net, emptyList(), watch.scannedBlock, clock.nowMs())
            return null
        }

        // The node may hold rows past the script's synced block; they are not ours to judge yet.
        val rows = walk.items.filter { rowBlock(it.blockNumber) <= scriptBlock }
        val highestWalked = walk.items.maxOfOrNull { rowBlock(it.blockNumber) }
        val candidate = highestWalked?.let { minOf(scriptBlock, it) }
        // Never lower: a rewound script (a rescan from an older height) leaves the watermark alone.
        // Always write, even with nothing new: it stamps the row as finished for the fair ordering.
        val newScanned = maxOf(watch.scannedBlock, candidate ?: watch.scannedBlock)

        val receipts = rows.groupBy { it.transaction.hash }
            .mapNotNull { (hash, txRows) ->
                val tx = txRows.first().transaction
                val ownSend = txRows.any { it.ioType == "input" }
                // Only plain CKB cells count: a token cell carries its capacity but is not a payment of CKB.
                val plain = txRows.filter { row ->
                    row.ioType == "output" && tx.outputs.getOrNull(outputIndex(row))?.let { it.type == null } == true
                }
                val amount = plain.sumOf { capacityOf(it.ioCapacity) }
                val daoRelated = tx.outputs.any { it.type?.codeHash == DaoConstants.DAO_CODE_HASH } ||
                    tx.headerDeps.size >= 2
                if (amount > 0L && !ownSend && !daoRelated) {
                    Receipt(hash, rowBlock(txRows.first().blockNumber), amount)
                } else {
                    null
                }
            }
            .sortedWith(compareByDescending<Receipt> { it.block }.thenBy { it.txHash })

        val now = clock.nowMs()
        val claims = receipts.map {
            EventClaimRow("rx:$net:${watch.walletId}:${it.txHash}", watch.walletId, net, KIND_RECEIPT, it.block, now)
        }
        val landed = store.commitScan(watch.walletId, net, claims, newScanned, now)
        val landedKeys = landed.map { it.claimKey }.toSet()
        val fresh = receipts.filter { "rx:$net:${watch.walletId}:${it.txHash}" in landedKeys }
        if (fresh.isEmpty()) return null
        val keys = fresh.map { "rx:$net:${watch.walletId}:${it.txHash}" }
        return ChainEvent.Received(
            claimKey = keys.first(),
            walletId = watch.walletId,
            network = network,
            amountShannons = fresh.sumOf { it.amountShannons },
            txCount = fresh.size,
            claimKeys = keys,
        )
    }

    private suspend fun scanDaoUnlocks(
        watch: EventWatchRow,
        network: NetworkType,
        tip: Tip,
        deadlineEpochMs: Long,
    ): List<ChainEvent> {
        val net = network.name
        val ready = readyDaoCells(watch, tip)
        if (ready.isEmpty()) return emptyList()
        val alreadyClaimed = store.claims(watch.walletId, net).map { it.claimKey }.toSet()
        val due = ready.filter { daoClaim(watch, net, it).claimKey !in alreadyClaimed }
        if (due.isEmpty()) return emptyList()
        // A cell unlocked from another device still reads withdrawing here, so a live read has the
        // last word. A cell that is not found, or a read that failed, stays silent.
        val searchKeyJson = json.encodeToString(JniSearchKey(script = lockScript(watch), withData = false))
        val live = liveOutPoints(searchKeyJson, due.map { normalizedOutPointKey(it.txHash, it.index) }.toSet(), deadlineEpochMs)
        val events = mutableListOf<ChainEvent>()
        for (cell in due) {
            if (clock.nowMs() >= deadlineEpochMs) break
            if (normalizedOutPointKey(cell.txHash, cell.index) !in live) continue
            val claim = daoClaim(watch, net, cell)
            val landed = store.commitScan(watch.walletId, net, listOf(claim), null, clock.nowMs())
            if (landed.isNotEmpty()) {
                events += ChainEvent.DaoUnlockReady(
                    claimKey = claim.claimKey,
                    walletId = watch.walletId,
                    network = network,
                    outPoint = OutPoint(cell.txHash, cell.index),
                )
            }
        }
        return events
    }

    /**
     * Cached withdrawing cells whose unlock epoch the tip has reached and that have no unlock in
     * flight, one per cell (outpoint spellings such as `0x0` and `0x00` are the same cell). Needs
     * the persisted epochs only; the live check is separate.
     */
    private suspend fun readyDaoCells(watch: EventWatchRow, tip: Tip): List<DaoCellRow> {
        val tipEpoch = tip.epoch ?: return emptyList()
        val net = watch.network
        val inFlight = pendingUnlocks.getByWalletAndNetwork(watch.walletId, net)
            .map { normalizedOutPointKey(it.withdrawingTxHash, it.withdrawingIndex) }
            .toSet()
        return daoCells.getActiveByWalletAndNetwork(watch.walletId, net).filter { cell ->
            if (cell.status !in WITHDRAWN_STATUSES) return@filter false
            val unlock = cell.unlockEpochHex?.let { runCatching { EpochInfo.fromHex(it) }.getOrNull() }
                ?: return@filter false
            tipEpoch.value >= unlock.value &&
                normalizedOutPointKey(cell.txHash, cell.index) !in inFlight
        }.distinctBy { normalizedOutPointKey(it.txHash, it.index) }
    }

    private fun daoClaim(watch: EventWatchRow, net: String, cell: DaoCellRow) = EventClaimRow(
        claimKey = "dao:$net:${watch.walletId}:${normalizedOutPointKey(cell.txHash, cell.index)}",
        walletId = watch.walletId,
        network = net,
        kind = KIND_DAO,
        blockNumber = cell.withdrawBlockNumber ?: 0L,
        claimedAt = clock.nowMs(),
    )

    /**
     * Which of [targets] (normalized outpoint keys) are among the wallet's live cells. Pages through
     * the cells until every target is found, the list ends, a read fails or the deadline passes, so
     * a cell that is deep in a long list is still found.
     */
    private suspend fun liveOutPoints(searchKeyJson: String, targets: Set<String>, deadlineEpochMs: Long): Set<String> {
        val remaining = targets.toMutableSet()
        val found = mutableSetOf<String>()
        var cursor: String? = null
        while (remaining.isNotEmpty()) {
            if (clock.nowMs() >= deadlineEpochMs) break
            val text = withContext(queryContext) {
                lightClient.getCells(searchKeyJson, "desc", PAGE_LIMIT, cursor)
            } ?: break
            val page = decodeOrNull<JniPagination<JniCell>>(text) ?: break
            for (cell in page.objects) {
                val key = normalizedOutPointKey(cell.outPoint.txHash, cell.outPoint.index)
                if (remaining.remove(key)) found += key
            }
            val next = page.lastCursor
            if (page.objects.size < PAGE_LIMIT || next.isNullOrEmpty() || next == cursor) break
            cursor = next
        }
        return found
    }

    // -- node reads --------------------------------------------------------------------------

    private class Tip(val number: Long, val epoch: EpochInfo?, val timestampMs: Long)

    /** The tip, or null when it cannot be read. Number and timestamp come from the same header. */
    private suspend fun readTip(): Tip? {
        val text = withContext(queryContext) { lightClient.getTipHeader() } ?: return null
        val header = decodeOrNull<JniHeaderView>(text) ?: return null
        val number = hexOrNull(header.number) ?: return null
        val timestamp = hexOrNull(header.timestamp) ?: return null
        return Tip(number, runCatching { EpochInfo.fromHex(header.epoch) }.getOrNull(), timestamp)
    }

    /** Registered lock args (normalized) to the block each script has synced to, or null when unreadable. */
    private suspend fun readRegisteredScripts(): Map<String, Long>? {
        val text = withContext(queryContext) { lightClient.getScripts() } ?: return null
        val scripts = decodeOrNull<List<JniScriptStatus>>(text) ?: return null
        return scripts.filter { it.scriptType == "lock" }
            .associate { normalizeLockArgs(it.script.args) to (hexOrNull(it.blockNumber) ?: 0L) }
    }

    private fun lockScript(watch: EventWatchRow) =
        Script(codeHash = Script.SECP256K1_CODE_HASH, hashType = "type", args = normalizeLockArgs(watch.lockArgs))

    private inline fun <reified T> decodeOrNull(text: String): T? = try {
        json.decodeFromString<T>(text)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    /** A row's block number, or -1 when it cannot be read (which ends a walk as incomplete). */
    private fun rowBlock(hex: String): Long = hexOrNull(hex) ?: -1L

    private fun outputIndex(row: JniTxWithCell): Int = hexOrNull(row.ioIndex)?.toInt() ?: -1

    private fun capacityOf(hex: String): Long = hexOrNull(hex) ?: 0L

    private fun hexOrNull(hex: String): Long? = hex.removePrefix("0x").toLongOrNull(16)

    private companion object {
        const val TAG = "ChainEventDetector"
        const val KIND_RECEIPT = "rx"
        const val KIND_DAO = "dao"
        const val PAGE_LIMIT = 100
        const val MAX_TX_PAGES = 10
        const val CLAIM_RETENTION_MS = 90L * 24 * 60 * 60 * 1_000
        val WITHDRAWN_STATUSES = setOf(
            DaoCellStatus.WITHDRAWING.name,
            DaoCellStatus.LOCKED.name,
            DaoCellStatus.UNLOCKABLE.name,
        )
    }
}
