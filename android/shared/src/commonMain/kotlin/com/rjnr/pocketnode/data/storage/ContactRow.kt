package com.rjnr.pocketnode.data.storage

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * Address book entry. A null `walletId` is a global contact visible from every wallet;
 * otherwise the contact is scoped to that wallet. Mirrors the Android app's
 * `ContactEntity`, including the defaults on `lastUsedAt` and `useCount`.
 */
@Entity(
    tableName = "contacts",
    indices = [
        Index(value = ["address"], name = "idx_contacts_address"),
        Index(value = ["walletId"], name = "idx_contacts_walletId"),
    ],
)
data class ContactRow(
    @PrimaryKey val id: String,
    val walletId: String?,
    val name: String,
    val address: String,
    val network: String,
    val notes: String?,
    val tags: String?,
    val createdAt: Long,
    val updatedAt: Long,
    @ColumnInfo(defaultValue = "NULL") val lastUsedAt: Long?,
    @ColumnInfo(defaultValue = "0") val useCount: Int,
)

/**
 * Reads and writes [ContactRow]. Same statements as the Android `ContactDao`.
 *
 * Scoping differs per read. [observeAll] and [search] take a `walletId` and return that
 * wallet's rows plus the global ones (`walletId IS NULL`). [recentlyUsed] filters on
 * `walletId = :walletId` only, so it excludes global contacts. [getById], [getByAddress]
 * and [count] take no `walletId` and look across every row. `insert` aborts on a
 * duplicate primary key so the caller can offer an update instead of replacing.
 */
@Dao
interface ContactRoomDao {

    @Query(
        "SELECT * FROM contacts " +
            "WHERE walletId = :walletId OR walletId IS NULL " +
            "ORDER BY name COLLATE NOCASE ASC"
    )
    fun observeAll(walletId: String): Flow<List<ContactRow>>

    @Query("SELECT * FROM contacts WHERE id = :id")
    suspend fun getById(id: String): ContactRow?

    @Query("SELECT * FROM contacts WHERE address = :address LIMIT 1")
    suspend fun getByAddress(address: String): ContactRow?

    /** Substring search over name and address. [q] already carries its `%` wildcards. Capped at 20. */
    @Query(
        "SELECT * FROM contacts " +
            "WHERE (walletId = :walletId OR walletId IS NULL) " +
            "AND (name LIKE :q OR address LIKE :q) " +
            "ORDER BY lastUsedAt IS NULL, lastUsedAt DESC " +
            "LIMIT 20"
    )
    suspend fun search(walletId: String, q: String): List<ContactRow>

    /** Top 5 most-used contacts for the wallet. */
    @Query(
        "SELECT * FROM contacts " +
            "WHERE walletId = :walletId AND useCount > 0 " +
            "ORDER BY useCount DESC, lastUsedAt DESC " +
            "LIMIT 5"
    )
    suspend fun recentlyUsed(walletId: String): List<ContactRow>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(row: ContactRow)

    @Update
    suspend fun update(row: ContactRow)

    @Delete
    suspend fun delete(row: ContactRow)

    /** Bumps the count and the timestamp in one write so the recent ordering stays consistent. */
    @Query("UPDATE contacts SET useCount = useCount + 1, lastUsedAt = :now WHERE id = :id")
    suspend fun markUsed(id: String, now: Long)

    @Query("SELECT COUNT(*) FROM contacts")
    suspend fun count(): Int

    /** Every contact of every wallet. Only the iOS UI tests' launch reset calls it. */
    @Query("DELETE FROM contacts")
    suspend fun deleteAllForTesting()
}
