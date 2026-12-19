package com.rjnr.pocketnode.data.storage

/**
 * A derivable-but-not-yet-restored slot, as the sync code reads it.
 *
 * Mirrors the Android app's `SubAccountCandidateEntity` minus `createdAt`,
 * which no sync path reads. The lifecycle states are the same four strings the
 * entity declares, repeated here so shared code can compare against them
 * without reaching into the app module.
 */
data class SubAccountCandidateRecord(
    val parentWalletId: String,
    /** Full BIP44 path this slot derives at — the candidate's identity. */
    val derivationPath: String,
    val accountIndex: Int,
    val scriptArgs: String,
    val state: String = STATE_PENDING,
    /**
     * Lowest block this candidate's script was ever registered to scan from
     * (0 = never registered).
     */
    val registeredFromBlock: Long = 0,
) {
    companion object {
        const val STATE_PENDING = "PENDING"
        const val STATE_FOUND = "FOUND"
        const val STATE_RESTORED = "RESTORED"
        const val STATE_EMPTY = "EMPTY"
    }
}

/**
 * The `sub_account_candidates` reads and writes the registration path and the
 * discovery reconciler perform, narrowed to the ones they need.
 *
 * Android binds it to `SubAccountCandidateDao` through
 * `RoomSubAccountCandidateStore`; iOS binds it to the shared database's DAO
 * through `RoomKmpSubAccountCandidateStore`.
 */
interface SubAccountCandidateStore {

    /** Every candidate recorded for [parentId], lowest account index first. */
    suspend fun getForParent(parentId: String): List<SubAccountCandidateRecord>

    /**
     * Record the scan start for a registration, keeping the LOWEST block ever
     * used (deepest coverage wins; 0 means never registered). Implementations
     * apply the keep-min themselves.
     */
    suspend fun updateRegisteredFrom(
        parentId: String,
        derivationPath: String,
        fromBlock: Long,
    )

    /** Set only after a current canonical recovery snapshot proves this result. */
    suspend fun updateRecoveryState(parentId: String, derivationPath: String, state: String, network: String, generation: String, scriptJson: String, scriptArgs: String) = Unit

    /** Commit the candidate verdict and recovery job completion in one transaction.
     * Candidate-capable stores must implement this; empty platform stores never call it. */
    suspend fun completeRecoveryState(parentId: String, derivationPath: String, state: String, network: String, generation: String, scriptJson: String, scriptArgs: String, tip: Long): Boolean = error("Atomic candidate recovery completion is not supported by this store")

    /**
     * Lock-script args of every candidate on record, across all parents and
     * all lifecycle states. The gap-limit signature check treats them
     * as scripts we know, so a change output landing on one is not a missing
     * change leg.
     */
    suspend fun allScriptArgs(): List<String>

    /**
     * Record [candidates] as new slots, stamped [createdAt]. IGNORE on the
     * (parent, path) key: a re-import of the same parent must not clobber a
     * FOUND or RESTORED state.
     */
    suspend fun insertAll(candidates: List<SubAccountCandidateRecord>, createdAt: Long)

    /** Every candidate in [state], across all parents. */
    suspend fun getByState(state: String): List<SubAccountCandidateRecord>

    /**
     * Move the candidate at ([parentId], [derivationPath]) to [state]. Does
     * nothing when there is no such row.
     */
    suspend fun updateState(parentId: String, derivationPath: String, state: String)
}
