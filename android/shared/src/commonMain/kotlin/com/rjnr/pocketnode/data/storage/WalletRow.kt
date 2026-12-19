package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

/**
 * One wallet or HD sub-account. Mirrors the Android app's `WalletEntity` field for field.
 *
 * iOS: never written. iOS keeps its wallet list in `wallet.json`
 * (`Services/Wallet/WalletStore.swift`), so the `wallets` table in its per-network
 * databases stays empty. The fields map one to one, should the list ever move:
 *
 * | iOS `WalletRecord`              | [WalletRow]                     | Notes                                              |
 * |---------------------------------|---------------------------------|----------------------------------------------------|
 * | id                              | walletId                        | verbatim, never case-folded                        |
 * | name, type, derivationPath      | name, type, derivationPath      | type is "mnemonic" or "raw_key" on both            |
 * | parentWalletId, accountIndex    | parentWalletId, accountIndex    |                                                    |
 * | mainnetAddress, testnetAddress  | mainnetAddress, testnetAddress  |                                                    |
 * | (computed)                      | isActive                        | id == the document's activeWalletId, never stored  |
 * | createdAt, lastActiveAt         | createdAt, lastActiveAt         | epoch ms; lastActiveAt defaults to createdAt       |
 * | colorIndex                      | colorIndex                      | defaults to 0                                      |
 * | mnemonicBackedUp                | (none)                          | iOS only; Android keeps it on `key_material`       |
 */
@Entity(tableName = "wallets")
data class WalletRow(
    @PrimaryKey val walletId: String,
    val name: String,
    val type: String,                    // "mnemonic" | "raw_key"
    val derivationPath: String?,         // BIP44 path, null for raw_key
    val parentWalletId: String?,         // non-null for HD sub-accounts
    val accountIndex: Int = 0,           // BIP44 account index (0 for primary)
    val mainnetAddress: String = "",
    val testnetAddress: String = "",
    val isActive: Boolean = false,
    val createdAt: Long = 0L,
    val lastActiveAt: Long = 0L,
    val colorIndex: Int = 0,
)

/** Reads and writes [WalletRow]. Same statements as the Android `WalletDao`. */
@Dao
interface WalletRoomDao {

    @Query("SELECT * FROM wallets ORDER BY createdAt ASC")
    fun getAllFlow(): Flow<List<WalletRow>>

    @Query("SELECT * FROM wallets ORDER BY createdAt ASC")
    suspend fun getAll(): List<WalletRow>

    @Query("SELECT * FROM wallets WHERE walletId = :walletId")
    suspend fun getById(walletId: String): WalletRow?

    @Query("SELECT * FROM wallets WHERE isActive = 1 LIMIT 1")
    suspend fun getActive(): WalletRow?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(wallet: WalletRow)

    @Update
    suspend fun update(wallet: WalletRow)

    @Query("UPDATE wallets SET isActive = 0")
    suspend fun deactivateAll()

    @Query("UPDATE wallets SET isActive = 1 WHERE walletId = :walletId")
    suspend fun activate(walletId: String)

    @Query("UPDATE wallets SET name = :name WHERE walletId = :walletId")
    suspend fun updateName(walletId: String, name: String)

    @Query("DELETE FROM wallets WHERE walletId = :walletId")
    suspend fun delete(walletId: String)

    @Query("SELECT COUNT(*) FROM wallets")
    suspend fun count(): Int

    @Query("SELECT * FROM wallets WHERE isActive = 1 LIMIT 1")
    fun getActiveWallet(): Flow<WalletRow?>

    @Query("SELECT * FROM wallets ORDER BY createdAt ASC")
    fun getAllWallets(): Flow<List<WalletRow>>

    @Query("SELECT * FROM wallets WHERE parentWalletId = :parentId ORDER BY accountIndex ASC")
    fun getSubAccounts(parentId: String): Flow<List<WalletRow>>

    @Query("SELECT * FROM wallets WHERE parentWalletId = :parentId ORDER BY accountIndex ASC")
    suspend fun getSubAccountsList(parentId: String): List<WalletRow>

    @Query("UPDATE wallets SET name = :name WHERE walletId = :walletId")
    suspend fun rename(walletId: String, name: String)

    @Query("UPDATE wallets SET lastActiveAt = :timestamp WHERE walletId = :walletId")
    suspend fun updateLastActiveAt(walletId: String, timestamp: Long)
}
