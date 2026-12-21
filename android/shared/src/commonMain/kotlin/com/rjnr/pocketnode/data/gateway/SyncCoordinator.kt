package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.SyncPreferences
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.models.JniHeaderView
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.gateway.models.getCheckpoint
import com.rjnr.pocketnode.data.gateway.models.toFromBlock
import com.rjnr.pocketnode.data.storage.SubAccountCandidateRecord
import com.rjnr.pocketnode.data.storage.SubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.storage.SyncProgressStore
import com.rjnr.pocketnode.data.storage.TransactionStore
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.storage.WalletRegistry
import com.rjnr.pocketnode.data.sync.state.RegistrationStarts
import com.rjnr.pocketnode.data.sync.state.ScriptSyncState
import com.rjnr.pocketnode.data.sync.state.lockRecord
import com.rjnr.pocketnode.data.sync.state.SyncStateReader
import com.rjnr.pocketnode.data.sync.state.SyncStateResult
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext

/**
 * Pure BALANCED filter algorithm — no I/O. Lives next to [SyncCoordinator]
 * so unit tests can exercise the production implementation directly without
 * constructing a full GatewayRepository instance.
 *
 * Returns `Pair(kept, dropped)`. The active wallet always lands in `kept`.
 */
internal fun balancedFilterAlgorithm(
    wallets: List<WalletRecord>,
    progressByWalletId: Map<String, Long>,
    activeId: String,
    threshold: Long,
): Pair<List<WalletRecord>, List<WalletRecord>> {
    if (wallets.size <= 1) return wallets to emptyList()
    val maxProgress = progressByWalletId.values.maxOrNull() ?: 0L
    return wallets.partition { wallet ->
        val lag = maxProgress - (progressByWalletId[wallet.walletId] ?: 0L)
        wallet.walletId == activeId || lag <= threshold
    }
}

/**
 * Sync-coordination helper extracted from [GatewayRepository] (#106 phase 1).
 *
 * Owns three pieces of script-registration state:
 *
 *  1. `scriptArgsToWalletId` — reverse map from a registered lock script's
 *     `args` to the walletId it belongs to. The sync poll uses this to fan
 *     progress updates out to every registered wallet, not just the active
 *     one.
 *  2. `lastBalancedEligibleSet` — cache of the most recent BALANCED filter
 *     decision, so a periodic re-evaluation can short-circuit when the set
 *     hasn't changed and avoid a wasteful `nativeSetScripts` round-trip.
 *  3. The three knobs ([MAX_CONCURRENT_WALLET_SCRIPTS], [BALANCED_LAG_THRESHOLD])
 *     that bound how many wallets sync simultaneously and how aggressively
 *     BALANCED drops laggards.
 *
 * ## Why a separate class
 *
 * `GatewayRepository` was ~2100 lines; the sync registration + BALANCED
 * filter block was the largest self-contained cluster (4 methods + 2
 * fields + 2 constants). Pulling it out exposes a small typed seam
 * ([SyncContext]) for the per-call state the repository still owns,
 * while letting unit tests target the registration logic directly. (#106)
 *
 * ## Threading
 *
 * Both mutable fields are `@Volatile`. Worst-case race on
 * `scriptArgsToWalletId` is one dropped progress update for a
 * newly-registered wallet (corrected next poll). Worst-case race on
 * `lastBalancedEligibleSet` is one extra `nativeSetScripts` call, which
 * is idempotent and benign.
 */
/**
 * Clamp PARTIAL setScripts rewinds (#332). For each requested script status,
 * if the same script (by lock args) is already registered at a HIGHER block,
 * replace the requested block with the current one. A rewind makes the Rust
 * light client restart its filter scan from the older block (no monotonic
 * guard in `update_filter_scripts`, and it clears the matched-block download
 * queue) — a multi-hour re-scan on long-history wallets. Returns the clamped
 * list and how many entries were clamped.
 */
internal fun clampPartialRewinds(
    requested: List<JniScriptStatus>,
    currentBlockByArgs: Map<String, Long>,
): Pair<List<JniScriptStatus>, Int> {
    var clampedCount = 0
    val out = requested.map { status ->
        val req = status.blockNumber.removePrefix("0x").toLongOrNull(16)
            ?: return@map status
        val cur = currentBlockByArgs[status.script.args] ?: return@map status
        if (req < cur) {
            clampedCount++
            status.copy(blockNumber = "0x${cur.toString(16)}")
        } else {
            status
        }
    }
    return out to clampedCount
}

/**
 * The start block the light client really runs a registration from. It clamps a
 * start above what a wallet has already scanned (it never skips a block range
 * over kept cells), so a resync to a later start while an earlier scan is
 * unfinished continues the earlier scan. Progress and the saved start must
 * describe that, not the request. Only ever lower than the request: a reading
 * above it (the scan moved on) or no reading keeps the request, and nothing is
 * ever reset to 0 or the tip. A wallet that asked for a later start is never
 * recorded at 0 (the light client reports 0 transiently, e.g. while a genesis
 * pass is pending): the app never writes a 0 sync point it did not choose.
 */
internal fun effectiveRegisteredStart(requested: Long, reported: Long?): Long {
    val effective = if (reported != null && reported < requested) reported else requested
    return if (requested > 0L) maxOf(effective, 1L) else effective
}

/**
 * #382: the mode-derived historical sync start for a wallet — what a fresh
 * registration would use — ignoring any saved resume progress. Mirrors the
 * guards both registration paths apply: a future block resets to the RECENT
 * window, and a zero resolution outside FULL_HISTORY falls back to the
 * network checkpoint.
 */
fun historicalStartBlock(
    syncMode: SyncMode,
    customHeight: Long?,
    tipHeight: Long,
    network: NetworkType,
): Long {
    val calculated = syncMode.toFromBlock(
        if (syncMode == SyncMode.CUSTOM) customHeight else null, tipHeight, network
    ).toLongOrNull() ?: 0L
    val checkpoint = getCheckpoint(network)
    return when {
        calculated > tipHeight && tipHeight > 0 -> (tipHeight - 200_000L).coerceAtLeast(0L)
        calculated == 0L && syncMode != SyncMode.FULL_HISTORY && checkpoint > 0 -> checkpoint
        else -> calculated
    }
}

/**
 * #382 (sub-PR 3 review P1): the block gap-limit candidates register from.
 * Candidates must scan HISTORY — inheriting the parent's resume height meant
 * a tip-synced wallet registered them at ~tip, where the Neuron change can
 * never be found. Deepest reasonable start wins:
 *  - the mode-derived historical start ([historicalStartBlock]),
 *  - the earliest cached transaction's block minus a small margin (sibling
 *    change left DURING those transactions),
 *  - and never shallower than the RECENT window when the tip is known.
 */
fun candidateScanStart(
    modeDerivedStart: Long,
    earliestKnownTxBlock: Long?,
    tipHeight: Long,
): Long {
    val recentFloor = if (tipHeight > 0) (tipHeight - 200_000L).coerceAtLeast(0L) else modeDerivedStart
    var start = minOf(modeDerivedStart, recentFloor)
    earliestKnownTxBlock?.let { start = minOf(start, (it - 1_000L).coerceAtLeast(0L)) }
    return start.coerceAtLeast(0L)
}

/**
 * #382 Tier 2 registration policy, pure for unit-test directness.
 * Account-axis candidates (restorable sub-account slots) trickle at most
 * [accountAxisCap] per cycle, lowest indices first — each batch is a fresh
 * filter rewind and they resolve one wallet at a time. Chain-axis gap-limit
 * candidates (accountIndex 0) register as ONE batch: 41 scripts through a
 * capped pipe would rewind-and-rescan the window once per batch.
 */
fun selectCandidatesForRegistration(
    candidates: List<SubAccountCandidateRecord>,
    accountAxisCap: Int,
): List<SubAccountCandidateRecord> {
    val pendingStates = setOf(
        SubAccountCandidateRecord.STATE_PENDING,
    )
    val (chainAxisAll, accountAxis) = candidates.partition { it.accountIndex == 0 }
    // Chain-axis FOUND slots stay registered PERSISTENTLY: dropping a found
    // side script from the filter freezes its view — the sweep spending its
    // cells never indexes against it, so its spent-set never grows and the
    // found-funds amount survives the sweep forever (emulator, 2026-07-08).
    // Account-axis FOUND slots are excluded as before: restore turns them
    // into wallets that register on their own.
    val chainAxis = chainAxisAll.filter {
        it.state in pendingStates ||
            it.state == SubAccountCandidateRecord.STATE_FOUND
    }
    return accountAxis
        .filter { it.state in pendingStates }
        .sortedBy { it.accountIndex }
        .take(accountAxisCap) + chainAxis
}

/**
 * A registration computed for one active wallet was aborted because the
 * user switched wallets before it reached the light client (#431). The
 * switch starts its own registration, so callers that only refresh the
 * set treat this as a quiet no-op.
 */
class ActiveWalletChangedException : Exception("Active wallet changed during registration")

class SyncCoordinator(
    private val walletRegistry: WalletRegistry,
    private val syncProgressStore: SyncProgressStore,
    private val subAccountCandidateStore: SubAccountCandidateStore,
    private val transactionStore: TransactionStore,
    private val lightClient: LightClientApi,
    private val syncPreferences: SyncPreferences,
    private val json: Json,
    private val logger: Logger,
    private val clock: Clock = SystemClock,
    private val queryContext: CoroutineContext = Dispatchers.Default,
    private val historyRecovery: com.rjnr.pocketnode.data.storage.HistoryRecoveryRoomDao? = null,
    // The engine's cache of the last sync record read: dropped when a
    // registration sets a wallet's start exactly, since the light client may
    // reseed that wallet's record (see SyncStateCache.invalidate).
    private val syncStateCache: com.rjnr.pocketnode.data.sync.state.SyncStateCache? = null,
) {

    // The three light-client calls this class makes. [LightClientApi] is
    // blocking, so each one hops to [queryContext], which SharedModule sets to
    // `Dispatchers.IO` on Android.
    //
    // Most callers were already on IO before the extraction (the repository
    // scope is `SupervisorJob() + Dispatchers.IO`, and registerAllWalletScripts
    // wraps its own body), so for them this is a same-dispatcher hop that
    // re-dispatches nothing. Two were not: the zero-live-cells rescue rescan in
    // `GatewayRepository.refreshBalance` and `rescanForOlderDaoDeposits` reach
    // `setScriptsAndRecord` from Main. Those now hop to [queryContext] on
    // purpose, which takes a blocking `nativeSetScripts` off the main thread.
    private suspend fun setScripts(scriptsJson: String, command: Int): Boolean =
        withContext(queryContext) { lightClient.setScripts(scriptsJson, command) }

    private suspend fun getTipHeaderRaw(): String? =
        withContext(queryContext) { lightClient.getTipHeader() }

    private suspend fun getScriptsRaw(): String? =
        withContext(queryContext) { lightClient.getScripts() }

    // Sync diet step 3c: a fresh `get_sync_state` read per registration pass,
    // never published into [syncStateCache] (registration runs at launch,
    // before the shadow check's first read fills it).
    private val syncStateReader = SyncStateReader(lightClient, logger, queryContext)
    private val registrationStarts = RegistrationStarts(logger)

    /** The wallet's lock args from its cached address, or null when the address does not decode. */
    private fun lockArgsOf(wallet: WalletRecord): String? = try {
        WalletDerivation.lockScriptFromAddress(wallet.testnetAddress.ifBlank { wallet.mainnetAddress }).args
    } catch (e: Exception) {
        null
    }

    /**
     * [read] plus the record of each wallet in [wallets] it does not list.
     * `REQUEST_ALL` lists registered scripts only, but the light client keeps
     * the record of a script taken out of the set (BALANCED dropped it,
     * ACTIVE_ONLY, the cap). Without it such a wallet is measured by its saved
     * point again, which can be above what was scanned: BALANCED would bring
     * it back and an empty wallet would register above the gap. A wallet whose
     * own read fails stays unlisted and falls back as before.
     */
    private suspend fun withUnlistedLocks(read: SyncStateResult, wallets: List<WalletRecord>): SyncStateResult {
        if (read !is SyncStateResult.Ok) return read
        val extra = ArrayList<ScriptSyncState>()
        for (wallet in wallets) {
            val args = lockArgsOf(wallet) ?: continue
            if (read.state.lockRecord(args) != null || extra.any { it.args.equals(args, ignoreCase = true) }) continue
            val one = syncStateReader.readLock(args)
            if (one is SyncStateResult.Ok) one.state.lockRecord(args)?.let { extra += it }
        }
        return if (extra.isEmpty()) read else SyncStateResult.Ok(read.state.copy(scripts = read.state.scripts + extra))
    }

    /** [scriptArgs]'s record from a full read, or from its own read when the full one does not list it. */
    private suspend fun readWithLock(scriptArgs: String): SyncStateResult {
        val read = syncStateReader.read()
        if (read !is SyncStateResult.Ok || read.state.lockRecord(scriptArgs) != null) return read
        val one = syncStateReader.readLock(scriptArgs)
        val record = (one as? SyncStateResult.Ok)?.state?.lockRecord(scriptArgs) ?: return read
        return SyncStateResult.Ok(read.state.copy(scripts = read.state.scripts + record))
    }

    /**
     * The start a resuming wallet registers from, by the sync record rule
     * ([RegistrationStarts.start]), with one fresh `get_sync_state` read.
     * For a registration path that computes its own start (Android's
     * `registerAccount`); call it under the registration lock. [cursor] is the
     * script's `get_scripts` block (null when not listed), [saved] its saved
     * point and [today] the start the caller would use without the record.
     */
    suspend fun resumeStartFromRecord(
        walletId: String,
        scriptArgs: String,
        cursor: Long?,
        saved: Long,
        today: Long,
    ): Long = registrationStarts.start(walletId, scriptArgs, readWithLock(scriptArgs), cursor, saved, today)

    /**
     * What the light client reports for each registered script right after a
     * set landed, by script args. Null when unreadable: callers then keep
     * the requested start. The read stays outside runCatching so a cancelled
     * caller still throws; only the decode is guarded.
     */
    private suspend fun reportedStartsByArgs(): Map<String, Long>? {
        val raw = getScriptsRaw() ?: return null
        return runCatching {
            json.decodeFromString<List<JniScriptStatus>>(raw).associate { st ->
                st.script.args to (st.blockNumber.removePrefix("0x").toLongOrNull(16) ?: return@runCatching null)
            }
        }.getOrNull()
    }

    @Serializable
    private data class UnseededFlag(
        val script: Script,
        @kotlinx.serialization.SerialName("script_type") val scriptType: String = "lock",
        @kotlinx.serialization.SerialName("block_number") val blockNumber: String = "0x0",
        @kotlinx.serialization.SerialName("history_unseeded") val historyUnseeded: Boolean = false,
    )

    /**
     * One `get_scripts` read: the [unseeded] scripts (see [unseededScripts])
     * and each registered lock script's current cursor ([lockCursors]), both
     * keyed on the full script. A cursor of 0 is left out of [lockCursors]:
     * the light client reports 0 transiently (a genesis pass pending), and
     * taking the lower of it and the sync record would drop a resuming wallet
     * to its mode start (see [effectiveRegisteredStart]).
     */
    private class RegisteredScripts(val unseeded: Map<Script, Long>, val lockCursors: Map<Script, Long>)

    private suspend fun registeredScripts(): RegisteredScripts {
        val raw = getScriptsRaw() ?: return RegisteredScripts(emptyMap(), emptyMap())
        return try {
            val statuses = Json { ignoreUnknownKeys = true }.decodeFromString<List<UnseededFlag>>(raw)
            RegisteredScripts(
                unseeded = statuses.filter { it.historyUnseeded }
                    .associate { it.script to (it.blockNumber.removePrefix("0x").toLongOrNull(16) ?: 0L) },
                lockCursors = statuses.filter { it.scriptType == "lock" }
                    .mapNotNull { st ->
                        st.blockNumber.removePrefix("0x").toLongOrNull(16)?.takeIf { it > 0L }?.let { st.script to it }
                    }
                    .toMap(),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Could not read unseeded scripts", e)
            RegisteredScripts(emptyMap(), emptyMap())
        }
    }

    /**
     * Scripts the light client reports as `history_unseeded`: its store upgrade
     * found no registration start for them, so it kept their cells but claims
     * no coverage below its own point. Such a wallet registers from its own
     * start ([unseededOwnStart]), not its saved progress. Keyed on the full
     * script (code hash, hash type and args), with the native cursor it
     * reports. Empty when unreadable.
     */
    suspend fun unseededScripts(): Map<Script, Long> = registeredScripts().unseeded

    /**
     * The start an unseeded wallet registers from: its own start
     * ([walletOwnStarts]), the lowest of its previous registration start, its
     * saved progress, its earliest cached or archived transaction and its
     * earliest archived DAO deposit (each minus the margin), and its mode
     * start, floored at 0, and never above [nativeCursor]: the light client
     * holds nothing scanned above its cursor, so a start above it (a mode start
     * at the tip, with nothing else known) would skip blocks. 0 is returned
     * only for Full history; any other genesis start is 1, because a saved 0
     * means "no progress" (the light client's rewind marker still clamps it).
     */
    suspend fun unseededOwnStart(walletId: String, network: NetworkType, modeStart: Long?, nativeCursor: Long): Long {
        val progress = syncProgressStore.getAllForNetwork(network.name).firstOrNull { it.walletId == walletId }
        val txHints = historyRecovery?.archiveBlockHints(network.name).orEmpty().filter { it.walletId == walletId } +
            listOfNotNull(earliestCachedTxBlock(walletId, network.name)?.let {
                com.rjnr.pocketnode.data.storage.WalletBlockHint(walletId, "0x" + it.toString(16))
            })
        val daoHint = historyRecovery?.daoDepositHints(network.name).orEmpty().firstOrNull { it.walletId == walletId }
        val starts = com.rjnr.pocketnode.data.storage.walletOwnStarts(
            progressStarts = progress?.let { mapOf(walletId to minOf(it.lightStartBlockNumber, it.localSavedBlockNumber)) }.orEmpty(),
            archiveHints = txHints,
            daoHints = daoHint?.let { mapOf(walletId to it.height) }.orEmpty(),
            modeStarts = modeStart?.let { mapOf(walletId to it) }.orEmpty(),
        )
        val start = minOf(starts[walletId] ?: 0L, nativeCursor)
        return if (start == 0L && modeStart != 0L) 1L else start
    }

    /**
     * Per-call state the [GatewayRepository] owns and threads through.
     * Bundles the small handful of values + callbacks the sync logic
     * needs without bringing back a circular dependency.
     */
    data class SyncContext(
        val network: NetworkType,
        val activeWalletId: String,
        val awaitNodeReady: suspend () -> Boolean,
        val getWalletSyncBlock: suspend (walletId: String) -> Long,
        val onScriptsRegistered: () -> Unit,
        /**
         * The active wallet as of NOW, read when the BALANCED filter and the
         * cap run (after the node wait). [activeWalletId] is a snapshot from
         * when the context was built; a wallet switch in between must still
         * keep the wallet the user is looking at (#431).
         */
        val liveActiveWalletId: () -> String = { activeWalletId },
        /**
         * Runs right before the CMD_SET_SCRIPTS_ALL call, after the tip
         * wait, under the registration mutex together with that call.
         * Throwing aborts the registration without touching the light
         * client, e.g. when a resync went stale (#431).
         */
        val beforeSetScripts: suspend () -> Unit = {},
        /**
         * A (syncMode, customHeight) to use for a wallet instead of its
         * stored prefs, or null for the prefs. A resync passes its new
         * choice here so it can write the prefs only once the set is
         * certain to land (#431). A wallet named here is also the only one
         * whose saved light start this registration may raise; every other
         * wallet's may only go down (sync diet step 3a).
         */
        val syncModeOverride: (walletId: String) -> Pair<SyncMode, Long?>? = { null },
        /**
         * Runs under the registration lock when the set did NOT land: the
         * staleness check or [beforeSetScripts] threw, or the light client
         * refused or threw before taking the set. Never runs once the set
         * landed, whatever fails afterwards. A resync undoes what its
         * [beforeSetScripts] persisted here, before any other registration
         * or a sync poll can read the half-written state (#539).
         */
        val onSetScriptsNotLanded: suspend () -> Unit = {},
        /**
         * Skip the registration when the last set that landed was already
         * computed for the live active wallet. Lets a "make sure the active
         * wallet is registered" retry be a no-op when another registration
         * got there first (#539).
         */
        val skipIfActiveRegistered: Boolean = false,
        /**
         * Which wallets from the registry take part in this registration.
         * Applied right after the registry read, before the BALANCED filter
         * and the cap. A wallet named by [syncModeOverride] is always kept.
         * Android keeps the default (every wallet); iOS passes "has a stored
         * sync mode", because a wallet with none is still waiting for the
         * user to choose and must not register on a defaulted mode.
         */
        val includeWallet: (walletId: String) -> Boolean = { true },
        /**
         * Runs the moment a CMD_SET_SCRIPTS_ALL from
         * [registerAllWalletScripts] landed, right after
         * [onScriptsRegistered], under the registration lock and before the
         * bookkeeping writes. [walletIds] holds the wallets whose own script
         * was in the landed set (candidates excluded); [startBlocks] the
         * block each of them was registered from. Lets a caller tell whether
         * a given wallet made it into the set, and use the exact start the
         * set carried rather than read a row back. Must not suspend or throw.
         */
        val onLandedSet: (walletIds: Set<String>, startBlocks: Map<String, Long>) -> Unit = { _, _ -> },
        /**
         * Runs right after [onLandedSet], once the light client was read back,
         * with the block each own wallet's script really runs from: the
         * requested start unless the light client clamped it to an unfinished
         * earlier scan ([effectiveRegisteredStart]). Runs before the
         * bookkeeping that can throw. Must not suspend or throw.
         */
        val onEffectiveStarts: (startBlocks: Map<String, Long>) -> Unit = { },
        /**
         * Runs under the registration lock, in [NonCancellable], once a set
         * from [registerAllWalletScripts] landed: after the bookkeeping
         * writes, and even when one of them threw. Never runs for a set that
         * did not land. A caller that has to replace a row the bookkeeping
         * wrote (a fresh mode choice resets the saved progress) does it here,
         * before any poll or other registration can see the row in between.
         */
        val afterLandedLocked: suspend () -> Unit = {},
        /**
         * Record [registeredActiveWalletId] only when the active wallet's own
         * script is in the set that landed (an empty id or a candidate
         * placeholder never counts). False keeps the behaviour Android has
         * always had: a landed ALL set records the active wallet it was
         * computed for, whether or not that wallet's script made it in. iOS
         * sets true, because its filter can leave the active wallet out and
         * the "is the active wallet registered" check must then not skip it.
         */
        val requireActiveInLandedSet: Boolean = false,
    )

    /**
     * Serialises every script registration and the sync poll's progress
     * writes; see [setScriptsAndRecord], [withRegistrationLock] and
     * [tryWithRegistrationLock].
     *
     * Lock order: this mutex is a leaf. Nothing that holds it takes another
     * coroutine Mutex or waits for the node or the tip (those waits run
     * before it is taken). Callers may already hold `gapLimitScanMutex`
     * (GatewayRepository), never the other way round. The sync poll only
     * ever uses tryLock, so it never queues behind a registration.
     */
    private val registrationMutex = Mutex()

    /**
     * The active wallet the last landed CMD_SET_SCRIPTS_ALL was computed
     * for, or null before the first one (#539). Written under
     * [registrationMutex]; read by the "is the active wallet registered"
     * checks.
     */
    @Volatile
    var registeredActiveWalletId: String? = null
        private set

    /**
     * True while a registration or a poll's progress write holds the lock.
     * Visible for testing only (public so app tests can read it once this
     * class lives in :shared); production code must not branch on it.
     */
    val isRegistrationLocked: Boolean get() = registrationMutex.isLocked

    /**
     * Handle a [withRegistrationLock] block uses to set scripts while it
     * already holds the lock (the public [setScriptsAndRecord] would
     * deadlock: the mutex is not reentrant).
     */
    inner class LockedRegistration internal constructor() {
        /** @see SyncCoordinator.registeredActiveWalletId */
        val registeredActiveWalletId: String? get() = this@SyncCoordinator.registeredActiveWalletId

        /** Candidate assembly and its native cursor snapshot share this registration lock. */
        suspend fun pendingCandidateStatuses(
            walletId: String,
            lockScript: Script,
            blockNumberHex: String,
            network: NetworkType? = null,
        ): List<CandidateRegistration> = pendingCandidateStatusesLocked(walletId, lockScript, blockNumberHex, network)

        /**
         * [setScriptsAndRecord] without taking the lock. [onLanded] runs the
         * moment the light client accepted the set, before the bookkeeping
         * writes, so a caller can tell "refused" from "landed, then a write
         * failed". [forActiveWallet] is the active wallet a
         * CMD_SET_SCRIPTS_ALL set was computed for. [onReported] gets the one
         * read-back of what the light client reports per script args (null when
         * unreadable) right after [onLanded], before any fallible bookkeeping,
         * so a caller can record the effective start even if a later write
         * throws ([effectiveRegisteredStart]). [exactStartWalletIds] are the
         * wallets whose sync start the user explicitly changed: only their
         * light start may move up (see [setScriptsAndRecordLocked]).
         */
        suspend fun setScriptsLocked(
            statuses: List<JniScriptStatus>,
            walletIds: List<String>,
            cmd: Int,
            network: NetworkType,
            forActiveWallet: String? = null,
            onLanded: () -> Unit = {},
            requireActiveInLandedSet: Boolean = false,
            onReported: (Map<String, Long>?) -> Unit = {},
            exactStartWalletIds: Set<String> = emptySet(),
        ): Boolean = setScriptsAndRecordLocked(
            statuses, walletIds, cmd, network, allowRewind = false,
            onLanded = onLanded, forActiveWallet = forActiveWallet,
            requireActiveInLandedSet = requireActiveInLandedSet, onReported = onReported,
            exactStartWalletIds = exactStartWalletIds,
        )
    }

    /**
     * Run [block] holding the registration lock, queueing behind any
     * registration in flight. For registrations whose inputs (wallet set,
     * saved progress, prefs) must be read under the lock so a queued call
     * never applies a set computed before the one ahead of it landed (#539).
     * [block] must not wait for the node or the tip, and must not call a
     * registration path that takes the lock itself.
     */
    suspend fun <T> withRegistrationLock(block: suspend LockedRegistration.() -> T): T =
        registrationMutex.withLock { LockedRegistration().block() }

    /**
     * Run [block] under the registration lock only if it is free right now;
     * returns null without running it when a registration holds it. For
     * the sync poll, which must never queue behind a registration and
     * simply skips that tick (#539). [block] should return non-null.
     */
    suspend fun <T : Any> tryWithRegistrationLock(block: suspend () -> T): T? {
        if (!registrationMutex.tryLock()) return null
        try {
            return block()
        } finally {
            registrationMutex.unlock()
        }
    }

    /**
     * Drop every registration: the light client is handed an empty
     * CMD_SET_SCRIPTS_ALL set, and this object forgets which scripts it
     * registered for whom ([getWalletIdForScript]), the BALANCED eligible
     * set and [registeredActiveWalletId]. For the iOS erase (Forgot PIN),
     * whose wallets are gone; Android never calls it.
     *
     * Best effort and under the registration lock, so it never interleaves
     * with a registration. The set is only sent when [nodeReady] says the
     * node can take it; the bookkeeping is cleared either way, so the next
     * registration is a full one. Never throws for a refused set.
     *
     * [shouldSend] is asked again inside the lock, right before anything is
     * sent or cleared: false (a registration landed while this waited, say)
     * sends nothing, clears nothing and answers false. The default always
     * sends.
     *
     * @return whether the empty set landed on the light client.
     */
    @Throws(Throwable::class)
    suspend fun unregisterAll(
        nodeReady: () -> Boolean,
        shouldSend: () -> Boolean = { true },
    ): Boolean = registrationMutex.withLock {
        if (!shouldSend()) return@withLock false
        var landed = false
        if (nodeReady()) {
            landed = try {
                setScripts("[]", CMD_SET_SCRIPTS_ALL)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.w(TAG, "unregisterAll: the empty set did not land: ${e.message}")
                false
            }
        }
        scriptArgsToWalletId = emptyMap()
        lastBalancedEligibleSet = emptySet()
        registeredActiveWalletId = null
        landed
    }

    @Volatile
    private var scriptArgsToWalletId: Map<String, String> = emptyMap()

    @Volatile
    private var lastBalancedEligibleSet: Set<String> = emptySet()

    /**
     * Look up the walletId that registered the lock script with `args`,
     * or null if unknown. Drives the sync poll's per-wallet progress
     * fan-out.
     */
    fun getWalletIdForScript(args: String): String? = scriptArgsToWalletId[args]

    /**
     * Set lock scripts on the light client and persist the per-wallet
     * starting block into sync_progress.
     *
     * `walletIds` is parallel to `statuses` — same length, same order.
     * For single-wallet PARTIAL paths, pass `listOf(activeWalletId)`.
     *
     * Every registration reaches the light client through here, so
     * [registrationMutex] serialises them: [beforeSet] (a staleness check
     * that may throw to abort) and the set run as one step, and no other
     * registration can land between them (#431, #539). Only this short
     * section is locked, never the node or tip waits. It runs on
     * [queryContext] (IO on Android, see SharedModule) because the set
     * blocks. [beforeSet] must not call back into a registration path (the
     * mutex is not reentrant).
     */
    suspend fun setScriptsAndRecord(
        statuses: List<JniScriptStatus>,
        walletIds: List<String>,
        cmd: Int,
        network: NetworkType,
        allowRewind: Boolean = false,
        beforeSet: suspend () -> Unit = {},
    ): Boolean = registrationMutex.withLock {
        withContext(queryContext) {
            beforeSet()
            setScriptsAndRecordLocked(statuses, walletIds, cmd, network, allowRewind)
        }
    }

    private suspend fun setScriptsAndRecordLocked(
        statuses: List<JniScriptStatus>,
        walletIds: List<String>,
        cmd: Int,
        network: NetworkType,
        allowRewind: Boolean,
        onLanded: () -> Unit = {},
        forActiveWallet: String? = null,
        requireActiveInLandedSet: Boolean = false,
        onReported: (Map<String, Long>?) -> Unit = {},
        exactStartWalletIds: Set<String> = emptySet(),
    ): Boolean {
        require(statuses.size == walletIds.size) {
            "setScriptsAndRecord: statuses (${statuses.size}) and walletIds (${walletIds.size}) must be parallel"
        }
        // Explicit durable recovery overrides modes, saved/native cursors and ordinary
        // rewind clamps. Unselected wallet obligations remain durable under mode/cap filtering.
        val obligations = historyRecovery?.pending(network.name).orEmpty().associateBy { it.walletId }
        val registrations = statuses.zip(walletIds).toMutableList()
        // No discovery jobs are created here: candidates register from their
        // own historical start (candidateScanStart). Existing jobs (an explicit
        // recovery) still apply below.
        val scriptJobs = historyRecovery?.scripts(network.name).orEmpty().filter { it.status != "COMPLETE" }.associateBy { it.scriptJson }
        // Script jobs are discovery obligations: they apply only to candidate
        // registrations (no wallet id). A restored child wallet registers the
        // same script under its own id and keeps its seeded start even before
        // its candidate's job is retired.
        val recoveryStatuses = registrations.map { (status, walletId) ->
            if (walletId in obligations || (walletId.isEmpty() && json.encodeToString(status.script) in scriptJobs))
                status.copy(blockNumber = "0x0", historyRecovery = true) else status
        }
        val effectiveWalletIds = registrations.map { it.second }
        // #332: PARTIAL with an older block rewinds the rust filter scan for
        // hours. Clamp to the currently-registered block per script unless the
        // caller is an intentional rewind (rescue rescan, find-older-deposits).
        val effectiveStatuses = if (
            cmd == CMD_SET_SCRIPTS_PARTIAL && !allowRewind
        ) {
            // The read stays OUTSIDE runCatching on purpose: it suspends
            // through withContext, which calls ensureActive, so a cancelled
            // caller throws CancellationException here. Catching that would
            // swallow the cancellation and let a dead coroutine go on to
            // register scripts. Only the decode of whatever came back is
            // guarded, which is the failure this ever meant to tolerate.
            val currentScriptsRaw = getScriptsRaw()
            val currentByArgs = runCatching {
                currentScriptsRaw?.let { raw ->
                    json.decodeFromString<List<JniScriptStatus>>(raw).associate { st ->
                        st.script.args to (st.blockNumber.removePrefix("0x").toLongOrNull(16) ?: 0L)
                    }
                }
            }.getOrNull() ?: emptyMap()
            val (clamped, clampedCount) = clampPartialRewinds(recoveryStatuses, currentByArgs)
            if (clampedCount > 0) {
                logger.w(TAG, "setScripts PARTIAL: clamped $clampedCount rewind(s) to current block (#332)")
            }
            clamped.mapIndexed { index, status ->
                if (recoveryStatuses[index].historyRecovery) recoveryStatuses[index] else status
            }
        } else {
            recoveryStatuses
        }
        val jsonStr = json.encodeToString(effectiveStatuses)
        // Diagnostic for the production sync-stall reports (#150). Logs every
        // (walletId, startBlock) pair just before the JNI handoff. If a user
        // reports "stayed at 0", this line tells us deterministically what
        // block they were actually scanning from. NB: the Android release
        // build's proguard -assumenosideeffects strips direct android.util.Log
        // calls, not calls through the Logger interface, so whether this line
        // survives R8 depends on whether the AndroidLogger forwarder is
        // inlined. Do not rely on it being stripped, and do not log anything
        // here that would be unsafe in a release build.
        effectiveStatuses.zip(effectiveWalletIds).forEach { (status, walletId) ->
            val startBlock = status.blockNumber.removePrefix("0x").toLongOrNull(16) ?: -1L
            logger.i(
                TAG,
                "setScripts cmd=$cmd walletId=$walletId network=${network.name} " +
                    "startBlock=$startBlock (hex=${status.blockNumber})"
            )
        }
        val ok = setScripts(jsonStr, cmd)
        if (!ok) {
            logger.w(TAG, "setScripts cmd=$cmd returned false — light client refused registration")
            return false
        }
        // The set has landed: from here on a failure must not be treated as
        // "nothing registered" (no rollback, #539).
        //
        // A start the user just changed may reseed the wallet's sync record,
        // so the cached read is superseded now, before the callback or any
        // bookkeeping below can throw: readers fall back to the light start
        // until the next clean read.
        if (walletIds.any { it.isNotEmpty() && it in exactStartWalletIds }) {
            syncStateCache?.invalidate()
        }
        onLanded()
        // One read-back of what the light client really runs (it may clamp a
        // start above a wallet's scanned point), handed out before anything
        // below can throw. Non-cancellable: the set already landed.
        val reported = if (walletIds.any { it.isNotEmpty() }) {
            withContext(NonCancellable) { reportedStartsByArgs() }
        } else {
            null
        }
        onReported(reported)
        if (cmd == CMD_SET_SCRIPTS_ALL) {
            // By default (Android) the active wallet the set was computed
            // for, as it has always been, even when its own script is not in
            // the set (an undecodable address in registerAllWalletScripts).
            // With [SyncContext.requireActiveInLandedSet] (iOS) only when its
            // script is: a set that landed without it (filtered out, an
            // undecodable address, an empty registry) must not let the "is
            // the active wallet registered" checks skip it for good. The
            // empty id candidates register under never counts.
            registeredActiveWalletId = if (requireActiveInLandedSet) {
                forActiveWallet?.takeIf { it.isNotEmpty() && it in walletIds }
            } else {
                forActiveWallet
            }
        }

        // Native and Room are distinct commits. Until this succeeds the durable job
        // remains pending; retry intentionally rewinds again instead of assuming success.
        if (obligations.isNotEmpty() || scriptJobs.isNotEmpty()) {
            val rawTip = getTipHeaderRaw()
            val target = runCatching { rawTip?.let { json.decodeFromString<JniHeaderView>(it).number.removePrefix("0x").toLongOrNull(16) } }
                .getOrNull()?.takeIf { it > 0 } ?: 0L
            effectiveStatuses.zip(effectiveWalletIds).forEach { (status, walletId) ->
                val scriptJson = json.encodeToString(status.script)
                val job = obligations[walletId]
                if (job != null) historyRecovery?.registered(walletId, network.name, job.generation, target, scriptJson)
                val scriptJob = if (walletId.isEmpty()) scriptJobs[scriptJson] else null
                if (scriptJob != null) historyRecovery?.registerScript(scriptJob.parentWalletId, network.name, scriptJson, scriptJob.generation, target)
            }
        }
        val now = clock.nowMs()
        val newMapping = mutableMapOf<String, String>()
        // The light client may have clamped a start above what a wallet already
        // scanned: record the start it really runs from, so progress is honest.
        effectiveStatuses.zip(effectiveWalletIds).forEach { (status, walletId) ->
            if (walletId.isEmpty()) return@forEach
            newMapping[status.script.args] = walletId
            // Malformed block number from the node: skip this script's row
            // rather than abort registration for every wallet (#321).
            val requestedStart = status.blockNumber.removePrefix("0x").toLongOrNull(16) ?: return@forEach
            val startBlock = effectiveRegisteredStart(requestedStart, reported?.get(status.script.args))
            if (startBlock != requestedStart) {
                logger.i(TAG, "setScripts walletId=$walletId: light client runs from $startBlock, not the requested $requestedStart")
            }
            // Atomic UPDATE preserves localSavedBlockNumber under concurrent writes
            // from the sync poll's setWalletSyncBlock. Falls through to upsert only
            // when no row exists yet (no race possible — nothing to overwrite).
            //
            // The light start is the wallet's start intent, so an ordinary
            // registration (which resumes from the saved point) may only
            // lower it; writing the resume block made it climb on every
            // launch. Only a wallet whose start the user just changed
            // (exactStartWalletIds) gets the exact, possibly higher, value.
            val rowsUpdated = if (walletId in exactStartWalletIds) {
                syncProgressStore.updateLightStart(walletId, network.name, startBlock, now)
            } else {
                syncProgressStore.lowerLightStart(walletId, network.name, startBlock, now)
            }
            if (rowsUpdated == 0) {
                syncProgressStore.upsert(
                    SyncProgressRecord(
                        walletId = walletId,
                        network = network.name,
                        lightStartBlockNumber = startBlock,
                        localSavedBlockNumber = startBlock,
                        updatedAt = now,
                    )
                )
            }
        }
        // ALL replaces the entire registered set; PARTIAL adds to it.
        scriptArgsToWalletId = if (cmd == CMD_SET_SCRIPTS_ALL) {
            newMapping
        } else {
            scriptArgsToWalletId + newMapping
        }
        return true
    }

    private var lastScriptRecoveryCheck = 0L

    /** Returns true when the bounded discovery queue can advance. Native absence
     * is accepted only after a complete canonical, generation-bound genesis scan. */
    suspend fun refreshScriptRecovery(network: NetworkType): Boolean {
        val dao = historyRecovery ?: return false
        val now = clock.nowMs()
        if (lastScriptRecoveryCheck != 0L && now - lastScriptRecoveryCheck < 30_000L) return false
        lastScriptRecoveryCheck = now
        val generation = dao.generation(network.name) ?: return false
        val owners = walletRegistry.allWallets().associateBy { it.walletId }
        var completed = false
        for (job in dao.scripts(network.name).filter { it.status == "REGISTERED" && it.generation == generation }) {
            val owner = owners[job.parentWalletId] ?: continue
            val expected = runCatching { WalletDerivation.lockScriptFromAddress(owner.testnetAddress.ifBlank { owner.mainnetAddress }) }.getOrNull() ?: continue
            val script = runCatching { json.decodeFromString<Script>(job.scriptJson) }.getOrNull() ?: continue
            val candidate = subAccountCandidateStore.getForParent(owner.walletId).firstOrNull {
                expected.copy(args = it.scriptArgs) == script && it.state != SubAccountCandidateRecord.STATE_RESTORED
            } ?: continue
            val snapshot = recoverySnapshot(job.scriptJson) ?: continue
            if (!snapshot.validFor(script, network.name) || !snapshot.hasDurableCoverage ||
                snapshot.startHeight != "0" || snapshot.storeGeneration != generation ||
                (job.targetBlock != null && snapshot.tipHeight.toLong() < job.targetBlock)) continue
            val current = recoverySnapshot(job.scriptJson)
            if (current != snapshot || dao.generation(network.name) != generation) continue
            if (job.targetBlock == null) dao.registerScript(owner.walletId, network.name, job.scriptJson, generation, snapshot.tipHeight.toLong())
            if (!subAccountCandidateStore.completeRecoveryState(owner.walletId, candidate.derivationPath,
                if (snapshot.hashes.isEmpty()) SubAccountCandidateRecord.STATE_EMPTY else SubAccountCandidateRecord.STATE_FOUND,
                network.name, generation, job.scriptJson, candidate.scriptArgs, snapshot.tipHeight.toLong())) continue
            completed = true
        }
        return completed
    }

    private suspend fun recoverySnapshot(scriptJson: String): CanonicalHistorySnapshot? {
        val raw = withContext(queryContext) { lightClient.getHistorySnapshot(scriptJson) } ?: return null
        return runCatching { json.decodeFromString<CanonicalHistorySnapshot>(raw) }.getOrNull()
    }

    suspend fun candidateRecoveryStates(network: NetworkType): Map<Pair<String, String>, Boolean> = historyRecovery?.scripts(network.name).orEmpty().mapNotNull { job ->
        runCatching { json.decodeFromString<Script>(job.scriptJson) }.getOrNull()?.let { script ->
            (job.parentWalletId to script.args) to (job.status == "COMPLETE")
        }
    }.toMap()

    /**
     * ALL must retain chain-axis FOUND scripts to keep indexing later spends.
     * Preserve their current native cursor; only absent FOUND and PENDING
     * discovery candidates use the historical scan start. Called under the
     * registration lock by both multi-wallet and Android active-only assembly.
     * Snapshot/store failures abort the registration rather than drop retained
     * candidates or mistake an unreadable snapshot for an empty registered set.
     */
    private suspend fun pendingCandidateStatusesLocked(
        walletId: String,
        lockScript: Script,
        blockNumberHex: String,
        network: NetworkType?,
    ): List<CandidateRegistration> {
        val inventory = subAccountCandidateStore.getForParent(walletId)
        val jobs = network?.let { historyRecovery?.scripts(it.name) }.orEmpty()
            .filter { it.parentWalletId == walletId && it.status != "COMPLETE" }.associateBy { it.scriptJson }
        // One selection combines ordinary discovery and outstanding recovery.
        // Old FOUND/EMPTY classifications are selection hints, not fresh proof;
        // the source records keep their state until canonical recovery settles.
        val candidates = selectCandidatesForRegistration(inventory.map { candidate ->
            if (candidate.state != SubAccountCandidateRecord.STATE_RESTORED &&
                json.encodeToString(lockScript.copy(args = candidate.scriptArgs)) in jobs)
                candidate.copy(state = SubAccountCandidateRecord.STATE_PENDING) else candidate
        }, accountAxisCap = MAX_CANDIDATE_SCRIPTS_PER_PARENT)
        val originals = inventory.associateBy { it.derivationPath }
        val ordinaryFound = candidates.any { candidate ->
            candidate.state == SubAccountCandidateRecord.STATE_FOUND &&
                json.encodeToString(lockScript.copy(args = candidate.scriptArgs)) !in jobs
        }
        val current = if (ordinaryFound) registeredCandidateCursors() else emptyMap()
        return candidates.map { selected ->
            val candidate = originals.getValue(selected.derivationPath)
            val script = lockScript.copy(args = candidate.scriptArgs)
            val recovery = json.encodeToString(script) in jobs
            val from = when {
                recovery -> "0x0"
                candidate.state == SubAccountCandidateRecord.STATE_FOUND -> current[script to "lock"] ?: blockNumberHex
                else -> blockNumberHex
            }
            CandidateRegistration(candidate, JniScriptStatus(script, "lock", from, historyRecovery = recovery))
        }
    }

    // Required script_type avoids JniScriptStatus's default silently treating
    // an incomplete native snapshot row as a lock-script registration.
    @Serializable
    private data class RegisteredCandidateCursor(
        val script: Script,
        @SerialName("script_type") val scriptType: String,
        @SerialName("block_number") val blockNumber: String,
    )

    private suspend fun registeredCandidateCursors(): Map<Pair<Script, String>, String> {
        val raw = requireNotNull(getScriptsRaw()) { "Registered candidate cursors unavailable" }
        val statuses = json.decodeFromString<List<RegisteredCandidateCursor>>(raw)
        val cursors = mutableMapOf<Pair<Script, String>, String>()
        for (status in statuses) {
            require(status.scriptType in setOf("lock", "type") &&
                status.script.codeHash.matches(Regex("0x[0-9a-fA-F]{64}")) &&
                status.script.hashType in setOf("data", "type", "data1", "data2") &&
                status.script.args.matches(Regex("0x([0-9a-fA-F]{2})*")) &&
                status.blockNumber.matches(Regex("0x[0-9a-fA-F]+")) &&
                status.blockNumber.removePrefix("0x").toLongOrNull(16) != null
            ) { "Invalid registered candidate cursor" }
            val identity = status.script to status.scriptType
            require(identity !in cursors) { "Duplicate registered candidate cursor" }
            cursors[identity] = status.blockNumber
        }
        // The mutex excludes other application registrations, not native scan
        // progress. A later set can still rewind blocks scanned after this read;
        // native coherent rollback/availability guards remain authoritative.
        return cursors
    }

    /**
     * Earliest cached transaction block for a wallet, or null when the cache
     * is empty or unreadable. Anchors [candidateScanStart].
     */
    suspend fun earliestCachedTxBlock(walletId: String, network: String): Long? =
        runCatching {
            transactionStore.getBlockNumbers(walletId, network)
                .mapNotNull { it.removePrefix("0x").toLongOrNull(16) }
                .filter { it > 0L }
                .minOrNull()
        }.getOrNull()

    /**
     * A candidate paired with the script status it registers as — identity
     * kept so a successful registration can be recorded back into
     * `registeredFromBlock` (the reconciler's EMPTY coverage gate is inert
     * while that column stays 0).
     */
    data class CandidateRegistration(
        val candidate: SubAccountCandidateRecord,
        val status: JniScriptStatus,
    )

    /**
     * Persist the fromBlock each candidate was just registered to scan from
     * (keep-min semantics live in the DAO query). Call ONLY after the
     * CMD_SET_SCRIPTS_ALL that included these candidates succeeded.
     */
    suspend fun recordCandidateRegistrations(registrations: List<CandidateRegistration>) {
        registrations.forEach { reg ->
            val fromBlock = reg.status.blockNumber.removePrefix("0x").toLongOrNull(16) ?: return@forEach
            runCatching {
                subAccountCandidateStore.updateRegisteredFrom(
                    reg.candidate.parentWalletId,
                    reg.candidate.derivationPath,
                    fromBlock,
                )
            }.onFailure {
                logger.w(TAG, "recordCandidateRegistrations failed for ${reg.candidate.derivationPath}: ${it.message}")
            }
        }
    }

    /**
     * BALANCED strategy filter: drop wallets whose `localSavedBlockNumber`
     * lags the max-progress wallet by more than [BALANCED_LAG_THRESHOLD]
     * blocks. Active wallet always passes regardless of its own lag.
     *
     * Reference = max localSavedBlockNumber across the candidate set, NOT
     * the active wallet's progress — survives wallet-switch correctly.
     *
     * Pure-ish: I/O is only the bulk read from sync_progress. Decision
     * logic lives in [balancedFilterAlgorithm] for unit-test directness.
     */
    suspend fun applyBalancedFilter(
        wallets: List<WalletRecord>,
        activeWalletId: String,
        network: NetworkType,
        // Per-wallet progress when the caller knows better than the stored
        // rows, e.g. a resync whose wallet restarts from 0 but whose row is
        // only zeroed once the set lands (#431).
        progressOf: (suspend (walletId: String) -> Long)? = null,
        // This pass's `get_sync_state` read (sync diet step 3c): a wallet with
        // a proven record is measured by its `synced_to` instead of the value
        // above. Null when no read was made: the value above stands.
        syncRead: SyncStateResult? = null,
        // Wallets the record may measure; a resync's wallet restarts, so its
        // progress is the caller's, not its old record.
        useRecordFor: (walletId: String) -> Boolean = { true },
    ): List<WalletRecord> {
        if (wallets.size <= 1) return wallets

        // The bulk read is only needed when the caller supplies no progress
        // of its own (#539: it was dead work on every registration).
        val rows = if (progressOf == null) {
            syncProgressStore.getAllForNetwork(network.name).associateBy { it.walletId }
        } else {
            emptyMap()
        }
        val progress = wallets.associate { wallet ->
            val today = progressOf?.invoke(wallet.walletId)
                ?: rows[wallet.walletId]?.localSavedBlockNumber ?: 0L
            wallet.walletId to (
                if (syncRead != null && useRecordFor(wallet.walletId)) {
                    registrationStarts.progress(wallet.walletId, lockArgsOf(wallet), syncRead, today)
                } else {
                    today
                }
                )
        }

        val (kept, dropped) = balancedFilterAlgorithm(
            wallets, progress, activeWalletId, BALANCED_LAG_THRESHOLD
        )

        if (dropped.isNotEmpty()) {
            val maxProgress = progress.values.maxOrNull() ?: 0L
            logger.i(
                TAG,
                "BALANCED: dropped ${dropped.size} laggards: " +
                    dropped.map { "${it.walletId}(lag=${maxProgress - (progress[it.walletId] ?: 0L)})" }
            )
        }
        return kept
    }

    /**
     * Cheap BALANCED re-evaluation: compute the eligible set, compare to
     * [lastBalancedEligibleSet]; only re-issue setScripts when it changed.
     * Caller must already be on a coroutine context.
     *
     * The comparison here is only a cheap pre-check. The registration itself
     * recomputes the set under the registration lock and compares again
     * there, so a registration that landed in between (or a wallet switch)
     * is never overwritten by this snapshot (#539).
     */
    suspend fun maybeReregisterBalanced(ctx: SyncContext) {
        val allWallets = includedWallets(ctx)
        // One fresh sync record read for this pre-check, only when the
        // filter has more than one wallet to weigh.
        val syncRead = if (allWallets.size > 1) withUnlistedLocks(syncStateReader.read(), allWallets) else null
        val filtered = applyBalancedFilter(allWallets, ctx.liveActiveWalletId(), ctx.network, syncRead = syncRead)
        val newSet = filtered.map { it.walletId }.toSet()

        if (newSet == lastBalancedEligibleSet) return

        logger.i(
            TAG,
            "BALANCED set changed (was=$lastBalancedEligibleSet, now=$newSet): re-registering"
        )
        try {
            registerAllWalletScripts(ctx, onlyIfBalancedSetChanged = true)
        } catch (e: ActiveWalletChangedException) {
            // The switch's own registration supersedes this one.
            logger.d(TAG, "BALANCED re-registration skipped: ${e.message}")
        }
    }

    /**
     * The registry's wallets this registration considers, most recently
     * active first: those [SyncContext.includeWallet] keeps, plus any wallet
     * [SyncContext.syncModeOverride] names. Runs before the BALANCED filter
     * and the cap.
     */
    private suspend fun includedWallets(ctx: SyncContext): List<WalletRecord> =
        walletRegistry.allWallets()
            .filter { ctx.includeWallet(it.walletId) || ctx.syncModeOverride(it.walletId) != null }
            .sortedByDescending { it.lastActiveAt }

    /**
     * Register lock scripts for ALL wallets with the light client
     * simultaneously. Used when SyncStrategy is ALL_WALLETS or BALANCED.
     *
     * Capped at the [MAX_CONCURRENT_WALLET_SCRIPTS] most-recently-active
     * wallets to bound resource usage.
     *
     * The node and tip waits run first, outside the registration lock.
     * Everything the set is computed from (wallets, strategy, active wallet,
     * BALANCED filter, saved progress, sync prefs, candidates) is read under
     * the lock, so a registration that queued behind another applies a set
     * computed after that one landed, never a stale one (#539).
     */
    suspend fun registerAllWalletScripts(
        ctx: SyncContext,
        // maybeReregisterBalanced: skip when the set computed under the lock
        // equals the one that last landed (another registration got there).
        onlyIfBalancedSetChanged: Boolean = false,
    ) = withContext(queryContext) {
        // Force IO dispatcher for the whole body — JNI calls (nativeGetTipHeader,
        // nativeSetScripts via setScriptsAndRecord) block the UI thread otherwise.
        // Symptom #109: adding the 3rd wallet (which triggers a re-registration
        // of all scripts) flashed the screen white because the caller chain ran
        // on viewModelScope.launch (Main) and the JNI round-trip blocked Main
        // long enough for Android to render a blank surface.
        if (!ctx.awaitNodeReady()) {
            throw Exception("Node initialization failed")
        }

        val tipHeight = awaitTipHeight()

        logger.d(TAG, "Registering wallet scripts with light client (waiting for the registration lock)")
        withRegistrationLock {
            registerAllWalletScriptsLocked(ctx, tipHeight, onlyIfBalancedSetChanged)
        }
    }

    /**
     * Bounded tip-wait: awaitNodeReady() only guarantees init success, not
     * that a tip header has arrived from peers. On a fresh wallet boot the
     * light client can be up but tip is still null for several seconds
     * while it handshakes with peers. If we read tipHeight = 0 in that
     * window, toFromBlock(NEW_WALLET, ...) falls back to the hardcoded
     * mainnet checkpoint (~18.3M from the v1.6.0 cut), which by 2026-05
     * is hundreds of thousands of blocks stale, so the user perceives a
     * "syncing from a million blocks ago" experience instead of the
     * instant sync NEW_WALLET should deliver.
     *
     * Poll the tip header for up to TIP_WAIT_BUDGET_MS before computing
     * fromBlock; if the budget expires we still fall through to the
     * checkpoint path so the wallet doesn't hang waiting for peers.
     * matt (Telegram, 2026-05-28) reported the symptom.
     *
     * Never called under [registrationMutex] (#539).
     */
    private suspend fun awaitTipHeight(): Long {
        val tipDeadline = clock.nowMs() + TIP_WAIT_BUDGET_MS
        var tipHeight = 0L
        var tipPolls = 0
        while (clock.nowMs() < tipDeadline) {
            val tipStr = getTipHeaderRaw()
            if (tipStr != null) {
                val parsed = runCatching {
                    json.decodeFromString<JniHeaderView>(tipStr)
                        .number.removePrefix("0x").toLong(16)
                }.getOrNull() ?: 0L
                if (parsed > 0L) {
                    tipHeight = parsed
                    break
                }
            }
            tipPolls++
            delay(TIP_WAIT_POLL_MS)
        }
        if (tipHeight == 0L) {
            logger.w(
                TAG,
                "tip header still null after ${TIP_WAIT_BUDGET_MS}ms ($tipPolls polls); " +
                    "falling back to checkpoint. fromBlock may be stale."
            )
        } else if (tipPolls > 0) {
            logger.i(TAG, "tip resolved after $tipPolls poll(s): $tipHeight")
        }
        return tipHeight
    }

    private suspend fun LockedRegistration.registerAllWalletScriptsLocked(
        ctx: SyncContext,
        tipHeight: Long,
        onlyIfBalancedSetChanged: Boolean,
    ) {
        // The wallet the user is on now is the one the filter and the cap
        // must keep; read under the lock.
        val activeWalletId = ctx.liveActiveWalletId()
        if (ctx.skipIfActiveRegistered && registeredActiveWalletId == activeWalletId) {
            logger.d(TAG, "registerAllWalletScripts: active wallet already registered, skipping")
            return
        }

        val allWallets = includedWallets(ctx)
        val strategy = syncPreferences.getSyncStrategy()

        // Sync diet step 3c: ONE fresh sync record read for this pass (every
        // registered script in one call, plus one read per wallet it does not
        // list), under the lock, for both the BALANCED filter and the resume
        // starts below. A failed read falls back everywhere.
        val syncRead = withUnlistedLocks(
            syncStateReader.read(),
            allWallets.filter { ctx.syncModeOverride(it.walletId) == null },
        )

        // Step 1: BALANCED filter runs BEFORE the cap (Q2=A in design).
        val candidateWallets = when (strategy) {
            SyncStrategy.BALANCED -> applyBalancedFilter(
                allWallets, activeWalletId, ctx.network, progressOf = ctx.getWalletSyncBlock,
                syncRead = syncRead,
                useRecordFor = { id -> ctx.syncModeOverride(id) == null },
            )
            else -> allWallets
        }
        if (onlyIfBalancedSetChanged && strategy == SyncStrategy.BALANCED &&
            candidateWallets.map { it.walletId }.toSet() == lastBalancedEligibleSet
        ) {
            logger.d(TAG, "BALANCED set already registered, skipping re-registration")
            return
        }
        // Step 2: Cap (unchanged behavior for ALL_WALLETS). The active wallet
        // goes first so the cap can never drop it, whatever its lastActiveAt
        // (stable sort: the rest keep their recency order).
        val wallets = candidateWallets
            .sortedByDescending { it.walletId == activeWalletId }
            .take(MAX_CONCURRENT_WALLET_SCRIPTS)
        if (candidateWallets.size > wallets.size) {
            val keptIds = wallets.map { it.walletId }.toSet()
            val droppedIds = candidateWallets.map { it.walletId }.filterNot { it in keptIds }
            logger.i(
                TAG,
                "${strategy.name}: syncing top-${wallets.size} of ${candidateWallets.size} wallets " +
                    "(dropped: $droppedIds)"
            )
        }

        // Per-wallet lock-script recovery. Address-only path — V2 wallets
        // boot without a BiometricPrompt (#213 sub-PR 5). The cached
        // WalletEntity already has the address; AddressUtils.decode
        // round-trips to the exact same Script.
        // One get_scripts read for both the unseeded flags and the cursors.
        val registered = registeredScripts()
        val unseeded = registered.unseeded
        val cursors = registered.lockCursors
        val perWallet = coroutineScope {
            wallets.map { wallet ->
                async(queryContext) {
                    val lockScript = try {
                        WalletDerivation.lockScriptFromAddress(
                            wallet.testnetAddress.ifBlank { wallet.mainnetAddress }
                        )
                    } catch (e: Exception) {
                        logger.w(TAG, "Cannot decode address for wallet ${wallet.walletId}, skipping", e)
                        return@async null
                    }

                    // The wallet's sync mode + custom height: a resync passes
                    // its new choice through the context instead of writing
                    // the prefs before the set lands (#431).
                    val (syncMode, customHeight) = ctx.syncModeOverride(wallet.walletId)
                        ?: (syncPreferences.getSyncMode(walletId = wallet.walletId) to
                            syncPreferences.getCustomBlockHeight(walletId = wallet.walletId))
                    // Resume from saved per-wallet progress, or calculate from sync mode if first sync.
                    // An unseeded script (see unseededScripts) registers from the
                    // wallet's own start, never the tip.
                    val unseededCursor = unseeded[lockScript]
                    val savedBlock = if (unseededCursor != null) {
                        val mode = if (syncMode == SyncMode.FULL_HISTORY) 0L
                            else historicalStartBlock(syncMode, customHeight, tipHeight, ctx.network)
                        unseededOwnStart(wallet.walletId, ctx.network, mode, unseededCursor)
                    } else {
                        val saved = ctx.getWalletSyncBlock(wallet.walletId)
                        if (ctx.syncModeOverride(wallet.walletId) != null) {
                            // The user's new start is exact; the record does not apply.
                            saved
                        } else {
                            // A resuming wallet: the proven sync record (lower of
                            // synced_to and the cursor) beats the saved point,
                            // which a row-deleting rewind leaves too high.
                            val today = if (saved > 0) saved
                                else historicalStartBlock(syncMode, customHeight, tipHeight, ctx.network)
                            registrationStarts.start(
                                wallet.walletId, lockScript.args, syncRead, cursors[lockScript], saved, today,
                            )
                        }
                    }
                    val blockNum: String
                    if (savedBlock > 0) {
                        blockNum = savedBlock.toString()
                    } else {
                        // Same guards as registerAccount: a start past the tip
                        // (e.g. a CUSTOM height above it) resets to the RECENT
                        // window, and 0 outside FULL_HISTORY uses the checkpoint.
                        blockNum = historicalStartBlock(syncMode, customHeight, tipHeight, ctx.network).toString()
                    }
                    val blockNumberHex = "0x${blockNum.toLongOrNull()?.toString(16) ?: "0"}"

                    val own = wallet.walletId to JniScriptStatus(
                        script = lockScript,
                        scriptType = "lock",
                        blockNumber = blockNumberHex,
                    )

                    // #82 phase 2: register PENDING sub-account discovery
                    // candidates alongside their parent so the filter sync
                    // covers them. See [pendingCandidateStatuses].
                    // #382 P1: candidates get their own HISTORICAL start —
                    // inheriting the parent's resume height registered them
                    // at ~tip on synced wallets, where a scan finds nothing.
                    val candidateHex = "0x" + candidateScanStart(
                        historicalStartBlock(syncMode, customHeight, tipHeight, ctx.network),
                        earliestCachedTxBlock(wallet.walletId, ctx.network.name),
                        tipHeight,
                    ).toString(16)
                    val candidates =
                        pendingCandidateStatuses(wallet.walletId, lockScript, candidateHex, ctx.network)
                    Triple(wallet.walletId, own, candidates)
                }
            }.awaitAll().filterNotNull()
        }

        val registrations = perWallet.flatMap { it.third }
        val pairs = perWallet.flatMap { (_, own, candidates) ->
            listOf(own) + candidates.map { "" to it.status }
        }

        if (pairs.isEmpty()) {
            logger.w(TAG, "registerAllWalletScripts: no scripts to register")
            return
        }

        val scriptStatuses = pairs.map { it.second }
        val walletIds = pairs.map { it.first }
        // The wallets whose own script is in this set, and the block each
        // registers from, for [SyncContext.onLandedSet].
        val ownStartBlocks = perWallet.mapNotNull { (_, own, _) ->
            own.second.blockNumber.removePrefix("0x").toLongOrNull(16)?.let { own.first to it }
        }.toMap()
        val ownWalletIds = perWallet.map { it.first }.filter { it.isNotEmpty() }.toSet()
        // A wallet named by syncModeOverride is the user's explicit new sync
        // start (a resync, or iOS's mode choice): the only light start this
        // registration may raise.
        val exactStartWalletIds = ownWalletIds.filter { ctx.syncModeOverride(it) != null }.toSet()
        logger.d(TAG, "Setting ${scriptStatuses.size} wallet scripts on the light client")
        var landed = false
        try {
            // A set computed for one active wallet must not land after a
            // switch to another (#431); the switch's own registration stands.
            if (ctx.liveActiveWalletId() != activeWalletId) throw ActiveWalletChangedException()
            ctx.beforeSetScripts()
            val ok = setScriptsLocked(
                scriptStatuses, walletIds, CMD_SET_SCRIPTS_ALL, ctx.network,
                forActiveWallet = activeWalletId,
                requireActiveInLandedSet = ctx.requireActiveInLandedSet,
                exactStartWalletIds = exactStartWalletIds,
                // At the moment the set lands, before any bookkeeping write
                // that may throw or be cancelled (#539).
                onLanded = {
                    landed = true
                    ctx.onScriptsRegistered()
                    ctx.onLandedSet(ownWalletIds, ownStartBlocks)
                },
                onReported = { reported ->
                    ctx.onEffectiveStarts(
                        perWallet.mapNotNull { (_, own, _) ->
                            ownStartBlocks[own.first]?.let { requested ->
                                own.first to effectiveRegisteredStart(requested, reported?.get(own.second.script.args))
                            }
                        }.toMap()
                    )
                },
            )
            if (!ok) throw Exception("Failed to set scripts for all wallets")
        } finally {
            // Still under the lock: no other registration or poll write can
            // see what beforeSetScripts wrote before it is undone (#539).
            if (!landed) withContext(NonCancellable) { ctx.onSetScriptsNotLanded() }
            // And what a landed set's caller must replace is replaced before
            // anything else can read it, even when the bookkeeping threw.
            if (landed) withContext(NonCancellable) { ctx.afterLandedLocked() }
        }
        // Only a set that actually landed defines the eligible set the next
        // maybeReregisterBalanced compares against.
        if (strategy == SyncStrategy.BALANCED) {
            lastBalancedEligibleSet = candidateWallets.map { it.walletId }.toSet()
        }

        // #382: persist each candidate's scan-from block so the reconciler's
        // EMPTY coverage gate can actually pass (it is inert at 0).
        recordCandidateRegistrations(registrations)
    }

    companion object {
        private const val TAG = "SyncCoordinator"

        /**
         * The `setScripts` command codes, as documented on
         * [LightClientApi.setScripts]: ALL replaces the registered set,
         * PARTIAL merges into it. Same values as the Android JNI object's
         * `LightClientNative.CMD_SET_SCRIPTS_*`, which `commonMain` cannot
         * see; the app still uses its own copies at its own call sites.
         */
        const val CMD_SET_SCRIPTS_ALL = 0
        const val CMD_SET_SCRIPTS_PARTIAL = 1

        /**
         * Upper bound for wallets synced simultaneously under ALL_WALLETS.
         * Wallets beyond this are dropped by `lastActiveAt` descending; the
         * dropped ids are logged so support can diagnose "why isn't wallet X
         * syncing".
         */
        private const val MAX_CONCURRENT_WALLET_SCRIPTS = 3

        /**
         * Source: Neuron's THRESHOLD_BLOCK_NUMBER_IN_DIFF_WALLET, validated in
         * production for years. Wallets lagging the max-progress wallet by
         * more than this are dropped from the registered script set (BALANCED
         * strategy) until the leader's tail catches up.
         * https://github.com/nervosnetwork/neuron/blob/develop/packages/neuron-wallet/src/block-sync-renderer/sync/light-synchronizer.ts#L22
         */
        const val BALANCED_LAG_THRESHOLD = 100_000L

        /**
         * PENDING discovery candidates registered per parent per cycle (#82).
         * Each registered script adds filter-sync work in the light client,
         * so scan the low indices first — sub-accounts are created
         * contiguously from 1, so the first few cover real usage.
         */
        private const val MAX_CANDIDATE_SCRIPTS_PER_PARENT = 5

        /**
         * How long to wait for a non-null tip header before falling back to
         * the hardcoded checkpoint when computing NEW_WALLET fromBlock.
         * 5s covers the typical peer-handshake window on a fresh wallet
         * boot without blocking the user noticeably if peers are slow.
         */
        private const val TIP_WAIT_BUDGET_MS = 5_000L
        private const val TIP_WAIT_POLL_MS = 200L
    }
}
