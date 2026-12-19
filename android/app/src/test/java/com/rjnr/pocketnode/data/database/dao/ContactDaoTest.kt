package com.rjnr.pocketnode.data.database.dao

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.database.entity.ContactEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ContactDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: ContactDao

    private fun contact(
        id: String = UUID.randomUUID().toString(),
        walletId: String? = "wallet-1",
        name: String,
        address: String,
        network: String = "testnet",
        useCount: Int = 0,
        lastUsedAt: Long? = null,
        now: Long = 1_000_000L,
    ) = ContactEntity(
        id = id,
        walletId = walletId,
        name = name,
        address = address,
        network = network,
        notes = null,
        tags = null,
        createdAt = now,
        updatedAt = now,
        lastUsedAt = lastUsedAt,
        useCount = useCount,
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.contactDao()
    }

    @After
    fun tearDown() { db.close() }

    @Test
    fun `insert and getById round-trips`() = runTest {
        val c = contact(name = "Alice", address = "ckt1_alice")
        dao.insert(c)
        val fetched = dao.getById(c.id)
        assertNotNull(fetched)
        assertEquals("Alice", fetched!!.name)
        assertEquals("ckt1_alice", fetched.address)
    }

    @Test
    fun `getByAddress returns the first matching row`() = runTest {
        dao.insert(contact(name = "Alice", address = "ckt1_alice"))
        val found = dao.getByAddress("ckt1_alice")
        assertNotNull(found)
        assertEquals("Alice", found!!.name)
    }

    @Test
    fun `getByAddress returns null for unknown address`() = runTest {
        assertNull(dao.getByAddress("ckt1_missing"))
    }

    @Test
    fun `observeAll returns wallet-scoped and global contacts sorted by name`() = runTest {
        dao.insert(contact(walletId = "wallet-1", name = "bob", address = "ckt1_bob"))
        dao.insert(contact(walletId = null, name = "alice", address = "ckt1_alice")) // global
        dao.insert(contact(walletId = "wallet-1", name = "Carol", address = "ckt1_carol"))
        // Contact for a different wallet — must NOT appear in wallet-1's list.
        dao.insert(contact(walletId = "wallet-2", name = "eve", address = "ckt1_eve"))

        val list = dao.observeAll("wallet-1").first()
        assertEquals(listOf("alice", "bob", "Carol"), list.map { it.name })
    }

    @Test
    fun `search matches by name OR address with LIKE wildcards`() = runTest {
        dao.insert(contact(name = "Alice", address = "ckt1_alice"))
        dao.insert(contact(name = "Alicia", address = "ckt1_alicia"))
        dao.insert(contact(name = "Bob", address = "ckt1_bob"))

        // The DAO does NOT add wildcards itself — repository is in charge.
        val nameHit = dao.search("wallet-1", "%Ali%")
        assertEquals(2, nameHit.size)

        val addrHit = dao.search("wallet-1", "%bob%")
        assertEquals(1, addrHit.size)
        assertEquals("Bob", addrHit.first().name)
    }

    @Test
    fun `search orders used contacts by recency and never-used last`() = runTest {
        dao.insert(contact(name = "Never", address = "ckt1_never", lastUsedAt = null))
        dao.insert(contact(name = "Old", address = "ckt1_old", lastUsedAt = 100L))
        dao.insert(contact(name = "New", address = "ckt1_new", lastUsedAt = 300L))
        dao.insert(contact(name = "Mid", address = "ckt1_mid", lastUsedAt = 200L))

        val hits = dao.search("wallet-1", "%ckt1%")
        assertEquals(listOf("New", "Mid", "Old", "Never"), hits.map { it.name })
    }

    @Test
    fun `recentlyUsed sorts by useCount desc and excludes unused`() = runTest {
        dao.insert(contact(name = "Cold", address = "ckt1_cold", useCount = 0))
        dao.insert(contact(name = "Warm", address = "ckt1_warm", useCount = 2, lastUsedAt = 200L))
        dao.insert(contact(name = "Hot", address = "ckt1_hot", useCount = 5, lastUsedAt = 100L))

        val recent = dao.recentlyUsed("wallet-1")
        assertEquals(listOf("Hot", "Warm"), recent.map { it.name })
    }

    @Test
    fun `markUsed bumps count and timestamp atomically`() = runTest {
        val c = contact(name = "Alice", address = "ckt1_alice", useCount = 0, lastUsedAt = null)
        dao.insert(c)

        dao.markUsed(c.id, now = 5_000L)
        var after = dao.getById(c.id)!!
        assertEquals(1, after.useCount)
        assertEquals(5_000L, after.lastUsedAt)

        dao.markUsed(c.id, now = 6_000L)
        after = dao.getById(c.id)!!
        assertEquals(2, after.useCount)
        assertEquals(6_000L, after.lastUsedAt)
    }

    @Test
    fun `update writes new fields without touching id`() = runTest {
        val c = contact(name = "Alice", address = "ckt1_alice")
        dao.insert(c)
        dao.update(c.copy(name = "Alice (new)", notes = "moved"))

        val fetched = dao.getById(c.id)!!
        assertEquals("Alice (new)", fetched.name)
        assertEquals("moved", fetched.notes)
    }

    @Test
    fun `delete removes the row`() = runTest {
        val c = contact(name = "Alice", address = "ckt1_alice")
        dao.insert(c)
        dao.delete(c)
        assertNull(dao.getById(c.id))
    }

    @Test
    fun `search lists used contacts by recency and never-used ones last`() = runTest {
        dao.insert(contact(name = "Ann never", address = "ckt1_a1"))
        dao.insert(contact(name = "Ann old", address = "ckt1_a2", useCount = 1, lastUsedAt = 100L))
        dao.insert(contact(name = "Ann new", address = "ckt1_a3", useCount = 1, lastUsedAt = 200L))
        val names = dao.search("wallet-1", "%Ann%").map { it.name }
        assertEquals(listOf("Ann new", "Ann old", "Ann never"), names)
    }

    /**
     * `NULLS LAST` / `NULLS FIRST` need SQLite 3.30. Android 8 to 10 ship
     * older SQLite and throw at query time, which Robolectric's newer
     * SQLite cannot reproduce, so this guards the source instead.
     */
    @Test
    fun `no Room query uses NULLS LAST or NULLS FIRST`() {
        val root = java.io.File("src/main")
        assertTrue("run from android/app", root.isDirectory)
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { Regex("""NULLS\s+(LAST|FIRST)""", RegexOption.IGNORE_CASE).containsMatchIn(it.readText()) }
            .map { it.path }
            .toList()
        assertEquals(emptyList<String>(), offenders)
    }
}
