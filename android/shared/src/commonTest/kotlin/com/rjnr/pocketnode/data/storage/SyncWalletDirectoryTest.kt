package com.rjnr.pocketnode.data.storage

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The snapshot registry iOS pushes its wallet list into: what it accepts, what
 * it refuses, and that a refusal leaves the previous list in place.
 */
class SyncWalletDirectoryTest {

    private fun wallet(id: String, lastActiveAt: Long = 0L) = WalletRecord(
        walletId = id,
        mainnetAddress = "ckb1$id",
        testnetAddress = "ckt1$id",
        lastActiveAt = lastActiveAt,
    )

    private val directory = SyncWalletDirectory()
    private val a = wallet("A")
    private val b = wallet("B")

    @Test
    fun `starts empty`() = runTest {
        assertTrue(directory.allWallets().isEmpty())
        assertEquals("", directory.current().activeWalletId)
        assertFalse(directory.contains("A"))
    }

    @Test
    fun `a valid list replaces the snapshot and every wallet is answered`() = runTest {
        assertTrue(directory.replace(listOf(a, b), "B"))

        assertEquals(listOf(a, b), directory.allWallets(), "every wallet, not only the active one")
        assertEquals(SyncWalletDirectory.Snapshot(listOf(a, b), "B"), directory.current())
        assertTrue(directory.contains("A"))
        assertTrue(directory.contains("B"))
        assertFalse(directory.contains("C"))
    }

    @Test
    fun `ids are matched exactly and never case folded`() {
        val upper = wallet("6F1C2A9E-0000-4000-8000-00000000000A")
        assertTrue(directory.replace(listOf(upper), upper.walletId))

        assertTrue(directory.contains(upper.walletId))
        assertFalse(directory.contains(upper.walletId.lowercase()))
    }

    @Test
    fun `a duplicate id is refused and the previous list stays`() = runTest {
        assertTrue(directory.replace(listOf(a), "A"))

        assertFalse(directory.replace(listOf(b, b.copy(lastActiveAt = 9L)), "B"))

        assertEquals(SyncWalletDirectory.Snapshot(listOf(a), "A"), directory.current())
    }

    @Test
    fun `a blank or empty id is refused`() = runTest {
        assertTrue(directory.replace(listOf(a), "A"))

        assertFalse(directory.replace(listOf(a, wallet("")), "A"))
        assertFalse(directory.replace(listOf(a, wallet("  ")), "A"))

        assertEquals(listOf(a), directory.allWallets())
    }

    @Test
    fun `an active id that is not in the list is refused`() = runTest {
        assertTrue(directory.replace(listOf(a), "A"))

        assertFalse(directory.replace(listOf(a, b), "C"))
        assertFalse(directory.replace(emptyList(), "A"), "an empty list has no active wallet")

        assertEquals(SyncWalletDirectory.Snapshot(listOf(a), "A"), directory.current())
    }

    @Test
    fun `the snapshot is a copy and not the caller's list`() = runTest {
        val list = mutableListOf(a)
        assertTrue(directory.replace(list, "A"))

        list += b

        assertEquals(listOf(a), directory.allWallets())
    }
}
