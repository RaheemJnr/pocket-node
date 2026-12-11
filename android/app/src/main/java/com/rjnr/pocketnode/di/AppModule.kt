package com.rjnr.pocketnode.di

import android.content.Context
import androidx.room.Room
import androidx.room.RoomDatabase
import com.rjnr.pocketnode.data.auth.AuthManager
import com.rjnr.pocketnode.data.auth.PinManager
import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.crypto.Blake2b
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.crypto.KeystoreEncryptionManager
import com.rjnr.pocketnode.data.database.MIGRATION_1_2
import com.rjnr.pocketnode.data.database.MIGRATION_2_3
import com.rjnr.pocketnode.data.database.MIGRATION_3_4
import com.rjnr.pocketnode.data.database.MIGRATION_4_5
import com.rjnr.pocketnode.data.database.MIGRATION_5_6
import com.rjnr.pocketnode.data.database.MIGRATION_6_7
import com.rjnr.pocketnode.data.database.MIGRATION_7_8
import com.rjnr.pocketnode.data.database.MIGRATION_8_9
import com.rjnr.pocketnode.data.database.MIGRATION_9_10
import com.rjnr.pocketnode.data.database.MIGRATION_10_11
import com.rjnr.pocketnode.data.database.MIGRATION_11_12
import com.rjnr.pocketnode.data.database.MIGRATION_12_13
import com.rjnr.pocketnode.data.database.MIGRATION_13_14
import com.rjnr.pocketnode.data.database.MIGRATION_14_15
import com.rjnr.pocketnode.data.database.MIGRATION_15_16
import com.rjnr.pocketnode.data.database.MIGRATION_16_17
import com.rjnr.pocketnode.data.database.MIGRATION_17_18
import com.rjnr.pocketnode.data.database.MIGRATION_20_21
import com.rjnr.pocketnode.data.database.MIGRATION_19_20
import com.rjnr.pocketnode.data.database.MIGRATION_18_19
import com.rjnr.pocketnode.data.database.dao.BalanceCacheDao
import com.rjnr.pocketnode.data.database.dao.ContactDao
import com.rjnr.pocketnode.data.database.dao.DaoCellDao
import com.rjnr.pocketnode.data.database.dao.HeaderCacheDao
import com.rjnr.pocketnode.data.database.dao.KeyMaterialDao
import com.rjnr.pocketnode.data.database.dao.PendingBroadcastDao
import com.rjnr.pocketnode.data.database.dao.SyncProgressDao
import com.rjnr.pocketnode.data.database.dao.TransactionDao
import com.rjnr.pocketnode.data.database.dao.WalletDao
import com.rjnr.pocketnode.data.migration.WalletMigrationHelper
import com.rjnr.pocketnode.data.gateway.CacheManager
import com.rjnr.pocketnode.data.gateway.DaoSyncManager
import com.rjnr.pocketnode.data.gateway.GatewayRepository
import com.rjnr.pocketnode.data.gateway.TipSource
import com.rjnr.pocketnode.data.sync.LifecycleProvider
import com.rjnr.pocketnode.data.sync.ProcessLifecycleProvider
import com.rjnr.pocketnode.data.sync.LedgerTransactionStatusGateway
import com.rjnr.pocketnode.data.sync.TransactionStatusGateway
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.wallet.KeyManager
import com.rjnr.pocketnode.data.wallet.MnemonicManager
import com.rjnr.pocketnode.data.wallet.WalletPreferences
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.ktor.client.HttpClient
import io.ktor.client.engine.android.Android
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import com.rjnr.pocketnode.data.crypto.KeyStoreMigrationHelper
import com.rjnr.pocketnode.data.crypto.KeyBackupManager
import android.content.SharedPreferences
import java.io.File
import javax.inject.Named
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideVaultPrompt(): com.rjnr.pocketnode.data.vault.VaultPrompt = com.rjnr.pocketnode.ui.security.WalletPassphraseDialog()

    @Provides
    @Singleton
    fun provideVaultValidator(mnemonicManager: MnemonicManager) = com.rjnr.pocketnode.data.vault.WalletSecretValidator(mnemonicManager)

    @Provides
    @Singleton
    fun provideVaultDevice(authManager: AuthManager): com.rjnr.pocketnode.data.vault.VaultDeviceAuthentication =
        com.rjnr.pocketnode.data.vault.DeviceVaultKeyStore(authManager)

    @Provides
    @Singleton
    fun provideVaultCleanup(@ApplicationContext context: Context, backup: KeyBackupManager, db: AppDatabase, keyManager: KeyManager, legacy: KeyStoreMigrationHelper): com.rjnr.pocketnode.data.vault.VaultLegacyCleanup =
        com.rjnr.pocketnode.data.vault.WalletLegacyCleanup(context, backup, db, keyManager, legacy)

    @Provides
    @Singleton
    fun provideVaultCoordinator(db: AppDatabase, store: com.rjnr.pocketnode.data.vault.WalletVaultStore,
        crypto: com.rjnr.pocketnode.data.vault.WalletEnvelopeCrypto, validator: com.rjnr.pocketnode.data.vault.WalletSecretValidator,
        prompt: com.rjnr.pocketnode.data.vault.VaultPrompt, device: com.rjnr.pocketnode.data.vault.VaultDeviceAuthentication,
        cleanup: com.rjnr.pocketnode.data.vault.VaultLegacyCleanup) =
        com.rjnr.pocketnode.data.vault.WalletVaultCoordinator(db, store, crypto, validator, prompt, device, cleanup)

    @Provides
    @Singleton
    fun provideBlake2b(): Blake2b = Blake2b()

    @Provides
    @Singleton
    fun provideKeyManager(
        @ApplicationContext context: Context,
        mnemonicManager: MnemonicManager,
        keyBackupManager: KeyBackupManager,
        keyStoreMigrationHelper: KeyStoreMigrationHelper,
        authManager: AuthManager,
        logger: Logger,
    ): KeyManager = KeyManager(context, mnemonicManager, logger).also {
        it.keyBackupManager = keyBackupManager
        it.keyStoreMigrationHelper = keyStoreMigrationHelper
        it.authManager = authManager
    }

    @Provides
    @Singleton
    fun provideKeyBackupManager(
        @ApplicationContext context: Context,
        logger: Logger,
    ): KeyBackupManager = KeyBackupManager(File(context.filesDir, "key_backups"), logger, com.rjnr.pocketnode.data.wallet.WalletStorageBoundary(context))

    @Provides
    @Singleton
    fun provideMnemonicManager(): MnemonicManager = MnemonicManager()

    @Provides
    @Singleton
    fun provideJson(): Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    @Provides
    @Singleton
    fun provideHttpClient(json: Json): HttpClient = HttpClient(Android) {
        engine {
            connectTimeout = 10_000  // 10 seconds
            socketTimeout = 10_000   // 10 seconds
        }
        install(ContentNegotiation) {
            json(json)
        }
    }

    @Provides
    @Singleton
    fun provideAuthManager(
        @ApplicationContext context: Context
    ): AuthManager = AuthManager(context)

    @Provides
    @Singleton
    fun providePinManager(
        @ApplicationContext context: Context,
        blake2b: Blake2b,
        logger: Logger,
    ): PinManager = PinManager(context, blake2b, logger)

    @Provides
    @Singleton
    fun provideAppDatabase(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "pocket_node.db")
            .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9, MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12, MIGRATION_12_13, MIGRATION_13_14, MIGRATION_14_15, MIGRATION_15_16, MIGRATION_16_17, MIGRATION_17_18, MIGRATION_18_19, MIGRATION_19_20, MIGRATION_20_21)
            .build()

    @Provides
    fun provideTransactionDao(db: AppDatabase): TransactionDao = db.transactionDao()

    @Provides
    fun provideBalanceCacheDao(db: AppDatabase): BalanceCacheDao = db.balanceCacheDao()

    @Provides
    fun provideHeaderCacheDao(db: AppDatabase): HeaderCacheDao = db.headerCacheDao()

    @Provides
    fun provideDaoCellDao(db: AppDatabase): DaoCellDao = db.daoCellDao()

    @Provides
    @Singleton
    fun providePendingDaoWithdrawDao(db: AppDatabase): com.rjnr.pocketnode.data.database.dao.PendingDaoWithdrawDao =
        db.pendingDaoWithdrawDao()

    @Provides
    @Singleton
    fun providePendingDaoUnlockDao(db: AppDatabase): com.rjnr.pocketnode.data.database.dao.PendingDaoUnlockDao =
        db.pendingDaoUnlockDao()

    @Provides
    fun provideWalletDao(db: AppDatabase): WalletDao = db.walletDao()

    @Provides
    fun provideSubAccountCandidateDao(db: AppDatabase): com.rjnr.pocketnode.data.database.dao.SubAccountCandidateDao =
        db.subAccountCandidateDao()

    @Provides
    fun provideKeyMaterialDao(db: AppDatabase): KeyMaterialDao = db.keyMaterialDao()

    @Provides
    fun provideWalletVaultDao(db: AppDatabase): com.rjnr.pocketnode.data.database.dao.WalletVaultDao = db.walletVaultDao()

    @Provides
    fun provideContactDao(db: AppDatabase): ContactDao = db.contactDao()

    @Provides
    fun provideSyncProgressDao(db: AppDatabase): SyncProgressDao = db.syncProgressDao()

    @Provides
    @Singleton
    fun providePendingBroadcastDao(db: AppDatabase): PendingBroadcastDao = db.pendingBroadcastDao()

    @Provides
    @Singleton
    fun provideKeystoreEncryptionManager(): KeystoreEncryptionManager = KeystoreEncryptionManager()

    @Provides
    @Singleton
    @Named("migrationPrefs")
    fun provideMigrationPrefs(@ApplicationContext context: Context): SharedPreferences =
        context.getSharedPreferences("key_migration", Context.MODE_PRIVATE)

    @Provides
    @Singleton
    fun provideKeyStoreMigrationHelper(
        database: AppDatabase,
        keyMaterialDao: KeyMaterialDao,
        encryptionManager: KeystoreEncryptionManager,
        @Named("migrationPrefs") migrationPrefs: SharedPreferences,
        logger: Logger,
    ): KeyStoreMigrationHelper = KeyStoreMigrationHelper(keyMaterialDao, encryptionManager, migrationPrefs, logger, database)

    @Provides
    @Singleton
    fun provideKeystoreV2MigrationHelper(
        database: AppDatabase,
        keyMaterialDao: KeyMaterialDao,
        encryptionManager: KeystoreEncryptionManager,
        @Named("migrationPrefs") migrationPrefs: SharedPreferences,
        logger: Logger,
    ): com.rjnr.pocketnode.data.crypto.KeystoreV2MigrationHelper =
        com.rjnr.pocketnode.data.crypto.KeystoreV2MigrationHelper(
            keyMaterialDao, encryptionManager, migrationPrefs, logger = logger, database = database
        )

    @Provides
    @Singleton
    fun provideCacheManager(
        transactionDao: TransactionDao,
        balanceCacheDao: BalanceCacheDao,
        logger: Logger,
        verificationCacheGate: com.rjnr.pocketnode.data.gateway.VerificationCacheGate,
    ): CacheManager = CacheManager(transactionDao, balanceCacheDao, logger, verificationCacheGate)

    @Provides
    @Singleton
    fun provideDaoSyncManager(
        headerCacheDao: HeaderCacheDao,
        daoCellDao: DaoCellDao,
        pendingDaoWithdrawDao: com.rjnr.pocketnode.data.database.dao.PendingDaoWithdrawDao,
        pendingDaoUnlockDao: com.rjnr.pocketnode.data.database.dao.PendingDaoUnlockDao,
        logger: Logger,
        verificationCacheGate: com.rjnr.pocketnode.data.gateway.VerificationCacheGate,
    ): DaoSyncManager = DaoSyncManager(
        headerCacheDao, daoCellDao, pendingDaoWithdrawDao, pendingDaoUnlockDao, logger, verificationCacheGate,
    )

    @Provides
    @Singleton
    fun provideTipSource(impl: GatewayRepository): TipSource = impl

    @Provides
    @Singleton
    fun provideTransactionStatusGateway(
        ledgerReader: com.rjnr.pocketnode.data.gateway.LedgerReader,
    ): TransactionStatusGateway = LedgerTransactionStatusGateway(ledgerReader)

    @Provides
    @Singleton
    fun provideLifecycleProvider(impl: ProcessLifecycleProvider): LifecycleProvider = impl

    @Provides
    @Singleton
    fun provideDaoGateway(
        appDatabase: AppDatabase,
        daoSyncManager: DaoSyncManager,
        daoDepositReader: com.rjnr.pocketnode.data.gateway.DaoDepositReader,
        daoHeaderResolver: com.rjnr.pocketnode.data.gateway.DaoHeaderResolver,
        lightClient: com.rjnr.pocketnode.data.gateway.LightClientReadOnly,
        transactionBuilder: TransactionBuilder,
        sendPipeline: com.rjnr.pocketnode.data.send.SendPipeline,
        logger: Logger,
        verificationCacheGate: com.rjnr.pocketnode.data.gateway.VerificationCacheGate,
        recovery: com.rjnr.pocketnode.data.gateway.DaoRecoveryCoordinator,
    ): com.rjnr.pocketnode.data.gateway.DaoGateway = com.rjnr.pocketnode.data.gateway.DaoGateway(
        appDatabase, daoSyncManager, daoDepositReader, daoHeaderResolver,
        lightClient, transactionBuilder, sendPipeline, logger, verificationCacheGate, recovery,
    )

    @Provides
    @Singleton
    fun provideGapLimitGateway(
        appDatabase: AppDatabase,
        walletPreferences: WalletPreferences,
        keyManager: KeyManager,
        subAccountDiscovery: com.rjnr.pocketnode.data.wallet.SubAccountDiscovery,
        transactionBuilder: TransactionBuilder,
        ledgerReader: com.rjnr.pocketnode.data.gateway.LedgerReader,
        pendingBroadcastDao: PendingBroadcastDao,
        sendPipeline: com.rjnr.pocketnode.data.send.SendPipeline,
        json: Json,
        logger: Logger,
    ): com.rjnr.pocketnode.data.gateway.GapLimitGateway = com.rjnr.pocketnode.data.gateway.GapLimitGateway(
        appDatabase, walletPreferences, keyManager, subAccountDiscovery,
        transactionBuilder, ledgerReader, pendingBroadcastDao, sendPipeline, json, logger,
    )

    @Provides
    @Singleton
    fun provideGatewayRepository(
        keyManager: KeyManager,
        walletPreferences: WalletPreferences,
        json: Json,
        cacheManager: CacheManager,
        walletMigrationHelper: WalletMigrationHelper,
        walletDao: WalletDao,
        appDatabase: AppDatabase,
        syncProgressDao: SyncProgressDao,
        sendPipeline: com.rjnr.pocketnode.data.send.SendPipeline,
        syncCoordinator: com.rjnr.pocketnode.data.gateway.SyncCoordinator,
        daoGateway: com.rjnr.pocketnode.data.gateway.DaoGateway,
        gapLimitGateway: com.rjnr.pocketnode.data.gateway.GapLimitGateway,
        lightClient: com.rjnr.pocketnode.data.gateway.LightClientReadOnly,
        ledgerReader: com.rjnr.pocketnode.data.gateway.LedgerReader,
        subAccountReconciler: com.rjnr.pocketnode.data.wallet.SubAccountReconciler,
        syncServiceCommands: com.rjnr.pocketnode.data.sync.contract.SyncServiceCommands,
        nodeLifecycle: com.rjnr.pocketnode.data.gateway.NodeLifecycle,
        syncEngine: com.rjnr.pocketnode.data.sync.SyncEngine,
        startupReconciler: com.rjnr.pocketnode.data.gateway.StartupReconciler,
        logger: Logger,
        // The Hilt singleton that VerificationCacheGate and WalletRepository invalidate.
        recoveryLifetime: com.rjnr.pocketnode.data.gateway.DaoRecoveryLifetime,
        upgradeRescan: com.rjnr.pocketnode.data.gateway.UpgradeRescanAdvisor,
    ): GatewayRepository = GatewayRepository(keyManager, walletPreferences, json, cacheManager, walletMigrationHelper, walletDao, appDatabase, syncProgressDao, sendPipeline, syncCoordinator, daoGateway, gapLimitGateway, lightClient, ledgerReader, subAccountReconciler, syncServiceCommands, nodeLifecycle, syncEngine, startupReconciler, logger, recoveryLifetime, upgradeRescan)

    /**
     * Production activity probe for sub-account discovery (#82 phase 2):
     * one nativeGetTransactions(limit=1) against the candidate's lock
     * script. Null (indeterminate) when the light client returns null —
     * the reconciler retries on a later pass instead of mis-classifying.
     */
    @Provides
    @Singleton
    fun provideSubAccountActivityProbe(json: Json): com.rjnr.pocketnode.data.wallet.SubAccountActivityProbe =
        com.rjnr.pocketnode.data.wallet.SubAccountActivityProbe { scriptArgs ->
            // Blocking JNI read: keep it off the caller's (possibly main) dispatcher.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching {
                val searchKey = com.rjnr.pocketnode.data.gateway.models.JniSearchKey(
                    script = com.rjnr.pocketnode.data.gateway.models.Script(
                        codeHash = com.rjnr.pocketnode.data.gateway.models.Script.SECP256K1_CODE_HASH,
                        hashType = "type",
                        args = scriptArgs,
                    )
                )
                val raw = com.nervosnetwork.ckblightclient.LightClientNative.nativeGetTransactions(
                    json.encodeToString(
                        com.rjnr.pocketnode.data.gateway.models.JniSearchKey.serializer(),
                        searchKey,
                    ),
                    "desc",
                    1,
                    null,
                ) ?: return@runCatching null
                val page = json.decodeFromString<
                    com.rjnr.pocketnode.data.gateway.models.JniPagination<
                        com.rjnr.pocketnode.data.gateway.models.JniTxWithCell>>(raw)
                page.objects.isNotEmpty()
            }.getOrNull()
            }
        }

    /** #623: live per-script scan cursor from nativeGetScripts; null when unreadable. */
    @Provides
    @Singleton
    fun provideScriptCursorProbe(json: Json): com.rjnr.pocketnode.data.wallet.ScriptCursorProbe =
        com.rjnr.pocketnode.data.wallet.ScriptCursorProbe { scriptArgs ->
            // Blocking JNI read: keep it off the caller's (possibly main) dispatcher.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val wanted = scriptArgs.toSet()
                    val raw = com.nervosnetwork.ckblightclient.LightClientNative.nativeGetScripts()
                    if (raw == null || wanted.isEmpty()) {
                        emptyMap()
                    } else {
                        json.decodeFromString<List<com.rjnr.pocketnode.data.gateway.models.JniScriptStatus>>(raw)
                            .filter { it.script.args in wanted }
                            .mapNotNull { status ->
                                status.blockNumber.removePrefix("0x").toLongOrNull(16)
                                    ?.let { status.script.args to it }
                            }
                            .toMap()
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyMap()
                }
            }
        }
}
