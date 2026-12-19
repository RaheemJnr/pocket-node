package com.rjnr.pocketnode.data.contacts

import com.rjnr.pocketnode.data.database.dao.ContactDao
import com.rjnr.pocketnode.data.database.entity.ContactEntity
import com.rjnr.pocketnode.data.storage.ContactRow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * [ContactStore] over the app's Room [ContactDao]. The shared repository speaks
 * [ContactRow]; the app database keeps [ContactEntity] as its table, so its
 * schema and migrations are untouched. The two carry the same eleven fields.
 */
class RoomContactStore(
    private val dao: ContactDao,
) : ContactStore {
    override fun observeAll(walletId: String): Flow<List<ContactRow>> =
        dao.observeAll(walletId).map { list -> list.map { it.toRow() } }

    override suspend fun getById(id: String): ContactRow? = dao.getById(id)?.toRow()
    override suspend fun getByAddress(address: String): ContactRow? = dao.getByAddress(address)?.toRow()
    override suspend fun search(walletId: String, query: String): List<ContactRow> =
        dao.search(walletId, query).map { it.toRow() }

    override suspend fun recentlyUsed(walletId: String): List<ContactRow> =
        dao.recentlyUsed(walletId).map { it.toRow() }

    override suspend fun insert(row: ContactRow) = dao.insert(row.toEntity())
    override suspend fun update(row: ContactRow) = dao.update(row.toEntity())
    override suspend fun delete(row: ContactRow) = dao.delete(row.toEntity())
    override suspend fun markUsed(id: String, now: Long) = dao.markUsed(id, now)
    override suspend fun count(): Int = dao.count()
}

internal fun ContactEntity.toRow() = ContactRow(
    id = id, walletId = walletId, name = name, address = address, network = network,
    notes = notes, tags = tags, createdAt = createdAt, updatedAt = updatedAt,
    lastUsedAt = lastUsedAt, useCount = useCount,
)

internal fun ContactRow.toEntity() = ContactEntity(
    id = id, walletId = walletId, name = name, address = address, network = network,
    notes = notes, tags = tags, createdAt = createdAt, updatedAt = updatedAt,
    lastUsedAt = lastUsedAt, useCount = useCount,
)
