package com.rjnr.pocketnode.data.gateway

import com.rjnr.pocketnode.data.gateway.models.DaoDeposit
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.OutPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** CKB indexes are hexadecimal even without 0x. Reject signed/overflow aliases. */
data class RecoveryOutPoint(val transactionHash: String, val outputIndex: Long) {
    companion object {
        fun from(outPoint: OutPoint): RecoveryOutPoint {
            val hash = outPoint.txHash.lowercase()
            require(Regex("0x[0-9a-f]{64}").matches(hash))
            val index = outPoint.index.removePrefix("0x")
            require(index.isNotEmpty() && index.all { it in '0'..'9' || it.lowercaseChar() in 'a'..'f' })
            val number = requireNotNull(index.toLongOrNull(16))
            require(number in 0..0xffff_ffffL)
            return RecoveryOutPoint(hash, number)
        }
    }
}

/**
 * One durable withdrawal-recovery guard, as the shared DAO code sees it.
 * Mirrors the Android `dao_recovery_guards` row field for field, so two reads
 * of the same guard compare equal exactly when the rows do.
 */
data class DaoRecoveryGuard(
    val walletId: String,
    val network: String,
    val genesisHash: String,
    val transactionHash: String,
    val outputIndex: Long,
    val capacity: Long,
    val depositBlockNumber: Long,
    val scriptJson: String,
    val withdrawBlockNumber: Long,
    val withdrawBlockHash: String,
    val storeGeneration: String,
    val runNonce: String,
    val proofVersion: Int,
)

/** A guard whose native receipt validated just now, at [lifecycle]. */
data class DaoRecoveryProof(
    val guard: DaoRecoveryGuard,
    val receipt: DaoRecoveryReceipt,
    val lifecycle: Long,
)

/**
 * What the shared DAO code needs from withdrawal recovery: the durable guards
 * for an outpoint, a fresh native validation of one, and the projection that
 * strips any withdrawal evidence a guard no longer backs.
 *
 * Android adapts `DaoRecoveryCoordinator`. iOS has no recovery adoption or
 * durable guards yet and uses [NoDaoRecovery].
 */
interface DaoRecoveryView {
    /** Bumped whenever a validated receipt stops being current. */
    val invalidation: StateFlow<Long>

    suspend fun guards(network: NetworkType, outPoint: OutPoint): List<DaoRecoveryGuard>

    suspend fun validateGuard(network: NetworkType, outPoint: OutPoint, walletId: String? = null): DaoRecoveryProof?

    suspend fun project(network: NetworkType, walletId: String?, position: DaoDeposit): DaoDeposit
}

/**
 * The platform without recovery adoption: no guards exist, so nothing is ever
 * validated and every position is returned exactly as read. Same capability
 * statement as [com.rjnr.pocketnode.data.send.NoDaoRecoveryAdoption] on the
 * send side.
 */
object NoDaoRecovery : DaoRecoveryView {
    private val never = MutableStateFlow(0L)
    override val invalidation: StateFlow<Long> = never.asStateFlow()

    override suspend fun guards(network: NetworkType, outPoint: OutPoint): List<DaoRecoveryGuard> = emptyList()

    override suspend fun validateGuard(network: NetworkType, outPoint: OutPoint, walletId: String?): DaoRecoveryProof? = null

    override suspend fun project(network: NetworkType, walletId: String?, position: DaoDeposit): DaoDeposit = position
}
