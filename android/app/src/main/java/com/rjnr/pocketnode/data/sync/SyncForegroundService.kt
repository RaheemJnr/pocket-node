package com.rjnr.pocketnode.data.sync

import com.rjnr.pocketnode.R
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.events.EventPassRunner
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.ui.util.resolveString
import com.rjnr.pocketnode.ui.util.syncNotificationText
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class SyncForegroundService : Service() {

    @Inject lateinit var gatewayRepository: GatewayRepository
    @Inject lateinit var syncNotificationManager: SyncNotificationManager
    @Inject lateinit var eventPassRunner: EventPassRunner
    @Inject lateinit var logger: Logger

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var observeJob: Job? = null

    @Volatile
    private var lastEventPassMs = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        logger.d(TAG, "onStartCommand (flags=$flags, startId=$startId)")
        // startForeground can throw on Android 12+ if the system rejects the
        // start (ForegroundServiceStartNotAllowedException), and on Android 14+
        // if the service-type declaration is missing or mismatched. Samsung's
        // bg-restrict ROMs also surface a SecurityException here when waking
        // from deep sleep. Catching here is critical: an uncaught exception in
        // onStartCommand crashes the host process. (matt, Telegram, 2026-05)
        try {
            startAsForeground()
        } catch (e: Throwable) {
            logger.e(TAG, "startForeground failed; stopping self to avoid crash", e)
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // Guard against duplicate coroutines on repeated onStartCommand
        if (observeJob?.isActive != true) {
            serviceScope.launch {
                try {
                    // Re-init wallet if needed (e.g. after process restart via START_STICKY)
                    if (gatewayRepository.walletInfo.value == null) {
                        logger.d(TAG, "Wallet not initialized, attempting re-init")
                        gatewayRepository.initializeWallet()
                    }
                    gatewayRepository.startSyncPolling()
                } catch (e: Throwable) {
                    logger.e(TAG, "Service-scope sync bootstrap failed", e)
                }
            }
            observeProgress()
        }

        return START_STICKY
    }

    private fun startAsForeground() {
        val notification = syncNotificationManager.buildSyncingNotification(0, getString(R.string.sync_notification_starting))
        ServiceCompat.startForeground(
            this,
            SyncNotificationManager.NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
    }

    private fun observeProgress() {
        observeJob = serviceScope.launch {
            gatewayRepository.syncProgress.collectLatest { progress ->
                // NotificationManager.notify() can throw a SecurityException on
                // Android 13+ when the user revokes POST_NOTIFICATIONS, and on
                // some Samsung ROMs throws a RemoteException if the system
                // notification service is briefly unavailable during a
                // background → foreground transition. Catching here keeps the
                // sync running even when the notification surface is sick.
                try {
                    val notification = if (progress.isSyncing) {
                        syncNotificationManager.buildSyncingNotification(
                            progress.percentage.toInt(),
                            syncNotificationText(progress).resolveString(this@SyncForegroundService)
                        )
                    } else {
                        syncNotificationManager.buildSyncedNotification()
                    }
                    syncNotificationManager.notify(notification)
                } catch (e: Throwable) {
                    logger.w(TAG, "notification update failed; continuing", e)
                }
                if (!progress.isSyncing) maybeRunEventPass()
            }
        }
    }

    /**
     * While the node is caught up, look for received CKB and ready DAO unlocks, at most once every
     * [EVENT_PASS_INTERVAL_MS]. The pass runs beside the progress collector so a new sync reading
     * never cancels it, and it does nothing while wallet notifications are off.
     */
    private fun maybeRunEventPass() {
        val now = System.currentTimeMillis()
        if (now - lastEventPassMs < EVENT_PASS_INTERVAL_MS) return
        lastEventPassMs = now
        serviceScope.launch {
            try {
                eventPassRunner.runPass(
                    deadlineEpochMs = now + EVENT_PASS_BUDGET_MS,
                    reason = "service",
                    appInForeground = eventPassRunner::isAppInForeground,
                )
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                logger.w(TAG, "event pass failed; continuing", e)
            }
        }
    }

    /**
     * API 34 (Android 14) FGS time-limit callback for short-lived service
     * types. `dataSync` is capped at ~6h per 24h window. When the system
     * fires this we MUST stop the FGS or it kills the process with
     * `ForegroundServiceDidNotStopInTimeException` on the main thread —
     * a SystemServer-injected RuntimeException that no in-process
     * try-catch can intercept. matt reported the symptom on a Samsung
     * S24 Ultra after extended background time.
     *
     * Stopping the FGS does NOT stop the sync poll on the repository
     * scope. If the app is foregrounded again, the next onStartCommand
     * starts a new FGS instance and the system grants a fresh budget.
     */
    override fun onTimeout(startId: Int) {
        logger.w(TAG, "FGS dataSync timeout received (startId=$startId, API 34 path). Stopping cleanly.")
        stopSelf(startId)
    }

    /**
     * API 35 (Android 15) variant of [onTimeout] that includes the FGS
     * type. Same behaviour: stop the service before the system kills
     * the process.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        logger.w(TAG, "FGS timeout received (startId=$startId, fgsType=$fgsType, API 35 path). Stopping cleanly.")
        stopSelf(startId)
    }

    override fun onDestroy() {
        super.onDestroy()
        observeJob?.cancel()
        serviceScope.cancel()
        logger.d(TAG, "Service destroyed")
    }

    companion object {
        private const val TAG = "SyncForegroundService"
        private const val EVENT_PASS_INTERVAL_MS = 2L * 60L * 1000L
        private const val EVENT_PASS_BUDGET_MS = 60L * 1000L
    }
}
