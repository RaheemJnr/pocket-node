package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.database.dao.DaoCellDao
import com.rjnr.pocketnode.data.database.entity.DaoCellEntity
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Room binding for the shared [DaoCellStore] seam.
 *
 * A pure field-for-field mapping in both directions: [DaoCellRow] carries exactly the
 * columns [DaoCellEntity] does (`SchemaParityTest` guards that), so nothing is
 * defaulted or dropped, and the DAO's REPLACE and rows-affected semantics reach shared
 * code unchanged. Failures propagate, as the seam documents.
 */
@Singleton
class RoomDaoCellStore @Inject constructor(
    private val dao: DaoCellDao,
) : DaoCellStore {

    override suspend fun getActiveByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow> =
        dao.getActiveByWalletAndNetwork(walletId, network).map { it.toRow() }

    override suspend fun getCompletedByWalletAndNetwork(walletId: String, network: String): List<DaoCellRow> =
        dao.getCompletedByWalletAndNetwork(walletId, network).map { it.toRow() }

    override suspend fun getByOutPoint(txHash: String, index: String): DaoCellRow? =
        dao.getByOutPoint(txHash, index)?.toRow()

    override suspend fun upsert(row: DaoCellRow) = dao.upsert(row.toEntity())

    override suspend fun upsertAll(rows: List<DaoCellRow>) = dao.upsertAll(rows.map { it.toEntity() })

    override suspend fun updateStatus(txHash: String, index: String, status: String, updatedAt: Long) =
        dao.updateStatus(txHash, index, status, updatedAt)

    override suspend fun updateCompensation(
        txHash: String,
        index: String,
        network: String,
        walletId: String,
        compensation: Long,
    ): Int = dao.updateCompensation(txHash, index, network, walletId, compensation)

    override suspend fun deleteByNetwork(network: String) = dao.deleteByNetwork(network)

    override suspend fun deleteAll() = dao.deleteAll()
}

internal fun DaoCellEntity.toRow(): DaoCellRow = DaoCellRow(
    txHash = txHash,
    index = index,
    capacity = capacity,
    status = status,
    depositBlockNumber = depositBlockNumber,
    depositBlockHash = depositBlockHash,
    depositEpochHex = depositEpochHex,
    withdrawBlockNumber = withdrawBlockNumber,
    withdrawBlockHash = withdrawBlockHash,
    withdrawEpochHex = withdrawEpochHex,
    compensation = compensation,
    unlockEpochHex = unlockEpochHex,
    depositTimestamp = depositTimestamp,
    network = network,
    lastUpdatedAt = lastUpdatedAt,
    walletId = walletId,
)

internal fun DaoCellRow.toEntity(): DaoCellEntity = DaoCellEntity(
    txHash = txHash,
    index = index,
    capacity = capacity,
    status = status,
    depositBlockNumber = depositBlockNumber,
    depositBlockHash = depositBlockHash,
    depositEpochHex = depositEpochHex,
    withdrawBlockNumber = withdrawBlockNumber,
    withdrawBlockHash = withdrawBlockHash,
    withdrawEpochHex = withdrawEpochHex,
    compensation = compensation,
    unlockEpochHex = unlockEpochHex,
    depositTimestamp = depositTimestamp,
    network = network,
    lastUpdatedAt = lastUpdatedAt,
    walletId = walletId,
)
