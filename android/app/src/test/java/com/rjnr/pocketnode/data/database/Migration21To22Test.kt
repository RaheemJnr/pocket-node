package com.rjnr.pocketnode.data.database

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.data.events.WatchedWallet
import com.rjnr.pocketnode.data.storage.EventClaimRow
import com.rjnr.pocketnode.data.storage.RoomChainEventStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * MIGRATION_21_22 against the two real v21 files that exist:
 *
 *  - public 1.8.10's v21 (the exported `21.json`: history archive tables, no event tables);
 *  - the last ios/m4 Android build's v21 (event tables, NO archive tables), built from the same
 *    `21.json` minus the archive tables plus the event tables from `22.json`.
 *
 * Both must open at v22 with only MIGRATION_21_22 (Room's own schema validation runs on open), keep
 * every wallet's sync point and saved balance, and end with the same tables. The m4 file also gets
 * the archive copy main's 20 -> 21 would have written; the 1.8.10 file keeps its archive rows as
 * they were.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class Migration21To22Test {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "migration-21-22.db"
    private val dir = "schemas/com.rjnr.pocketnode.data.database.AppDatabase/"
    private val archiveTables = setOf(
        "history_archive", "dao_history_archive", "history_recovery_jobs", "history_recovery_epochs", "history_script_recovery_jobs",
    )
    private val eventTables = setOf("event_watch", "event_claims")

    private fun entities(version: Int): List<JSONObject> {
        val array = JSONObject(File("$dir$version.json").readText()).getJSONObject("database").getJSONArray("entities")
        return (0 until array.length()).map { array.getJSONObject(it) }
    }

    private fun create(db: SupportSQLiteDatabase, entity: JSONObject) {
        val table = entity.getString("tableName")
        db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
        val indices = entity.optJSONArray("indices") ?: JSONArray()
        for (j in 0 until indices.length()) {
            db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
        }
    }

    /** [lastM4Build] false: public 1.8.10's v21. True: the last ios/m4 Android build's v21. */
    private fun writeVersion21(lastM4Build: Boolean) {
        context.deleteDatabase(name)
        val v21 = entities(21)
        val event = entities(22).filter { it.getString("tableName") in eventTables }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(21) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val tables = if (lastM4Build) v21.filter { it.getString("tableName") !in archiveTables } + event else v21
                        tables.forEach { create(db, it) }
                        db.execSQL("INSERT INTO sync_progress VALUES ('w1', 'MAINNET', 7000, 7500, 1)")
                        db.execSQL("INSERT INTO sync_progress VALUES ('w2', 'TESTNET', 0, 0, 2)")
                        db.execSQL("INSERT INTO balance_cache VALUES ('w1', 'MAINNET', 'ckb1a', '0x174876e800', '1000.00000000', '0x10', 5)")
                        db.execSQL("INSERT INTO transactions VALUES ('0xtx', '0x10', '0xbh', 1000, '100', 'in', '0', 5, NULL, 'MAINNET', 'CONFIRMED', 0, 1, 'w1', NULL)")
                        if (lastM4Build) {
                            db.execSQL("INSERT INTO event_watch VALUES ('w1', 'MAINNET', '0xaa', 500, 501, 0, 1)")
                        } else {
                            db.execSQL("INSERT INTO history_archive VALUES ('w1', 'MAINNET', '0xold', '0x1', 1, '5', 'in', '0')")
                        }
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase
        helper.close()
    }

    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name)
        .addMigrations(MIGRATION_21_22)
        .allowMainThreadQueries()
        .build()

    private fun AppDatabase.longs(sql: String): List<Long> =
        openHelper.writableDatabase.query(sql).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }

    private fun AppDatabase.strings(sql: String): List<String> =
        openHelper.writableDatabase.query(sql).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    private fun AppDatabase.tableNames(): Set<String> =
        strings("SELECT name FROM sqlite_master WHERE type = 'table'").toSet()

    private fun assertWalletsKept(db: AppDatabase) {
        assertEquals(listOf(7000L), db.longs("SELECT lightStartBlockNumber FROM sync_progress WHERE walletId = 'w1' AND network = 'MAINNET'"))
        assertEquals(listOf(7500L), db.longs("SELECT localSavedBlockNumber FROM sync_progress WHERE walletId = 'w1' AND network = 'MAINNET'"))
        assertEquals(listOf(0L), db.longs("SELECT lightStartBlockNumber FROM sync_progress WHERE walletId = 'w2'"))
        assertEquals(2L, db.longs("SELECT COUNT(*) FROM sync_progress").single())
        assertEquals(listOf("0x174876e800"), db.strings("SELECT capacity FROM balance_cache WHERE walletId = 'w1'"))
        assertEquals(listOf("CONFIRMED"), db.strings("SELECT status FROM transactions WHERE txHash = '0xtx'"))
    }

    @Test
    fun `a public 1_8_10 v21 file keeps sync points balances and archive rows and gains the event tables`() = runBlocking {
        writeVersion21(lastM4Build = false)
        try {
            val db = open()
            try {
                assertWalletsKept(db)
                assertTrue(db.tableNames().containsAll(archiveTables + eventTables))
                // The archive is left as the 1.8.10 install wrote it: no second copy of the transactions.
                assertEquals(listOf("0xold"), db.strings("SELECT txHash FROM history_archive"))
                assertTrue(db.eventDao().getActiveWatches("MAINNET").isEmpty())
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `the last ios_m4 v21 file keeps sync points balances and event rows and gains the archive`() = runBlocking {
        writeVersion21(lastM4Build = true)
        try {
            val db = open()
            try {
                assertWalletsKept(db)
                assertTrue(db.tableNames().containsAll(archiveTables + eventTables))
                // The archive copy a 1.8.10 install got at its own 20 -> 21 is made here.
                assertEquals(listOf("0xtx"), db.strings("SELECT txHash FROM history_archive"))
                val watch = db.eventDao().getActiveWatches("MAINNET").single()
                assertEquals("w1", watch.walletId)
                assertEquals(500L, watch.baselineBlock)
                assertEquals(501L, watch.scannedBlock)
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `a migrated 1_8_10 file reopens and the event store works on it`() = runBlocking {
        writeVersion21(lastM4Build = false)
        try {
            val db = open()
            try {
                val store = RoomChainEventStore(db.eventDao())
                store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
                assertTrue(store.setBaselineIfUnset("w1", "TESTNET", 500L, emptyList(), 2L))
                val landed = store.commitScan(
                    "w1", "TESTNET",
                    listOf(EventClaimRow("rx:TESTNET:w1:0xtx", "w1", "TESTNET", "rx", 501L, 3L)),
                    501L, 3L,
                )
                assertEquals(1, landed.size)
            } finally {
                db.close()
            }

            val reopened = open()
            try {
                val row = RoomChainEventStore(reopened.eventDao()).activeWatches("TESTNET").single()
                assertEquals(500L, row.baselineBlock)
                assertEquals(501L, row.scannedBlock)
                assertFalse(row.retired)
                assertNull(RoomChainEventStore(reopened.eventDao()).activeWatches("MAINNET").firstOrNull())
                assertWalletsKept(reopened)
            } finally {
                reopened.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `the store keeps its guarantees on the real app database`() = runBlocking {
        writeVersion21(lastM4Build = false)
        try {
            val db = open()
            try {
                val store = RoomChainEventStore(db.eventDao())
                fun claim(key: String, kind: String = "rx", at: Long = 1_000L) =
                    EventClaimRow(key, "w1", "TESTNET", kind, 10L, at)

                store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 1L)
                assertNull(store.activeWatches("TESTNET").single().baselineBlock)
                store.setBaselineIfUnset("w1", "TESTNET", 100L, emptyList(), 2L)
                assertFalse(store.setBaselineIfUnset("w1", "TESTNET", 900L, emptyList(), 3L))

                val first = store.commitScan("w1", "TESTNET", listOf(claim("k1"), claim("k2")), 130L, 4L)
                assertEquals(listOf("k1", "k2"), first.map { it.claimKey })
                val second = store.commitScan("w1", "TESTNET", listOf(claim("k2"), claim("k3")), 90L, 5L)
                assertEquals(listOf("k3"), second.map { it.claimKey })
                assertEquals(130L, store.activeWatches("TESTNET").single().scannedBlock)

                store.commitScan("w1", "TESTNET", listOf(claim("old-dao", "dao", 1L), claim("old-rx", "rx", 1L)), null, 6L)
                assertEquals(1, store.pruneReceiptClaims(500L))
                val left = store.claims("w1", "TESTNET").map { it.claimKey }.toSet()
                assertTrue("old-dao" in left)
                assertFalse("old-rx" in left)

                store.retire("w1", 7L)
                assertTrue(store.activeWatches("TESTNET").isEmpty())
                assertTrue(store.commitScan("w1", "TESTNET", listOf(claim("k9")), 500L, 8L).isEmpty())
                store.upsertWatch(listOf(WatchedWallet("w1", "0xaa")), "TESTNET", 9L)
                assertTrue("watch does not bring a retired wallet back", store.activeWatches("TESTNET").isEmpty())
                store.unretire("w1", 10L)
                assertNull(store.activeWatches("TESTNET").single().baselineBlock)

                // Spelling does not reset a row; the baseline and its claims land together.
                store.upsertWatch(listOf(WatchedWallet("w2", "0xAA")), "TESTNET", 11L)
                assertTrue(store.setBaselineIfUnset("w2", "TESTNET", 77L, listOf(EventClaimRow("dao-1", "w2", "TESTNET", "dao", 1L, 1L)), 12L))
                store.upsertWatch(listOf(WatchedWallet("w2", "aa")), "TESTNET", 13L)
                assertEquals(77L, store.activeWatches("TESTNET").first { it.walletId == "w2" }.baselineBlock)
                assertEquals(listOf("dao-1"), store.claims("w2", "TESTNET").map { it.claimKey })
            } finally {
                db.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
