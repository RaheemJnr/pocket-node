package com.rjnr.pocketnode.data.gateway

import android.content.Context
import androidx.room.withTransaction
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.gateway.models.NetworkType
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
    private val syncPreferences: com.rjnr.pocketnode.core.prefs.SyncPreferences,
) {
    private val applied = context.getSharedPreferences("verified_chain_cache", Context.MODE_PRIVATE)
    internal var writeGeneration: suspend (String, String) -> Boolean = { network, generation ->
        applied.edit().putString(network, generation).commit()
    }
    private val _readyNetworks = MutableStateFlow<Set<String>>(emptySet())
    val readyNetworks: StateFlow<Set<String>> = _readyNetworks
    fun isReady(network: String): Boolean = network in _readyNetworks.value

    private var revision = 0L
    private var lifecycle = 0L
    private var generations = emptyMap<String, String>()

    @Synchronized fun lifecycleRevision(): Long = lifecycle
    @Synchronized fun generation(network: String): String? = generations[network]
    // Lock order is gate state, then Room transaction. Never acquire state from
    // inside an existing Room transaction. Native/read work holds neither lock.
    private val state = Mutex()
    private val reconciliation = Mutex()
    // SharedPreferences can publish a value in memory even when commit fails.
    // Only a checked successful write clears that network/generation's debt.
    private val dirtyGenerations = mutableSetOf<Pair<String, String>>()

    @Synchronized
    fun currentRevision(): Long = revision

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
    fun requireReadyRevision(network: String): Long {
        check(isReady(network)) { "Chain cache verification is not ready" }
        return revision
    }

    @Synchronized
    fun requireCurrent(network: String, ticket: Long) {
        check(revision == ticket && isReady(network)) { "Chain cache verification changed" }
    }

    /** Apply a read/stage operation only while its authorization is current.
     * close() cannot pass this boundary until SQL commits or rolls back. */
    suspend fun commitIfCurrent(network: String, ticket: Long, mutations: suspend () -> Unit) = state.withLock {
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
     *   first launch after the database upgrade over a 1.8.7 store. Nothing is
     *   wiped and nothing is rescanned; the epoch is recorded.
     * - A new generation (a 1.8.6 store whose evidence the light client wiped,
     *   or a store it set aside): cached chain claims go, history is
     *   quarantined, and each wallet keeps its POSITION. Its progress is
     *   rebased to its own start ([walletOwnStarts]) so it rescans from there,
     *   never from the tip and never from genesis unless Full history.
     */
    suspend fun reconcile(client: LightClientApi, network: NetworkType) = reconciliation.withLock {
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
            val tip = runCatching {
                client.getTipHeader()?.let {
                    kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
                        .decodeFromString<com.rjnr.pocketnode.data.gateway.models.JniHeaderView>(it)
                        .number.removePrefix("0x").toLongOrNull(16)
                }
            }.getOrNull()?.takeIf { it > 0 }
            state.withLock {
                check(ticket == currentRevision()) { "Verification superseded by a network change" }
                val modeStarts = database.walletDao().getAll().mapNotNull { wallet ->
                    modeStart(wallet.walletId, network, tip)?.let { wallet.walletId to it }
                }.toMap()
                database.withTransaction {
                    val recovery = database.historyRecovery()
                    recovery.captureArchive(network.name)
                    val db = database.openHelper.writableDatabase
                    db.execSQL("INSERT OR REPLACE INTO dao_history_archive SELECT c.walletId, c.network, c.txHash, c.`index`, c.depositBlockNumber, COALESCE(c.withdrawBlockNumber, a.withdrawBlockHint), c.capacity, c.status FROM dao_cells c LEFT JOIN dao_history_archive a ON a.walletId = c.walletId AND a.network = c.network AND a.txHash = c.txHash AND a.outputIndex = c.`index` WHERE c.network = ?", arrayOf(network.name))
                    recovery.rebaseProgress(network.name, modeStarts, System.currentTimeMillis())
                    // Candidate verdicts (EMPTY, FOUND) came from the evidence being
                    // re-verified. Send them back to discovery so they are scanned
                    // again from their own historical start (candidateScanStart),
                    // and clear the coverage an EMPTY verdict relied on. Restored
                    // candidates are wallets now and are left alone.
                    db.execSQL("UPDATE sub_account_candidates SET state = 'PENDING', registeredFromBlock = 0 WHERE state IN ('EMPTY', 'FOUND')")
                    for (table in listOf("balance_cache", "header_cache")) {
                        db.execSQL("DELETE FROM $table WHERE network = ?", arrayOf(network.name))
                    }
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
     * A wallet's mode-derived start on [network]: 0 for Full history, the
     * custom height for Custom, and for the tip-relative modes only when the
     * tip is known. Null when unknown; the wallet then registers from its mode
     * start once the tip is, unless its history gives a lower own start.
     */
    private fun modeStart(walletId: String, network: NetworkType, tip: Long?): Long? {
        val mode = syncPreferences.getSyncMode(network, walletId)
        val custom = syncPreferences.getCustomBlockHeight(network, walletId)
        return when {
            mode == com.rjnr.pocketnode.data.gateway.models.SyncMode.FULL_HISTORY -> 0L
            tip != null -> historicalStartBlock(mode, custom, tip, network)
            mode == com.rjnr.pocketnode.data.gateway.models.SyncMode.CUSTOM -> custom
            else -> null
        }
    }
}
