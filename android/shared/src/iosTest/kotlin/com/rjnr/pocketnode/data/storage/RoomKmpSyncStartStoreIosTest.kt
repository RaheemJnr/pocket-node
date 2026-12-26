package com.rjnr.pocketnode.data.storage

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.test.runTest
import platform.Foundation.NSFileManager
import platform.Foundation.NSTemporaryDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [RoomKmpSyncStartStore] and [SyncStartRoomDao] against a real database on
 * the simulator. The row counts and the insert-or-ignore are SQL behaviour an
 * in-memory fake can only imitate: this is the test that proves them.
 */
class RoomKmpSyncStartStoreIosTest {

    private val path = NSTemporaryDirectory() + "sync-start-store-${Random.nextLong()}.db"
    private val db = createIosPocketNodeCoreDatabase(path)
    private val dao = db.syncStart()
    private val store = RoomKmpSyncStartStore(dao)

    // NSFileManager's trailing NSError** parameter is a cinterop pointer type.
    @OptIn(ExperimentalForeignApi::class)
    @AfterTest
    fun tearDown() {
        db.close()
        val files = NSFileManager.defaultManager
        // The bundled driver runs in WAL mode, so the sidecar files exist too.
        listOf(path, "$path-wal", "$path-shm").forEach { files.removeItemAtPath(it, null) }
    }

    @Test
    fun `a seeded row round trips through the database unchanged`() = runTest {
        assertNull(dao.get("wallet-a", "TESTNET"), "a fresh database is empty")

        store.seed("wallet-a", "MAINNET", 18_300_000L, 1_726_000_000_000L)
        store.seed("wallet-a", "TESTNET", 0L, 1_726_000_001_000L)

        assertEquals(SyncStartRow("wallet-a", "MAINNET", 18_300_000L, 1_726_000_000_000L), dao.get("wallet-a", "MAINNET"))
        assertEquals(SyncStartRow("wallet-a", "TESTNET", 0L, 1_726_000_001_000L), dao.get("wallet-a", "TESTNET"))
        assertEquals(2, dao.all().size)
        assertEquals(18_300_000L, store.get("wallet-a", "MAINNET"))
        assertEquals(mapOf("wallet-a" to 0L), store.getAll("TESTNET"))
    }

    @Test
    fun `seed never overwrites an existing row higher or lower`() = runTest {
        store.seed("wallet-a", "TESTNET", 1_000L, 1L)

        store.seed("wallet-a", "TESTNET", 5_000L, 2L)
        assertEquals(SyncStartRow("wallet-a", "TESTNET", 1_000L, 1L), dao.get("wallet-a", "TESTNET"))

        store.seed("wallet-a", "TESTNET", 10L, 3L)
        assertEquals(SyncStartRow("wallet-a", "TESTNET", 1_000L, 1L), dao.get("wallet-a", "TESTNET"))
        assertEquals(1, dao.all().size, "no duplicate row")
    }

    @Test
    fun `lower never raises the start and never inserts`() = runTest {
        assertEquals(0, store.lower("nobody", "TESTNET", 500L, 7L), "no row, no insert")
        assertTrue(store.getAll("TESTNET").isEmpty())
        store.seed("wallet-a", "TESTNET", 1_000L, 1L)

        assertEquals(1, store.lower("wallet-a", "TESTNET", 1_500L, 7L))
        assertEquals(1_000L, store.get("wallet-a", "TESTNET"), "never raised")

        assertEquals(1, store.lower("wallet-a", "TESTNET", 400L, 8L))
        assertEquals(SyncStartRow("wallet-a", "TESTNET", 400L, 8L), dao.get("wallet-a", "TESTNET"))
    }

    @Test
    fun `setExact sets the start either way and never inserts`() = runTest {
        assertEquals(0, store.setExact("nobody", "TESTNET", 500L, 7L), "no row, no insert")
        assertTrue(store.getAll("TESTNET").isEmpty())
        store.seed("wallet-a", "TESTNET", 1_000L, 1L)

        assertEquals(1, store.setExact("wallet-a", "TESTNET", 3_000L, 7L))
        assertEquals(3_000L, store.get("wallet-a", "TESTNET"))
        assertEquals(1, store.setExact("wallet-a", "TESTNET", 200L, 8L))
        assertEquals(SyncStartRow("wallet-a", "TESTNET", 200L, 8L), dao.get("wallet-a", "TESTNET"))
    }

    @Test
    fun `writes touch only the wallet and network they name`() = runTest {
        store.seed("wallet-a", "TESTNET", 1_000L, 1L)
        store.seed("wallet-a", "MAINNET", 1_000L, 1L)
        store.seed("wallet-b", "TESTNET", 1_000L, 1L)

        assertEquals(1, store.lower("wallet-a", "TESTNET", 42L, 7L))
        assertEquals(1, store.setExact("wallet-a", "TESTNET", 43L, 8L))

        assertEquals(mapOf("wallet-a" to 43L, "wallet-b" to 1_000L), store.getAll("TESTNET"))
        assertEquals(mapOf("wallet-a" to 1_000L), store.getAll("MAINNET"))
    }
}
