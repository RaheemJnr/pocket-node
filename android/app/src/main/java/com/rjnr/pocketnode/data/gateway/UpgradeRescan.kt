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
import com.rjnr.pocketnode.data.sync.state.SyncPositions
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

/** How long "Not now" on the upgrade-scan banner hides it before it is offered again. */
internal const val UPGRADE_SNOOZE_MS = 7L * 24 * 60 * 60 * 1000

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
internal fun interactionUpperBound(tx: JniTransactionView, lock: Script): Int =
    tx.outputs.count { walkMatches(it.lock, lock) } + tx.inputs.size

/**
 * Whether the 1.8.6 history walk of [lock] would see a cell locked by
 * [cellLock]: the light client's `get_transactions` searches by prefix (same
 * code hash and hash type, args starting with the wallet's args).
 */
internal fun walkMatches(cellLock: Script, lock: Script): Boolean =
    cellLock.codeHash.equals(lock.codeHash, ignoreCase = true) &&
        cellLock.hashType == lock.hashType &&
        cellLock.args.lowercase().startsWith(lock.args.lowercase())

/** Attempts at the part B proof before the full-history banner is offered. */
internal const val UPGRADE_PROOF_MAX_ATTEMPTS = 3

/** The null out point a cellbase input spends. */
private const val NULL_TX_HASH = "0x0000000000000000000000000000000000000000000000000000000000000000"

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
    val fetched = fetchTxBodies(hashes, lightClient, json, pollMs) ?: return null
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

/**
 * `fetch_transaction` for every hash, polled while peers are asked. Each
 * value is (block hash, body). Null as soon as any hash is not found, not
 * committed, has no body or answers malformed.
 */
internal suspend fun fetchTxBodies(
    hashes: Collection<String>,
    lightClient: LightClientApi,
    json: Json,
    pollMs: Long = UPGRADE_LOOKUP_POLL_MS,
): Map<String, Pair<String, JniTransactionView>>? {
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
    return fetched
}

/** Per wallet + network persistence for the 1.8.7.1 upgrade scan. */
class UpgradeRescanFlags(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isDone(walletId: String, network: String): Boolean = prefs.getBoolean(doneKey(walletId, network), false)

    fun markDone(walletId: String, network: String) {
        // commit(), not apply(): the handoff writes this before it records the
        // generation, and a crash in between must not lose it (review L4).
        prefs.edit().putBoolean(doneKey(walletId, network), true).commit()
    }

    /**
     * A real verification handoff (a new generation) replaces the chain data
     * every earlier decision was made against: forget them all for this
     * wallet and network, so the handoff's own flags decide (review H1). The
     * same-generation upgrade never calls this, so its done flags still win.
     */
    fun resetForHandoff(walletId: String, network: String) {
        prefs.edit()
            .remove(doneKey(walletId, network))
            .remove(plannedKey(walletId, network))
            .remove(proofKey(walletId, network))
            .remove(attemptsKey(walletId, network))
            .remove(fullKey(walletId, network))
            .remove(sharedKey(walletId, network))
            .remove(snoozeKey(walletId, network))
            .commit()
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

    /**
     * Part B: the start the handoff seeded, while the background proof that
     * the old cache was complete is still owed; null once it has run.
     */
    fun proofSeed(walletId: String, network: String): Long? =
        prefs.getLong(proofKey(walletId, network), -1L).takeIf { it >= 0L }

    fun setProofPending(walletId: String, network: String, seed: Long) {
        prefs.edit().putLong(proofKey(walletId, network), seed).remove(attemptsKey(walletId, network)).commit()
    }

    fun clearProofPending(walletId: String, network: String) {
        prefs.edit().remove(proofKey(walletId, network)).remove(attemptsKey(walletId, network)).apply()
    }

    fun proofAttempts(walletId: String, network: String): Int = prefs.getInt(attemptsKey(walletId, network), 0)

    fun recordProofAttempt(walletId: String, network: String): Int {
        val attempts = proofAttempts(walletId, network) + 1
        prefs.edit().putInt(attemptsKey(walletId, network), attempts).apply()
        return attempts
    }

    /** The proof failed: offer the banner, and its Scan is full history only. */
    fun needsFullHistory(walletId: String, network: String): Boolean = prefs.getBoolean(fullKey(walletId, network), false)

    fun requireFullHistory(walletId: String, network: String) {
        prefs.edit().putBoolean(fullKey(walletId, network), true).commit()
    }

    /** Part A: whether another wallet's leftover rows involve this wallet; null while unknown. */
    fun sharedInvolvement(walletId: String, network: String): Boolean? =
        if (prefs.contains(sharedKey(walletId, network))) prefs.getBoolean(sharedKey(walletId, network), false) else null

    fun recordSharedInvolvement(walletId: String, network: String, involved: Boolean) {
        prefs.edit().putBoolean(sharedKey(walletId, network), involved).apply()
    }

    /** "Not now": the wall-clock time the offer stays hidden until; 0 when it was never put off. */
    fun snoozedUntil(walletId: String, network: String): Long = prefs.getLong(snoozeKey(walletId, network), 0L)

    fun snoozeUntil(walletId: String, network: String, untilMs: Long) {
        prefs.edit().putLong(snoozeKey(walletId, network), untilMs).apply()
    }

    fun clearSnooze(walletId: String, network: String) {
        prefs.edit().remove(snoozeKey(walletId, network)).apply()
    }

    private fun doneKey(walletId: String, network: String) = "done_${network}_$walletId"
    private fun plannedKey(walletId: String, network: String) = "planned_${network}_$walletId"
    private fun proofKey(walletId: String, network: String) = "proof_seed_${network}_$walletId"
    private fun attemptsKey(walletId: String, network: String) = "proof_attempts_${network}_$walletId"
    private fun fullKey(walletId: String, network: String) = "full_only_${network}_$walletId"
    private fun sharedKey(walletId: String, network: String) = "shared_${network}_$walletId"
    private fun snoozeKey(walletId: String, network: String) = "snoozed_until_${network}_$walletId"

    companion object {
        const val PREFS = "upgrade_rescan_1871"
    }
}

/**
 * Part A: decides whether Home shows the "older transactions are not shown"
 * banner for a wallet, and records what the user did about it.
 *
 * A wallet is affected when all of these hold:
 *  - no done flag for this wallet and network, and "Not now" was not tapped in
 *    the last [UPGRADE_SNOOZE_MS];
 *  - its saved progress is within [SYNCED_TOLERANCE_BLOCKS] of the tip, so
 *    the registered range has been fully scanned;
 *  - it still has non-local UNVERIFIED transactions (the 1.8.7 reconcile left
 *    every cached row UNVERIFIED; the scan re-confirms the ones it reaches);
 *  - one of them lies below the wallet's current start ([leftoverBelowStart]).
 *    A start that already covered the history (full history from 0, a custom
 *    start below the rows) gets no banner, even with stale rows left over.
 * Rows are keyed by hash, so a transfer between two of the user's wallets may
 * be cached under the other wallet: when this wallet has no leftover rows of
 * its own, [runBackgroundChecks] fetches the network's leftover bodies once
 * and records whether any input or output is this wallet's.
 *
 * Part B wallets (seeded on the 1.8.6 -> 1.8.7.1 handoff) are not done at
 * once: [runBackgroundChecks] proves, once synced, that the old cache was
 * complete (the same interaction bound as [planUpgradeScan]) and that no
 * transaction paying this wallet sits below the seed. Proven: done, no
 * banner. Not proven (over the cap, an older payment, or still unreadable
 * after [UPGRADE_PROOF_MAX_ATTEMPTS] launches): the banner, full history only.
 * Fresh installs have nothing to seed and are done at the handoff.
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
    // The one resume rule (record, cursor, legacy saved point), read fresh:
    // a cached record can be higher than the truth after a reorg lowering or
    // a rescan the user asked for.
    private val syncPositions: SyncPositions,
) {
    private val flags = UpgradeRescanFlags(context)
    private val snoozeLock = Any()
    // Background checks already run this launch, per wallet and network.
    private val checkedThisLaunch = mutableSetOf<Pair<String, String>>()

    // Test seams: the light-client calls block, so production runs them on IO.
    internal var lookupContext: CoroutineContext = Dispatchers.IO
    internal var lookupBudgetMs: Long = UPGRADE_LOOKUP_BUDGET_MS
    internal var lookupPollMs: Long = UPGRADE_LOOKUP_POLL_MS
    internal var nowMs: () -> Long = { System.currentTimeMillis() }

    /** True when Home should offer the full-history scan for this wallet. */
    suspend fun shouldOffer(walletId: String, network: NetworkType, tipNumber: Long, tipTimestampMs: Long): Boolean {
        if (walletId.isEmpty() || tipNumber <= 0L) return false
        val net = network.name
        if (flags.isDone(walletId, net) || isSnoozed(walletId, net)) return false
        // Part B: the proof is still owed; it decides.
        if (flags.proofSeed(walletId, net) != null) return false
        val mode = syncPreferences.getSyncMode(network, walletId)
        if (mode == SyncMode.FULL_HISTORY) return false
        if (flags.needsFullHistory(walletId, net)) return true
        val customHeight = syncPreferences.getCustomBlockHeight(network, walletId)
        if (!isSyncedNearTip(walletId, network, tipNumber)) return false

        var leftovers = leftoverRows(walletId, net)
        if (leftovers.isEmpty()) {
            // Only rows cached under another wallet: count them once the
            // background check has shown this wallet is in them.
            if (flags.sharedInvolvement(walletId, net) != true) return false
            leftovers = leftoverRows(null, net)
            if (leftovers.isEmpty()) return false
        }
        return leftoverBelowStart(
            mode, customHeight, leftovers.mapNotNull { it.latestTimeMs }, leftovers.mapNotNull { it.block },
            tipNumber, tipTimestampMs,
        )
    }

    private class LeftoverRow(val hash: String, val block: Long?, val latestTimeMs: Long?)

    /** Non-local UNVERIFIED rows of [walletId], or of every wallet when null. */
    private fun leftoverRows(walletId: String?, net: String): List<LeftoverRow> {
        val rows = mutableListOf<LeftoverRow>()
        val (where, args) = if (walletId != null) {
            "walletId = ? AND network = ?" to arrayOf<Any?>(walletId, net)
        } else {
            "network = ?" to arrayOf<Any?>(net)
        }
        database.openHelper.readableDatabase.query(
            "SELECT txHash, timestamp, blockNumber, cachedAt FROM transactions " +
                "WHERE $where AND status = 'UNVERIFIED' AND isLocal = 0",
            args,
        ).use { c ->
            while (c.moveToNext()) {
                rows += LeftoverRow(
                    hash = c.getString(0),
                    block = parseBlock(c.getString(2)),
                    latestTimeMs = listOfNotNull(c.getLong(1).takeIf { it > 0L }, c.getLong(3).takeIf { it > 0L }).minOrNull(),
                )
            }
        }
        return rows
    }

    /**
     * True when the wallet's scan is within [SYNCED_TOLERANCE_BLOCKS] of the
     * tip, by the resume rule's sync position ([SyncPositions.syncPosition]):
     * the proven record (the lower of synced_to and the cursor), else the
     * cursor, else the legacy saved block. None of them known (or no
     * decodable lock): not synced.
     */
    private suspend fun isSyncedNearTip(walletId: String, network: NetworkType, tipNumber: Long): Boolean {
        val lock = walletLock(walletId) ?: return false
        val scannedTo = syncPositions.syncPosition(walletId, network, lock)?.block ?: return false
        return scannedTo >= tipNumber - SYNCED_TOLERANCE_BLOCKS
    }

    private suspend fun walletLock(walletId: String): Script? {
        val wallet = database.walletDao().getById(walletId) ?: return null
        return runCatching {
            WalletDerivation.lockScriptFromAddress(wallet.testnetAddress.ifBlank { wallet.mainnetAddress })
        }.getOrNull()
    }

    /**
     * The checks that need the network, run once per wallet and network per
     * launch, in the background, once the wallet is synced near the tip:
     *  - part B's proof, if the handoff left it owed;
     *  - otherwise, if the wallet has no leftover rows of its own but the
     *    network has some, whether those rows involve it.
     * Never scans and never deletes; it only records what the banner shows.
     */
    suspend fun runBackgroundChecks(walletId: String, network: NetworkType, tipNumber: Long) {
        if (walletId.isEmpty() || tipNumber <= 0L) return
        val net = network.name
        if (flags.isDone(walletId, net)) return
        if (!isSyncedNearTip(walletId, network, tipNumber)) return
        val seed = flags.proofSeed(walletId, net)
        val sharedOwed = seed == null && !flags.needsFullHistory(walletId, net) &&
            flags.sharedInvolvement(walletId, net) == null &&
            leftoverRows(walletId, net).isEmpty() && leftoverRows(null, net).isNotEmpty()
        if (seed == null && !sharedOwed) return
        if (!synchronized(checkedThisLaunch) { checkedThisLaunch.add(walletId to net) }) return
        val lock = walletLock(walletId) ?: return
        if (seed != null) proveSeed(walletId, net, lock, seed) else checkSharedInvolvement(walletId, net, lock)
    }

    private suspend fun proveSeed(walletId: String, net: String, lock: Script, seed: Long) {
        val hashes = mutableListOf<String>()
        database.openHelper.readableDatabase.query(
            "SELECT txHash FROM transactions WHERE network = ? AND isLocal = 0",
            arrayOf<Any?>(net),
        ).use { c -> while (c.moveToNext()) hashes += c.getString(0) }
        val resolved = if (hashes.isEmpty()) emptyList() else withTimeoutOrNull(lookupBudgetMs) {
            withContext(lookupContext) { resolveTxBlocks(hashes, lightClient, json, lookupPollMs) }
        }
        if (resolved == null) {
            // Unreadable or timed out: try again on a later launch, then give up to full history.
            if (flags.recordProofAttempt(walletId, net) >= UPGRADE_PROOF_MAX_ATTEMPTS) {
                flags.requireFullHistory(walletId, net)
                flags.clearProofPending(walletId, net)
            }
            return
        }
        val bound = resolved.sumOf { interactionUpperBound(it.transaction, lock).toLong() }
        // A payment to this wallet below the seed: a row cached under another
        // wallet that the seed (from this wallet's own rows) did not see.
        val olderPayment = resolved.any { tx -> tx.block < seed && tx.transaction.outputs.any { walkMatches(it.lock, lock) } }
        if (bound >= UPGRADE_WALK_CAP_INTERACTIONS || olderPayment) {
            flags.requireFullHistory(walletId, net)
        } else {
            flags.markDone(walletId, net)
        }
        flags.clearProofPending(walletId, net)
    }

    private suspend fun checkSharedInvolvement(walletId: String, net: String, lock: Script) {
        val involved = withTimeoutOrNull(lookupBudgetMs) {
            withContext(lookupContext) {
                val bodies = fetchTxBodies(leftoverRows(null, net).map { it.hash }, lightClient, json, lookupPollMs)
                    ?: return@withContext null
                val txs = bodies.values.map { it.second }
                if (txs.any { tx -> tx.outputs.any { walkMatches(it.lock, lock) } }) return@withContext true
                // Inputs: the cells they spend, read from the transactions that created them.
                val spent = txs.flatMap { it.inputs }.map { it.previousOutput }
                    .filter { !it.txHash.equals(NULL_TX_HASH, ignoreCase = true) }
                val creators = fetchTxBodies(spent.map { it.txHash }.toSet(), lightClient, json, lookupPollMs)
                    ?: return@withContext null
                spent.any { outPoint ->
                    val index = outPoint.index.removePrefix("0x").toIntOrNull(16) ?: return@any false
                    creators[outPoint.txHash]?.second?.outputs?.getOrNull(index)?.let { walkMatches(it.lock, lock) } == true
                }
            }
        }
        // Unknown (unreadable or timed out): leave it for a later launch.
        if (involved != null) flags.recordSharedInvolvement(walletId, net, involved)
    }

    /**
     * "Not now": hidden for [UPGRADE_SNOOZE_MS], across launches, then offered again. Never for
     * good: the offer is how a user learns that older transactions are not shown. Wall-clock
     * time, so it holds across launches and reboots.
     */
    fun snooze(walletId: String, network: NetworkType) = synchronized(snoozeLock) {
        flags.snoozeUntil(walletId, network.name, nowMs() + UPGRADE_SNOOZE_MS)
    }

    /**
     * Inside the window "Not now" opened. A saved end further away than one whole window means
     * the clock was set back since: the pause is over. So from any reading of the clock the offer
     * stays hidden for at most [UPGRADE_SNOOZE_MS] more; a smaller set-back only delays its return
     * by that much. A pause that is over is removed, so a later clock change cannot bring it back
     * without a new tap. The lock keeps that removal from taking a "Not now" tapped meanwhile.
     */
    private fun isSnoozed(walletId: String, net: String): Boolean = synchronized(snoozeLock) {
        val until = flags.snoozedUntil(walletId, net)
        if (until == 0L) return false
        val now = nowMs()
        if (now < until && until - now <= UPGRADE_SNOOZE_MS) return true
        flags.clearSnooze(walletId, net)
        false
    }

    /**
     * The banner's Scan: look up every leftover row's block and plan the
     * resync. Records a CUSTOM start so [recordResync] can tell whether a
     * landed resync covers it.
     */
    suspend fun planScan(walletId: String, network: NetworkType): UpgradeScanPlan {
        if (walletId.isEmpty()) return UpgradeScanPlan.FullHistory
        val net = network.name
        // Part B's proof failed: the rows sit above the seeded start, so a
        // lookup of them cannot bound what is missing.
        if (flags.needsFullHistory(walletId, net)) return UpgradeScanPlan.FullHistory
        val lock = walletLock(walletId) ?: return UpgradeScanPlan.FullHistory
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
