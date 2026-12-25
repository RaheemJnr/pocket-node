package com.rjnr.pocketnode.data.storage

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update

/** Read-only presentation seam. Hints never establish chain, spending or DAO authority. */
class HistoryRecoveryReader(
    private val dao: HistoryRecoveryRoomDao,
    /** Round 9 (N2): true once the wallet's verification is done; its archived DAO hints are then stale. */
    private val verificationDone: (walletId: String, network: String) -> Boolean,
) {
    /** Swift does not see default arguments: iOS keeps its one-argument call. */
    constructor(dao: HistoryRecoveryRoomDao) : this(dao, { _, _ -> false })

    /** How many [observePresentation] and [observeRecords] collections are between start and completion. */
    private val activeObservations = kotlinx.coroutines.flow.MutableStateFlow(0)

    fun observePresentation(walletId: String, network: String) = observeRows(walletId, network)
        .map { (archive, hints) -> com.rjnr.pocketnode.data.history.RecoveryPresentation.from(archive, hints) }

    /** The same records as [observePresentation], as values with no wording. */
    fun observeRecords(walletId: String, network: String) = observeRows(walletId, network)
        .map { (archive, hints) -> com.rjnr.pocketnode.data.history.RecoveryRecords.from(archive, hints) }

    private fun observeRows(walletId: String, network: String) = kotlinx.coroutines.flow.combine(
        dao.observeDisplayArchive(walletId, network),
        dao.observeDisplayDaoHints(walletId, network),
    ) { archive, hints -> archive to (if (verificationDone(walletId, network)) emptyList() else hints) }
        .onStart { activeObservations.update { it + 1 } }
        // Runs on cancellation too, and only once the in-flight query has returned: a cancelled
        // collector cannot leave its Room query before the query itself finishes.
        .onCompletion { activeObservations.update { it - 1 } }

    /**
     * Suspends until every [observePresentation] and [observeRecords] collection has completed, or [timeoutMs] passes.
     * True when none is left running. Cancelling a Swift task that iterates the flow does not stop
     * a query already running on the query context, so the owner calls this after cancelling and
     * before closing the database: closing under a running query is a native crash.
     */
    suspend fun awaitObservationsIdle(timeoutMs: Long): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { activeObservations.first { it <= 0 } } != null

    fun observeArchive(walletId: String, network: String) = dao.observeDisplayArchive(walletId, network)
    suspend fun archive(walletId: String, network: String) = dao.displayArchive(walletId, network)
    suspend fun daoHints(walletId: String, network: String) =
        if (verificationDone(walletId, network)) emptyList() else dao.displayDaoHints(walletId, network)
}
