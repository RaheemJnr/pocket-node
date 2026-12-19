package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.database.entity.DaoRecoveryEntity
import com.rjnr.pocketnode.data.gateway.models.DaoDeposit
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import kotlinx.coroutines.flow.StateFlow

/**
 * The shared DAO code's view of [DaoRecoveryCoordinator]. Every call is the
 * coordinator's own; the guard rows and validated snapshots are copied field
 * for field into the shared types, so two reads compare equal exactly when
 * the coordinator's do.
 */
class AndroidDaoRecoveryView(private val coordinator: DaoRecoveryCoordinator) : DaoRecoveryView {
    override val invalidation: StateFlow<Long> get() = coordinator.invalidation

    override suspend fun guards(network: NetworkType, outPoint: OutPoint): List<DaoRecoveryGuard> =
        coordinator.guards(network, outPoint).map { it.toGuard() }

    override suspend fun validateGuard(network: NetworkType, outPoint: OutPoint, walletId: String?): DaoRecoveryProof? =
        coordinator.validateGuard(network, outPoint, walletId)?.let {
            DaoRecoveryProof(it.guard.toGuard(), it.receipt, it.lifecycle)
        }

    override suspend fun project(network: NetworkType, walletId: String?, position: DaoDeposit): DaoDeposit =
        coordinator.project(network, walletId, position)
}

private fun DaoRecoveryEntity.toGuard() = DaoRecoveryGuard(
    walletId = walletId,
    network = network,
    genesisHash = genesisHash,
    transactionHash = transactionHash,
    outputIndex = outputIndex,
    capacity = capacity,
    depositBlockNumber = depositBlockNumber,
    scriptJson = scriptJson,
    withdrawBlockNumber = withdrawBlockNumber,
    withdrawBlockHash = withdrawBlockHash,
    storeGeneration = storeGeneration,
    runNonce = runNonce,
    proofVersion = proofVersion,
)
