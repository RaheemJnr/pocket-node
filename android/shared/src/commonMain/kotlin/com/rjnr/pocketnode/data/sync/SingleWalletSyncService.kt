package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.SyncPreferences
import com.rjnr.pocketnode.core.prefs.SyncStrategy
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.ActiveWalletChangedException
import com.rjnr.pocketnode.data.gateway.StalePollException
import com.rjnr.pocketnode.data.gateway.SyncCoordinator
import com.rjnr.pocketnode.data.gateway.SyncPollSource
import com.rjnr.pocketnode.data.gateway.SyncProgress
import com.rjnr.pocketnode.data.gateway.models.AccountStatusResponse
import com.rjnr.pocketnode.data.gateway.models.JniScriptStatus
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.gateway.models.getCheckpoint
import com.rjnr.pocketnode.data.storage.SyncProgressRecord
import com.rjnr.pocketnode.data.storage.SyncProgressStartStore
import com.rjnr.pocketnode.data.storage.SyncProgressStore
import com.rjnr.pocketnode.data.storage.SyncStartStore
import com.rjnr.pocketnode.data.storage.SyncWalletDirectory
import com.rjnr.pocketnode.data.storage.WalletRecord
import com.rjnr.pocketnode.data.sync.state.SyncStateCheckInputs
import com.rjnr.pocketnode.data.wallet.SubAccountReconciler
import com.rjnr.pocketnode.data.wallet.WalletDerivation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext

/**
 * The whole chain-sync surface for the iOS wallet list, in one object Swift
 * can drive: N wallets, one active.
 *
 * Android's equivalent is spread across `GatewayRepository`: `registerAccount`
 * for the first registration, `registerAllWalletScripts` for the later ones,
 * `onActiveWalletChanged` for the tracker resets and `getAccountStatus` for the
 * poll and its per-wallet progress fan-out. All of them are methods on a
 * repository that also owns balance, send and DAO state. This is the slice
 * that is only sync. The name predates the wallet list and is kept for now to
 * keep the change focused.
 *
 * ## The wallets
 *
 * Swift pushes the whole list and the active wallet through [setWallets] after
 * every read of `wallet.json`, the one place the list and the active id are
 * stored. The list lands in the shared [SyncWalletDirectory] (which the
 * coordinator and the ledger read too), the active wallet in one immutable
 * [ActiveSlot], so a switch is never read half done.
 *
 * Every registration goes through `SyncCoordinator.registerAllWalletScripts`,
 * never a one-script CMD_SET_SCRIPTS_ALL: ALL replaces the whole registered
 * set, so a one-script set would unregister every other wallet and every
 * discovery candidate. Only wallets with a stored sync mode take part (see
 * [makeContext]); one without is still waiting for the user to choose.
 *
 * ## Why it owns its scope
 *
 * Every other shared class takes the caller's [CoroutineScope]
 * ([SyncEngine.start] still does). Swift cannot construct one: `CoroutineScope`
 * is a Kotlin interface from a non-exported dependency, with no Swift-visible
 * factory. So this class creates the one the poll loop runs in, and [close]
 * cancels it. That makes the object's lifetime meaningful, which is why
 * `SyncService.swift` holds exactly one for the life of the app.
 *
 * [scopeContext] is where the poll loop runs. It defaults to
 * [Dispatchers.Default] for the same reason the rest of the shared core does:
 * `Dispatchers.IO` is JVM-only and invisible from `commonMain`.
 */
class SingleWalletSyncService(
    private val coordinator: SyncCoordinator,
    private val engine: SyncEngine,
    private val syncProgressStore: SyncProgressStore,
    private val directory: SyncWalletDirectory,
    private val syncPreferences: SyncPreferences,
    private val logger: Logger,
    private val clock: Clock = SystemClock,
    scopeContext: CoroutineContext = Dispatchers.Default,
    /**
     * Resolves PENDING sub-account discovery candidates after each poll's
     * progress write (the reconciler throttles itself to one pass per 30 s).
     * Null (the default) runs no discovery, which is every profile that
     * records no candidates.
     */
    private val reconciler: SubAccountReconciler? = null,
) {

    /**
     * The scope the poll loop runs in. `SupervisorJob` so one failed child
     * cannot take the loop down with it, matching the repository scope the
     * Android poll has always run in.
     */
    private val scope = CoroutineScope(SupervisorJob() + scopeContext)

    /** The wallets' start choices, read through their own seam (sync diet step 4). */
    private val startStore: SyncStartStore = SyncProgressStartStore(syncProgressStore)

    /** The active wallet: what the poll reports on and what registration keeps first. */
    data class ActiveSlot(
        val wallet: ActiveWallet,
        val walletId: String,
        val network: NetworkType,
    )

    /**
     * The active slot, the registration epoch and the registered flag as one
     * immutable value, changed only by compare-and-set ([transition]).
     *
     * [setWallets] runs on the caller's thread (the main thread on iOS) while
     * a landed set's [onLanded] runs on a worker under the registration lock,
     * and the two share no lock. Keeping the three together means no epoch
     * bump is lost, and the registered flag is always the one computed for the
     * slot it sits beside.
     */
    private class SlotState(
        val slot: ActiveSlot?,
        val epoch: Long,
        val registered: Boolean,
    )

    @OptIn(ExperimentalAtomicApi::class)
    private val state = AtomicReference(SlotState(slot = null, epoch = 0L, registered = false))

    /** The active wallet: one reference, so a reader never sees one wallet's id with another's address. */
    @OptIn(ExperimentalAtomicApi::class)
    private val activeSlot: ActiveSlot? get() = state.load().slot

    /**
     * Apply [change] to the current state with compare-and-set, retrying on a
     * concurrent change, then publish the registered flag of whatever state is
     * current. The publish re-checks the state after writing, so a writer that
     * read an older state never leaves its value as the last one.
     */
    @OptIn(ExperimentalAtomicApi::class)
    private inline fun transition(change: (SlotState) -> SlotState): SlotState {
        var next: SlotState
        while (true) {
            val current = state.load()
            next = change(current)
            if (state.compareAndSet(current, next)) break
        }
        while (true) {
            val current = state.load()
            _isRegistered.value = current.registered
            if (state.load() === current) break
        }
        return next
    }

    /**
     * The node-ready predicate the last registration was given, kept for the
     * poll's BALANCED re-evaluation, which has no caller to ask.
     */
    @Volatile
    private var lastNodeReady: (() -> Boolean)? = null

    /**
     * Bumped on every set that lands and on every switch of the active wallet.
     * A poll that read the chain state before either carries the old value and
     * is refused a write when it lands after it; see [recordProgress].
     *
     * `internal` rather than private, with [recordProgress], so the module's
     * own tests can stage that interleaving directly. Driving it through the
     * poll loop would need a suspension point between the chain read and the
     * store write that no test dispatcher can give: the two run in one
     * continuation chain.
     */
    @OptIn(ExperimentalAtomicApi::class)
    internal val registrationEpoch: Long get() = state.load().epoch

    private val _isRegistered = MutableStateFlow(false)

    /**
     * Whether the active wallet's script was in the last set that landed in
     * this process.
     *
     * The repository's own reading of the same flag: set when a registration
     * lands, not when the node confirms the script. The stricter,
     * node-confirmed reading is the `isRegistered` that
     * [SingleWalletSyncPollSource.statusFrom] derives on every poll.
     */
    val isRegistered: StateFlow<Boolean> = _isRegistered.asStateFlow()

    /** @see SyncEngine.syncProgress */
    val syncProgress: StateFlow<SyncProgress> get() = engine.syncProgress

    /** @see SyncEngine.tipFlow */
    val tipFlow: StateFlow<Long> get() = engine.tipFlow

    /**
     * Point the service at the wallet list and its active wallet.
     *
     * [wallets] is every wallet in `wallet.json`; [activeWallet] is the active
     * one's address and lock args on [network]. Cheap and idempotent, so the
     * caller can re-run it on every read of the list.
     *
     * Non-suspending and never throws: Swift calls it. A list the directory
     * refuses (a blank or duplicate id, an active id not in it) is logged and
     * changes nothing.
     *
     * @return [SetWalletsResult.REFUSED] when the list was refused and
     *   nothing changed; [SetWalletsResult.ACTIVE_CHANGED] when the active
     *   wallet changed (including the first call), in which case
     *   [isRegistered] is recomputed for the new wallet and the epoch is
     *   bumped, so a poll read for the old one writes and publishes nothing;
     *   otherwise [SetWalletsResult.SAME_ACTIVE].
     */
    fun setWallets(
        wallets: List<WalletRecord>,
        activeWallet: ActiveWallet,
        activeWalletId: String,
        network: NetworkType,
    ): SetWalletsResult {
        if (!directory.replace(wallets, activeWalletId)) {
            logger.w(TAG, "setWallets: refused a wallet list (${wallets.size} wallet(s)); keeping the previous one")
            return SetWalletsResult.REFUSED
        }
        val slot = ActiveSlot(activeWallet, activeWalletId, network)
        var changed = false
        transition { current ->
            changed = current.slot?.walletId != activeWalletId
            if (changed) {
                SlotState(slot, current.epoch + 1, coordinator.registeredActiveWalletId == activeWalletId)
            } else {
                SlotState(slot, current.epoch, current.registered)
            }
        }
        return if (changed) SetWalletsResult.ACTIVE_CHANGED else SetWalletsResult.SAME_ACTIVE
    }

    /**
     * Get the progress tracker ready for the active wallet, before its first
     * poll: reset it, seed it from the block the wallet's sync started at (its
     * `sync_progress` row, when there is one), then clear the derived state.
     * Android's `onActiveWalletChanged` does the same on a switch, so the
     * percentage is measured from this wallet's start, not the last one's
     * (so a switch never reuses the previous wallet's baseline).
     */
    @Throws(Throwable::class)
    suspend fun prepareActiveWallet() {
        val slot = activeSlot ?: return
        engine.resetTracker()
        val lightStart = startStore.get(slot.walletId, slot.network.name)
        // The light client's sync record when it is known, the start choice
        // otherwise (sync diet 3a).
        val start = engine.recordStarts.baselineStart(slot.walletId, slot.wallet.scriptArgs, lightStart) ?: 0L
        if (start > 0L) engine.seedStartHeight(start)
        engine.resetProgressState()
    }

    /**
     * The first block a restore hint may claim [walletId] was scanned from on
     * [network], given its saved [lightStart] (null with no row): the light
     * client's sync record when the record is known, the start choice
     * otherwise. A wallet not in the list, or a network other
     * than the active wallet's (the light client only runs one), answers
     * [lightStart]. Non-suspending and never throws: Swift calls it.
     */
    fun coverageStartFor(walletId: String, network: NetworkType, lightStart: Long?): Long? {
        val slot = activeSlot
        val args = when {
            slot == null || slot.network != network -> null
            slot.walletId == walletId -> slot.wallet.scriptArgs
            else -> directory.current().wallets.firstOrNull { it.walletId == walletId }?.let { wallet ->
                runCatching {
                    WalletDerivation.lockScriptFromAddress(wallet.testnetAddress.ifBlank { wallet.mainnetAddress }).args
                }.getOrNull()
            }
        }
        return engine.recordStarts.coverageStart(walletId, args, lightStart)
    }

    /**
     * The one registration context every path here builds.
     *
     * [modeOverride] is a (walletId, (mode, customHeight)) a fresh mode choice
     * registers that wallet with, from its mode's historical start rather than
     * its saved progress. Only wallets with a stored sync mode (or the
     * modeOverride's) take part: a wallet with none is waiting for the user to
     * choose, and registering it on the defaulted mode would skip its history.
     */
    private fun makeContext(
        slot: ActiveSlot,
        nodeReady: () -> Boolean,
        modeOverride: Pair<String, Pair<SyncMode, Long?>>? = null,
    ): SyncCoordinator.SyncContext {
        lastNodeReady = nodeReady
        val network = slot.network
        return SyncCoordinator.SyncContext(
            network = network,
            activeWalletId = slot.walletId,
            awaitNodeReady = { nodeReady() },
            getWalletSyncBlock = { id -> if (modeOverride?.first == id) 0L else savedBlockFor(id, network) },
            onScriptsRegistered = {},
            liveActiveWalletId = { activeSlot?.walletId ?: "" },
            syncModeOverride = { id -> modeOverride?.takeIf { it.first == id }?.second },
            includeWallet = { id -> syncPreferences.getSyncModeOrNull(null, id) != null },
            onLandedSet = { ids, _ -> onLanded(ids) },
            requireActiveInLandedSet = true,
        )
    }

    /**
     * What every landed set does: invalidate any poll read against the
     * previous set, and say whether the active wallet is in this one.
     */
    private fun onLanded(ids: Set<String>) {
        // The flag is decided for the slot this transition sees, never one a
        // concurrent switch has already replaced.
        transition { current ->
            SlotState(current.slot, current.epoch + 1, current.slot?.walletId in ids)
        }
    }

    /**
     * First registration of the active wallet: the user has just picked how
     * far back to sync.
     *
     * The single-wallet slice of `GatewayRepository.registerAccount` on its
     * `forceResync` branch, run through the coordinator's all-wallets
     * registration so the other wallets and the candidates stay registered.
     * This wallet registers from its mode's historical start; the others
     * resume from their saved progress.
     *
     * The preferences are written only once the light client has accepted a
     * set that carries this wallet, at the moment it lands, so a refused
     * registration leaves nothing behind claiming the wallet is set up. The
     * wallet's `sync_progress` row is then replaced with the new start in one
     * write, still under the registration lock: the old mode's progress no
     * longer describes anything, and leaving it would have the next launch
     * resume from where the PREVIOUS mode got to.
     *
     * [expectedWalletId] is the wallet the choice was made for. The choice
     * applies only while that wallet is active: it is compared with the
     * active wallet on entry and again under the registration lock right
     * before the set, so a switch at any point before the set lands answers
     * false and writes no preference.
     *
     * [nodeReady] is a plain (non-suspending) predicate because Swift cannot
     * pass a Kotlin `suspend` lambda. The caller polls its node state itself
     * before calling in, and this is the last-moment re-check.
     *
     * @return true when a set carrying this wallet landed while it was still
     *   the active one. False (a refused set, the wallet left out of the set,
     *   a switch to another wallet before the set) writes no preference. A
     *   failure after the set landed throws, as it always has.
     */
    @Throws(Throwable::class)
    suspend fun registerWallet(
        mode: SyncMode,
        customBlockHeight: Long?,
        expectedWalletId: String,
        nodeReady: () -> Boolean,
    ): Boolean {
        val slot = activeSlot ?: run {
            logger.w(TAG, "registerWallet: no active wallet")
            return false
        }
        if (slot.walletId != expectedWalletId) {
            logger.w(TAG, "registerWallet: the choice was for a wallet that is no longer active")
            return false
        }
        if (!nodeReady()) {
            logger.w(TAG, "registerWallet: node is not ready")
            return false
        }
        val target = slot.walletId
        val net = slot.network
        var landed = false
        var landedStart: Long? = null
        val ctx = makeContext(slot, nodeReady, target to (mode to customBlockHeight)).copy(
            // Under the lock, right before the set: a switch that landed
            // after the entry check (during the tip wait, say) aborts the
            // choice rather than registering it for a wallet that is no
            // longer the one on screen.
            beforeSetScripts = {
                if (activeSlot?.walletId != target) throw ActiveWalletChangedException()
            },
            onLandedSet = { ids, starts ->
                landed = true
                onLanded(ids)
                if (target in ids) {
                    // Written with a null network, which means "the currently
                    // selected one": the key the registration's own reads use.
                    syncPreferences.setSyncMode(mode, walletId = target)
                    if (mode == SyncMode.CUSTOM) {
                        syncPreferences.setCustomBlockHeight(customBlockHeight, walletId = target)
                    }
                    syncPreferences.setInitialSyncCompleted(true, walletId = target)
                    landedStart = starts[target]
                }
            },
            // The start the light client really runs from (it may clamp a later
            // request to an unfinished earlier scan), read back right after the
            // set landed and before any bookkeeping that can throw.
            onEffectiveStarts = { effective ->
                effective[target]?.let { landedStart = it }
            },
            afterLandedLocked = {
                // The coordinator's bookkeeping wrote the row through
                // `updateLightStart`, which deliberately keeps
                // `localSavedBlockNumber`. Right for a re-registration, wrong
                // for a new mode: replace the row in one write, the same thing
                // Android does by zeroing it first.
                landedStart?.let { start ->
                    syncProgressStore.upsert(
                        SyncProgressRecord(
                            walletId = target,
                            network = net.name,
                            lightStartBlockNumber = start,
                            localSavedBlockNumber = start,
                            updatedAt = clock.nowMs(),
                        )
                    )
                }
            },
        )
        logger.i(TAG, "registerWallet mode=$mode for the active wallet")
        try {
            coordinator.registerAllWalletScripts(ctx)
        } catch (e: ActiveWalletChangedException) {
            logger.d(TAG, "registerWallet superseded by a wallet switch")
            return false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A set that landed and then failed its bookkeeping is reported:
            // the light client runs the new mode. One that never landed
            // (refused) changed nothing, and answers false as it always has.
            if (landed) throw e
            logger.w(TAG, "registerWallet: the set did not land: ${e.message}")
            return false
        }
        val start = landedStart ?: run {
            logger.w(TAG, "registerWallet: the landed set did not carry the wallet")
            return false
        }

        // The percentage is measured from where this wallet started, not from
        // genesis, so the tracker is reset and re-seeded on the block just
        // registered. Without the seed the first sample anchors the maths to a
        // transient syncedToBlock=0 reading while the node warms up.
        if (activeSlot?.walletId == target) {
            engine.resetTracker()
            engine.seedStartHeight(start)
            engine.resetProgressState()
        }
        return true
    }

    /**
     * Second and later launches: re-register every wallet that has a stored
     * sync mode from what this device already synced.
     *
     * The resume block is each wallet's sync position by the one resume rule
     * (SyncPositions: the proven sync record, else the cursor, else the legacy
     * saved point the poll advances, see [recordProgress]). So this resumes
     * where the device actually got to, and a mode change is not quietly
     * undone by it.
     *
     * A switch of the active wallet while this was in flight makes it a quiet
     * no-op: the switch's own registration supersedes it. Other registration
     * failures throw; the caller has the UI to say so.
     */
    @Throws(Throwable::class)
    suspend fun reregisterFromSavedProgress(nodeReady: () -> Boolean) {
        val slot = activeSlot ?: run {
            logger.w(TAG, "reregisterFromSavedProgress: no active wallet")
            return
        }
        try {
            coordinator.registerAllWalletScripts(makeContext(slot, nodeReady))
        } catch (e: ActiveWalletChangedException) {
            logger.d(TAG, "re-registration superseded by a wallet switch")
        }
    }

    /**
     * Make sure the active wallet ends up registered, the port of Android's
     * `ensureActiveWalletRegistered` (#539): when the last set that landed was
     * not computed with this wallet in it (a superseded registration, or a
     * switch), register once more. A no-op when it already is, or when the
     * wallet has no stored sync mode yet. Never throws for a registration
     * failure; it logs it, and the next activation tries again.
     */
    @Throws(Throwable::class)
    suspend fun ensureActiveRegistered(nodeReady: () -> Boolean) {
        val slot = activeSlot ?: return
        if (coordinator.registeredActiveWalletId == slot.walletId) return
        if (syncPreferences.getSyncModeOrNull(null, slot.walletId) == null) return
        try {
            coordinator.registerAllWalletScripts(
                makeContext(slot, nodeReady).copy(skipIfActiveRegistered = true)
            )
        } catch (e: ActiveWalletChangedException) {
            logger.d(TAG, "ensureActiveRegistered superseded by a wallet switch")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "ensureActiveRegistered failed: ${e.message}")
        }
    }

    /**
     * Read the node's tip and publish it to [tipFlow], answering what was read.
     *
     * The fallback half of [com.rjnr.pocketnode.data.gateway.TipSource], which
     * [SingleWalletTipSource] delegates here: the watchdog's 15-second timer
     * has to be able to move the tip itself when poll events have stalled.
     * Degrades to 0 the way every other bridge read does rather than throwing.
     */
    suspend fun fetchAndPublishTip(): Long {
        val tip = runCatching { engine.readChainSyncState().tipNumber }
            .onFailure { logger.w(TAG, "fetchAndPublishTip: ${it.message}") }
            .getOrDefault(0L)
        engine.publishTip(tip)
        return tip
    }

    /**
     * The active wallet's id and network name, or null before one is set.
     *
     * The other half of [com.rjnr.pocketnode.data.gateway.TipSource]: the
     * watchdog needs to know whose `pending_broadcasts` rows to sweep, and
     * that is exactly what [setWallets] already recorded.
     */
    fun activeWalletAndNetworkOrNull(): Pair<String, String>? {
        val slot = activeSlot ?: return null
        if (slot.walletId.isEmpty()) return null
        return slot.walletId to slot.network.name
    }

    /**
     * The last block fully processed for [id], or 0 when nothing is recorded.
     * K4: remove legacy_saved. Only the BALANCED filter's legacy step reads it
     * now (through the context); resume starts come from SyncPositions.
     */
    private suspend fun savedBlockFor(id: String, network: NetworkType): Long =
        syncProgressStore.getAllForNetwork(network.name)
            .firstOrNull { it.walletId == id }
            ?.localSavedBlockNumber
            ?: 0L

    /**
     * The light client's live scan cursor for the lock script with `scriptArgs`
     * (case-insensitive), or null when it is not registered or the node cannot
     * answer. Used to start a discovered account where its own scan got to.
     */
    @Throws(Throwable::class)
    suspend fun scriptCursor(scriptArgs: String): Long? {
        val status = engine.readChainSyncState().scripts.firstOrNull {
            it.scriptType == "lock" && it.script.args.equals(scriptArgs, ignoreCase = true)
        } ?: return null
        return status.blockNumber.removePrefix("0x").toLongOrNull(16)
    }

    /** Start the sync poll. Idempotent: a second call while running does nothing. */
    fun startPolling() {
        engine.start(scope, progressRecordingSource)
    }

    /**
     * The poll: one chain read per tick, every registered wallet's progress
     * written back, then the active wallet's numbers.
     *
     * Android does the same inline in `GatewayRepository.getAccountStatus`.
     * Without the write-back `localSavedBlockNumber` never moves off the block
     * a wallet registered at, and every launch re-registers from there: the
     * sync appears to restart from scratch each time the app is opened.
     *
     * Under BALANCED, a tick that moved any wallet re-evaluates the eligible
     * set, after the registration lock is released (the re-registration takes
     * it itself), as Android does.
     */
    private val progressRecordingSource: SyncPollSource = object : SyncPollSource {

        override fun hasWalletInfo(): Boolean = activeSlot != null

        /**
         * The sync state shadow check's inputs: the same args-to-wallet
         * mapping and wallet filter as [recordProgressLocked], and the saved
         * progress for the active network. Read without the registration lock.
         */
        override suspend fun syncStateCheckInputs(): SyncStateCheckInputs? {
            val network = activeSlot?.network ?: return null
            return SyncStateCheckInputs(
                walletIdForArgs = { args ->
                    (coordinator.getWalletIdForScript(args) ?: coordinator.getWalletIdForScript(args.lowercase()))
                        ?.takeIf { it.isNotEmpty() && directory.contains(it) }
                },
                progress = syncProgressStore.getAllForNetwork(network.name),
            )
        }

        override suspend fun getAccountStatus(): Result<AccountStatusResponse> = runCatching {
            val slot = activeSlot ?: throw Exception("No wallet")
            // Captured before the read, not after: the point is to notice a
            // registration or a switch that happened while this poll was in
            // flight.
            val epoch = registrationEpoch
            val state = engine.readChainSyncState()
            val moved = recordProgressOrNull(state.scripts, epoch)
            // A switch or a landed set while the chain was read: these
            // numbers belong to the previous slot or range. No sample, no
            // publish; the next tick reads against the current one.
            if (activeSlot != slot || registrationEpoch != epoch) throw StalePollException()
            // Skipped, like the progress write, while a registration holds
            // the lock (moved == null): its scripts are mid-change.
            if (moved != null) reconcileCandidates(state)
            if (moved == true && syncPreferences.getSyncStrategy() == SyncStrategy.BALANCED) {
                lastNodeReady?.let { nodeReady ->
                    try {
                        coordinator.maybeReregisterBalanced(makeContext(slot, nodeReady))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logger.w(TAG, "balanced: ${e.message}")
                    }
                }
            }
            SingleWalletSyncPollSource.statusFrom(engine, state, slot.wallet)
        }
    }

    /**
     * Advance each registered wallet's saved progress to the block the light
     * client reports for its script, where that is ahead.
     *
     * The script's wallet comes from the coordinator's args map (the exact
     * args, then their lowercase form). Discovery candidates (registered with
     * an empty id) and wallets no longer in the list are skipped, so no row is
     * ever created for something that is not a wallet.
     *
     * The higher-only guard and the update-then-upsert order are both
     * Android's. Higher-only because the light client can report a lower block
     * for a script mid-rescan, and rewriting the row with it would throw away
     * real progress. Update-then-upsert because the atomic statement preserves
     * a `lightStartBlockNumber` written by a registration landing beside this
     * write.
     *
     * [epoch] is the registration generation the poll was read against. A
     * mismatch means a set landed (or the active wallet changed) in between,
     * so these blocks belong to a range that no longer applies and none is
     * written: the higher-only guard would make it permanent.
     *
     * @return whether any row moved. False when a registration holds the lock:
     *   the poll never queues behind one (#539), it skips the tick.
     */
    internal suspend fun recordProgress(scripts: List<JniScriptStatus>, epoch: Long): Boolean =
        recordProgressOrNull(scripts, epoch) ?: false

    /** [recordProgress], with null (not false) when a registration held the lock and nothing was attempted. */
    private suspend fun recordProgressOrNull(scripts: List<JniScriptStatus>, epoch: Long): Boolean? {
        // tryLock, never a queue. Holding the lock across the read and the
        // writes is what makes the epoch check hold: no registration can land
        // between the check and the writes.
        val ran = coordinator.tryWithRegistrationLock { recordProgressLocked(scripts, epoch) }
        if (ran == null) {
            logger.d(TAG, "a registration holds the lock; skipping this poll's progress write")
        }
        return ran
    }

    /**
     * Hands the poll's per-script scan heights and the tip to the discovery
     * reconciler. Never allowed to break the poll: a failure is logged and the
     * tick goes on, as Android's inline call does.
     */
    private suspend fun reconcileCandidates(state: ChainSyncState) {
        val reconciler = reconciler ?: return
        try {
            reconciler.reconcile(
                scannedByArgs = state.scripts.associate { s ->
                    s.script.args to (s.blockNumber.removePrefix("0x").toLongOrNull(16) ?: 0L)
                },
                tipHeight = state.tipNumber,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "Sub-account candidate reconcile failed (non-fatal): ${e.message}")
        }
    }

    private suspend fun recordProgressLocked(scripts: List<JniScriptStatus>, epoch: Long): Boolean {
        if (epoch != registrationEpoch) {
            logger.d(TAG, "dropping a poll from before the last registration")
            return false
        }
        val network = activeSlot?.network ?: return false
        if (scripts.isEmpty()) return false
        val saved = syncProgressStore.getAllForNetwork(network.name)
            .associate { it.walletId to it.localSavedBlockNumber }
            .toMutableMap()
        val now = clock.nowMs()
        var moved = false
        for (status in scripts) {
            val args = status.script.args
            val id = coordinator.getWalletIdForScript(args)
                ?: coordinator.getWalletIdForScript(args.lowercase())
                ?: continue
            if (id.isEmpty() || !directory.contains(id)) continue
            // Parsed exactly the way `SyncEngine.computeStatus` derives the
            // script's block, so the active wallet's saved value is the
            // number the poll reports.
            val block = status.blockNumber.removePrefix("0x").toLongOrNull(16) ?: 0L
            if (block <= 0L || block <= (saved[id] ?: 0L)) continue

            val updated = syncProgressStore.updateLocalSaved(id, network.name, block, now)
            if (updated == 0) {
                syncProgressStore.upsert(
                    SyncProgressRecord(
                        walletId = id,
                        network = network.name,
                        lightStartBlockNumber = block,
                        localSavedBlockNumber = block,
                        updatedAt = now,
                    )
                )
            }
            saved[id] = block
            moved = true
        }
        return moved
    }

    /**
     * Forget every wallet, for the iOS erase (Forgot PIN): the wallets this
     * service was pointed at are gone, and nothing about them may be polled,
     * registered or written again.
     *
     * In order: the poll stops; the active slot is cleared and the epoch
     * bumped (so a poll or a registration read before this writes nothing);
     * the directory is emptied and [isRegistered] goes false. Then, best
     * effort, the light client's registered scripts are dropped through
     * [SyncCoordinator.unregisterAll] when [nodeReady] says the node can take
     * a set. The next [setWallets] is a first activation.
     *
     * Android never calls it. Never throws for a refused set.
     */
    @Throws(Throwable::class)
    suspend fun clearWallets(nodeReady: () -> Boolean): Boolean {
        stopPolling()
        transition { current -> SlotState(slot = null, epoch = current.epoch + 1, registered = false) }
        directory.clear()
        _isRegistered.value = false
        lastNodeReady = null
        return try {
            coordinator.unregisterAll(nodeReady)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "clearWallets: unregistering failed: ${e.message}")
            false
        }
    }

    /**
     * The light client may still hold an erased wallet's scripts (an erase
     * while its node was down, or on the other network). Called by iOS when
     * the node is ready and that is still pending; answers whether the
     * registered set is now clean.
     *
     * With an active wallet and some wallet that has a sync mode, the normal
     * CMD_SET_SCRIPTS_ALL registration replaces the whole set: CLEARED once
     * one carrying the active wallet has landed, PENDING before. Otherwise
     * nothing would ever register a set, so an empty CMD_SET_SCRIPTS_ALL is
     * sent: CLEARED only when it landed. Android never calls it.
     */
    @Throws(Throwable::class)
    suspend fun settleScriptClear(nodeReady: () -> Boolean): ScriptClearOutcome {
        val slot = activeSlot
        if (slot != null && anyWalletHasMode()) {
            return if (coordinator.registeredActiveWalletId == slot.walletId) {
                ScriptClearOutcome.CLEARED
            } else {
                ScriptClearOutcome.PENDING
            }
        }
        val landed = try {
            // Decided again under the registration lock: a first registration
            // that landed while this waited for the lock must not be emptied.
            coordinator.unregisterAll(nodeReady) {
                val active = activeSlot?.walletId
                val registered = active != null && coordinator.registeredActiveWalletId == active
                !registered && !anyWalletHasMode()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(TAG, "settleScriptClear: the empty set did not land: ${e.message}")
            false
        }
        return if (landed) ScriptClearOutcome.CLEARED else ScriptClearOutcome.PENDING
    }

    private fun anyWalletHasMode(): Boolean =
        directory.current().wallets.any { syncPreferences.getSyncModeOrNull(null, it.walletId) != null }

    /** Stop the sync poll and clear the derived progress state. */
    fun stopPolling() {
        engine.stop()
    }

    /**
     * Release the scope. Terminal: [startPolling] afterwards launches into a
     * cancelled scope and the loop never runs.
     */
    fun close() {
        stopPolling()
        scope.cancel()
    }

    companion object {
        private const val TAG = "SingleWalletSyncService"
    }
}

/** What [SingleWalletSyncService.settleScriptClear] found. */
enum class ScriptClearOutcome {
    /** The light client's registered set holds no erased wallet's script. */
    CLEARED,

    /** Not yet: the node was not ready, the set did not land, or a registration is still to land. */
    PENDING,
}

/** What [SingleWalletSyncService.setWallets] did with a wallet list. */
enum class SetWalletsResult {
    /** The list was refused (a blank or duplicate id, an active id not in it); nothing changed. */
    REFUSED,

    /** Accepted; the active wallet is the one it was. */
    SAME_ACTIVE,

    /** Accepted, and the active wallet changed (or was set for the first time). */
    ACTIVE_CHANGED,
}

/**
 * The two safety clamps [SingleWalletSyncService.registerWallet] applies to the
 * block [toFromBlock][com.rjnr.pocketnode.data.gateway.models.toFromBlock]
 * calculated, the same pair `GatewayRepository.registerAccount` applies on
 * Android.
 *
 * A height above the tip would register a filter that can never match, and is
 * reachable from the sync sheet's custom-height field; it falls back to the
 * last 200,000 blocks. A height of zero on a mode that did not ask for genesis
 * means the tip was still unknown, and the network's checkpoint is a far better
 * guess than block 0.
 *
 * Top-level and public so both platforms can assert the rule directly rather
 * than through a registration: the iOS parity suite
 * (`ios/PocketNodeTests/Parity/M3ParityTests.swift`) calls this, and
 * `M3ParityFixtures` records the table both sides check.
 */
fun clampStartBlock(
    calculated: Long,
    mode: SyncMode,
    tipHeight: Long,
    network: NetworkType,
): Long {
    val checkpoint = getCheckpoint(network)
    return when {
        tipHeight > 0 && calculated > tipHeight -> (tipHeight - 200_000L).coerceAtLeast(0L)
        calculated == 0L && mode != SyncMode.FULL_HISTORY && checkpoint > 0L -> checkpoint
        else -> calculated
    }
}
