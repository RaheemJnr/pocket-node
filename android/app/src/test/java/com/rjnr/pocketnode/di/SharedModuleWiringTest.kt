package com.rjnr.pocketnode.di

import com.rjnr.pocketnode.core.SharedCore
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.LightClientApi
import com.rjnr.pocketnode.data.sync.LightClientInputConflictProbe
import com.rjnr.pocketnode.data.sync.LightClientRebroadcaster
import io.mockk.mockk
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Proves the `:shared` KMP module is on the app's classpath (#451). Replaces a
 * startup log line that R8 would have stripped via -assumenosideeffects.
 */
class SharedModuleWiringTest {
    @Test
    fun sharedCoreIsReachableFromApp() {
        assertTrue(SharedCore.describe().contains(SharedCore.VERSION))
    }

    @Test
    fun watchdogProviderWiresTheRebroadcasterAndConflictProbe() {
        val watchdog = SharedModule.provideBroadcastWatchdog(
            pendingBroadcasts = mockk(relaxed = true),
            statusGateway = mockk(relaxed = true),
            transactions = mockk(relaxed = true),
            tipSource = mockk(relaxed = true),
            lifecycleProvider = mockk(relaxed = true),
            logger = NoopLogger,
            lightClient = mockk<LightClientApi>(relaxed = true),
            inFlight = com.rjnr.pocketnode.data.send.InFlightSends(),
        )
        assertTrue(watchdog.rebroadcaster is LightClientRebroadcaster)
        assertTrue(watchdog.conflictProbe is LightClientInputConflictProbe)
    }
}
