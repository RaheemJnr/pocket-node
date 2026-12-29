package com.rjnr.pocketnode.data.database.dao

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.data.database.AppDatabase
import com.rjnr.pocketnode.data.storage.SyncStartRow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SyncStartDaoTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: SyncStartDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.syncStartDao()
    }

    @After
    fun tearDown() { db.close() }

    @Test
    fun `seed then get returns the row`() = runTest {
        dao.seed("w-1", "MAINNET", 500L, 1_000L)
        assertEquals(SyncStartRow("w-1", "MAINNET", 500L, 1_000L), dao.get("w-1", "MAINNET"))
    }

    @Test
    fun `get returns null when row absent`() = runTest {
        assertNull(dao.get("w-1", "MAINNET"))
    }

    @Test
    fun `seed is insert or ignore and never replaces a row`() = runTest {
        dao.seed("w-1", "MAINNET", 500L, 1L)
        dao.seed("w-1", "MAINNET", 900L, 2L)
        dao.seed("w-1", "MAINNET", 100L, 3L)
        assertEquals(SyncStartRow("w-1", "MAINNET", 500L, 1L), dao.get("w-1", "MAINNET"))
        assertEquals(1, dao.all().size)
    }

    @Test
    fun `same walletId different network are distinct rows`() = runTest {
        dao.seed("w-1", "MAINNET", 100L, 1L)
        dao.seed("w-1", "TESTNET", 200L, 1L)
        assertEquals(100L, dao.get("w-1", "MAINNET")!!.startBlock)
        assertEquals(200L, dao.get("w-1", "TESTNET")!!.startBlock)
    }

    @Test
    fun `getAllForNetwork returns only rows for that network`() = runTest {
        dao.seed("w-1", "MAINNET", 100L, 1L)
        dao.seed("w-2", "MAINNET", 100L, 1L)
        dao.seed("w-3", "TESTNET", 100L, 1L)
        assertEquals(setOf("w-1", "w-2"), dao.getAllForNetwork("MAINNET").map { it.walletId }.toSet())
        assertEquals(listOf("w-3"), dao.getAllForNetwork("TESTNET").map { it.walletId })
    }

    @Test
    fun `lower returns 0 and inserts nothing when row absent`() = runTest {
        assertEquals(0, dao.lower("w-1", "MAINNET", 50L, 2L))
        assertNull(dao.get("w-1", "MAINNET"))
    }

    @Test
    fun `lower never raises the start`() = runTest {
        dao.seed("w-1", "MAINNET", 100L, 1L)
        assertEquals(1, dao.lower("w-1", "MAINNET", 150L, 2L))
        assertEquals(100L, dao.get("w-1", "MAINNET")!!.startBlock)
        assertEquals(1, dao.lower("w-1", "MAINNET", 40L, 3L))
        assertEquals(SyncStartRow("w-1", "MAINNET", 40L, 3L), dao.get("w-1", "MAINNET"))
    }

    @Test
    fun `setExact returns 0 when row absent and sets either way when present`() = runTest {
        assertEquals(0, dao.setExact("w-1", "MAINNET", 50L, 2L))
        assertNull(dao.get("w-1", "MAINNET"))
        dao.seed("w-1", "MAINNET", 100L, 1L)
        assertEquals(1, dao.setExact("w-1", "MAINNET", 900L, 2L))
        assertEquals(900L, dao.get("w-1", "MAINNET")!!.startBlock)
        assertEquals(1, dao.setExact("w-1", "MAINNET", 20L, 3L))
        assertEquals(SyncStartRow("w-1", "MAINNET", 20L, 3L), dao.get("w-1", "MAINNET"))
    }

    @Test
    fun `deleteForWallet removes all networks for that walletId`() = runTest {
        dao.seed("w-1", "MAINNET", 100L, 1L)
        dao.seed("w-1", "TESTNET", 100L, 1L)
        dao.seed("w-2", "MAINNET", 100L, 1L)
        dao.deleteForWallet("w-1")
        assertNull(dao.get("w-1", "MAINNET"))
        assertNull(dao.get("w-1", "TESTNET"))
        assertNotNull(dao.get("w-2", "MAINNET"))
    }
}
