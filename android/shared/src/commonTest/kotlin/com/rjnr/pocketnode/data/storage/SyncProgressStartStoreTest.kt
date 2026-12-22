package com.rjnr.pocketnode.data.storage

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class SyncProgressStartStoreTest {

    private fun row(id: String, net: String, start: Long, saved: Long) =
        SyncProgressRecord(id, net, start, saved, 1L)

    private val rows = FakeSyncProgressStore(
        listOf(row("a", "MAINNET", 500, 900), row("b", "MAINNET", 700, 0), row("a", "TESTNET", 10, 20)),
    )
    private val starts = SyncProgressStartStore(rows)

    @Test
    fun getAndGetAllAreScopedToTheNetwork() = runTest {
        assertEquals(500L, starts.get("a", "MAINNET"))
        assertEquals(10L, starts.get("a", "TESTNET"))
        assertNull(starts.get("b", "TESTNET"))
        assertEquals(mapOf("a" to 500L, "b" to 700L), starts.getAll("MAINNET"))
    }

    @Test
    fun lowerKeepsTheLowerValueAndLeavesTheSavedPointAlone() = runTest {
        assertEquals(1, starts.lower("a", "MAINNET", 300, 5L))
        assertEquals(300L, starts.get("a", "MAINNET"))
        assertEquals(1, starts.lower("a", "MAINNET", 400, 6L))
        assertEquals(300L, starts.get("a", "MAINNET"))
        assertEquals(900L, rows.rows["a" to "MAINNET"]!!.localSavedBlockNumber)
        assertEquals(0, starts.lower("zzz", "MAINNET", 1, 7L))
    }

    @Test
    fun setExactRaisesAndLowers() = runTest {
        assertEquals(1, starts.setExact("a", "MAINNET", 800, 5L))
        assertEquals(800L, starts.get("a", "MAINNET"))
        assertEquals(1, starts.setExact("a", "MAINNET", 100, 6L))
        assertEquals(100L, starts.get("a", "MAINNET"))
        assertEquals(0, starts.setExact("zzz", "MAINNET", 1, 7L))
    }

    @Test
    fun deleteRemovesOnlyThatWalletAndNetwork() = runTest {
        starts.delete("a", "MAINNET")
        assertNull(starts.get("a", "MAINNET"))
        assertEquals(10L, starts.get("a", "TESTNET"))
        assertEquals(700L, starts.get("b", "MAINNET"))
    }
}
