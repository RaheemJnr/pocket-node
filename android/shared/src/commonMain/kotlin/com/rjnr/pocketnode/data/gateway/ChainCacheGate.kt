package com.rjnr.pocketnode.data.gateway

/**
 * The verified-chain-cache gate the shared DAO code reads and writes through.
 *
 * Persisted chain claims (headers, `dao_cells`, cached transaction inclusion)
 * may only be shown or acted on while the platform has finished its
 * verification-epoch handoff for that network. Every cached read is bracketed
 * by a [currentRevision] snapshot, and every chain-dependent write of a DAO
 * refresh is staged and applied in one [commitIfCurrent], so a read that a
 * network switch or epoch cleanup superseded can neither retire local intent
 * nor repopulate a cache.
 *
 * Android implements it with `VerificationCacheGate` (unchanged behaviour);
 * iOS with [RoomKmpChainCacheGate], which its `SyncService` opens once its own
 * verification handoff is done.
 */
interface ChainCacheGate {
    /** True once [network]'s cache was verified for the current node run. */
    fun isReady(network: String): Boolean

    /** Bumped on every close; a changed value invalidates earlier reads. */
    fun currentRevision(): Long

    /** [currentRevision], or throws when [network] is not ready. */
    fun requireReadyRevision(network: String): Long

    /** Throws unless [ticket] is still the revision and [network] is ready. */
    fun requireCurrent(network: String, ticket: Long)

    /** Bumped only by a close (node lifecycle), never by a commit. */
    fun lifecycleRevision(): Long

    /**
     * Runs [mutations] in one database transaction, only while [ticket] is
     * current. A close cannot pass this boundary until the SQL commits or
     * rolls back.
     */
    @Throws(Throwable::class)
    suspend fun commitIfCurrent(network: String, ticket: Long, mutations: suspend () -> Unit)
}
