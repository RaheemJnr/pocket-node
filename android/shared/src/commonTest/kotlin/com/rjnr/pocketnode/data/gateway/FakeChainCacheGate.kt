package com.rjnr.pocketnode.data.gateway

/**
 * A [ChainCacheGate] for the shared DAO tests: every network is verified
 * unless [ready] says otherwise, and a commit runs its mutations in line.
 * [close] makes every earlier ticket stale, like the real gates.
 */
class FakeChainCacheGate(
    var ready: (String) -> Boolean = { true },
) : ChainCacheGate {
    private var revision = 0L
    private var lifecycle = 0L

    /** Every commit that ran, by network. */
    val commits = mutableListOf<String>()

    override fun isReady(network: String): Boolean = ready(network)
    override fun currentRevision(): Long = revision
    override fun lifecycleRevision(): Long = lifecycle

    override fun requireReadyRevision(network: String): Long {
        check(isReady(network)) { "Chain cache verification is not ready" }
        return revision
    }

    override fun requireCurrent(network: String, ticket: Long) {
        check(revision == ticket && isReady(network)) { "Chain cache verification changed" }
    }

    @Throws(Throwable::class)
    override suspend fun commitIfCurrent(network: String, ticket: Long, mutations: suspend () -> Unit) {
        requireCurrent(network, ticket)
        mutations()
        commits += network
    }

    fun close() {
        revision += 1
        lifecycle += 1
    }
}
