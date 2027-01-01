package com.rjnr.pocketnode.data.gateway

import android.content.Context
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.NetworkPreferences
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Embedded-node lifecycle extracted from [GatewayRepository] (#460 part 1).
 *
 * Owns everything between the app and the Rust light client's process-level
 * state:
 *
 *  1. the on-disk layout: the one-time `data/` to `data/mainnet/` migration
 *     and the per-network TOML config copied out of `assets` into `filesDir`;
 *  2. the node bring-up: [LightClientApi.init] / [LightClientApi.start] with
 *     retry, plus the status listener that feeds [nodeStatus];
 *  3. the selected network ([network], [currentNetwork]) and the
 *     restart-based [switchNetwork].
 *
 * Network switching kills the process on purpose: the Rust bridge keeps its
 * storage, runtime and peer handles in `OnceLock`s, which expose no reset, so
 * stopping and re-initializing the client cannot work in one process
 * lifetime. Do not "fix" that here without a Rust-side refactor first.
 *
 * [GatewayRepository] delegates its node-lifecycle API to this class; it is a
 * plain `@Singleton` with no dependency back on the repository.
 */
@Singleton
class NodeLifecycle @Inject constructor(
    @ApplicationContext private val context: Context,
    private val lightClient: LightClientApi,
    private val networkPreferences: NetworkPreferences,
    private val cacheManager: CacheManager,
    private val daoSyncManager: DaoSyncManager,
    private val logger: Logger,
    private val verificationCacheGate: VerificationCacheGate,
    private val scanSpeed: ScanSpeed,
) {

    private val _nodeStatus = MutableStateFlow("Stopped")
    val nodeStatus: StateFlow<String> = _nodeStatus.asStateFlow()

    private val _storeReset = MutableStateFlow(false)
    private var storeResetNotice: File? = null

    /**
     * True when the light client could not use its store, set it aside
     * (renamed, never deleted) and started a fresh one, until the user has
     * seen the notice ([acknowledgeStoreReset]).
     */
    val storeReset: StateFlow<Boolean> = _storeReset.asStateFlow()

    /** The notice was shown: drop the marker so it shows once. */
    fun acknowledgeStoreReset() {
        _storeReset.value = false
        storeResetNotice?.let { notice ->
            if (notice.exists() && !notice.delete()) logger.w(TAG, "Could not delete ${notice.name}")
        }
    }

    private val _network = MutableStateFlow(networkPreferences.getSelectedNetwork())
    val network: StateFlow<NetworkType> = _network.asStateFlow()
    val currentNetwork: NetworkType get() = _network.value

    private val _isSwitchingNetwork = MutableStateFlow(false)
    val isSwitchingNetwork: StateFlow<Boolean> = _isSwitchingNetwork.asStateFlow()

    private val _nodeReady = MutableStateFlow<Boolean?>(null)

    /**
     * Marks node init as failed from outside [initializeNode]: used when the
     * repository's startup sequence throws before it ever reaches node init,
     * so [awaitNodeReady] can't suspend forever.
     */
    fun markInitFailed() {
        _nodeReady.value = false
    }

    /** True once node init has succeeded in this process. A cheap peek; [awaitNodeReady] waits. */
    val isNodeReady: Boolean get() = _nodeReady.value == true

    /**
     * Suspends until the node is ready. Returns true if init succeeded, false if it failed.
     */
    suspend fun awaitNodeReady(): Boolean {
        return _nodeReady.filterNotNull().first()
    }

    /**
     * One-time migration: moves old flat data/ layout (store.db, network/) into data/mainnet/.
     * Existing users upgrading from pre-testnet have data directly in data/ — this moves it
     * so each network gets its own isolated subdirectory.
     */
    fun migrateDataDirectoryIfNeeded() {
        val dataDir = File(context.filesDir, "data")
        val mainnetDir = File(dataDir, "mainnet")
        val storeDb = File(dataDir, "store.db")
        val networkDir = File(dataDir, "network")

        // If mainnet subdir already exists or there's nothing to migrate, skip
        if (mainnetDir.exists() || (!storeDb.exists() && !networkDir.exists())) return

        logger.d(TAG, "Migrating data directory to per-network layout...")
        if (!mainnetDir.mkdirs() && !mainnetDir.exists()) {
            logger.e(TAG, "Failed to create mainnet directory, skipping migration")
            return
        }

        var migrationOk = true
        if (storeDb.exists()) {
            if (storeDb.renameTo(File(mainnetDir, "store.db"))) {
                logger.d(TAG, "Moved store.db -> mainnet/store.db")
            } else {
                logger.e(TAG, "Failed to move store.db to mainnet/store.db")
                migrationOk = false
            }
        }
        if (networkDir.exists()) {
            if (networkDir.renameTo(File(mainnetDir, "network"))) {
                logger.d(TAG, "Moved network/ -> mainnet/network/")
            } else {
                logger.e(TAG, "Failed to move network/ to mainnet/network/")
                migrationOk = false
            }
        }
        if (!migrationOk) {
            logger.e(TAG, "Migration incomplete — manual intervention may be needed")
        }
    }

    /**
     * Copies the network's TOML config into `filesDir`, points it at the
     * per-network data directory and brings the embedded light client up via
     * `nativeInit` / `nativeStart` (3 attempts, 2s/4s/8s backoff).
     *
     * [onStarted] runs once, immediately after the node is marked ready and
     * before returning - it carries the repository-side work that follows a
     * successful start (orphan reconciliation, sync polling, background sync).
     */
    suspend fun initializeNode(targetNetwork: NetworkType, onStarted: suspend () -> Unit) {
        try {
            _nodeReady.value = null // Reset for re-initialization
            logger.d(TAG, "Initializing embedded node for ${targetNetwork.name}...")

            val configName = "${targetNetwork.name.lowercase()}.toml"
            val configFile = File(context.filesDir, configName)

            // Copy config from assets (deterministic, no retry needed)
            logger.d(TAG, "Copying config from assets: $configName")
            try {
                context.assets.open(configName).use { input ->
                    configFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            } catch (e: Exception) {
                logger.e(TAG, "Failed to copy $configName from assets", e)
                _nodeReady.value = false
                return
            }

            // Update paths in config — each network gets its own data subdirectory
            val configContent = configFile.readText()
            val dataDir = File(context.filesDir, "data/${targetNetwork.name.lowercase()}")
            if (!dataDir.exists()) {
                logger.d(TAG, "Creating data directory: ${dataDir.absolutePath}")
                if (!dataDir.mkdirs()) {
                    logger.e(TAG, "Failed to create data directory")
                    _nodeReady.value = false
                    return
                }
            }

            val newConfig = configContent
                .replace("path = \"data/store\"", "path = \"${File(dataDir, "store.db").absolutePath}\"")
                .replace("path = \"data/network\"", "path = \"${File(dataDir, "network").absolutePath}\"")
            configFile.writeText(newConfig)
            logger.d(TAG, "Config updated with absolute paths for ${targetNetwork.name}")

            // Init and start JNI with retry (transient failures can occur)
            val maxRetries = 3
            val backoffMs = longArrayOf(2_000, 4_000, 8_000)

            for (attempt in 1..maxRetries) {
                logger.d(TAG, "JNI init attempt $attempt/$maxRetries...")

                // dataDir is empty because Android bakes the store and network
                // paths into the TOML above; only iOS needs the override.
                val initResult = lightClient.init(
                    configFile.absolutePath,
                    "",
                    object : LightClientStatusListener {
                        override fun onStatusChanged(status: String, data: String) {
                            logger.d(TAG, "Native Status Change: $status")
                            _nodeStatus.value = status
                        }
                    }
                )

                if (!initResult) {
                    logger.e(TAG, "nativeInit returned false (attempt $attempt)")
                    if (attempt < maxRetries) {
                        delay(backoffMs[attempt - 1])
                        continue
                    }
                    _nodeReady.value = false
                    return
                }

                // The light client set its store aside and started a fresh one
                // (it left this file behind): tell the user once.
                storeResetNotice = File(dataDir, "store.db" + STORE_RESET_NOTICE_SUFFIX)
                if (storeResetNotice?.exists() == true) _storeReset.value = true

                verificationCacheGate.reconcile(lightClient, targetNetwork)
                val startResult = lightClient.start()
                if (startResult) {
                    logger.d(TAG, "Node started successfully on ${targetNetwork.name} (attempt $attempt)")
                    _nodeReady.value = true

                    // After the ready flag: a toggle that saw the node not
                    // ready has already saved, so this read picks it up.
                    scanSpeed.applySaved()
                    onStarted()
                    return
                }

                logger.e(TAG, "nativeStart returned false (attempt $attempt)")
                if (attempt < maxRetries) {
                    delay(backoffMs[attempt - 1])
                } else {
                    _nodeReady.value = false
                }
            }

        } catch (e: Exception) {
            logger.e(TAG, "Setup error during node initialization", e)
            _nodeReady.value = false
        }
    }

    /** The "Faster sync" choice changed. Applies it now if the node runs; otherwise the next start does. */
    suspend fun applyScanSpeed() {
        if (isNodeReady) scanSpeed.applySaved()
    }

    /**
     * Switches to a different network by persisting the selection and restarting the process.
     *
     * The JNI light client does not support in-process re-initialization: the Rust globals live
     * in OnceLocks that nativeStop() cannot clear, so nativeInit() rejects calls when already
     * initialized. Restarting the process gives a clean JNI state at zero engineering cost.
     *
     * Process death safety: setSelectedNetwork() uses commit() (synchronous) so the preference
     * is guaranteed on disk before killProcess(). On restart, initializeNode() reads the new
     * network from NetworkPreferences. Data directories are isolated per network.
     */
    suspend fun switchNetwork(target: NetworkType): Result<Unit> = runCatching {
        val originalNetwork = currentNetwork
        if (target == originalNetwork) return@runCatching
        check(_isSwitchingNetwork.compareAndSet(false, true)) { "Network switch already in progress" }

        // The native client and registration state stay on this network until process death.
        // An epoch identifies a generation, not a network: never reconcile the failed target.
        val canRestoreReadiness = _nodeReady.value == true && verificationCacheGate.isReady(originalNetwork.name)
        var selectionWriteAttempted = false
        try {
            verificationCacheGate.close()
            logger.d(TAG, "Switching network: ${currentNetwork.name} -> ${target.name}")

            // The JNI light client does not support re-initialization in the same process lifetime:
            // nativeStop() is terminal (it cannot reset the Rust OnceLocks) and nativeInit()
            // rejects calls while already initialized ("Already initialized!"). The only reliable
            // path is to persist the selection and restart the process — Android will relaunch the
            // app and initializeNode() will pick up the new network from NetworkPreferences.

            // Clear Room caches before process restart
            cacheManager.clearAll()
            daoSyncManager.clearAll()

            // A failed commit can still publish the target in SharedPreferences memory.
            selectionWriteAttempted = true
            networkPreferences.setSelectedNetwork(target) // checked synchronous commit
            logger.d(TAG, "Persisted ${target.name}, restarting process for clean JNI init")

            // ProcessPhoenix-style restart: launch fresh activity before killing process.
            // This ensures the app visibly restarts on all devices/launchers.
            val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)!!
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK)
            context.startActivity(intent)
            android.os.Process.killProcess(android.os.Process.myPid())
        } catch (e: Exception) {
            try {
                // Keep ownership until rollback and the old native handshake finish, including
                // when cancellation interrupted a suspend operation after closing the gate.
                withContext(NonCancellable) {
                    if (selectionWriteAttempted) networkPreferences.setSelectedNetwork(originalNetwork)
                    if (canRestoreReadiness) verificationCacheGate.reconcile(lightClient, originalNetwork)
                }
            } catch (recoveryFailure: Exception) {
                if (recoveryFailure !== e) e.addSuppressed(recoveryFailure)
            } finally {
                _isSwitchingNetwork.value = false
            }
            throw e
        }
    }

    companion object {
        private const val TAG = "NodeLifecycle"

        /** Native `store_version::RESET_NOTICE_SUFFIX`. */
        const val STORE_RESET_NOTICE_SUFFIX = ".reset-notice"
    }
}
