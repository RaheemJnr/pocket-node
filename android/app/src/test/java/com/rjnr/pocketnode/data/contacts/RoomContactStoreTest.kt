package com.rjnr.pocketnode.data.contacts

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.entity.ContactEntity
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.ContactRow
import com.rjnr.pocketnode.data.wallet.AddressUtils
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** [RoomContactStore] over an in-memory [AppDatabase], alone and under [ContactRepository]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class RoomContactStoreTest {

    private lateinit var db: AppDatabase
    private lateinit var store: RoomContactStore
    private lateinit var repo: ContactRepository
    private var fakeNow = 1_000_000L
    private var ids = 0

    private fun address(byte: String) = AddressUtils.encode(
        Script(
            codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
            hashType = "type",
            args = "0x" + byte.repeat(20),
        ),
        NetworkType.TESTNET,
    )

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AppDatabase::class.java).allowMainThreadQueries().build()
        store = RoomContactStore(db.contactDao())
        repo = ContactRepository(store, { "wallet-1" }, NoopLogger, { fakeNow }, { "id-${++ids}" })
    }

    @After
    fun tearDown() { db.close() }

    @Test
    fun `all eleven fields round-trip through the entity and back`() = runTest {
        val row = ContactRow(
            id = "c1", walletId = "w1", name = "Alice", address = "ckt1_alice", network = "testnet",
            notes = "n", tags = "a,b", createdAt = 11L, updatedAt = 22L, lastUsedAt = 33L, useCount = 4,
        )
        assertEquals(row, row.toEntity().toRow())
        assertEquals(
            ContactEntity("c1", "w1", "Alice", "ckt1_alice", "testnet", "n", "a,b", 11L, 22L, 33L, 4),
            row.toEntity(),
        )

        store.insert(row)
        assertEquals(row, store.getById("c1"))
        assertEquals(row, store.getByAddress("ckt1_alice"))

        val nulls = row.copy(id = "c2", address = "ckt1_b", walletId = null, notes = null, tags = null, lastUsedAt = null, useCount = 0)
        store.insert(nulls)
        assertEquals(nulls, store.getById("c2"))
    }

    @Test
    fun `repository add duplicate update and delete over the real store`() = runTest {
        val a = address("aa")
        val saved = (repo.add("Alice", a, activeNetwork = NetworkType.TESTNET) as ContactWriteResult.Success).row
        assertEquals(1_000_000L, saved.createdAt)
        assertEquals(1_000_000L, saved.updatedAt)
        assertEquals(saved, store.getById(saved.id))

        val dup = repo.add("Other", a, activeNetwork = NetworkType.TESTNET) as ContactWriteResult.Failure
        assertEquals(ContactRepository.ContactError.DuplicateAddress(saved.id), dup.error)

        fakeNow = 2_000_000L
        repo.update(saved.id, "Alice B", "note", null)
        val updated = store.getById(saved.id)!!
        assertEquals("Alice B", updated.name)
        assertEquals("note", updated.notes)
        assertEquals(1_000_000L, updated.createdAt)
        assertEquals(2_000_000L, updated.updatedAt)

        repo.delete(saved.id)
        assertNull(store.getById(saved.id))
    }

    @Test
    fun `repository search puts used contacts by recency first and never-used last`() = runTest {
        val never = (repo.add("Never", address("01"), activeNetwork = NetworkType.TESTNET) as ContactWriteResult.Success).row
        val old = (repo.add("Old", address("02"), activeNetwork = NetworkType.TESTNET) as ContactWriteResult.Success).row
        val recent = (repo.add("Recent", address("03"), activeNetwork = NetworkType.TESTNET) as ContactWriteResult.Success).row
        fakeNow = 100L
        repo.markUsed(old.address)
        fakeNow = 200L
        repo.markUsed(recent.address)

        val hits = repo.search("ckt1")
        assertEquals(listOf(recent.id, old.id, never.id), hits.map { it.id })
        assertTrue(hits.last().lastUsedAt == null)
    }
}
