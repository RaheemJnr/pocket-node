package com.rjnr.pocketnode.data.contacts

import com.rjnr.pocketnode.data.storage.ContactRow
import kotlinx.coroutines.flow.Flow

/**
 * Persistence seam for [ContactRepository]: the address book's row operations,
 * with no validation. Android binds it to the app's Room `ContactDao`
 * (`RoomContactStore`), iOS to the shared database ([RoomKmpContactStore]).
 *
 * Scoping is the store's contract: [observeAll] and [search] return the
 * wallet's rows plus the global ones (`walletId IS NULL`), [recentlyUsed]
 * returns the wallet's own rows only, and [getById] / [getByAddress] look across
 * every row. [insert] must fail on a duplicate primary key rather than replace.
 */
interface ContactStore {
    fun observeAll(walletId: String): Flow<List<ContactRow>>
    suspend fun getById(id: String): ContactRow?
    suspend fun getByAddress(address: String): ContactRow?

    /** [query] already carries its `%` wildcards. At most 20 rows, most recently used first, never-used last. */
    suspend fun search(walletId: String, query: String): List<ContactRow>

    /** At most 5 rows with a use count above zero, most used first. */
    suspend fun recentlyUsed(walletId: String): List<ContactRow>
    suspend fun insert(row: ContactRow)
    suspend fun update(row: ContactRow)
    suspend fun delete(row: ContactRow)

    /** Bumps the use count and stamps [now] in one write. */
    suspend fun markUsed(id: String, now: Long)
    suspend fun count(): Int
}
