package com.rjnr.pocketnode.data.sync

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.BuildConfig
import com.rjnr.pocketnode.data.events.EventPassRunner
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.NodeLifecycle
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException

/**
 * Background-sync catch-up for the Play build, which ships no foreground service
 * (see BG_FGS_ENABLED, #338/#427). Scheduled by [SyncWorkScheduler] as a ~4h
 * periodic backstop and as a one-time run when the app goes to the background.
 *
 * The worker waits, within a bound that stays well inside WorkManager's
 * ~10-minute execution window, for the light client to reach the chain tip
 * ([CatchUp]). It is best-effort: whatever the light client syncs is persisted,
 * and the next run continues from there. It only reads; the node itself is
 * brought up by [GatewayRepository], whose startup the worker's process runs.
 *
 * Whatever the catch-up outcome, the worker then runs one wallet event pass
 * ([EventPassRunner]), which posts a notification for received CKB or a DAO
 * unlock that became ready. The pass does nothing while wallet notifications
 * are off.
 *
 * ## Warm vs cold process
 *
 * The worker logs `cold=true` when the node was not yet ready as the run began
 * (a fresh process) and `cold=false` when it was already up. Whether a cold
 * process really reaches a fresh tip is read off those log lines on a device
 * rather than assumed.
 */
@HiltWorker
class SyncCatchUpWorker @AssistedInject constructor(
    @Assisted appContext: Context,
    @Assisted params: WorkerParameters,
    private val repository: GatewayRepository,
    private val nodeLifecycle: NodeLifecycle,
    private val catchUp: CatchUp,
    private val eventPassRunner: EventPassRunner,
    private val logger: Logger,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        // Builds that keep the foreground service never rely on WorkManager for
        // sync. The scheduler already guards this; this is defence in depth so a
        // stale enqueued request on an upgraded install is a no-op.
        if (BuildConfig.BG_FGS_ENABLED) return Result.success()
        return catchUpThenCheckEvents()
    }

    /** The worker body without the build gate: catch up, then run one event pass. */
    internal suspend fun catchUpThenCheckEvents(): Result {
        if (!repository.hasWallet()) {
            logger.d(TAG, "No wallet; nothing to catch up")
            return Result.success()
        }

        val cold = !nodeLifecycle.isNodeReady
        var failed = false
        try {
            repository.initializeWallet()

            // Like the loop this replaced, stop as soon as the active wallet is synced: waiting for
            // every registered wallet would keep a Play user's process busy for the whole bound
            // whenever a second wallet lags. With no active wallet to name, fall back to all.
            val activeArgs = repository.walletInfo.value?.script?.args
            val result = catchUp.run(
                deadlineEpochMs = System.currentTimeMillis() + MAX_RUN_MS,
                nodeReady = nodeLifecycle::awaitNodeReady,
                scriptArgs = activeArgs?.let { setOf(it) },
            )
            logger.i(
                TAG,
                "catch-up finished: ${result.outcome} cold=$cold tipFresh=${result.tipFresh} " +
                    "peers=${result.peersMax} elapsedMs=${result.elapsedMs}",
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failed = true
            logger.w(TAG, "catch-up failed; will retry with backoff", e)
        }

        // Whatever the catch-up outcome: a node that got part of the way may still
        // have seen a payment.
        eventPassRunner.runPass(
            deadlineEpochMs = System.currentTimeMillis() + EVENT_PASS_MS,
            reason = "worker",
            appInForeground = eventPassRunner::isAppInForeground,
        )

        // Best-effort in every other case; the next run continues.
        return if (failed) Result.retry() else Result.success()
    }

    companion object {
        private const val TAG = "SyncCatchUpWorker"

        // Stay comfortably inside WorkManager's ~10-minute cap.
        private const val MAX_RUN_MS = 8L * 60L * 1000L

        // Budget for the event pass after the catch-up.
        private const val EVENT_PASS_MS = 60L * 1000L
    }
}
