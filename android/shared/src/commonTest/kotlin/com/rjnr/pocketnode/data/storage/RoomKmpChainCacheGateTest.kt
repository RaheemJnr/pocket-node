package com.rjnr.pocketnode.data.storage

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The iOS chain-cache gate's state rules, the same ones Android's
 * VerificationCacheGate keeps: nothing is ready before a handoff, one network
 * at a time, and a close makes every earlier ticket stale. The Room
 * transaction itself is pinned in VerificationCacheIosTest.
 */
class RoomKmpChainCacheGateTest {

    private val ran = mutableListOf<String>()
    private val gate = RoomKmpChainCacheGate { block -> block() }

    @Test
    fun `nothing is ready before the handoff`() {
        assertFalse(gate.isReady("TESTNET"))
        assertFailsWith<IllegalStateException> { gate.requireReadyRevision("TESTNET") }
    }

    @Test
    fun `a handoff readies exactly one network`() = runTest {
        assertTrue(gate.markVerified("TESTNET"))
        assertTrue(gate.isReady("TESTNET"))
        assertFalse(gate.isReady("MAINNET"))
        assertTrue(gate.markVerified("MAINNET"))
        assertFalse(gate.isReady("TESTNET"))
    }

    @Test
    fun `a close bumps both revisions and stales every ticket`() = runTest {
        gate.markVerified("TESTNET")
        val ticket = gate.requireReadyRevision("TESTNET")
        val lifecycle = gate.lifecycleRevision()
        gate.close()
        assertEquals(ticket + 1, gate.currentRevision())
        assertEquals(lifecycle + 1, gate.lifecycleRevision())
        gate.markVerified("TESTNET")
        assertFailsWith<IllegalStateException> { gate.requireCurrent("TESTNET", ticket) }
        assertFailsWith<IllegalStateException> { gate.commitIfCurrent("TESTNET", ticket) { ran += "stale" } }
        assertEquals(emptyList<String>(), ran)
    }

    @Test
    fun `a current ticket commits`() = runTest {
        gate.markVerified("TESTNET")
        gate.commitIfCurrent("TESTNET", gate.requireReadyRevision("TESTNET")) { ran += "first" }
        assertEquals(listOf("first"), ran)
    }

    @Test
    fun `a close waits for the commit already in flight and the commit lands`() = runTest {
        gate.markVerified("TESTNET")
        val ticket = gate.requireReadyRevision("TESTNET")
        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val commit = launch {
            gate.commitIfCurrent("TESTNET", ticket) {
                ran += "writing"
                inside.complete(Unit)
                release.await()
                ran += "written"
            }
        }
        inside.await()

        val closed = launch {
            gate.close()
            ran += "closed"
        }
        runCurrent()
        assertFalse(closed.isCompleted, "close must not return while a commit is inside its transaction")
        assertTrue(gate.isReady("TESTNET"), "and the gate is not closed under it")

        release.complete(Unit)
        commit.join()
        closed.join()

        assertEquals(listOf("writing", "written", "closed"), ran, "the commit finished before the close")
        assertFalse(gate.isReady("TESTNET"))
        assertFailsWith<IllegalStateException> { gate.requireCurrent("TESTNET", ticket) }
    }

    @Test
    fun `a commit that starts after a close is refused and writes nothing`() = runTest {
        gate.markVerified("TESTNET")
        val ticket = gate.requireReadyRevision("TESTNET")
        gate.close()
        gate.markVerified("TESTNET")

        assertFailsWith<IllegalStateException> { gate.commitIfCurrent("TESTNET", ticket) { ran += "stale" } }
        assertEquals(emptyList<String>(), ran)
    }

    @Test
    fun `a handoff that began before a pending close is refused and never revalidates old tickets`() = runTest {
        gate.markVerified("TESTNET")
        val old = gate.requireReadyRevision("TESTNET")
        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val commit = launch {
            gate.commitIfCurrent("TESTNET", old) {
                inside.complete(Unit)
                release.await()
            }
        }
        inside.await()
        val token = gate.handoffToken() // a handoff starts here
        val closing = launch { gate.close() } // a close is requested; it waits for the commit
        runCurrent()

        // The handoff finishes while the close is still pending: it must be refused,
        // not recorded and then silently wiped by the close.
        var accepted: Boolean? = null
        val handoff = launch { accepted = gate.markVerified("TESTNET", token) }
        runCurrent()
        release.complete(Unit)
        commit.join()
        closing.join()
        handoff.join()

        assertEquals(false, accepted)
        assertFalse(gate.isReady("TESTNET"), "nothing is ready, and the caller was told so")
        assertFailsWith<IllegalStateException> { gate.requireCurrent("TESTNET", old) }
    }

    @Test
    fun `a handoff that began after the close request survives it`() = runTest {
        gate.markVerified("TESTNET")
        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val commit = launch {
            gate.commitIfCurrent("TESTNET", gate.requireReadyRevision("TESTNET")) {
                inside.complete(Unit)
                release.await()
            }
        }
        inside.await()
        val closing = launch { gate.close() }
        runCurrent()

        val token = gate.handoffToken() // began after the close was requested
        var accepted: Boolean? = null
        val handoff = launch { accepted = gate.markVerified("TESTNET", token) }
        runCurrent()
        release.complete(Unit)
        commit.join()
        closing.join()
        handoff.join()

        assertEquals(true, accepted)
        assertTrue(gate.isReady("TESTNET"), "queued behind the close on the same lock, so it is not lost")
    }

    @Test
    fun `markVerified waits for a commit in flight instead of writing under it`() = runTest {
        gate.markVerified("TESTNET")
        val ticket = gate.requireReadyRevision("TESTNET")
        val inside = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val commit = launch {
            gate.commitIfCurrent("TESTNET", ticket) {
                inside.complete(Unit)
                release.await()
                ran += "commit"
            }
        }
        inside.await()
        val marked = launch {
            gate.markVerified("MAINNET")
            ran += "marked"
        }
        runCurrent()
        assertFalse(marked.isCompleted)
        release.complete(Unit)
        commit.join()
        marked.join()

        assertEquals(listOf("commit", "marked"), ran)
    }
}
