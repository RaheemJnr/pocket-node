package com.rjnr.pocketnode.data.contacts

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.ContactRow
import com.rjnr.pocketnode.data.storage.createIosPocketNodeCoreDatabase
import com.rjnr.pocketnode.data.wallet.AddressUtils
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * [RoomKmpContactStore] against a real database on the simulator: the scoping
 * of each read, the search order that must not use `NULLS LAST` (SQLite before
 * 3.30), and the repository running over it end to end.
 */
class RoomKmpContactStoreIosTest {

    private val path = NSTemporaryDirectory() + "m4-contacts-${Random.nextLong()}.db"
    private val db = createIosPocketNodeCoreDatabase(path)
    private val store = RoomKmpContactStore(db.contacts())

    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        db.close()
        val files = NSFileManager.defaultManager
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    private fun row(
        id: String,
        name: String,
        walletId: String? = "w1",
        lastUsedAt: Long? = null,
        useCount: Int = 0,
    ) = ContactRow(
        id = id, walletId = walletId, name = name, address = "ckt1_$id", network = "testnet",
        notes = null, tags = null, createdAt = 1L, updatedAt = 1L,
        lastUsedAt = lastUsedAt, useCount = useCount,
    )

    @Test
    fun `search puts used contacts first by recency and never-used last`() = runTest {
        store.insert(row("never", "Never"))
        store.insert(row("old", "Old", lastUsedAt = 100L))
        store.insert(row("new", "New", lastUsedAt = 300L))
        store.insert(row("mid", "Mid", lastUsedAt = 200L))

        assertEquals(listOf("New", "Mid", "Old", "Never"), store.search("w1", "%ckt1%").map { it.name })
    }

    @Test
    fun `reads are scoped to the wallet plus global rows`() = runTest {
        store.insert(row("a", "Alice", walletId = "w1", useCount = 1))
        store.insert(row("b", "Bob", walletId = null, useCount = 1))
        store.insert(row("c", "Carol", walletId = "w2", useCount = 1))

        assertEquals(listOf("Alice", "Bob"), store.observeAll("w1").first().map { it.name })
        assertEquals(listOf("Alice", "Bob"), store.search("w1", "%ckt1%").map { it.name }.sorted())
        // recentlyUsed is the wallet's own rows only, so the global one is excluded.
        assertEquals(listOf("Alice"), store.recentlyUsed("w1").map { it.name })
        assertEquals("Carol", store.getByAddress("ckt1_c")?.name)
        assertEquals(3, store.count())
    }

    @Test
    fun `markUsed bumps the count and stamp and delete removes`() = runTest {
        store.insert(row("a", "Alice"))
        store.markUsed("a", 9_000L)
        val after = store.getById("a")!!
        assertEquals(1, after.useCount)
        assertEquals(9_000L, after.lastUsedAt)

        store.delete(after)
        assertNull(store.getById("a"))
    }

    @Test
    fun `repository over the real store adds and rejects a duplicate`() = runTest {
        val repo = ContactRepository(store, { "w1" }, NoopLogger, { 5L }, { "id-1" })
        val address = AddressUtils.encode(
            Script(
                codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
                hashType = "type",
                args = "0x" + "aa".repeat(20),
            ),
            NetworkType.TESTNET,
        )
        val first = repo.add("Alice", address, activeNetwork = NetworkType.TESTNET)
        val saved = assertIs<ContactWriteResult.Success>(first).row
        assertEquals(saved, store.getById(saved.id))

        val second = repo.add("Alice again", address, activeNetwork = NetworkType.TESTNET)
        assertIs<ContactRepository.ContactError.DuplicateAddress>(assertIs<ContactWriteResult.Failure>(second).error)
    }
}
