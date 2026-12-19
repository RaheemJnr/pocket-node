package com.rjnr.pocketnode.data.gateway

import kotlin.test.Test
import kotlin.test.assertEquals

/** The iOS DAO screen's bookkeeping rules: the pending-deposit banner and the post-broadcast claim. */
class DaoClaimRulesTest {

    private val hour = 60 * 60 * 1000L

    @Test
    fun `a pending deposit shows while its transaction is unresolved and young`() {
        assertEquals(PendingDepositState.SHOW, pendingDepositState(null, ageMs = 0L, liveHasTx = false))
        assertEquals(PendingDepositState.SHOW, pendingDepositState("PENDING", ageMs = 23 * hour, liveHasTx = false))
        assertEquals(
            PendingDepositState.SHOW,
            pendingDepositState("PENDING", ageMs = PENDING_DEPOSIT_BANNER_TTL_MS, liveHasTx = false),
        )
    }

    @Test
    fun `a pending deposit hides once failed or once it scans live or after a day`() {
        assertEquals(PendingDepositState.HIDE, pendingDepositState("FAILED", ageMs = 0L, liveHasTx = false))
        assertEquals(PendingDepositState.HIDE, pendingDepositState("PENDING", ageMs = 0L, liveHasTx = true))
        assertEquals(PendingDepositState.HIDE, pendingDepositState("CONFIRMED", ageMs = 0L, liveHasTx = true))
        assertEquals(
            PendingDepositState.HIDE,
            pendingDepositState(null, ageMs = PENDING_DEPOSIT_BANNER_TTL_MS + 1, liveHasTx = false),
        )
    }

    @Test
    fun `a claim is released by a terminal transaction`() {
        assertEquals(ClaimFate.RELEASE, daoClaimFate("FAILED", persistedGuardPresent = false, listCleared = false, ageMs = 0L))
        assertEquals(ClaimFate.RELEASE, daoClaimFate("CONFIRMED", persistedGuardPresent = false, listCleared = false, ageMs = 0L))
    }

    @Test
    fun `a claim is released once a persisted guard or the list takes over`() {
        assertEquals(ClaimFate.RELEASE, daoClaimFate(null, persistedGuardPresent = true, listCleared = false, ageMs = 0L))
        assertEquals(ClaimFate.RELEASE, daoClaimFate("PENDING", persistedGuardPresent = false, listCleared = true, ageMs = 0L))
    }

    @Test
    fun `a claim never outlives the hold`() {
        assertEquals(
            ClaimFate.HOLD,
            daoClaimFate("PENDING", persistedGuardPresent = false, listCleared = false, ageMs = DAO_CLAIM_HOLD_MS),
        )
        assertEquals(
            ClaimFate.RELEASE,
            daoClaimFate("PENDING", persistedGuardPresent = false, listCleared = false, ageMs = DAO_CLAIM_HOLD_MS + 1),
        )
    }

    @Test
    fun `an unguarded young claim is held`() {
        assertEquals(ClaimFate.HOLD, daoClaimFate(null, persistedGuardPresent = false, listCleared = false, ageMs = 1L))
    }

    @Test
    fun `outpoint keys match across index spellings and hash case`() {
        val hash = "0x" + "AB".repeat(32)
        assertEquals(normalizedOutPointKey(hash, "0x1"), normalizedOutPointKey(hash.lowercase(), "1"))
        assertEquals("0x" + "ab".repeat(32) + ":0", normalizedOutPointKey(hash, "0x0"))
        assertEquals("0xaa:not-an-index", normalizedOutPointKey("0xAA", "not-an-index"))
    }
}
