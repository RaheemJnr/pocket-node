package com.rjnr.pocketnode.data.storage

import androidx.room.immediateTransaction
import androidx.room.useWriterConnection
import com.rjnr.pocketnode.data.gateway.ChainCacheGate
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.Volatile

/**
 * The iOS [ChainCacheGate], over the shared database.
 *
 * iOS runs its verification-epoch handoff in `SyncService` (the same
 * `get_verification_epoch` check and [VerificationCacheRoomDao.invalidate]
 * cleanup Android's gate runs), then calls [markVerified] for the network. [close]
 * runs on shutdown and on the Forgot-PIN erase. Same readiness semantics as
 * Android's `VerificationCacheGate`: nothing is ready until a handoff
 * finished in this process, a close bumps both revisions, and a commit is
 * refused unless its ticket is still current.
 *
 * [markVerified] and [close] take the commit lock, so the state is written under
 * one lock whichever thread resumes them. The state is one immutable snapshot, so a reader on another thread sees either the old or
 * the new one, never a mix. [close] waits for a commit already inside its
 * transaction, so it never lands mid-commit; a commit whose ticket the close
 * made stale is refused before it writes anything, and the end-of-transaction
 * check still rolls back a batch whose state changed some other way.
 *
 * @param transaction runs its block in one writer transaction. Production
 *   uses [forDatabase]; tests may pass a plain runner.
 */
class RoomKmpChainCacheGate(
    private val transaction: suspend (suspend () -> Unit) -> Unit,
) : ChainCacheGate {

    private class State(val revision: Long, val lifecycle: Long, val ready: Set<String>)

    @Volatile
    private var state = State(revision = 0L, lifecycle = 0L, ready = emptySet())

    private val commits = Mutex()

    override fun isReady(network: String): Boolean = network in state.ready

    override fun currentRevision(): Long = state.revision

    override fun lifecycleRevision(): Long = state.lifecycle

    override fun requireReadyRevision(network: String): Long {
        val snapshot = state
        check(network in snapshot.ready) { "Chain cache verification is not ready" }
        return snapshot.revision
    }

    override fun requireCurrent(network: String, ticket: Long) {
        val snapshot = state
        check(snapshot.revision == ticket && network in snapshot.ready) { "Chain cache verification changed" }
    }

    /**
     * Counts every [close] the moment it is requested, before it waits for the
     * commit lock. A handoff takes this as its token when it starts
     * ([handoffToken]) and [markVerified] refuses it if a close was requested
     * since: a verification that began before a close must not re-validate
     * what the close was meant to invalidate. A handoff that starts after the
     * close request carries the newer token and queues behind the close on the
     * same lock, so it survives it.
     */
    @Volatile
    private var closeRequests = 0L

    /** The token a handoff passes to [markVerified]; read when the handoff starts. */
    fun handoffToken(): Long = closeRequests

    /**
     * [network]'s cache is verified for this node run. Takes the same lock as
     * [close] and a commit, so the state is never written from two threads at
     * once. Answers false (and changes nothing) when a close was requested
     * after [token] was read.
     */
    suspend fun markVerified(network: String, token: Long = closeRequests): Boolean = commits.withLock {
        if (token != closeRequests) return@withLock false
        val snapshot = state
        state = State(snapshot.revision, snapshot.lifecycle, setOf(network))
        true
    }

    /**
     * Nothing is verified any more; every earlier ticket is stale.
     *
     * Waits for a commit that is already inside its transaction, as Android's
     * `VerificationCacheGate.close` does by holding the same mutex a commit
     * holds: when this returns, no commit staged against the old state is
     * still writing, so the caller may close the database after it. A close
     * therefore never lands in the middle of a commit; a commit that has not
     * started yet is refused by its stale ticket.
     *
     * Must not be called from inside a [commitIfCurrent] block: the commit
     * holds the lock this waits for, so the call would never return.
     */
    @Throws(Throwable::class)
    suspend fun close() {
        closeRequests += 1
        commits.withLock {
            val snapshot = state
            state = State(snapshot.revision + 1, snapshot.lifecycle + 1, emptySet())
        }
    }

    @Throws(Throwable::class)
    override suspend fun commitIfCurrent(network: String, ticket: Long, mutations: suspend () -> Unit) =
        commits.withLock {
            currentCoroutineContext().ensureActive()
            requireCurrent(network, ticket)
            transaction {
                mutations()
                // Checked again last, inside the transaction: a close that
                // landed meanwhile rolls the whole batch back.
                requireCurrent(network, ticket)
            }
        }

    companion object {
        /** A gate whose commits run in one immediate writer transaction of [database]. */
        fun forDatabase(database: PocketNodeCoreDatabase): RoomKmpChainCacheGate =
            RoomKmpChainCacheGate { block ->
                database.useWriterConnection { transactor -> transactor.immediateTransaction { block() } }
            }
    }
}
