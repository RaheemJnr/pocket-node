package com.rjnr.pocketnode.data.wallet

import com.rjnr.pocketnode.core.crypto.hexToByteArray
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.prefs.AppStatePreferences
import com.rjnr.pocketnode.core.prefs.SyncPreferences
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.DatabaseMaintenanceUtil
import com.rjnr.pocketnode.data.database.dao.BalanceCacheDao
import com.rjnr.pocketnode.data.database.dao.DaoCellDao
import com.rjnr.pocketnode.data.database.dao.KeyMaterialDao
import com.rjnr.pocketnode.data.database.dao.PendingDaoUnlockDao
import com.rjnr.pocketnode.data.database.dao.PendingDaoWithdrawDao
import com.rjnr.pocketnode.data.database.dao.TransactionDao
import com.rjnr.pocketnode.data.database.dao.WalletDao
import com.rjnr.pocketnode.data.database.entity.WalletEntity
import androidx.room.withTransaction
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.SyncMode
import com.rjnr.pocketnode.data.crypto.WalletKeyBundle
import kotlinx.coroutines.flow.Flow
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "WalletRepository"

/** Wallet rows are already removed. The durable cleanup intent remains for a later retry. */
class WalletCleanupPendingException : IllegalStateException("Wallet removed; local key cleanup still needs a retry.")

@Singleton
class WalletRepository @Inject constructor(
    private val walletDao: WalletDao,
    private val keyManager: KeyManager,
    private val appStatePreferences: AppStatePreferences,
    private val syncPreferences: SyncPreferences,
    private val mnemonicManager: MnemonicManager,
    private val appDatabase: AppDatabase,
    private val transactionDao: TransactionDao,
    private val balanceCacheDao: BalanceCacheDao,
    private val daoCellDao: DaoCellDao,
    private val pendingDaoWithdrawDao: PendingDaoWithdrawDao,
    private val pendingDaoUnlockDao: PendingDaoUnlockDao,
    private val keyMaterialDao: KeyMaterialDao,
    private val subAccountCandidateDao: com.rjnr.pocketnode.data.database.dao.SubAccountCandidateDao,
    private val subAccountDiscovery: SubAccountDiscovery,
    private val walletPreferences: WalletPreferences,
    private val logger: Logger,
    private val recoveryLifetime: com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime,
    private val eventCleanup: com.rjnr.pocketnode.data.events.WalletEventCleanup =
        com.rjnr.pocketnode.data.events.WalletEventCleanup.None,
    private val scriptCursorProbe: ScriptCursorProbe = ScriptCursorProbe { emptyMap() },
    private val parentSyncPosition: ParentSyncPosition = ParentSyncPosition { _, _, _ -> null },
) {
    /** Operation-owned proposed metadata; only new UUID creation paths issue this context. */
    class Creation internal constructor(internal val wallet: WalletEntity, internal val expectedParent: WalletEntity? = null) {
        val walletId: String get() = wallet.walletId
        internal fun parentMatches(current: WalletEntity?): Boolean = expectedParent?.let {
            current != null && stableWalletIdentity(it) == stableWalletIdentity(current)
        } ?: (wallet.parentWalletId == null)
    }


    suspend fun markVerifiedMnemonicBackup(witness: WalletBackupWitness): Boolean = appDatabase.withTransaction {
        keyManager.walletStorage.requireOpen()
        val id = witness.wallet.walletId
        val vaults = appDatabase.walletVaultDao()
        if (!witness.matches(walletDao.getById(id), keyMaterialDao.getByWalletId(id), vaults.get(id), vaults.profile()))
            return@withTransaction false
        keyMaterialDao.updateMnemonicBackedUp(id, true, System.currentTimeMillis())
        true
    }

    val walletsFlow: Flow<List<WalletEntity>> = walletDao.getAllFlow()

    /**
     * Synchronous snapshot of the currently-active walletId, or null if
     * no wallet has been selected yet. Reads from
     * [AppStatePreferences.getActiveWalletId] directly so it can be called
     * outside a coroutine; the underlying SharedPreferences read is fast.
     * Used by V2-aware call sites that need to peek the kdfVersion before
     * deciding whether a BiometricPrompt CryptoObject step is required.
     */
    fun activeWalletIdSnapshot(): String? = appStatePreferences.getActiveWalletId()

    fun getActiveWallet(): Flow<WalletEntity?> = walletDao.getActiveWallet()

    fun getAllWallets(): Flow<List<WalletEntity>> = walletDao.getAllWallets()

    fun getSubAccounts(parentWalletId: String): Flow<List<WalletEntity>> =
        walletDao.getSubAccounts(parentWalletId)

    suspend fun getAll(): List<WalletEntity> = walletDao.getAll()

    suspend fun getActive(): WalletEntity? = walletDao.getActive()

    suspend fun getById(walletId: String): WalletEntity? = walletDao.getById(walletId)

    /**
     * Validate that a wallet name is unique (case-insensitive).
     */
    private suspend fun validateUniqueName(name: String) {
        val existing = walletDao.getAll()
        if (existing.any { it.name.equals(name, ignoreCase = true) }) {
            throw IllegalArgumentException("A wallet named \"$name\" already exists")
        }
    }

    /**
     * Reject imports that produce an address already tracked by another wallet.
     * Prevents two WalletEntity rows pointing at the same keypair, which would split
     * tx history, balance cache and DAO cells across duplicate records.
     */
    private suspend fun validateUniqueAddress(mainnetAddress: String, testnetAddress: String) {
        val existing = walletDao.getAll()
        val dup = existing.firstOrNull {
            it.mainnetAddress == mainnetAddress || it.testnetAddress == testnetAddress
        }
        if (dup != null) {
            throw IllegalArgumentException("This wallet is already imported as \"${dup.name}\"")
        }
    }

    /**
     * A newly generated wallet has no history, so default its sync mode to NEW_WALLET
     * (start from current tip) on both networks. Imports default to RECENT instead
     * (see [markImportedWalletSyncMode]) since an imported key may already have
     * on-chain history; the post-import sync sheet lets the user override either
     * default before the wallet registers with the light client.
     */
    private fun markFreshWalletSyncMode(walletId: String) {
        syncPreferences.setSyncMode(SyncMode.NEW_WALLET, NetworkType.MAINNET, walletId)
        syncPreferences.setSyncMode(SyncMode.NEW_WALLET, NetworkType.TESTNET, walletId)
    }

    /**
     * An imported wallet (mnemonic or raw key) may have pre-existing on-chain
     * history, so default its sync mode to RECENT (last ~30 days) on both
     * networks rather than NEW_WALLET (current tip), starting at the tip would
     * silently hide any activity the user is restoring the wallet to see (#431).
     * The post-import sync sheet still lets the user pick a different mode.
     */
    private fun markImportedWalletSyncMode(walletId: String) {
        syncPreferences.setSyncMode(SyncMode.RECENT, NetworkType.MAINNET, walletId)
        syncPreferences.setSyncMode(SyncMode.RECENT, NetworkType.TESTNET, walletId)
    }

    /**
     * Create a fresh UUID namespace. The foreground writer receives immutable proposed metadata
     * and commits it together with verified passphrase protection. Selection/preferences follow;
     * cancellation after commit leaves a discoverable protected wallet, never an orphan vault.
     */
    suspend fun createWallet(
        name: String,
        persistKeys: suspend (walletId: Creation, bundle: WalletKeyBundle) -> WalletKeyWriter.Result,
        wordCount: MnemonicManager.WordCount = MnemonicManager.WordCount.TWELVE,
    ): Result<WalletEntity> = runCatching {
        keyManager.walletStorage.requireOpen()
        validateUniqueName(name)

        val words = mnemonicManager.generateMnemonic(wordCount)
        val privateKey = mnemonicManager.mnemonicToPrivateKey(words)
        try {
            val info = keyManager.deriveWalletInfo(privateKey)
            val walletId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val colorIndex = walletDao.count() % 8

            val bundle = keyManager.encodePlaintextBundle(privateKey, words)
            val entity = WalletEntity(
                walletId = walletId,
                name = name,
                type = KeyManager.WALLET_TYPE_MNEMONIC,
                derivationPath = "m/44'/309'/0'/0/0",
                parentWalletId = null,
                accountIndex = 0,
                mainnetAddress = info.mainnetAddress,
                testnetAddress = info.testnetAddress,
                isActive = true,
                createdAt = now,
                lastActiveAt = now,
                colorIndex = colorIndex
            )

            val persistResult = persistKeys(Creation(entity.copy(isActive = false)), bundle)
            if (persistResult !is WalletKeyWriter.Result.Success) {
                throw WalletKeyWriter.PersistException(persistResult)
            }
            check(walletDao.getById(walletId) != null) { "Wallet protection did not commit metadata" }
            try {
                switchActiveWallet(walletId)
                markFreshWalletSyncMode(walletId)
            } catch (e: Throwable) {
                logger.e(TAG, "Post-persist selection failed for $walletId; protected wallet remains available", e)
                throw e
            }

            logger.d(TAG, "Created wallet: ${entity.walletId} (${entity.name})")
            entity
        } finally { privateKey.fill(0) }
    }

    /**
     * Import a wallet from a mnemonic phrase. See [createWallet] for the
     * callback-based persistence contract.
     */
    suspend fun importFromMnemonic(
        words: List<String>,
        name: String,
        persistKeys: suspend (walletId: Creation, bundle: WalletKeyBundle) -> WalletKeyWriter.Result,
        passphrase: String = "",
    ): Result<WalletEntity> = runCatching {
        keyManager.walletStorage.requireOpen()
        validateUniqueName(name)
        require(mnemonicManager.validateMnemonic(words)) { "Invalid mnemonic" }
        val privateKey = mnemonicManager.mnemonicToPrivateKey(words, passphrase)
        try {
            val info = keyManager.deriveWalletInfo(privateKey)
            validateUniqueAddress(info.mainnetAddress, info.testnetAddress)
            val walletId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val colorIndex = walletDao.count() % 8

            val bundle = keyManager.encodePlaintextBundle(privateKey, words)
            val entity = WalletEntity(
                walletId = walletId,
                name = name,
                type = KeyManager.WALLET_TYPE_MNEMONIC,
                derivationPath = "m/44'/309'/0'/0/0",
                parentWalletId = null,
                accountIndex = 0,
                mainnetAddress = info.mainnetAddress,
                testnetAddress = info.testnetAddress,
                isActive = true,
                createdAt = now,
                lastActiveAt = now,
                colorIndex = colorIndex
            )

            val persistResult = persistKeys(Creation(entity.copy(isActive = false)), bundle)
            if (persistResult !is WalletKeyWriter.Result.Success) {
                throw WalletKeyWriter.PersistException(persistResult)
            }
            check(walletDao.getById(walletId) != null) { "Wallet protection did not commit metadata" }
            try {
                switchActiveWallet(walletId)
                markImportedWalletSyncMode(walletId)
            } catch (e: Throwable) {
                logger.e(TAG, "Post-persist selection failed for $walletId; protected wallet remains available", e)
                throw e
            }

            // #82 phase 1: record derivable sub-account slots while the mnemonic
            // is in memory. Args only, no keys. Never allowed to fail the import,
            // discovery is an enhancement, the wallet row above is the product.
            // #382 Tier 2 adds the gap-limit slots along account 0's receiving
            // and change chains: an imported seed may have been used in Neuron or
            // any standard BIP44 wallet, which spread funds across those paths.
            runCatching {
                val now2 = System.currentTimeMillis()
                val candidates = subAccountDiscovery.deriveCandidates(words, passphrase) +
                    subAccountDiscovery.deriveChainCandidates(words, passphrase)
                subAccountCandidateDao.insertAll(
                    candidates.map {
                        com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity(
                            parentWalletId = walletId,
                            derivationPath = it.derivationPath,
                            accountIndex = it.accountIndex,
                            scriptArgs = it.scriptArgs,
                            createdAt = now2,
                        )
                    }
                )
            }.onFailure { logger.w(TAG, "Sub-account candidate derivation failed (non-fatal)", it) }

            logger.d(TAG, "Imported wallet: ${entity.walletId} (${entity.name})")
            entity
        } finally { privateKey.fill(0) }
    }

    /**
     * Import a wallet from a raw private key hex string. See [createWallet]
     * for the callback-based persistence contract.
     */
    suspend fun importRawKey(
        privateKeyHex: String,
        name: String,
        persistKeys: suspend (walletId: Creation, bundle: WalletKeyBundle) -> WalletKeyWriter.Result,
    ): Result<WalletEntity> = runCatching {
        keyManager.walletStorage.requireOpen()
        validateUniqueName(name)
        val privateKeyBytes = privateKeyHex.hexToByteArray()
        try {
            require(privateKeyBytes.size == 32) { "Private key must be 32 bytes" }
            val info = keyManager.deriveWalletInfo(privateKeyBytes)
            validateUniqueAddress(info.mainnetAddress, info.testnetAddress)
            val walletId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val colorIndex = walletDao.count() % 8

            val bundle = keyManager.encodePlaintextBundle(privateKeyBytes, mnemonic = null)
            val entity = WalletEntity(
                walletId = walletId,
                name = name,
                type = KeyManager.WALLET_TYPE_RAW_KEY,
                derivationPath = null,
                parentWalletId = null,
                accountIndex = 0,
                mainnetAddress = info.mainnetAddress,
                testnetAddress = info.testnetAddress,
                isActive = true,
                createdAt = now,
                lastActiveAt = now,
                colorIndex = colorIndex
            )

            val persistResult = persistKeys(Creation(entity.copy(isActive = false)), bundle)
            if (persistResult !is WalletKeyWriter.Result.Success) {
                throw WalletKeyWriter.PersistException(persistResult)
            }
            check(walletDao.getById(walletId) != null) { "Wallet protection did not commit metadata" }
            try {
                switchActiveWallet(walletId)
                markImportedWalletSyncMode(walletId)
            } catch (e: Throwable) {
                logger.e(TAG, "Post-persist selection failed for $walletId; protected wallet remains available", e)
                throw e
            }

            logger.d(TAG, "Imported raw key wallet: ${entity.walletId} (${entity.name})")
            entity
        } finally { privateKeyBytes.fill(0) }
    }

    /**
     * Reads the live scan cursors of [scriptArgs] in one light-client call and
     * records the network they were read on. Unreadable cursors are absent.
     */
    suspend fun snapshotCandidateCursors(scriptArgs: Collection<String>): CursorSnapshot {
        val network = walletPreferences.getSelectedNetwork()
        val cursors = try {
            scriptCursorProbe.cursorsFor(scriptArgs)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyMap()
        }
        return CursorSnapshot(network, cursors)
    }

    /**
     * Create a sub-account derived from a parent mnemonic wallet.
     *
     * The parent mnemonic is now a mandatory parameter, callers must
     * pre-unlock the parent via [WalletKeyReader.readKeyMaterial] (which
     * fires its own BiometricPrompt) and pass the recovered words in. The
     * previous fallback that silently read V1 storage (and crashed on V2
     * parents, #213 sub-PR 5) is gone.
     *
     * Persistence of the new sub-account's key material flows through
     * [persistKeys] (same callback contract as [createWallet]).
     */
    suspend fun createSubAccount(
        parentWalletId: String,
        name: String,
        parentMnemonic: List<String>,
        explicitIndex: Int? = null,
        expectedParent: WalletEntity? = null,
        cursorSnapshot: CursorSnapshot? = null,
        persistKeys: suspend (walletId: Creation, bundle: WalletKeyBundle) -> WalletKeyWriter.Result,
    ): Result<WalletEntity> = runCatching {
        keyManager.walletStorage.requireOpen()
        val parent = walletDao.getById(parentWalletId)
            ?: throw IllegalArgumentException("Parent wallet not found")
        require(expectedParent == null || stableWalletIdentity(expectedParent) == stableWalletIdentity(parent)) { "Parent wallet changed. Authenticate again." }
        require(parent.type == KeyManager.WALLET_TYPE_MNEMONIC) {
            "Sub-accounts require a mnemonic wallet"
        }

        val existingSubs = walletDao.getSubAccountsList(parentWalletId)
        // explicitIndex = discovery restore (#82): recreate the account at the
        // exact index whose script showed on-chain history. Default path keeps
        // the contiguous max+1 scheme.
        val nextIndex = if (explicitIndex != null) {
            require(explicitIndex >= 1) { "Sub-account index must be >= 1" }
            require(existingSubs.none { it.accountIndex == explicitIndex }) {
                "Sub-account index $explicitIndex already exists"
            }
            explicitIndex
        } else {
            if (existingSubs.isEmpty()) 1 else existingSubs.maxOf { it.accountIndex } + 1
        }
        val seed = mnemonicManager.mnemonicToSeed(parentMnemonic)
        val privateKey = try { mnemonicManager.derivePrivateKey(seed, accountIndex = nextIndex) }
        finally { seed.fill(0) }
        try {
            val publicKey = keyManager.derivePublicKey(privateKey)
            val lockScript = keyManager.deriveLockScript(publicKey)
            val mainnetAddress = AddressUtils.encode(lockScript, NetworkType.MAINNET)
            val testnetAddress = AddressUtils.encode(lockScript, NetworkType.TESTNET)

            val walletId = UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val colorIndex = walletDao.count() % 8

            // Sub-accounts don't store mnemonic, only the parent holds it.
            val bundle = keyManager.encodePlaintextBundle(privateKey, mnemonic = null)
            val entity = WalletEntity(
                walletId = walletId,
                name = name,
                type = KeyManager.WALLET_TYPE_MNEMONIC,
                derivationPath = "m/44'/309'/$nextIndex'/0/0",
                parentWalletId = parentWalletId,
                accountIndex = nextIndex,
                mainnetAddress = mainnetAddress,
                testnetAddress = testnetAddress,
                isActive = true,
                createdAt = now,
                lastActiveAt = now,
                colorIndex = colorIndex
            )

            // #623: read the candidate's live scan cursor BEFORE the wallet is
            // committed, so a cancelled read leaves nothing half-activated.
            // Only the live cursor of the running (active) network is used; the
            // candidate's registeredFromBlock has no network column and may
            // belong to the other chain. The network is recorded with the
            // cursor so it is only ever applied to that network's row. A batch
            // restore passes the snapshot it took before the first activation.
            val candidate = if (explicitIndex != null) {
                subAccountCandidateDao.getForParent(parentWalletId)
                    .firstOrNull { it.derivationPath == SubAccountDiscovery.accountPath(nextIndex) }
            } else null
            val snapshot = candidate?.let {
                cursorSnapshot ?: snapshotCandidateCursors(listOf(it.scriptArgs))
            }
            val cursorNetwork = snapshot?.network
            val discoveredCursor: Long? = candidate?.let { snapshot?.cursors?.get(it.scriptArgs) }

            val persistResult = persistKeys(Creation(entity.copy(isActive = false), expectedParent ?: parent), bundle)
            if (persistResult !is WalletKeyWriter.Result.Success) {
                throw WalletKeyWriter.PersistException(persistResult)
            }
            check(walletDao.getById(walletId) != null) { "Wallet protection did not commit metadata" }
            try {
                switchActiveWallet(walletId)
                if (explicitIndex != null) {
                    // Discovery restore: the account has on-chain HISTORY, fresh
                    // from-tip sync would hide exactly what made it discoverable.
                    // Inherit the parent's sync window per network instead.
                    for (net in listOf(NetworkType.MAINNET, NetworkType.TESTNET)) {
                        syncPreferences.setSyncMode(
                            syncPreferences.getSyncMode(net, parentWalletId), net, walletId
                        )
                        syncPreferences.setCustomBlockHeight(
                            syncPreferences.getCustomBlockHeight(net, parentWalletId), net, walletId
                        )
                    }
                    // Also inherit the parent's sync POSITION. The candidate
                    // script already scanned the window alongside the parent
                    // during discovery (its matched txs sit in light-client
                    // storage); without a progress row the fresh wallet
                    // registered from the window start and re-scanned ~200k
                    // blocks the device had just covered (device-test 2026-07).
                    //
                    // The parent's position is the one resume rule
                    // (ParentSyncPosition: record, cursor, legacy saved point),
                    // never its saved point alone, which a row-deleting rewind
                    // leaves too high.
                    //
                    // #623: never start the child above its own scan progress.
                    // The candidate may have turned FOUND while its cursor was
                    // still far below the parent's height, so start at the
                    // lower of the two (see DiscoveredProgress). Only the live
                    // cursor is used, and only for the active network: it is
                    // read from the running light client. The candidate's
                    // registeredFromBlock has no network column (it keeps the
                    // lowest height across networks), so it may belong to the
                    // other chain and is not used here. With no usable cursor no
                    // row is copied and the child registers from the copied
                    // mode's start (the parent's lightStartBlockNumber is the last
                    // re-registration point, not its coverage, so it is no
                    // fallback). A cursor read on another network (a switch
                    // committed in between) is not usable. The other network's
                    // row is never copied.
                    // The cursor was read before the wallet was committed (see
                    // discoveredCursor), so nothing below can be cancelled
                    // half-way through activation.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    try {
                        val spDao = appDatabase.syncProgressDao()
                        for (net in listOf(walletPreferences.getSelectedNetwork())) {
                            val cursor = discoveredCursor.takeIf { net == cursorNetwork }
                            spDao.get(parentWalletId, net.name)?.let { parentRow ->
                                val parentLock = runCatching {
                                    WalletDerivation.lockScriptFromAddress(parent.testnetAddress.ifBlank { parent.mainnetAddress })
                                }.getOrNull() ?: return@let
                                val start = DiscoveredProgress.childStart(
                                    parentSaved = parentSyncPosition.blockOf(parentWalletId, net, parentLock),
                                    cursor = cursor,
                                    registeredFromBlock = 0L,
                                ) ?: return@let
                                // The saved point (legacy, K4 removes it) is never
                                // above the row's own start (sync diet step 4, K3).
                                val childStart = minOf(parentRow.lightStartBlockNumber, start)
                                spDao.upsert(
                                    parentRow.copy(
                                        walletId = walletId,
                                        lightStartBlockNumber = childStart,
                                        localSavedBlockNumber = childStart,
                                        updatedAt = System.currentTimeMillis(),
                                    )
                                )
                            }
                        }
                    } catch (e: Exception) {
                        logger.w(TAG, "Progress inherit failed (non-fatal)", e)
                    }
                    }
                } else {
                    markFreshWalletSyncMode(walletId)
                }
            } catch (e: Throwable) {
                logger.e(TAG, "Post-persist sub-account selection failed for $walletId; protected wallet remains available", e)
                throw e
            }

            // Retire the discovery candidate at this index if one exists (any
            // creation at index N supersedes the candidate row; IGNORE-on-insert
            // means a plain no-candidate create is a harmless 0-row update).
            // Its discovery recovery job is retired in the same transaction.
            //
            // This runs after the child is committed and active, and that is
            // safe: a job applies only to candidate registrations, never to the
            // child's own (SyncCoordinator), so a registration in between still
            // uses the seeded start. A failure is not fatal to the create (the
            // wallet exists and is active; failing now would report a wallet
            // that was made as not made), so it is retried, then logged, and
            // the startup repair finishes it on the next launch.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                val path = SubAccountDiscovery.accountPath(nextIndex)
                var lastFailure: Exception? = null
                for (attempt in 1..RESTORE_MARK_ATTEMPTS) {
                    try {
                        subAccountCandidateDao.markRestored(parentWalletId, path)
                        lastFailure = null
                        break
                    } catch (e: Exception) {
                        lastFailure = e
                        logger.w(TAG, "Marking candidate $path restored failed (attempt $attempt)", e)
                    }
                }
                lastFailure?.let {
                    logger.e(TAG, "Candidate $path of $parentWalletId left unrestored; startup repair will retire it", it)
                }
            }

            logger.d(TAG, "Created sub-account: $walletId (parent: $parentWalletId, index: $nextIndex)")
            entity
        } finally { privateKey.fill(0) }
    }

    /**
     * Switch active wallet. Updates Room, preferences, and last-active timestamp.
     */
    suspend fun switchActiveWallet(walletId: String) {
        recoveryLifetime.invalidate()
        val wallet = walletDao.getById(walletId)
            ?: throw IllegalArgumentException("Wallet not found: $walletId")
        // One transaction (#563 review F3): a failure part-way must leave
        // the previous wallet active, never no active wallet. The pref
        // follows only once Room has committed.
        appDatabase.withTransaction {
            keyManager.walletStorage.requireOpen()
            walletDao.deactivateAll()
            walletDao.activate(walletId)
            walletDao.updateLastActiveAt(walletId, System.currentTimeMillis())
        }
        appStatePreferences.setActiveWalletId(walletId)
        logger.d(TAG, "Switched to wallet: $walletId")
    }

    /**
     * Rename a wallet. Rejects duplicates to stay consistent with create/import.
     */
    suspend fun renameWallet(walletId: String, newName: String) {
        val existing = walletDao.getAll()
        if (existing.any { it.walletId != walletId && it.name.equals(newName, ignoreCase = true) }) {
            throw IllegalArgumentException("A wallet named \"$newName\" already exists")
        }
        walletDao.updateName(walletId, newName)
    }

    /**
     * Delete a wallet and its scoped keys. Unknown global legacy sources remain recoverable;
     * only installation reset erases every scope. Runs VACUUM to reclaim freed pages.
     * Refuses to delete the active wallet, callers must switch first.
     * [keepBackupFile]: leave the wallet's PIN-encrypted backup file on disk
     * (the Recovery screen removes a wallet whose keys are lost but keeps
     * its backup).
     */
    suspend fun deleteWallet(walletId: String, keepBackupFile: Boolean = false, expectedWallet: WalletEntity? = null) {
        val wallet = walletDao.getById(walletId)
            ?: throw IllegalArgumentException("Wallet not found: $walletId")
        if (wallet.isActive || appStatePreferences.getActiveWalletId() == walletId) {
            throw IllegalStateException("Cannot delete the active wallet. Switch to another wallet first.")
        }
        // Delete the wallet row and wallet-scoped caches first, all in one transaction.
        // Only destroy keys after the DB removal commits, otherwise a failure between
        // key destruction and row deletion leaves an orphaned wallet whose keys are gone.
        appDatabase.withTransaction {
            keyManager.walletStorage.requireOpen()
            if (expectedWallet != null) check(ownsInitialCreation(expectedWallet)) {
                "Added wallet identity changed"
            }
            // Retry intent must survive a crash immediately after this transaction commits.
            // A reused identity may retain an older refused intent; this authorized
            // removal atomically supersedes it with the caller's latest backup choice.
            appDatabase.walletPendingCleanupDao().insert(
                com.rjnr.pocketnode.data.database.entity.WalletPendingCleanupEntity(walletId, keepBackupFile)
            )
            // Retire the wallet's event watch first, in this transaction, so no pass can scan the
            // wallet or announce anything for it from here on, even while its script is still
            // registered. The rows themselves are deleted below.
            eventCleanup.retire(walletId)
            // Store lock order is mutex then Room; use DAOs in this existing transaction.
            appDatabase.walletVaultDao().deleteVault(walletId)
            appDatabase.walletVaultDao().deleteLegacy(walletId)
            keyMaterialDao.delete(walletId)
            walletDao.delete(walletId)
            for (table in listOf("history_archive", "dao_history_archive", "history_recovery_jobs")) {
                appDatabase.openHelper.writableDatabase.execSQL("DELETE FROM $table WHERE walletId = ?", arrayOf(walletId))
            }
            appDatabase.openHelper.writableDatabase.execSQL("DELETE FROM history_script_recovery_jobs WHERE parentWalletId = ?", arrayOf(walletId))
            for (network in listOf("MAINNET", "TESTNET")) {
                transactionDao.deleteByWalletAndNetwork(walletId, network)
                balanceCacheDao.deleteByWalletAndNetwork(walletId, network)
                daoCellDao.deleteByWalletAndNetwork(walletId, network)
                // The two in-flight DAO markers are wallet-scoped too. Left
                // behind, they would re-attach to a wallet re-imported under
                // the same id and overlay a confirming state on a position
                // that has nothing in flight (#529).
                pendingDaoWithdrawDao.deleteByWalletAndNetwork(walletId, network)
                pendingDaoUnlockDao.deleteByWalletAndNetwork(walletId, network)
            }
            // #563: its sync progress and the discovery slots recorded on
            // import are this wallet's rows too. Left behind, a wallet
            // removed right after import (Cancel on the sync sheet) would
            // leave them orphaned.
            appDatabase.daoRecoveryDao().deleteGuardsForWallet(walletId)
            appDatabase.daoRecoveryDao().deleteBudgetsForWallet(walletId)
            appDatabase.syncProgressDao().deleteForWallet(walletId)
            subAccountCandidateDao.deleteForParent(walletId)
            // Its send records (pending, broadcast and failed) go with it.
            appDatabase.pendingBroadcastDao().deleteForWallet(walletId)
            // The wallet's event claims go. Its watch rows stay, retired by the call above: a retired
            // row is a tombstone, so a seed built from a wallet list read before this removal can
            // never create a live row for it again.
            appDatabase.eventDao().deleteClaimsForWallet(walletId)
        }
        // Notifications already shown for the removed wallet go with it.
        try {
            eventCleanup.cancelNotifications(walletId)
        } catch (failure: Exception) {
            logger.w(TAG, "Clearing a removed wallet's notifications failed (${failure.javaClass.simpleName})")
        }
        val cleanupComplete = retryWalletCleanup(walletId)
        // #538 review: a deleted wallet's gap-limit sweep markers must not
        // outlive it (they are keyed by walletId, but nothing else ever
        // reads or prunes them otherwise).
        // Removal has committed. Housekeeping must not replace its cleanup outcome with
        // a generic deletion error, which would leave caller gateway/recovery state stale.
        try {
            walletPreferences.clearSweepTxHashes(walletId)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.w(TAG, "Post-removal sweep housekeeping failed (${failure.javaClass.simpleName})")
        }
        // VACUUM must run outside the transaction above, SQLite rejects VACUUM
        // when a transaction is open on the same connection.
        try {
            DatabaseMaintenanceUtil.vacuum(appDatabase)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.w(TAG, "Post-removal database housekeeping failed (${failure.javaClass.simpleName})")
        }
        if (!cleanupComplete) throw WalletCleanupPendingException()
        logger.d(TAG, "Deleted wallet and caches: $walletId")
    }

    /** Startup retries explicit committed removals only; unknown legacy copies are never swept. */
    suspend fun retryPendingWalletCleanup(): Boolean {
        keyManager.walletStorage.requireOpen()
        var complete = true
        for (intent in appDatabase.walletPendingCleanupDao().all()) {
            if (!retryWalletCleanup(intent.walletId)) complete = false
        }
        return complete
    }

    private suspend fun retryWalletCleanup(walletId: String): Boolean {
        repeat(2) {
            try {
                return appDatabase.withTransaction {
                    keyManager.walletStorage.requireOpen()
                    val pending = appDatabase.walletPendingCleanupDao()
                    val intent = pending.get(walletId) ?: return@withTransaction true
                    // Hold the Room writer transaction through file cleanup. A replacement commit
                    // cannot race this ownership check, and an already reused ID is never cleaned.
                    if (walletDao.getById(walletId) != null || keyMaterialDao.getByWalletId(walletId) != null ||
                        appDatabase.walletVaultDao().get(walletId) != null || appDatabase.walletVaultDao().legacy(walletId) != null)
                        return@withTransaction false
                    keyManager.deleteWalletKeys(walletId, keepBackup = intent.keepBackup)
                    pending.delete(walletId)
                    true
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                logger.w(TAG, "Local wallet cleanup remains pending (${failure.javaClass.simpleName})")
            }
        }
        return false
    }

    /**
     * #563: undo an Add Wallet whose post-import sync choice was cancelled.
     * Makes [previousActiveWalletId] active again, then removes only
     * [addedWallet] (its rows and its keys) through [deleteWallet]. No
     * other wallet's data is touched.
     *
     * If the delete fails while the added wallet's row still exists, the
     * added wallet is made active again and the error is rethrown: the
     * wallet stays added and active, as before the cancel. Returns the
     * wallet that is active afterwards.
     */
    suspend fun rollbackAddedWallet(addedWallet: WalletEntity, previousActiveWalletId: String): WalletEntity {
        val addedWalletId = addedWallet.walletId
        require(addedWalletId != previousActiveWalletId) { "Nothing to roll back to" }
        check(ownsInitialCreation(addedWallet)) { "Added wallet identity changed" }
        val previous = walletDao.getById(previousActiveWalletId)
            ?: throw IllegalStateException("Previous wallet not found: $previousActiveWalletId")
        switchActiveWallet(previousActiveWalletId)
        try {
            deleteWallet(addedWalletId, expectedWallet = addedWallet)
        } catch (e: Throwable) {
            if (walletDao.getById(addedWalletId) == null) {
                // The rows are gone (only a later key or VACUUM step failed):
                // the wallet is removed, the rollback stands.
                logger.w(TAG, "Rollback of $addedWalletId finished with an error after its rows were deleted", e)
                return walletDao.getById(previousActiveWalletId) ?: previous
            }
            runCatching { switchActiveWallet(addedWalletId) }
                .onFailure { logger.e(TAG, "Could not re-activate $addedWalletId after a failed rollback", it) }
            throw e
        }
        logger.d(TAG, "Rolled back added wallet $addedWalletId; active again: $previousActiveWalletId")
        return walletDao.getById(previousActiveWalletId) ?: previous
    }

    private suspend fun ownsInitialCreation(expected: WalletEntity): Boolean =
        sameCreatedIdentity(expected, walletDao.getById(expected.walletId)) &&
            appDatabase.walletVaultDao().get(expected.walletId)?.let { it.generation == 0L && !it.cleanupPending } == true &&
            appDatabase.walletVaultDao().legacy(expected.walletId) == null &&
            keyMaterialDao.getKdfVersion(expected.walletId) == 3

    private fun sameCreatedIdentity(expected: WalletEntity, actual: WalletEntity?): Boolean =
        actual != null && expected.copy(isActive = actual.isActive, lastActiveAt = actual.lastActiveAt) == actual

    suspend fun walletCount(): Int = walletDao.count()

    /** Explicit installation reset. The marker survives failure, cancellation and process death. */
    suspend fun factoryReset() {
        recoveryLifetime.invalidate()
        appDatabase.withTransaction { keyManager.walletStorage.beginReset() }
        com.rjnr.pocketnode.ui.screens.auth.ReauthLockEvents.onLocked()
        keyManager.deleteInstallationFiles()
        appDatabase.withTransaction {
            // Row-independent deletion also removes orphan keys, archives and profiles.
            for (table in RESET_TABLES) appDatabase.openHelper.writableDatabase.execSQL("DELETE FROM $table")
        }
        appStatePreferences.clearActiveWalletId()
        // A reset also ends wallet notifications: off again, and nothing left in the shade.
        try {
            walletPreferences.resetEventNotifications()
            eventCleanup.cancelAllNotifications()
        } catch (failure: Exception) {
            logger.w(TAG, "Resetting wallet notifications failed (${failure.javaClass.simpleName})")
        }
        verifyResetEmpty()
    }

    internal suspend fun verifyResetEmpty() {
        keyManager.verifyInstallationFilesEmpty()
        appDatabase.withTransaction {
            for (table in SECRET_TABLES) {
                appDatabase.openHelper.writableDatabase.query("SELECT COUNT(*) FROM $table").use {
                    check(it.moveToFirst() && it.getLong(0) == 0L) { "Wallet reset incomplete." }
                }
            }
        }
    }

    internal val resetBoundary get() = keyManager.walletStorage

    private companion object {
        const val RESTORE_MARK_ATTEMPTS = 3
        val SECRET_TABLES = listOf("wallets", "key_material", "wallet_vault", "wallet_vault_legacy", "wallet_passphrase_profile")
        val RESET_TABLES = SECRET_TABLES + listOf("wallet_pending_cleanup", "history_archive", "dao_history_archive", "history_recovery_jobs", "history_script_recovery_jobs", "history_recovery_epochs", "transactions", "balance_cache", "dao_cells", "pending_dao_withdraws",
            "pending_dao_unlocks", "dao_recovery_guards", "dao_recovery_retry_budget", "sync_progress", "sub_account_candidates", "pending_broadcasts",
            "event_watch", "event_claims")
    }

}

/** Stable identity excludes presentation and activity changes caused by restoring sibling accounts. */
internal fun stableWalletIdentity(wallet: WalletEntity) = wallet.copy(name = "", isActive = false, lastActiveAt = 0, colorIndex = 0)
