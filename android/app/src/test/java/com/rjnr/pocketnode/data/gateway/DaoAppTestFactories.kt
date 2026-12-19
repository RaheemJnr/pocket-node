package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.dao.DaoCellDao
import com.rjnr.pocketnode.data.database.dao.HeaderCacheDao
import com.rjnr.pocketnode.data.database.dao.PendingDaoUnlockDao
import com.rjnr.pocketnode.data.database.dao.PendingDaoWithdrawDao
import com.rjnr.pocketnode.data.send.SendPipeline
import com.rjnr.pocketnode.data.storage.RoomDaoCellStore
import com.rjnr.pocketnode.data.storage.RoomHeaderCache
import com.rjnr.pocketnode.data.storage.RoomPendingBroadcastStore
import com.rjnr.pocketnode.data.storage.RoomPendingDaoUnlockStore
import com.rjnr.pocketnode.data.storage.RoomPendingDaoWithdrawStore
import com.rjnr.pocketnode.data.storage.RoomTransactionStore
import com.rjnr.pocketnode.data.transaction.TransactionBuilder
import com.rjnr.pocketnode.data.database.entity.DaoCellEntity
import com.rjnr.pocketnode.data.gateway.models.DaoDeposit
import com.rjnr.pocketnode.data.gateway.models.EpochInfo
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.storage.toEntity
import com.rjnr.pocketnode.data.storage.toRow
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json

/*
 * Entity-shaped bridges for main's tests, which work on Room DaoCellEntity
 * rows. The shared mapping works on DaoCellRow; these convert through the
 * same RoomDaoCellStore mappers production uses.
 */

internal fun DaoDeposit.toDaoCellEntity(network: String, walletId: String, nowMs: Long): DaoCellEntity =
    toDaoCellRow(network, walletId, nowMs).toEntity()

internal fun DaoCellEntity.toUnverifiedCacheProjection(): DaoDeposit = toRow().toUnverifiedCacheProjection()

internal suspend fun DaoCellEntity.toCachedDeposit(recovery: DaoRecoveryCoordinator): DaoDeposit =
    toRow().toCachedDeposit(AndroidDaoRecoveryView(recovery))

internal suspend fun DaoCellEntity.toOutsideWindowDeposit(recovery: DaoRecoveryCoordinator): DaoDeposit =
    toRow().toOutsideWindowDeposit(AndroidDaoRecoveryView(recovery))

internal fun DaoCellEntity.withoutWithdrawalEvidence(): DaoCellEntity = toRow().withoutWithdrawalEvidence().toEntity()

internal fun DaoCellEntity.hasResolvedWithdrawalHeaders(): Boolean = toRow().hasResolvedWithdrawalHeaders()

internal suspend fun DaoDepositReader.recomputeCachedCompensation(
    entity: DaoCellEntity,
    cachedDao: suspend (blockHash: String) -> String?,
): Long? = recomputeCachedCompensation(entity.toRow(), cachedDao)

internal suspend fun DaoDepositReader.revalidateCachedWithdrawing(
    entity: DaoCellEntity,
    currentEpoch: EpochInfo?,
    network: NetworkType,
): DaoCellEntity = revalidateCachedWithdrawing(entity.toRow(), currentEpoch, network).toEntity()

/** Main's app LightClientReadOnly defaulted to IO; the shared one names its context. */
internal fun LightClientReadOnly(lightClient: LightClientApi, json: Json, logger: Logger): LightClientReadOnly =
    LightClientReadOnly(lightClient, json, logger, Dispatchers.IO)

/*
 * Public main's app DAO tests build DaoSyncManager, DaoHeaderResolver,
 * DaoDepositReader and DaoGateway from Room DAOs and the app's
 * VerificationCacheGate / DaoRecoveryCoordinator. Those classes are shared
 * now, so these factories assemble them exactly as production does in
 * SharedModule: the Room store adapters, the gate as the ChainCacheGate, the
 * coordinator through AndroidDaoRecoveryView, and the bridge through
 * AndroidLightClientApi over JniLightClient, which Robolectric shadows with
 * DaoUnlockShadowLightClientNative just as the old direct native calls were.
 */

/** The production bridge binding; its natives are shadowed per test class. */
internal fun shadowedBridge(): LightClientApi = AndroidLightClientApi(JniLightClient())

internal fun DaoSyncManager(
    headerCacheDao: HeaderCacheDao,
    daoCellDao: DaoCellDao,
    pendingDaoWithdrawDao: PendingDaoWithdrawDao,
    pendingDaoUnlockDao: PendingDaoUnlockDao,
    logger: Logger,
    verificationCacheGate: ChainCacheGate,
): DaoSyncManager = DaoSyncManager(
    RoomDaoCellStore(daoCellDao),
    RoomHeaderCache(headerCacheDao),
    RoomPendingDaoUnlockStore(pendingDaoUnlockDao),
    RoomPendingDaoWithdrawStore(pendingDaoWithdrawDao),
    logger,
    verificationCacheGate,
)

internal fun DaoHeaderResolver(json: Json, daoSyncManager: DaoSyncManager, logger: Logger): DaoHeaderResolver =
    DaoHeaderResolver(json, daoSyncManager, shadowedBridge(), logger)

internal fun DaoDepositReader(
    json: Json,
    daoHeaderResolver: DaoHeaderResolver,
    logger: Logger,
    recovery: DaoRecoveryCoordinator,
    ledgerReader: LedgerReader,
): DaoDepositReader = DaoDepositReader(json, daoHeaderResolver, shadowedBridge(), logger, AndroidDaoRecoveryView(recovery), ledgerReader)

internal fun DaoGateway(
    appDatabase: AppDatabase,
    daoSyncManager: DaoSyncManager,
    daoDepositReader: DaoDepositReader,
    daoHeaderResolver: DaoHeaderResolver,
    lightClient: LightClientReadOnly,
    transactionBuilder: TransactionBuilder,
    sendPipeline: SendPipeline,
    logger: Logger,
    verificationCacheGate: VerificationCacheGate,
    recovery: DaoRecoveryCoordinator,
): DaoGateway = DaoGateway(
    pendingDaoWithdraws = RoomPendingDaoWithdrawStore(appDatabase.pendingDaoWithdrawDao()),
    pendingDaoUnlocks = RoomPendingDaoUnlockStore(appDatabase.pendingDaoUnlockDao()),
    transactionStore = RoomTransactionStore(
        appDatabase.transactionDao(),
        CacheManager(appDatabase.transactionDao(), appDatabase.balanceCacheDao(), logger, verificationCacheGate),
    ),
    daoSyncManager = daoSyncManager,
    daoDepositReader = daoDepositReader,
    daoHeaderResolver = daoHeaderResolver,
    lightClient = lightClient,
    lightClientApi = shadowedBridge(),
    transactionBuilder = transactionBuilder,
    sendPipeline = sendPipeline,
    logger = logger,
    daoCells = RoomDaoCellStore(appDatabase.daoCellDao()),
    headerCache = RoomHeaderCache(appDatabase.headerCacheDao()),
    verificationCacheGate = verificationCacheGate,
    recovery = AndroidDaoRecoveryView(recovery),
    pendingBroadcasts = RoomPendingBroadcastStore(appDatabase.pendingBroadcastDao()),
)
