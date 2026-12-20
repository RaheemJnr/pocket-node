package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.SyncPreferences
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.SystemClock
import com.rjnr.pocketnode.data.gateway.models.AccountStatusResponse
import com.rjnr.pocketnode.data.sync.contract.SyncProgressTracker
import com.rjnr.pocketnode.data.sync.state.SyncStateCheckInputs
import com.rjnr.pocketnode.data.sync.state.SyncStateShadowCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

data class SyncProgress(
    val isSyncing: Boolean = false,
    val syncedToBlock: Long = 0L,
    val tipBlockNumber: Long = 0L,
    val percentage: Double = 0.0,
    // English, for logs and the Android notification; a platform can word the
    // estimate itself from [etaSeconds] (null while it is still being worked out).
    val etaDisplay: String = "",
    val etaSeconds: Long? = null,
    val justReachedTip: Boolean = false,
    val firstCatchingUpAtMs: Long? = null
)

/**
 * Edge-trigger first-time tracking for the "catching up" state.
 *
 * - When `catching` flips false→true, returns `nowMs` (start of the run).
 * - While `catching` stays true, returns `prev` unchanged.
 * - When `catching` is false, returns null.
 */
fun computeFirstCatchingUpAtMs(prev: Long?, catching: Boolean, nowMs: Long): Long? = when {
    !catching -> null
    prev == null -> nowMs
    else -> prev
}

/**
 * What the poll loop needs from [GatewayRepository], narrowed to two calls so
 * [SyncPoller] carries no dependency back on the repository. The repository
 * implements this and hands `this` to [SyncPoller.start].
 */
interface SyncPollSource {
    /** True once a wallet is loaded into repository state (decrypted, unlocked). */
    fun hasWalletInfo(): Boolean

    /** Tip + per-script sync state for the active wallet. */
    suspend fun getAccountStatus(): Result<AccountStatusResponse>

    /**
     * The wallet matching and saved progress the sync state shadow check
     * compares against (logs only). Null, the default, runs no check.
     */
    suspend fun syncStateCheckInputs(): SyncStateCheckInputs? = null
}

/**
 * A [SyncPollSource] failure meaning "this tick's reading no longer applies":
 * the active wallet changed, or a registration landed, while it was being
 * read. [SyncPoller] takes no sample and publishes nothing for it, and does
 * not log it as an error. Android's repository never returns it.
 */
class StalePollException : Exception("Poll reading superseded by a wallet switch or a registration")

/**
 * Centralized sync polling extracted from [GatewayRepository] (#460 part 2).
 *
 * Owns the whole "how far along is this wallet" surface:
 *
 *  1. the polling job and its 5s (catching up) / 10s (synced) cadence;
 *  2. the [SyncProgressTracker] samples behind the percentage and ETA,
 *     including the wallet-switch reset/seed hooks;
 *  3. the derived [syncProgress] state — the `justReachedTip` edge, the
 *     `firstCatchingUpAtMs` coachmark grace tracker (#90) and the throttled
 *     `lastSyncedAt` pref write (#286);
 *  4. the monotonic [tipFlow] that `BroadcastWatchdog` wakes on.
 *
 * Coroutine semantics are unchanged from the repository: [start] takes the
 * caller's [CoroutineScope] and launches the loop there, so the loop still
 * runs under the repository's `SupervisorJob + Dispatchers.IO +
 * CoroutineExceptionHandler` scope and dies with it. Nothing here creates a
 * scope of its own.
 *
 * No dependency back on [GatewayRepository]; the repository forwards its
 * public sync API here so ViewModels and tests are unchanged. Lives in
 * `commonMain` (no Hilt annotations, per D0 in docs/IOS_M1_DESIGN.md): Android
 * gets it as a `@Singleton` from `SyncEngine`, which `SharedModule` provides,
 * and iOS constructs the same engine by hand.
 *
 * [clock] is the wall clock behind the `lastSyncedAt` throttle and the
 * `firstCatchingUpAtMs` edge; it was `System.currentTimeMillis()` before the
 * move and [SystemClock] answers the same value.
 */
class SyncPoller(
    private val syncPreferences: SyncPreferences,
    private val logger: Logger,
    private val clock: Clock = SystemClock,
    /**
     * Compares the light client's sync record with the app's values and
     * logs disagreements (sync diet step 2b). Null runs none. See
     * [maybeCheckSyncState] for when it runs.
     */
    private val syncStateCheck: SyncStateShadowCheck? = null,
) {

    private val _tipFlow = MutableStateFlow(0L)
    val tipFlow: StateFlow<Long> = _tipFlow.asStateFlow()

    /**
     * Publish a fresh tip to [tipFlow]. Monotonic — older tips are ignored
     * (light-client tip events can interleave). Public-by-package so the
     * sync polling path and send path can both keep the flow warm without
     * exposing a setter to outside callers.
     */
    internal fun publishTip(n: Long) {
        if (n > _tipFlow.value) _tipFlow.value = n
    }

    // --- Sync progress tracking ---
    private val syncProgressTracker = SyncProgressTracker()
    private var syncPollingJob: Job? = null

    // Generation token bumped on every start/stop of sync polling. In-flight
    // getAccountStatus().onSuccess lambdas capture the generation at the start
    // of each iteration and refuse to write `firstCatchingUpAtMs` /
    // `_syncProgress` if it's stale — coroutine cancellation is cooperative,
    // so without this gate a successful HTTP response that returned just
    // before stopSyncPolling() could resurrect the cleared state. (#90)
    @Volatile
    private var syncPollingGeneration: Long = 0L
    private var wasSyncing = false
    // Process-lifetime edge-tracker for the first time the wallet entered
    // "catching up" (actively downloading blocks). Used by the HomeViewModel
    // coachmark grace timer (#90). Null whenever we are not catching up.
    private var firstCatchingUpAtMs: Long? = null
    private val _syncProgress = MutableStateFlow(SyncProgress())
    val syncProgress: StateFlow<SyncProgress> = _syncProgress.asStateFlow()

    // Throttle for the lastSyncedAt pref write in the sync poll (#286).
    @Volatile
    private var lastSyncedAtWrittenMs = 0L

    // The sync state shadow check: the last start (wall clock, set by start()
    // so the first check waits a full interval) and the one in flight.
    private var lastSyncStateCheckMs = 0L
    private var syncStateCheckJob: Job? = null

    /**
     * Drop the previous wallet's sync samples. Called on a wallet switch
     * before the new wallet's baseline is read.
     */
    fun resetTracker() = syncProgressTracker.reset()

    /** @see SyncProgressTracker.seedStartHeight */
    fun seedStartHeight(startBlock: Long) = syncProgressTracker.seedStartHeight(startBlock)

    /** Clear the derived progress state on a wallet switch. */
    fun resetProgressState() {
        wasSyncing = false
        firstCatchingUpAtMs = null
        _syncProgress.value = SyncProgress()
    }

    /** Percentage/ETA for an arbitrary tip, off the same sample window. */
    fun calculate(tipHeight: Long): SyncProgressTracker.ProgressInfo =
        syncProgressTracker.calculate(tipHeight)

    /**
     * Start centralized sync polling. Idempotent — does nothing if already running.
     * Polls getAccountStatus(), records samples, calculates progress, and emits to syncProgress flow.
     *
     * The loop is launched in [scope] — the repository's, not one owned here —
     * so cancelling that scope stops the poll.
     */
    fun start(scope: CoroutineScope, source: SyncPollSource) {
        if (syncPollingJob?.isActive == true) return

        val generation = ++syncPollingGeneration
        // No shadow check on the first tick: startup is the light client's
        // busiest moment, and the check is never urgent.
        lastSyncStateCheckMs = clock.nowMs()

        syncPollingJob = scope.launch {
            logger.d(TAG, "Starting centralized sync polling")
            while (true) {
                // Wrap each poll iteration so an exception (JNI panic-returned-
                // null, state mutation race, notification update failure)
                // doesn't kill the polling loop. Without this, one bad cycle
                // produces a permanently-stuck "Syncing..." UI even though
                // the scope's SupervisorJob keeps the process alive. The
                // catch logs and waits for the next cycle.
                try {
                    pollSyncOnce(generation, source)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e // honour structured concurrency
                } catch (e: Throwable) {
                    logger.e(TAG, "syncPoll iteration failed; continuing", e)
                }
                maybeCheckSyncState(this, source)
                // Synced cadence is 10s (was 30s): balance only refreshes off
                // this poll, so a confirmed incoming tx could lag up to ~30s
                // after "Synced" (#355/#356). The poll is cheap local JNI
                // (tip header + account status); 10s bounds the lag without
                // meaningful battery cost. Catch-up stays at 5s.
                val delayMs = if (_syncProgress.value.isSyncing) 5_000L else 10_000L
                delay(delayMs)
            }
        }
    }

    /**
     * Single sync-poll iteration extracted from [start] so the
     * while loop can wrap each call in a try-catch without losing the
     * generation-guard semantics. Any throwable inside this function logs
     * and returns; the loop continues on the next tick.
     */
    private suspend fun pollSyncOnce(generation: Long, source: SyncPollSource) {
        // Skip the iteration when no wallet is loaded into repo state.
        // Happens during normal lifecycle windows: lock screen (PIN not
        // entered), brief startup race before wallet decryption, after
        // session clear on background. Without this guard, getAccountStatus
        // throws "No wallet" on every poll and floods logcat with stack
        // traces that look like real errors.
        if (!source.hasWalletInfo()) {
            return
        }

        source.getAccountStatus()
                    .onSuccess { status ->
                        // Generation gate: refuse to publish state if stopSyncPolling()
                        // (or a fresh start) has bumped the generation since this
                        // iteration began. Prevents in-flight responses that returned
                        // just before cancel() from resurrecting cleared state.
                        if (generation != syncPollingGeneration) return@onSuccess

                        val syncedBlock = status.syncedToBlock.toLongOrNull() ?: 0L
                        val tipBlock = status.tipNumber.toLongOrNull() ?: 0L

                        // Diagnostic for the production sync-stall reports (#150).
                        // Logged once every poll cycle so support can see the
                        // delta between syncedBlock and tipBlock in logcat
                        // without enabling verbose JNI logging.
                        logger.i(
                            TAG,
                            "syncPoll synced=$syncedBlock tip=$tipBlock " +
                                "delta=${tipBlock - syncedBlock} progress=${status.syncProgress}"
                        )

                        syncProgressTracker.recordSample(syncedBlock, clock.nowMs())
                        val info = syncProgressTracker.calculate(tipBlock)

                        // Staleness pill input (#286): persist "last time we
                        // observed sync progress", throttled to ~1 write/min
                        // (the poll runs every 5-30s; pref churn is pointless).
                        val nowMs = clock.nowMs()
                        if (syncedBlock > 0 && nowMs - lastSyncedAtWrittenMs > 60_000L) {
                            lastSyncedAtWrittenMs = nowMs
                            syncPreferences.setLastSyncedAt(nowMs)
                        }

                        val justReachedTip = wasSyncing && info.isSynced
                        wasSyncing = !info.isSynced

                        // Edge-track first time we entered "catching up" (actively
                        // downloading blocks) so HomeViewModel can apply a grace
                        // period before showing the sync coachmark (#90).
                        val catching = !info.isSynced && info.percentage < 100
                        firstCatchingUpAtMs = computeFirstCatchingUpAtMs(
                            firstCatchingUpAtMs,
                            catching,
                            clock.nowMs()
                        )

                        _syncProgress.value = SyncProgress(
                            isSyncing = !info.isSynced,
                            syncedToBlock = syncedBlock,
                            tipBlockNumber = tipBlock,
                            percentage = info.percentage,
                            etaDisplay = info.etaDisplay,
                            etaSeconds = info.etaSeconds,
                            justReachedTip = justReachedTip,
                            firstCatchingUpAtMs = firstCatchingUpAtMs
                        )
                    }
                    .onFailure { e ->
                        if (e is StalePollException) {
                            logger.d(TAG, "Sync polling: skipped a superseded reading")
                        } else {
                            logger.e(TAG, "Sync polling: failed to get account status", e)
                        }
                    }
    }

    /**
     * Start the sync state shadow check beside the poll, at most once every
     * [SYNC_STATE_CHECK_INTERVAL_MS] by [clock] (the first one an interval
     * after [start]; a clock that went backwards runs it at once instead of
     * waiting for the clock to catch up), while a wallet is loaded and
     * no check is still running. It runs as a child of the poll loop [loop],
     * so it never delays a tick and [stop] cancels it, and outside every lock
     * the tick takes. The check needs the node running and its inputs from
     * [source] (see [SyncStateShadowCheck.check]); it never throws, and this
     * wrapper catches anything that slips through, so the loop cannot fail on
     * it.
     */
    private fun maybeCheckSyncState(loop: CoroutineScope, source: SyncPollSource) {
        val check = syncStateCheck ?: return
        try {
            if (check.isDisabled) return
            if (syncStateCheckJob?.isActive == true) return
            val now = clock.nowMs()
            val last = lastSyncStateCheckMs
            if (now >= last && now - last < SYNC_STATE_CHECK_INTERVAL_MS) return
            if (!source.hasWalletInfo()) return
            lastSyncStateCheckMs = now
            syncStateCheckJob = loop.launch {
                try {
                    check.check { source.syncStateCheckInputs() }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    logger.w(TAG, "sync state check failed: ${e::class.simpleName}")
                }
            }
        } catch (e: Throwable) {
            logger.w(TAG, "sync state check not started: ${e::class.simpleName}")
        }
    }

    /**
     * Stop centralized sync polling. Resets tracker state.
     */
    fun stop() {
        // Bump the generation FIRST so any in-flight onSuccess lambda sees a
        // mismatch and refuses to write before we clear state below.
        syncPollingGeneration++
        syncPollingJob?.cancel()
        syncPollingJob = null
        syncProgressTracker.reset()
        wasSyncing = false
        // Clear the coachmark grace tracker (#90) so a subsequent
        // startSyncPolling() restarts the 2s grace from a clean clock.
        // Also strip the timestamp from the last-emitted SyncProgress so
        // HomeViewModel's combine doesn't see stale state during the gap.
        firstCatchingUpAtMs = null
        _syncProgress.value = _syncProgress.value.copy(firstCatchingUpAtMs = null)
        logger.d(TAG, "Stopped centralized sync polling")
    }

    companion object {
        private const val TAG = "SyncPoller"

        /** The sync state shadow check runs at most once a minute. */
        const val SYNC_STATE_CHECK_INTERVAL_MS = 60_000L
    }
}
