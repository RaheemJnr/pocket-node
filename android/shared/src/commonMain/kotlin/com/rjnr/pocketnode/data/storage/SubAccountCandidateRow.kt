package com.rjnr.pocketnode.data.storage

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * A derivable-but-not-yet-restored slot recorded at parent mnemonic import. Holds only
 * the public lock-script args for the path, never key material. Mirrors the Android
 * app's `SubAccountCandidateEntity`; the lifecycle states are the ones
 * [SubAccountCandidateRecord] declares.
 */
@Entity(
    tableName = "sub_account_candidates",
    primaryKeys = ["parentWalletId", "derivationPath"],
)
data class SubAccountCandidateRow(
    val parentWalletId: String,
    /** Full BIP44 path this slot derives at, the candidate's identity. */
    val derivationPath: String,
    val accountIndex: Int,
    val scriptArgs: String,
    val state: String = SubAccountCandidateRecord.STATE_PENDING,
    val createdAt: Long,
    /** Lowest block this candidate's script was ever registered to scan from (0 = never). */
    val registeredFromBlock: Long = 0,
)

/** Reads and writes [SubAccountCandidateRow]. Same statements as the Android `SubAccountCandidateDao`. */
@Dao
interface SubAccountCandidateRoomDao {

    /** IGNORE: re-import of the same parent must not clobber FOUND/RESTORED states. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(candidates: List<SubAccountCandidateRow>)

    @Query("SELECT * FROM sub_account_candidates WHERE parentWalletId = :parentId ORDER BY accountIndex ASC")
    suspend fun getForParent(parentId: String): List<SubAccountCandidateRow>

    @Query("SELECT * FROM sub_account_candidates WHERE state = :state")
    suspend fun getByState(state: String): List<SubAccountCandidateRow>

    /** All candidate script args across parents. */
    @Query("SELECT scriptArgs FROM sub_account_candidates")
    suspend fun getAllScriptArgs(): List<String>

    /** Drives the "Found N sub-accounts" restore banner. */
    @Query("SELECT * FROM sub_account_candidates WHERE state = :state ORDER BY parentWalletId, accountIndex")
    fun observeByState(state: String): Flow<List<SubAccountCandidateRow>>

    @Query(
        "UPDATE sub_account_candidates SET state = :state " +
            "WHERE parentWalletId = :parentId AND derivationPath = :derivationPath"
    )
    suspend fun updateState(parentId: String, derivationPath: String, state: String)

    /** Records the scan start for a registration, keeping the lowest block ever used. 0 means never registered. */
    @Query(
        "UPDATE sub_account_candidates SET registeredFromBlock = :fromBlock " +
            "WHERE parentWalletId = :parentId AND derivationPath = :derivationPath " +
            "AND (registeredFromBlock = 0 OR registeredFromBlock > :fromBlock)"
    )
    suspend fun updateRegisteredFrom(parentId: String, derivationPath: String, fromBlock: Long)

    /**
     * Re-arms retired chain-axis slots (account index 0) for an explicit re-scan. Account-axis
     * slots are left alone, their EMPTY still gates the restore banner. Returns rows re-armed.
     */
    @Query(
        "UPDATE sub_account_candidates SET state = 'PENDING' " +
            "WHERE parentWalletId = :parentId AND accountIndex = 0 AND state = 'EMPTY'"
    )
    suspend fun reArmEmptyChainSlots(parentId: String): Int

    @Query("DELETE FROM sub_account_candidates WHERE parentWalletId = :parentId")
    suspend fun deleteForParent(parentId: String)
}
