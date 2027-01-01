package com.rjnr.pocketnode.data.gateway

import com.nervosnetwork.ckblightclient.LightClientNative
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The arguments of [LightClientNative.nativeSetScanLimits]. */
data class ScanLimits(
    val windowsInFlight: Int,
    val windowsPerPeer: Int,
    val jobsInMemory: Int,
    val lookahead: Int,
    val requestsPerJob: Int,
)

/**
 * The two chain scan profiles. [NORMAL] is the light client's own defaults
 * (about 4k to 5k blocks/s), written out so that turning faster sync off
 * restores them on a running node. [FASTER] (about 15k blocks/s measured) is
 * opt-in, because it uses more data per minute and more battery.
 */
object ScanProfiles {
    val NORMAL = ScanLimits(6, 2, 8, 8, 8)
    val FASTER = ScanLimits(10, 3, 16, 16, 8)
}

/** The JNI call behind [ScanSpeed], separate so JVM tests can fake it. */
interface ScanLimitsApplier {
    /** Returns the limits now in force, as JSON. Blocking. */
    fun apply(limits: ScanLimits): String?
}

@Singleton
class JniScanLimitsApplier @Inject constructor() : ScanLimitsApplier {
    override fun apply(limits: ScanLimits): String? = LightClientNative.nativeSetScanLimits(
        limits.windowsInFlight,
        limits.windowsPerPeer,
        limits.jobsInMemory,
        limits.lookahead,
        limits.requestsPerJob,
    )
}

/** Puts the saved "Faster sync" choice in force on the running light client. */
@Singleton
class ScanSpeed @Inject constructor(
    private val preferences: WalletPreferences,
    private val applier: ScanLimitsApplier,
    private val logger: Logger,
) {
    /** Where the JNI call runs; a test seam. */
    internal var io: CoroutineDispatcher = Dispatchers.IO

    private val mutex = Mutex()

    /**
     * Reads the choice inside the lock, so quick toggles cannot leave an older
     * profile in force. A failure is logged and leaves the limits as they were:
     * it must never block node start or sync.
     */
    suspend fun applySaved() {
        try {
            mutex.withLock {
                withContext(io) {
                    val faster = preferences.isFasterSyncEnabled()
                    val inForce = applier.apply(if (faster) ScanProfiles.FASTER else ScanProfiles.NORMAL)
                    logger.i(TAG, "Faster sync ${if (faster) "on" else "off"}, scan limits: $inForce")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // Throwable: a JNI link failure is an Error, not an Exception.
            logger.w(TAG, "Could not set the scan limits: $e")
        }
    }

    private companion object {
        const val TAG = "ScanSpeed"
    }
}
