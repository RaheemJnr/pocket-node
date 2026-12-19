package com.rjnr.pocketnode.data.wallet

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.time.FakeClock
import com.rjnr.pocketnode.data.storage.FakeSubAccountCandidateStore
import com.rjnr.pocketnode.data.storage.SubAccountCandidateRecord
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * State machine under test: PENDING -> FOUND on history, PENDING -> EMPTY
 * only when scanned near tip with no history, PENDING preserved when the
 * scan is incomplete or the probe can't answer. Mis-declaring EMPTY
 * mid-scan would permanently hide a real sub-account.
 *
 * Moved from the app module with the reconciler; the cases are the ones that
 * ran against the Room DAO, now against the store seam.
 */
class SubAccountReconcilerTest {

    private val parent = "parent-1"
    private val store = FakeSubAccountCandidateStore()
    private val clock = FakeClock()

    private fun path(index: Int) = "m/44'/309'/$index'/0/0"

    private suspend fun seed(index: Int, args: String, registeredFrom: Long = 1_000L) {
        store.insertAll(
            listOf(
                SubAccountCandidateRecord(
                    parentWalletId = parent,
                    derivationPath = path(index),
                    accountIndex = index,
                    scriptArgs = args,
                    registeredFromBlock = registeredFrom,
                )
            ),
            createdAt = 1L,
        )
    }

    private fun stateOf(index: Int): String =
        store.candidates.getValue(parent to path(index)).state

    private fun reconciler(probe: SubAccountActivityProbe) =
        SubAccountReconciler(store, NoopLogger, probe, clock)

    @Test fun `durable recovery prevents near tip empty until genesis explicitly completes`() = runTest {
        seed(1, "0xaa", registeredFrom = 100_000L)
        val r = reconciler { false }
        r.reconcileNow(mapOf("0xaa" to 200_000L), 200_000L, mapOf((parent to "0xaa") to false))
        assertEquals(SubAccountCandidateRecord.STATE_PENDING, stateOf(1))
        r.reconcileNow(mapOf("0xaa" to 200_000L), 200_000L, mapOf((parent to "0xaa") to true))
        assertEquals(SubAccountCandidateRecord.STATE_EMPTY, stateOf(1))
    }

    @Test
    fun `history flips PENDING to FOUND`() = runTest {
        seed(1, "0xaa")
        reconciler { true }.reconcileNow(mapOf("0xaa" to 500L), tipHeight = 10_000L)
        assertEquals(SubAccountCandidateRecord.STATE_FOUND, stateOf(1))
    }

    @Test
    fun `no history near tip with real coverage retires candidate as EMPTY`() = runTest {
        seed(1, "0xaa", registeredFrom = 100_000L)
        reconciler { false }.reconcileNow(mapOf("0xaa" to 199_500L), tipHeight = 200_000L)
        assertEquals(SubAccountCandidateRecord.STATE_EMPTY, stateOf(1))
    }

    @Test
    fun `no history mid-scan stays PENDING`() = runTest {
        seed(1, "0xaa")
        reconciler { false }.reconcileNow(mapOf("0xaa" to 2_000L), tipHeight = 10_000L)
        assertEquals(SubAccountCandidateRecord.STATE_PENDING, stateOf(1))
    }

    @Test
    fun `unknown tip never declares EMPTY`() = runTest {
        seed(1, "0xaa")
        reconciler { false }.reconcileNow(mapOf("0xaa" to 9_999_999L), tipHeight = 0L)
        assertEquals(SubAccountCandidateRecord.STATE_PENDING, stateOf(1))
    }

    /**
     * Regression: a candidate first registered AT the tip has scanned~tip
     * instantly while covering zero history. Judging that as EMPTY retired
     * every candidate seconds after import (device-test 2026-07). EMPTY needs
     * real coverage.
     */
    @Test
    fun `no history at tip with zero coverage stays PENDING`() = runTest {
        seed(1, "0xaa", registeredFrom = 9_990L) // registered basically at tip
        seed(2, "0xbb", registeredFrom = 0L) // never recorded a start
        reconciler { false }.reconcileNow(mapOf("0xaa" to 10_000L, "0xbb" to 10_000L), tipHeight = 10_000L)
        assertEquals(SubAccountCandidateRecord.STATE_PENDING, stateOf(1))
        assertEquals(SubAccountCandidateRecord.STATE_PENDING, stateOf(2))
    }

    @Test
    fun `unregistered script or indeterminate probe stays PENDING`() = runTest {
        seed(1, "0xaa") // not in scannedByArgs
        seed(2, "0xbb") // probe returns null
        reconciler { args -> if (args == "0xbb") null else true }
            .reconcileNow(mapOf("0xbb" to 9_500L), tipHeight = 10_000L)
        assertEquals(SubAccountCandidateRecord.STATE_PENDING, stateOf(1))
        assertEquals(SubAccountCandidateRecord.STATE_PENDING, stateOf(2))
    }

    @Test
    fun `an indeterminate probe never retires a scanned candidate even with full coverage`() = runTest {
        seed(1, "0xaa", registeredFrom = 100_000L)
        reconciler { null }.reconcileNow(mapOf("0xaa" to 199_999L), tipHeight = 200_000L)
        assertEquals(SubAccountCandidateRecord.STATE_PENDING, stateOf(1))
    }

    @Test
    fun `FOUND survives later empty-looking passes`() = runTest {
        seed(1, "0xaa", registeredFrom = 100_000L)
        reconciler { true }.reconcileNow(mapOf("0xaa" to 199_500L), tipHeight = 200_000L)
        // Second pass with a probe that now says no history (e.g. transient
        // light-client hiccup) must not demote FOUND: only PENDING is judged.
        reconciler { false }.reconcileNow(mapOf("0xaa" to 199_900L), tipHeight = 200_000L)
        assertEquals(SubAccountCandidateRecord.STATE_FOUND, stateOf(1))
    }

    @Test
    fun `the throttled entry runs one pass per 30 seconds`() = runTest {
        seed(1, "0xaa")
        var asked = 0
        val r = reconciler {
            asked++
            null
        }
        val scanned = mapOf("0xaa" to 500L)

        r.reconcile(scanned, 10_000L)
        r.reconcile(scanned, 10_000L)
        assertEquals(1, asked, "the second call inside the interval is dropped")

        clock.advance(SubAccountReconciler.RUN_INTERVAL_MS - 1)
        r.reconcile(scanned, 10_000L)
        assertEquals(1, asked, "still inside the interval")

        clock.advance(1)
        r.reconcile(scanned, 10_000L)
        assertEquals(2, asked, "a pass is allowed again once the interval has passed")
    }

    @Test
    fun `the very first throttled call always runs whatever the clock reads`() = runTest {
        seed(1, "0xaa")
        var asked = 0
        val zeroClock = SubAccountReconciler(store, NoopLogger, { asked++; null }, clock = { 0L })
        zeroClock.reconcile(mapOf("0xaa" to 500L), 10_000L)
        assertEquals(1, asked)
    }
}
