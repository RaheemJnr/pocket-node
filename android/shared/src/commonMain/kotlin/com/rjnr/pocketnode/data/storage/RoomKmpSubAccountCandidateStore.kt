package com.rjnr.pocketnode.data.storage

/**
 * [SubAccountCandidateStore] over the shared database's `sub_account_candidates`
 * table, the iOS binding.
 *
 * Bound to one network's database: the found/empty state and the registered
 * start block are observations of that chain, so each network keeps its own
 * (Android keeps one network-neutral table). Empty until something writes
 * candidate rows (import-time discovery, or the reconciler's state changes), so
 * until then every read answers like [EmptySubAccountCandidateStore].
 *
 * Swift calls the four `@Throws` members at the bottom, not the interface's:
 * an override cannot carry a different `@Throws` filter than the interface,
 * and without one a Room failure (a database file that cannot be opened) is an
 * uncaught Kotlin exception that ends the process, instead of an error
 * `SyncService` can log and move past.
 */
class RoomKmpSubAccountCandidateStore(
    private val dao: SubAccountCandidateRoomDao,
) : SubAccountCandidateStore {

    override suspend fun getForParent(parentId: String): List<SubAccountCandidateRecord> =
        dao.getForParent(parentId).map { it.toRecord() }

    /** The keep-min lives in the SQL statement, never a read-modify-write here. */
    override suspend fun updateRegisteredFrom(
        parentId: String,
        derivationPath: String,
        fromBlock: Long,
    ) = dao.updateRegisteredFrom(parentId, derivationPath, fromBlock)

    override suspend fun allScriptArgs(): List<String> = dao.getAllScriptArgs()

    override suspend fun insertAll(candidates: List<SubAccountCandidateRecord>, createdAt: Long) =
        dao.insertAll(candidates.map { it.toRow(createdAt) })

    override suspend fun getByState(state: String): List<SubAccountCandidateRecord> =
        dao.getByState(state).map { it.toRecord() }

    override suspend fun updateState(parentId: String, derivationPath: String, state: String) =
        dao.updateState(parentId, derivationPath, state)

    // The same four calls, for Swift: a failure is thrown as an error it can catch.

    /** [insertAll], throwing. */
    @Throws(Throwable::class)
    suspend fun recordSlots(candidates: List<SubAccountCandidateRecord>, createdAt: Long) =
        insertAll(candidates, createdAt)

    /** [getByState], throwing. */
    @Throws(Throwable::class)
    suspend fun slotsIn(state: String): List<SubAccountCandidateRecord> = getByState(state)

    /** [getForParent], throwing. */
    @Throws(Throwable::class)
    suspend fun slotsOf(parentId: String): List<SubAccountCandidateRecord> = getForParent(parentId)

    /** [updateState], throwing. */
    @Throws(Throwable::class)
    suspend fun moveSlot(parentId: String, derivationPath: String, state: String) =
        updateState(parentId, derivationPath, state)
}

internal fun SubAccountCandidateRecord.toRow(createdAt: Long) = SubAccountCandidateRow(
    parentWalletId = parentWalletId,
    derivationPath = derivationPath,
    accountIndex = accountIndex,
    scriptArgs = scriptArgs,
    state = state,
    createdAt = createdAt,
    registeredFromBlock = registeredFromBlock,
)

internal fun SubAccountCandidateRow.toRecord() = SubAccountCandidateRecord(
    parentWalletId = parentWalletId,
    derivationPath = derivationPath,
    accountIndex = accountIndex,
    scriptArgs = scriptArgs,
    state = state,
    registeredFromBlock = registeredFromBlock,
)
