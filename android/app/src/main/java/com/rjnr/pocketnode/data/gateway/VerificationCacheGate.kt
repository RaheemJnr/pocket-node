package com.rjnr.pocketnode.data.gateway

import android.content.Context
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.rjnr.pocketnode.core.prefs.SyncPreferences
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.storage.VerificationEpoch
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Process-local gate: persisted caches cannot be displayed before the native handshake. */
@Singleton
class VerificationCacheGate @Inject constructor(
    @ApplicationContext context: Context,
    private val database: AppDatabase,
    private val recoveryLifetime: DaoRecoveryLifetime,
    // 1.8.7.1: the wallet's sync mode decides its own start on a handoff.
    // Required (no default), like the lifetime: a manual construction must
    // pass the real preferences.
    private val syncPreferences: SyncPreferences,
) : ChainCacheGate {
    private val upgradeFlags = UpgradeRescanFlags(context)
    private val applied = context.getSharedPreferences("verified_chain_cache", Context.MODE_PRIVATE)
    internal var writeGeneration: suspend (String, String) -> Boolean = { network, generation ->
        applied.edit().putString(network, generation).commit()
    }
    private val _readyNetworks = MutableStateFlow<Set<String>>(emptySet())
    val readyNetworks: StateFlow<Set<String>> = _readyNetworks
    override fun isReady(network: String): Boolean = network in _readyNetworks.value

    private var revision = 0L
    private var lifecycle = 0L
    private var generations = emptyMap<String, String>()

    @Synchronized override fun lifecycleRevision(): Long = lifecycle
    @Synchronized fun generation(network: String): String? = generations[network]
    // Lock order is gate state, then Room transaction. Never acquire state from
    // inside an existing Room transaction. Native/read work holds neither lock.
    private val state = Mutex()
    private val reconciliation = Mutex()
    // SharedPreferences can publish a value in memory even when commit fails.
    // Only a checked successful write clears that network/generation's debt.
    private val dirtyGenerations = mutableSetOf<Pair<String, String>>()

    @Synchronized
    override fun currentRevision(): Long = revision

    suspend fun close() = state.withLock {
        recoveryLifetime.invalidate()
        synchronized(this) {
            revision += 1
            lifecycle += 1
            generations = emptyMap()
            _readyNetworks.value = emptySet()
            revision
        }
    }

    @Synchronized
    override fun requireReadyRevision(network: String): Long {
        check(isReady(network)) { "Chain cache verification is not ready" }
        return revision
    }

    @Synchronized
    override fun requireCurrent(network: String, ticket: Long) {
        check(revision == ticket && isReady(network)) { "Chain cache verification changed" }
    }

    /** Apply a read/stage operation only while its authorization is current.
     * close() cannot pass this boundary until SQL commits or rolls back. */
    override suspend fun commitIfCurrent(network: String, ticket: Long, mutations: suspend () -> Unit) = state.withLock {
        currentCoroutineContext().ensureActive()
        requireCurrent(network, ticket)
        database.withTransaction { mutations() }
    }

    /** SQL commits first. Staged refresh tickets become stale before state is unlocked. */
    suspend fun commitRecoveryIfCurrent(network: String, ticket: Long, mutations: suspend () -> Unit): Long = state.withLock {
        currentCoroutineContext().ensureActive()
        requireCurrent(network, ticket)
        // A committed Room transaction must publish its fence even if cancellation
        // races the dispatcher return. This section contains SQL only, no native IO.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            database.withTransaction { mutations() }
            synchronized(this@VerificationCacheGate) { revision += 1; revision }
        }
    }

    /**
     * The native store's verification generation against what this app last
     * applied. Two different situations:
     *
     * - The same generation, with only the recovery epoch row missing: the
     *   first launch after the database upgrade over a 1.8.7 or 1.8.7.1
     *   store. Nothing is wiped and nothing is rescanned; the epoch is
     *   recorded. 1.8.7.1's upgrade-scan flags are untouched, so its banner
     *   (for rows the 1.8.6 -> 1.8.7 wipe hid) and its done flags still apply.
     * - A new generation (a 1.8.6 store whose evidence the light client wiped,
     *   or a store it set aside): cached chain claims go (headers; sync
     *   positions are lowered), the saved balance stays as a last known figure, history is
     *   quarantined, and each wallet keeps its POSITION. This is the 1.8.7.1
     *   part B handoff ([ownStarts], [upgradeOwnStart]): progress is lowered
     *   to the wallet's own start, and a seeded wallet owes the background
     *   proof. Never from the tip and never from genesis unless Full history.
     */
    suspend fun reconcile(client: LightClientApi, network: NetworkType) {
        try {
            reconcileLocked(client, network)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // #638: a failed handshake (the epoch cannot be read, the handoff
            // transaction fails, or a network-switch rollback fails) leaves the
            // gate closed. Whatever saved balance is on screen was kept across
            // a handshake that never completed: drop it and keep it dropped.
            recoveryLifetime.cacheReset(network.name)
            throw e
        }
    }

    private suspend fun reconcileLocked(client: LightClientApi, network: NetworkType) = reconciliation.withLock {
        val ticket = close()
        val generation = VerificationEpoch.requireGeneration(client.callRpc("get_verification_epoch"))
        val identity = network.name to generation
        val handoff = identity in dirtyGenerations || applied.getString(network.name, null) != generation
        val epochMissing = database.historyRecovery().generation(network.name) != generation
        if (!handoff && epochMissing) {
            state.withLock {
                check(ticket == currentRevision()) { "Verification superseded by a network change" }
                database.historyRecovery().recordEpoch(network.name, generation)
            }
        }
        if (handoff) {
            state.withLock {
                check(ticket == currentRevision()) { "Verification superseded by a network change" }
                val seeded = database.withTransaction {
                    val recovery = database.historyRecovery()
                    // #627: keep the history that is about to be quarantined
                    // as display-only hints (read-only, never evidence).
                    recovery.captureArchive(network.name)
                    val db = database.openHelper.writableDatabase
                    db.execSQL("INSERT OR REPLACE INTO dao_history_archive SELECT c.walletId, c.network, c.txHash, c.`index`, c.depositBlockNumber, COALESCE(c.withdrawBlockNumber, a.withdrawBlockHint), c.capacity, c.status FROM dao_cells c LEFT JOIN dao_history_archive a ON a.walletId = c.walletId AND a.network = c.network AND a.txHash = c.txHash AND a.outputIndex = c.`index` WHERE c.network = ?", arrayOf(network.name))
                    // 1.8.7.1: read each wallet's own start BEFORE the rows
                    // below lose their block numbers. 1.8.7 dropped
                    // sync_progress here, so registration restarted from the
                    // mode start (the tip for NEW_WALLET) and older funds never
                    // came back. The native cells are still gone (that is the
                    // trust boundary); only the position to rescan from is kept.
                    val seeds = ownStarts(db, network)
                    // balance_cache is deliberately not here: a saved balance is a
                    // display-only last known figure, never evidence, and a new
                    // generation does not make it less "last known". It stays
                    // until a live read replaces it.
                    db.execSQL("DELETE FROM header_cache WHERE network = ?", arrayOf(network.name))
                    // Sync diet step 4 (K3): each wallet's row is lowered to its
                    // own start, never deleted or raised. The start choice
                    // (SyncStartStore's column) and the legacy saved point both
                    // keep the lower of their value and the seed, so a retried
                    // handoff is a no-op. Every wallet with a row has a seed
                    // (its row is evidence); one without a row gets it here.
                    val now = System.currentTimeMillis()
                    for (seed in seeds) {
                        val block = seed.savedBlock ?: continue
                        db.execSQL(
                            "UPDATE sync_progress SET lightStartBlockNumber = MIN(lightStartBlockNumber, ?), localSavedBlockNumber = MIN(localSavedBlockNumber, ?), updatedAt = ? WHERE walletId = ? AND network = ?",
                            arrayOf<Any?>(block, block, now, seed.walletId, network.name),
                        )
                        db.execSQL(
                            "INSERT OR IGNORE INTO sync_progress (walletId, network, lightStartBlockNumber, localSavedBlockNumber, updatedAt) VALUES (?, ?, ?, ?, ?)",
                            arrayOf<Any?>(seed.walletId, network.name, block, block, now),
                        )
                    }
                    // #627: an EMPTY verdict came from evidence being re-verified,
                    // so it goes back to discovery (rescanned from its own
                    // historical start, candidateScanStart) with the coverage it
                    // relied on cleared. Only EMPTY: candidates have no network
                    // column, so this runs for whichever network hands off, and a
                    // FOUND sent back to PENDING could be judged EMPTY on the other
                    // network and lose its restore prompt. Re-checking an EMPTY can
                    // only bring a prompt back, never hide one.
                    db.execSQL("UPDATE sub_account_candidates SET state = 'PENDING', registeredFromBlock = 0 WHERE state = 'EMPTY'")
                    // Pending DAO broadcasts are separate durable tables and survive.
                    // A pending deposit cell is locally created; retain it for reconciliation.
                    db.execSQL("DELETE FROM dao_cells WHERE network = ? AND NOT (status = 'DEPOSITING' AND (txHash IN (SELECT txHash FROM transactions WHERE isLocal = 1 AND network = dao_cells.network) OR txHash IN (SELECT txHash FROM pending_broadcasts WHERE network = dao_cells.network)))", arrayOf(network.name))
                    db.execSQL(
                        "UPDATE transactions SET status = 'UNVERIFIED', confirmations = 0, " +
                            "blockNumber = '0x0', blockHash = '', blockTimestampHex = NULL, " +
                            "balanceChange = '0', fee = '', fee_shannons = NULL " +
                            "WHERE network = ? AND NOT (isLocal = 1 AND status IN ('PENDING', 'FAILED'))",
                        arrayOf(network.name),
                    )
                    recovery.recordEpoch(network.name, generation)
                    seeds
                }
                // No cacheReset here: the saved balance stays on screen, marked
                // as updating by close() above (an ordinary invalidation), until
                // a live read replaces it. Only a failed handshake clears it.
                // Clean (never quarantined) history: nothing to seed means
                // nothing to recover (a fresh install). A seed above genesis
                // owes the background proof that the old cache was complete
                // (UpgradeRescanAdvisor.runBackgroundChecks); until then no
                // banner, and the proof decides. A cache last written before
                // the full walk (1.7.8) cannot be proven complete: the banner,
                // full history only. Decided here, while the rows still carry
                // the old app's cachedAt; the seeded rescan rewrites them.
                // A new generation replaces the chain data any earlier done,
                // planned, proof or shared decision was made against: clear
                // them first, so a wallet already done before (a 1.8.7.1 or
                // fresh-install wallet whose store was later set aside) gets
                // its proof or banner again (review H1). The flags are written
                // with commit() before the generation is recorded below.
                // Round 9 (N3): the epoch row is committed in the handoff transaction. If
                // it is already here, this is the retry of a handoff that crashed before
                // writeGeneration: the first pass's flags (the proof seed) stand, and
                // this pass sees its own quarantined rows as unclean, so a reset would
                // only erase them.
                if (epochMissing) for (seed in seeded) upgradeFlags.resetForHandoff(seed.walletId, network.name)
                for (seed in seeded) {
                    if (!seed.clean) continue
                    val block = seed.savedBlock
                    when {
                        block == null || block <= 1L -> upgradeFlags.markDone(seed.walletId, network.name)
                        !seed.fullWalk -> upgradeFlags.requireFullHistory(seed.walletId, network.name)
                        else -> upgradeFlags.setProofPending(seed.walletId, network.name, block)
                    }
                }
            }
            // A crash or failed durable marker leaves cleanup retryable even if
            // SharedPreferences already exposed the generation in its memory map.
            dirtyGenerations.add(identity)
            check(writeGeneration(network.name, generation)) { "Cannot record verification epoch" }
            dirtyGenerations.remove(identity)
        }
        state.withLock {
            synchronized(this) {
                check(ticket == revision) { "Verification superseded by a network change" }
                generations = mapOf(network.name to generation)
                _readyNetworks.value = setOf(network.name)
            }
        }
    }

    /**
     * [fullWalk]: the wallet's cache on this network was last written by a
     * full history walk (1.7.8 or later), or holds no rows at all; see
     * UPGRADE_FULL_WALK_SINCE_MS.
     */
    private class OwnStartSeed(val walletId: String, val savedBlock: Long?, val clean: Boolean, val fullWalk: Boolean)

    /** Part B of the 1.8.7.1 hotfix; see [upgradeOwnStart]. Runs inside the handoff transaction. */
    private fun ownStarts(db: SupportSQLiteDatabase, network: NetworkType): List<OwnStartSeed> {
        val net = network.name
        val previous = mutableMapOf<String, Long>()
        db.query("SELECT walletId, lightStartBlockNumber, localSavedBlockNumber FROM sync_progress WHERE network = ?", arrayOf<Any?>(net)).use { c ->
            // A saved point of 0 means "unknown" (a resync zeroes it and, since
            // K3, nothing raises it again): it never pulls the start down.
            while (c.moveToNext()) {
                val start = c.getLong(1)
                val saved = c.getLong(2)
                previous[c.getString(0)] = (if (saved == 0L) start else minOf(start, saved)).coerceAtLeast(0L)
            }
        }
        val walletIds = linkedSetOf<String>()
        db.query("SELECT walletId FROM wallets").use { c -> while (c.moveToNext()) walletIds += c.getString(0) }
        walletIds += previous.keys
        return walletIds.filter { it.isNotEmpty() }.map { walletId ->
            var earliestTx: Long? = null
            var quarantined = false
            var walkedRows = 0
            var lastWalk = 0L
            db.query("SELECT blockNumber, status, isLocal, cachedAt FROM transactions WHERE walletId = ? AND network = ?", arrayOf<Any?>(walletId, net)).use { c ->
                while (c.moveToNext()) {
                    if (c.getString(1) == "UNVERIFIED" && c.getInt(2) == 0) quarantined = true
                    if (c.getInt(2) == 0) {
                        walkedRows++
                        lastWalk = maxOf(lastWalk, c.getLong(3))
                    }
                    val block = c.getString(0)?.removePrefix("0x")?.toLongOrNull(16)?.takeIf { it > 0L } ?: continue
                    earliestTx = minOf(earliestTx ?: block, block)
                }
            }
            val earliestDao = db.query("SELECT MIN(depositBlockNumber) FROM dao_cells WHERE walletId = ? AND network = ? AND depositBlockNumber > 0", arrayOf<Any?>(walletId, net)).use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
            val mode = syncPreferences.getSyncMode(network, walletId)
            val customHeight = syncPreferences.getCustomBlockHeight(network, walletId)
            val own = upgradeOwnStart(previous[walletId], earliestTx, earliestDao, mode, customHeight)
            OwnStartSeed(
                walletId, own?.let { ownStartSavedBlock(it, mode) }, clean = !quarantined,
                fullWalk = walkedRows == 0 || lastWalk >= UPGRADE_FULL_WALK_SINCE_MS,
            )
        }
    }
}
