package com.rjnr.pocketnode.data.gateway

import android.content.Context
import com.rjnr.pocketnode.core.prefs.SyncPreferences
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.gateway.models.JniFetchHeaderResponse
import com.rjnr.pocketnode.data.gateway.models.JniFetchTransactionResponse
import com.rjnr.pocketnode.data.gateway.models.JniTransactionView
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * 1.8.7.1 hotfix: the 1.8.6 -> 1.8.7 upgrade wiped the native scan data and,
 * through [VerificationCacheGate.reconcile], every wallet's `sync_progress`.
 * Registration then fell back to the mode-derived start (the tip for
 * NEW_WALLET), so funds older than that start never came back.
 *
 * Two parts:
 *  - Part B ([upgradeOwnStart], used by the gate): on a first-ever or changed
 *    verification generation, keep each wallet's sync position at its own
 *    start (its earliest known block minus a margin) instead of dropping it.
 *  - Part A ([UpgradeRescanAdvisor]): a wallet that already went through
 *    1.8.7 has lost those block hints. Home offers a one-time scan. On Scan
 *    the light client looks up the leftover rows' real blocks by hash and the
 *    scan starts just below the oldest; anything it cannot prove falls back
 *    to full history. Never automatic, never deletes anything.
 */

/** Blocks kept below the earliest known block when seeding a wallet's own start. */
internal const val OWN_START_MARGIN_BLOCKS = 1_000L

/** How close to the tip the saved progress must be to count as synced. */
internal const val SYNCED_TOLERANCE_BLOCKS = 100L

/**
 * Part B: the block a wallet's sync position is reset to on a verification
 * handoff. The minimum of:
 *  - the start it was registered from before the handoff,
 *  - its earliest cached transaction block minus [OWN_START_MARGIN_BLOCKS],
 *  - its earliest DAO deposit block minus [OWN_START_MARGIN_BLOCKS],
 *  - the mode start when it does not depend on the tip (FULL_HISTORY: 0,
 *    CUSTOM: the chosen height).
 * Floored at 0. Null when the wallet has no evidence at all (no previous
 * start, no history): registration then uses the mode start, exactly as a
 * fresh install does.
 */
internal fun upgradeOwnStart(
    previousStart: Long?,
    earliestTxBlock: Long?,
    earliestDaoBlock: Long?,
    syncMode: SyncMode,
    customHeight: Long?,
): Long? {
    val evidence = listOfNotNull(
        previousStart,
        earliestTxBlock?.let { it - OWN_START_MARGIN_BLOCKS },
        earliestDaoBlock?.let { it - OWN_START_MARGIN_BLOCKS },
    )
    if (evidence.isEmpty()) return null
    val modeStart = when (syncMode) {
        SyncMode.FULL_HISTORY -> 0L
        SyncMode.CUSTOM -> customHeight
        else -> null
    }
    return (evidence + listOfNotNull(modeStart)).min().coerceAtLeast(0L)
}

/**
 * The value written to `sync_progress` for an own start. Registration reads a
 * saved block of 0 as "no progress" and falls back to the mode start (the tip
 * for NEW_WALLET), so a genesis start outside FULL_HISTORY is stored as 1.
 */
internal fun ownStartSavedBlock(ownStart: Long, syncMode: SyncMode): Long =
    if (ownStart == 0L && syncMode != SyncMode.FULL_HISTORY) 1L else ownStart

/**
 * Deliberately slow block time for an upper bound: CKB never averages 30 s
 * per block, so a block estimated with it is at or above the real one.
 */
internal const val SLOW_BLOCK_MS = 30_000L

/** Block height at [timeMs], estimated back from the tip with [SLOW_BLOCK_MS]. Errs high. */
internal fun optimisticBlockAt(tipNumber: Long, tipTimestampMs: Long, timeMs: Long): Long {
    if (timeMs >= tipTimestampMs) return tipNumber
    return (tipNumber - (tipTimestampMs - timeMs) / SLOW_BLOCK_MS).coerceAtLeast(0L)
}

/**
 * Whether a leftover UNVERIFIED row lies below the wallet's current start.
 *
 * Neither `sync_progress.lightStartBlockNumber` nor the light client's
 * registered scripts hold the start: every registration rewrites the first
 * to the resume block, and the second reports the scan cursor. The start in
 * force is the one the last applied sync setting produced, and a resync that
 * lands writes that setting:
 *  - FULL_HISTORY starts at 0, so nothing lies below it.
 *  - CUSTOM starts at its height. A row lies below only when its latest
 *    possible block (a kept block number, or [optimisticBlockAt] its
 *    `cachedAt`, the last time 1.8.6 wrote it, which is after the block) is
 *    below that height. Otherwise the start may have covered it.
 *  - NEW_WALLET and RECENT restarted at the tip of the 1.8.7 upgrade (RECENT:
 *    200,000 blocks below it). The rows were all cached before that, and a
 *    complete scan writes every row it reaches back as CONFIRMED, so a row
 *    still UNVERIFIED after it lies below the start.
 */
internal fun leftoverBelowStart(
    syncMode: SyncMode,
    customHeight: Long?,
    rowLatestTimesMs: List<Long>,
    rowBlockHints: List<Long>,
    tipNumber: Long,
    tipTimestampMs: Long,
): Boolean = when (syncMode) {
    SyncMode.FULL_HISTORY -> false
    SyncMode.CUSTOM -> customHeight != null && customHeight > 0L && (
        rowBlockHints.any { it < customHeight } ||
            (tipTimestampMs > 0L && rowLatestTimesMs.any { it > 0L && optimisticBlockAt(tipNumber, tipTimestampMs, it) < customHeight })
        )
    else -> true
}

/** Blocks kept below the oldest looked-up block when the banner scan starts. */
internal const val UPGRADE_SCAN_MARGIN_BLOCKS = 1_000L

/** Total time Scan may spend looking up blocks before it falls back to full history. */
internal const val UPGRADE_LOOKUP_BUDGET_MS = 120_000L

/** Pause between polls while the light client fetches from peers. */
internal const val UPGRADE_LOOKUP_POLL_MS = 2_000L

/**
 * The history walk's runaway cap, in cell interactions: `walkAllPages(pageLimit
 * = 100, maxPages = MAX_TX_PAGES = 200)` over `get_transactions` with an
 * ungrouped search key, so every page item is one input or output cell of the
 * wallet's lock. The same 200 x 100 from 1.7.8 through 1.8.7. A walk that hit
 * it returned exactly this many interactions, newest first, and cached the
 * transactions they belong to; anything older was left out.
 */
internal const val UPGRADE_WALK_CAP_INTERACTIONS = 200 * 100

/**
 * 2026-07-07 UTC, the date of #388 (first shipped in 1.7.8). Before it the
 * history walk cached only the newest page of 100 interactions, so a wallet
 * whose rows were last written before then may be missing its older
 * transactions from the cache. Erring early is harmless: it only sends more
 * wallets to the full-history fallback.
 */
internal const val UPGRADE_FULL_WALK_SINCE_MS = 1_783_382_400_000L

/** What the banner's Scan registers. */
sealed interface UpgradeScanPlan {
    /** CUSTOM from [start]: the cache is proven complete and every row's block proven. */
    data class FromBlock(val start: Long) : UpgradeScanPlan

    /** Genesis: something could not be proven, so nothing narrower is safe. */
    data object FullHistory : UpgradeScanPlan
}

/** One cached transaction as the light client proved it. */
internal data class ResolvedTx(val block: Long, val transaction: JniTransactionView)

/**
 * An upper bound on how many cell interactions [tx] added to a history walk
 * of [lock]: every output whose lock could match the walk's prefix search
 * (same code hash and hash type, args starting with the wallet's args), plus
 * ALL inputs. Inputs are counted without resolving the cells they spend, so
 * an input of someone else's still counts: the bound can only be too high.
 */
internal fun interactionUpperBound(tx: JniTransactionView, lock: Script): Int {
    val args = lock.args.lowercase()
    val outputs = tx.outputs.count { output ->
        output.lock.codeHash.equals(lock.codeHash, ignoreCase = true) &&
            output.lock.hashType == lock.hashType &&
            output.lock.args.lowercase().startsWith(args)
    }
    return outputs + tx.inputs.size
}

/**
 * The scan plan from the proven transactions. [resolved] is null when any
 * lookup failed, timed out, or returned no transaction body: then full history.
 *
 * Completeness proof: a walk that hit the cap cached transactions holding at
 * least [UPGRADE_WALK_CAP_INTERACTIONS] interactions, and the app never
 * prunes cached rows (only a full wipe or a deleted wallet removes them). So
 * if the interaction upper bounds over every cached transaction add up to
 * less than the cap, no walk was ever capped and the cache holds the old
 * scan's whole history. Then the start is the lowest proven block (or an
 * older DAO deposit hint) minus [UPGRADE_SCAN_MARGIN_BLOCKS], floored at 1
 * (a CUSTOM height of 0 turns into the network checkpoint at registration).
 */
internal fun planUpgradeScan(resolved: List<ResolvedTx>?, lock: Script, daoHints: List<Long>): UpgradeScanPlan {
    if (resolved.isNullOrEmpty()) return UpgradeScanPlan.FullHistory
    val interactions = resolved.sumOf { interactionUpperBound(it.transaction, lock).toLong() }
    if (interactions >= UPGRADE_WALK_CAP_INTERACTIONS) return UpgradeScanPlan.FullHistory
    val oldest = (resolved.map { it.block } + daoHints.filter { it > 0L }).min()
    return UpgradeScanPlan.FromBlock((oldest - UPGRADE_SCAN_MARGIN_BLOCKS).coerceAtLeast(1L))
}

/**
 * Looks up every hash through the light client: `fetch_transaction` for the
 * transaction body and its block hash, then `fetch_header` for the block
 * number. Both answer "added" or "fetching" while peers are asked, so
 * unresolved hashes are polled every [pollMs]. Returns null as soon as any
 * hash is not found, is not committed, has no body, or answers malformed;
 * the caller bounds the total time.
 */
internal suspend fun resolveTxBlocks(
    hashes: Collection<String>,
    lightClient: LightClientApi,
    json: Json,
    pollMs: Long = UPGRADE_LOOKUP_POLL_MS,
): List<ResolvedTx>? {
    val fetched = mutableMapOf<String, Pair<String, JniTransactionView>>()
    var pending = hashes.toSet()
    while (pending.isNotEmpty()) {
        val retry = mutableSetOf<String>()
        for (hash in pending) {
            val raw = lightClient.fetchTransaction(hash) ?: return null
            val response = runCatching { json.decodeFromString<JniFetchTransactionResponse>(raw) }.getOrNull() ?: return null
            when (response.status) {
                "fetched" -> {
                    val data = response.data ?: return null
                    if (data.txStatus.status != "committed") return null
                    fetched[hash] = (data.txStatus.blockHash ?: return null) to (data.transaction ?: return null)
                }
                "added", "fetching" -> retry += hash
                else -> return null
            }
        }
        pending = retry
        if (pending.isNotEmpty()) delay(pollMs)
    }
    val numbers = mutableMapOf<String, Long>()
    var headers = fetched.values.map { it.first }.toSet()
    while (headers.isNotEmpty()) {
        val retry = mutableSetOf<String>()
        for (blockHash in headers) {
            val raw = lightClient.fetchHeader(blockHash) ?: return null
            val response = runCatching { json.decodeFromString<JniFetchHeaderResponse>(raw) }.getOrNull() ?: return null
            when (response.status) {
                "fetched" -> numbers[blockHash] =
                    response.data?.number?.removePrefix("0x")?.toLongOrNull(16) ?: return null
                "added", "fetching" -> retry += blockHash
                else -> return null
            }
        }
        headers = retry
        if (headers.isNotEmpty()) delay(pollMs)
    }
    return fetched.values.map { (blockHash, tx) -> ResolvedTx(numbers.getValue(blockHash), tx) }
}

/** Per wallet + network persistence for the 1.8.7.1 upgrade scan. */
class UpgradeRescanFlags(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isDone(walletId: String, network: String): Boolean = prefs.getBoolean(doneKey(walletId, network), false)

    fun markDone(walletId: String, network: String) {
        prefs.edit().putBoolean(doneKey(walletId, network), true).apply()
    }

    fun clearDone(walletId: String, network: String) {
        prefs.edit().remove(doneKey(walletId, network)).apply()
    }

    /** The CUSTOM start the banner's Scan chose, or null. */
    fun planned(walletId: String, network: String): Long? =
        prefs.getLong(plannedKey(walletId, network), -1L).takeIf { it >= 0L }

    fun recordPlanned(walletId: String, network: String, start: Long) {
        prefs.edit().putLong(plannedKey(walletId, network), start).apply()
    }

    private fun doneKey(walletId: String, network: String) = "done_${network}_$walletId"
    private fun plannedKey(walletId: String, network: String) = "planned_${network}_$walletId"

    companion object {
        const val PREFS = "upgrade_rescan_1871"
    }
}

/**
 * Part A: decides whether Home shows the "older transactions are not shown"
 * banner for a wallet, and records what the user did about it.
 *
 * A wallet is affected when all of these hold:
 *  - no done flag for this wallet and network, and not dismissed this launch;
 *  - its saved progress is within [SYNCED_TOLERANCE_BLOCKS] of the tip, so
 *    the registered range has been fully scanned;
 *  - it still has non-local UNVERIFIED transactions (the 1.8.7 reconcile left
 *    every cached row UNVERIFIED; the scan re-confirms the ones it reaches);
 *  - one of them lies below the wallet's current start ([leftoverBelowStart]).
 *    A start that already covered the history (full history from 0, a custom
 *    start below the rows) gets no banner, even with stale rows left over.
 * Fresh installs have no UNVERIFIED rows; part B marks every wallet it seeds
 * from clean (pre-1.8.7) data as done.
 *
 * Scan ([planScan]) looks up the cached transactions by hash (the hashes
 * survived 1.8.7, the block numbers and timestamps did not), proves the cache
 * complete from their bodies ([planUpgradeScan]) and starts below the oldest.
 * The light client proves each answer (the transaction against its block's
 * transactions root, the header by PoW and the MMR proof). Nothing else on
 * the device bounds how old an imported or restored seed's funds are, so
 * when any row cannot be proven in time, or the 1.8.6 cache may have been
 * capped, the scan falls back to full history. Never a guessed start.
 */
@Singleton
class UpgradeRescanAdvisor @Inject constructor(
    @ApplicationContext context: Context,
    private val database: AppDatabase,
    private val syncPreferences: SyncPreferences,
    private val lightClient: LightClientApi,
    private val json: Json,
) {
    private val flags = UpgradeRescanFlags(context)
    private val dismissed = mutableSetOf<Pair<String, String>>()

    // Test seams: the light-client calls block, so production runs them on IO.
    internal var lookupContext: CoroutineContext = Dispatchers.IO
    internal var lookupBudgetMs: Long = UPGRADE_LOOKUP_BUDGET_MS
    internal var lookupPollMs: Long = UPGRADE_LOOKUP_POLL_MS

    /** True when Home should offer the full-history scan for this wallet. */
    suspend fun shouldOffer(walletId: String, network: NetworkType, tipNumber: Long, tipTimestampMs: Long): Boolean {
        if (walletId.isEmpty() || tipNumber <= 0L) return false
        val net = network.name
        if (flags.isDone(walletId, net) || synchronized(dismissed) { (walletId to net) in dismissed }) return false
        val mode = syncPreferences.getSyncMode(network, walletId)
        if (mode == SyncMode.FULL_HISTORY) return false
        val customHeight = syncPreferences.getCustomBlockHeight(network, walletId)
        val progress = database.syncProgressDao().get(walletId, net) ?: return false
        if (progress.localSavedBlockNumber < tipNumber - SYNCED_TOLERANCE_BLOCKS) return false

        val latestTimes = mutableListOf<Long>()
        val hints = mutableListOf<Long>()
        var unverified = 0
        database.openHelper.readableDatabase.query(
            "SELECT timestamp, blockNumber, cachedAt FROM transactions " +
                "WHERE walletId = ? AND network = ? AND status = 'UNVERIFIED' AND isLocal = 0",
            arrayOf<Any?>(walletId, net),
        ).use { c ->
            while (c.moveToNext()) {
                unverified++
                parseBlock(c.getString(1))?.let(hints::add)
                listOfNotNull(c.getLong(0).takeIf { it > 0L }, c.getLong(2).takeIf { it > 0L })
                    .minOrNull()?.let(latestTimes::add)
            }
        }
        if (unverified == 0) return false
        return leftoverBelowStart(mode, customHeight, latestTimes, hints, tipNumber, tipTimestampMs)
    }

    /** "Not now": hidden until the next launch. */
    fun dismissForLaunch(walletId: String, network: NetworkType) {
        synchronized(dismissed) { dismissed += walletId to network.name }
    }

    /**
     * The banner's Scan: look up every leftover row's block and plan the
     * resync. Records a CUSTOM start so [recordResync] can tell whether a
     * landed resync covers it.
     */
    suspend fun planScan(walletId: String, network: NetworkType): UpgradeScanPlan {
        if (walletId.isEmpty()) return UpgradeScanPlan.FullHistory
        val net = network.name
        val wallet = database.walletDao().getById(walletId) ?: return UpgradeScanPlan.FullHistory
        val lock = runCatching {
            WalletDerivation.lockScriptFromAddress(wallet.testnetAddress.ifBlank { wallet.mainnetAddress })
        }.getOrNull() ?: return UpgradeScanPlan.FullHistory
        val db = database.openHelper.readableDatabase
        // Every cached transaction on the network, whichever wallet owns the
        // row: the row key is the hash alone, so a transfer between two of
        // the user's wallets is cached under whichever walked it last. All of
        // them count toward the bound and the oldest block.
        val hashes = mutableListOf<String>()
        db.query(
            "SELECT txHash FROM transactions WHERE network = ? AND isLocal = 0",
            arrayOf<Any?>(net),
        ).use { c -> while (c.moveToNext()) hashes += c.getString(0) }
        // The last time the pre-1.8.7 app walked this wallet's history: the
        // walk rewrites every row it sees, and 1.8.7 left the quarantined
        // rows' cachedAt alone.
        var ownLeftovers = 0
        var lastWalk = 0L
        db.query(
            "SELECT cachedAt FROM transactions WHERE walletId = ? AND network = ? AND isLocal = 0 AND status = 'UNVERIFIED'",
            arrayOf<Any?>(walletId, net),
        ).use { c ->
            while (c.moveToNext()) {
                ownLeftovers++
                lastWalk = maxOf(lastWalk, c.getLong(0))
            }
        }
        // No leftovers, or rows last written before the full walk existed
        // (1.7.8): the cache cannot bound the old scan.
        if (ownLeftovers == 0 || lastWalk < UPGRADE_FULL_WALK_SINCE_MS) return UpgradeScanPlan.FullHistory
        val daoHints = mutableListOf<Long>()
        db.query(
            "SELECT depositBlockNumber FROM dao_cells WHERE network = ? AND depositBlockNumber > 0",
            arrayOf<Any?>(net),
        ).use { c -> while (c.moveToNext()) daoHints += c.getLong(0) }

        val resolved = withTimeoutOrNull(lookupBudgetMs) {
            withContext(lookupContext) { resolveTxBlocks(hashes, lightClient, json, lookupPollMs) }
        }
        val plan = planUpgradeScan(resolved, lock, daoHints)
        if (plan is UpgradeScanPlan.FromBlock) flags.recordPlanned(walletId, net, plan.start)
        return plan
    }

    /**
     * Called after a resync landed. Full history, or a CUSTOM start at or
     * below the start [planScan] chose, covers the hidden rows and sets the
     * done flag. Any other landed setting clears it, so a later start above
     * hidden rows brings the banner back once its scan completes.
     */
    fun recordResync(walletId: String, network: NetworkType, syncMode: SyncMode, customHeight: Long?) {
        if (walletId.isEmpty()) return
        val net = network.name
        val planned = flags.planned(walletId, net)
        val covers = syncMode == SyncMode.FULL_HISTORY ||
            (syncMode == SyncMode.CUSTOM && customHeight != null && planned != null && customHeight <= planned)
        if (covers) flags.markDone(walletId, net) else flags.clearDone(walletId, net)
    }

    fun isDone(walletId: String, network: NetworkType): Boolean = flags.isDone(walletId, network.name)

    private fun parseBlock(hex: String?): Long? =
        hex?.removePrefix("0x")?.toLongOrNull(16)?.takeIf { it > 0L }
}
