package com.rjnr.pocketnode.data.contacts

import com.rjnr.pocketnode.data.storage.ContactRoomDao
import com.rjnr.pocketnode.data.storage.ContactRow
import kotlinx.coroutines.flow.Flow

/**
 * [ContactStore] over the shared-core Room database, the iOS binding. Every
 * member is a straight call into [ContactRoomDao]; the SQL lives there.
 */
class RoomKmpContactStore(
    private val dao: ContactRoomDao,
) : ContactStore {
    override fun observeAll(walletId: String): Flow<List<ContactRow>> = dao.observeAll(walletId)
    override suspend fun getById(id: String): ContactRow? = dao.getById(id)
    override suspend fun getByAddress(address: String): ContactRow? = dao.getByAddress(address)
    override suspend fun search(walletId: String, query: String): List<ContactRow> = dao.search(walletId, query)
    override suspend fun recentlyUsed(walletId: String): List<ContactRow> = dao.recentlyUsed(walletId)
    override suspend fun insert(row: ContactRow) = dao.insert(row)
    override suspend fun update(row: ContactRow) = dao.update(row)
    override suspend fun delete(row: ContactRow) = dao.delete(row)
    override suspend fun markUsed(id: String, now: Long) = dao.markUsed(id, now)
    override suspend fun count(): Int = dao.count()
}
