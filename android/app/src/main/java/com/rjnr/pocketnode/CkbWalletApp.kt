package com.rjnr.pocketnode

import android.app.Application
import android.content.Context
import android.content.res.Configuration as AndroidConfiguration
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.rjnr.pocketnode.core.locale.AmountLocaleSource
import com.rjnr.pocketnode.core.locale.AppLanguageHost
import com.rjnr.pocketnode.core.locale.SavedAppLanguage
import com.rjnr.pocketnode.data.sync.BroadcastWatchdog
import com.rjnr.pocketnode.data.sync.SyncWorkScheduler
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject

@HiltAndroidApp
class CkbWalletApp : Application(), Configuration.Provider, AppLanguageHost {
    @Inject lateinit var broadcastWatchdog: BroadcastWatchdog

    // Supplies the HiltWorkerFactory so @HiltWorker workers can be constructed
    // with their injected dependencies. Paired with the default WorkManager
    // initializer being removed in the manifest (on-demand initialization).
    @Inject lateinit var workerFactory: HiltWorkerFactory

    @Inject lateinit var syncWorkScheduler: SyncWorkScheduler

    @Inject lateinit var amountLocaleSource: AmountLocaleSource

    @Inject lateinit var syncNotificationManager: dagger.Lazy<com.rjnr.pocketnode.data.sync.SyncNotificationManager>

    @Inject lateinit var eventNotifier: dagger.Lazy<com.rjnr.pocketnode.data.events.EventNotifier>

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder()
            .setWorkerFactory(workerFactory)
            .build()

    // Android 8 to 12 have no per-app language, so a saved choice (#704) goes
    // into the application's resources here, before Hilt builds anything that
    // reads them.
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        SavedAppLanguage.applyTo(this)
    }

    override fun onCreate() {
        super.onCreate()
        SavedAppLanguage.handOverToSystem(this)
        broadcastWatchdog.start()
        // Register the periodic background-sync catch-up. No-ops on builds that
        // keep the foreground service (BG_FGS_ENABLED=true); only the Play build
        // relies on WorkManager for background freshness (#337).
        syncWorkScheduler.ensurePeriodicCatchUpScheduled()
    }

    // ViewModels outlive the Activity a locale change recreates; they read the
    // amount symbols from this source, so it follows the new configuration here.
    override fun onConfigurationChanged(newConfig: AndroidConfiguration) {
        super.onConfigurationChanged(newConfig)
        // The system just put the phone's languages back into the application's
        // resources; a saved language goes in front again.
        amountLocaleSource.onConfigurationChanged(SavedAppLanguage.applyTo(this, newConfig))
        refreshNotificationChannelLabels()
    }

    override fun onAppLanguageChanged() {
        amountLocaleSource.onConfigurationChanged(SavedAppLanguage.applyTo(this))
        refreshNotificationChannelLabels()
    }

    // Channel names shown in the system's notification settings are stored by
    // Android, so they are written again in the language now in use.
    private fun refreshNotificationChannelLabels() {
        syncNotificationManager.get().refreshChannelLabels()
        eventNotifier.get().refreshChannelLabels()
    }
}
