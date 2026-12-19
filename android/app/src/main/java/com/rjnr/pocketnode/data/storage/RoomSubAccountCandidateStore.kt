package com.rjnr.pocketnode.data.storage

import com.rjnr.pocketnode.data.database.dao.SubAccountCandidateDao
import com.rjnr.pocketnode.data.database.entity.SubAccountCandidateEntity
import javax.inject.Inject
import javax.inject.Singleton

/** Room binding for the shared [SubAccountCandidateStore] seam. */
@Singleton
class RoomSubAccountCandidateStore @Inject constructor(
    private val dao: SubAccountCandidateDao,
) : SubAccountCandidateStore {

    override suspend fun getForParent(parentId: String): List<SubAccountCandidateRecord> =
        dao.getForParent(parentId).map { it.toRecord() }

    override suspend fun updateRegisteredFrom(
        parentId: String,
        derivationPath: String,
        fromBlock: Long,
    ) = dao.updateRegisteredFrom(parentId, derivationPath, fromBlock)

    override suspend fun updateRecoveryState(parentId: String, derivationPath: String, state: String, network: String, generation: String, scriptJson: String, scriptArgs: String) =
        dao.applyRecoveryState(parentId, derivationPath, state, network, generation, scriptJson, scriptArgs)

    override suspend fun completeRecoveryState(parentId: String, derivationPath: String, state: String, network: String, generation: String, scriptJson: String, scriptArgs: String, tip: Long) =
        dao.completeRecoveryState(parentId, derivationPath, state, network, generation, scriptJson, scriptArgs, tip)

    override suspend fun allScriptArgs(): List<String> = dao.getAllScriptArgs()

    override suspend fun insertAll(candidates: List<SubAccountCandidateRecord>, createdAt: Long) =
        dao.insertAll(
            candidates.map {
                SubAccountCandidateEntity(
                    parentWalletId = it.parentWalletId,
                    derivationPath = it.derivationPath,
                    accountIndex = it.accountIndex,
                    scriptArgs = it.scriptArgs,
                    state = it.state,
                    createdAt = createdAt,
                    registeredFromBlock = it.registeredFromBlock,
                )
            }
        )

    override suspend fun getByState(state: String): List<SubAccountCandidateRecord> =
        dao.getByState(state).map { it.toRecord() }

    override suspend fun updateState(parentId: String, derivationPath: String, state: String) =
        dao.updateState(parentId, derivationPath, state)
}

private fun SubAccountCandidateEntity.toRecord() = SubAccountCandidateRecord(
    parentWalletId = parentWalletId,
    derivationPath = derivationPath,
    accountIndex = accountIndex,
    scriptArgs = scriptArgs,
    state = state,
    registeredFromBlock = registeredFromBlock,
)
