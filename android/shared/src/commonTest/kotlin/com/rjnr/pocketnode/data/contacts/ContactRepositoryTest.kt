package com.rjnr.pocketnode.data.contacts

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.data.gateway.models.NetworkType
import com.rjnr.pocketnode.data.gateway.models.Script
import com.rjnr.pocketnode.data.storage.ContactRow
import com.rjnr.pocketnode.data.wallet.AddressUtils
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * In-memory [ContactStore] with the contract the repository relies on: wallet
 * plus global scoping on `observeAll`, name ordering, abort on a duplicate
 * primary key, and `markUsed` bumping count and stamp together.
 */
class FakeContactStore : ContactStore {
    val rows = MutableStateFlow<List<ContactRow>>(emptyList())
    var failInsertWith: Throwable? = null

    /** Every query string handed to [search], exactly as received. */
    val searchQueries = mutableListOf<String>()

    override fun observeAll(walletId: String): Flow<List<ContactRow>> = rows.map { all ->
        all.filter { it.walletId == walletId || it.walletId == null }
            .sortedBy { it.name.lowercase() }
    }

    override suspend fun getById(id: String) = rows.value.firstOrNull { it.id == id }
    override suspend fun getByAddress(address: String) = rows.value.firstOrNull { it.address == address }

    override suspend fun search(walletId: String, query: String): List<ContactRow> {
        searchQueries += query
        val needle = query.trim('%').lowercase()
        return rows.value
            .filter { it.walletId == walletId || it.walletId == null }
            .filter { it.name.lowercase().contains(needle) || it.address.lowercase().contains(needle) }
            .take(20)
    }

    override suspend fun recentlyUsed(walletId: String): List<ContactRow> =
        rows.value.filter { it.walletId == walletId && it.useCount > 0 }
            .sortedByDescending { it.useCount }.take(5)

    override suspend fun insert(row: ContactRow) {
        failInsertWith?.let { throw it }
        check(rows.value.none { it.id == row.id }) { "duplicate primary key" }
        rows.value = rows.value + row
    }

    override suspend fun update(row: ContactRow) {
        rows.value = rows.value.map { if (it.id == row.id) row else it }
    }

    override suspend fun delete(row: ContactRow) {
        rows.value = rows.value.filterNot { it.id == row.id }
    }

    override suspend fun markUsed(id: String, now: Long) {
        rows.value = rows.value.map {
            if (it.id == id) it.copy(useCount = it.useCount + 1, lastUsedAt = now) else it
        }
    }

    override suspend fun count(): Int = rows.value.size
}

class ContactRepositoryTest {

    private val store = FakeContactStore()
    private var activeWallet: String? = "wallet-1"
    private var fakeNow = 1_000_000L
    private var idCounter = 0
    private val repo = ContactRepository(
        store = store,
        activeWalletId = { activeWallet },
        logger = NoopLogger,
        clock = { fakeNow },
        newId = { "id-${++idCounter}" },
    )

    // Addresses are encoded from a known lock script, the same path
    // AddressUtils round-trips, so getNetwork() is guaranteed to decode them.
    private val sampleScript = Script(
        codeHash = "0x9bd7e06f3ecf4be0f2fcd2188b23f1b9fcc88e5d4b65a8637b17723bbda3cce8",
        hashType = "type",
        args = "0x" + "aa".repeat(20),
    )
    private val testnetAddress by lazy { AddressUtils.encode(sampleScript, NetworkType.TESTNET) }
    private val mainnetAddress by lazy { AddressUtils.encode(sampleScript, NetworkType.MAINNET) }

    private fun ContactWriteResult.error(): ContactRepository.ContactError =
        assertIs<ContactWriteResult.Failure>(this).error

    private fun ContactWriteResult.row(): ContactRow =
        assertIs<ContactWriteResult.Success>(this).row

    // -- add: validation --

    @Test
    fun `add rejects empty name`() = runTest {
        val result = repo.add(name = "  ", address = testnetAddress, activeNetwork = NetworkType.TESTNET)
        assertEquals(ContactRepository.ContactError.InvalidName, result.error())
    }

    @Test
    fun `add rejects name longer than 64 chars`() = runTest {
        val result = repo.add(name = "x".repeat(65), address = testnetAddress, activeNetwork = NetworkType.TESTNET)
        assertEquals(ContactRepository.ContactError.InvalidName, result.error())
    }

    @Test
    fun `add accepts a 64 char name after trimming`() = runTest {
        val result = repo.add(name = " " + "x".repeat(64) + " ", address = testnetAddress, activeNetwork = NetworkType.TESTNET)
        assertEquals("x".repeat(64), result.row().name)
    }

    @Test
    fun `add rejects notes longer than 256 chars`() = runTest {
        val result = repo.add(
            name = "Alice", address = testnetAddress,
            notes = "x".repeat(257), activeNetwork = NetworkType.TESTNET,
        )
        assertEquals(ContactRepository.ContactError.NotesTooLong, result.error())
    }

    @Test
    fun `add rejects unparseable address`() = runTest {
        val result = repo.add(name = "Alice", address = "not-a-ckb-address", activeNetwork = NetworkType.TESTNET)
        assertEquals(ContactRepository.ContactError.InvalidAddress, result.error())
    }

    @Test
    fun `add rejects mainnet address on testnet`() = runTest {
        val result = repo.add(name = "Alice", address = mainnetAddress, activeNetwork = NetworkType.TESTNET)
        val err = assertIs<ContactRepository.ContactError.WrongNetwork>(result.error())
        assertEquals(NetworkType.TESTNET, err.expected)
        assertEquals(NetworkType.MAINNET, err.actual)
        assertEquals(0, store.count())
    }

    @Test
    fun `add rejects duplicate address`() = runTest {
        val first = repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET).row()
        val second = repo.add(name = "Alice 2", address = testnetAddress, activeNetwork = NetworkType.TESTNET)
        val err = assertIs<ContactRepository.ContactError.DuplicateAddress>(second.error())
        assertEquals(first.id, err.existingId)
    }

    @Test
    fun `add duplicate check spans wallets`() = runTest {
        activeWallet = "wallet-2"
        repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET).row()
        activeWallet = "wallet-1"
        val second = repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET)
        assertIs<ContactRepository.ContactError.DuplicateAddress>(second.error())
    }

    @Test
    fun `add scoped without an active wallet fails`() = runTest {
        activeWallet = null
        val result = repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET)
        assertEquals(ContactRepository.ContactError.NoActiveWallet, result.error())
    }

    @Test
    fun `add succeeds and writes scoped row`() = runTest {
        val result = repo.add(
            name = "Alice", address = testnetAddress,
            notes = "hot wallet", tags = listOf("friend", "frequent"),
            activeNetwork = NetworkType.TESTNET,
        )
        val saved = result.row()
        assertEquals("wallet-1", saved.walletId)
        assertEquals("Alice", saved.name)
        assertEquals("testnet", saved.network)
        assertEquals("friend,frequent", saved.tags)
        assertEquals(0, saved.useCount)
        assertNull(saved.lastUsedAt)
        assertEquals(1_000_000L, saved.createdAt)
        assertEquals(saved, store.getById(saved.id))
    }

    @Test
    fun `add as global writes null walletId`() = runTest {
        val saved = repo.add(
            name = "Alice", address = testnetAddress,
            scopedToActiveWallet = false, activeNetwork = NetworkType.TESTNET,
        ).row()
        assertNull(saved.walletId)
    }

    @Test
    fun `add lets a storage failure escape rather than reporting a validation error`() = runTest {
        store.failInsertWith = IllegalStateException("disk full")
        assertFailsWith<IllegalStateException> {
            repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET)
        }
    }

    // -- update / delete --

    @Test
    fun `update with blank notes clears them`() = runTest {
        val saved = repo.add(name = "Alice", address = testnetAddress, notes = "rent", activeNetwork = NetworkType.TESTNET).row()

        repo.update(id = saved.id, name = "Alice", notes = "   ", tags = null).row()

        assertNull(store.getById(saved.id)!!.notes)
    }

    @Test
    fun `update with null notes keeps them`() = runTest {
        val saved = repo.add(name = "Alice", address = testnetAddress, notes = "rent", activeNetwork = NetworkType.TESTNET).row()

        repo.update(id = saved.id, name = "Alice", notes = null, tags = null).row()

        assertEquals("rent", store.getById(saved.id)!!.notes)
    }

    @Test
    fun `update trims notes`() = runTest {
        val saved = repo.add(name = "Alice", address = testnetAddress, notes = "rent", activeNetwork = NetworkType.TESTNET).row()

        repo.update(id = saved.id, name = "Alice", notes = "  new  ", tags = null).row()

        assertEquals("new", store.getById(saved.id)!!.notes)
    }

    @Test
    fun `update preserves address and useCount`() = runTest {
        val original = repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET).row()
        store.markUsed(original.id, 5_000L) // simulate prior use

        fakeNow = 2_000_000L
        repo.update(id = original.id, name = "Alice (renamed)", notes = "updated", tags = null).row()

        val fetched = store.getById(original.id)!!
        assertEquals("Alice (renamed)", fetched.name)
        assertEquals("updated", fetched.notes)
        assertEquals(testnetAddress, fetched.address)
        assertEquals(1, fetched.useCount)
        assertEquals(5_000L, fetched.lastUsedAt)
        assertEquals(2_000_000L, fetched.updatedAt)
    }

    @Test
    fun `update fails on unknown id`() = runTest {
        val r = repo.update(id = "nonexistent", name = "X", notes = null, tags = null)
        assertIs<ContactRepository.ContactError.NotFound>(r.error())
    }

    @Test
    fun `update rejects an invalid name`() = runTest {
        val saved = repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET).row()
        val r = repo.update(id = saved.id, name = "  ", notes = null, tags = null)
        assertEquals(ContactRepository.ContactError.InvalidName, r.error())
        assertEquals("Alice", store.getById(saved.id)!!.name)
    }

    @Test
    fun `delete removes the row`() = runTest {
        val saved = repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET).row()
        repo.delete(saved.id).row()
        assertNull(store.getById(saved.id))
    }

    @Test
    fun `delete fails on unknown id`() = runTest {
        assertIs<ContactRepository.ContactError.NotFound>(repo.delete("nope").error())
    }

    // -- search / recentlyUsed / markUsed --

    @Test
    fun `search empty query returns empty list`() = runTest {
        repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET)
        assertEquals(emptyList(), repo.search(""))
        assertEquals(emptyList(), repo.search("   "))
    }

    @Test
    fun `search wraps query with LIKE wildcards`() = runTest {
        repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET).row()
        val hits = repo.search("alic")
        assertEquals(1, hits.size)
        assertEquals("Alice", hits.first().name)
        assertEquals(listOf("%alic%"), store.searchQueries)
    }

    @Test
    fun `search trims the query before wrapping it`() = runTest {
        repo.search("  alic \t")
        assertEquals(listOf("%alic%"), store.searchQueries)
    }

    @Test
    fun `markUsed silently no-ops for unsaved address`() = runTest {
        repo.markUsed("ckt1_not_saved") // should not throw
    }

    @Test
    fun `markUsed bumps counters on saved address`() = runTest {
        val saved = repo.add(name = "Alice", address = testnetAddress, activeNetwork = NetworkType.TESTNET).row()
        fakeNow = 9_000L
        repo.markUsed(testnetAddress)
        val after = store.getById(saved.id)!!
        assertEquals(1, after.useCount)
        assertEquals(9_000L, after.lastUsedAt)
    }

    @Test
    fun `recentlyUsed returns nothing without an active wallet`() = runTest {
        activeWallet = null
        repo.add(
            name = "Alice", address = testnetAddress,
            scopedToActiveWallet = false, activeNetwork = NetworkType.TESTNET,
        )
        assertEquals(emptyList(), repo.recentlyUsed())
    }

    @Test
    fun `listAll is empty when the active wallet id is blank`() = runTest {
        activeWallet = ""
        assertTrue(repo.listAll().isEmpty())
    }
}
