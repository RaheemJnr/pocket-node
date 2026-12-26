package com.rjnr.pocketnode.data.database

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.rjnr.pocketnode.data.storage.SyncStartMigration
import com.rjnr.pocketnode.data.storage.SyncStartRow
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * MIGRATION_22_23 against real v22 files built from the exported `22.json`: every `sync_progress`
 * row becomes a `sync_start` row holding the lower of its start and a nonzero saved point, an
 * existing `sync_start` row is only ever lowered, and `sync_progress` is dropped. Each file opens
 * through Room, whose schema validation runs on open.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class Migration22To23Test {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "migration-22-23.db"
    private val dir = "schemas/com.rjnr.pocketnode.data.database.AppDatabase/"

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

    /** Writes a v22 (or [version]) file from its exported schema, then runs [seed] on it. */
    private fun write(version: Int = 22, seed: (SupportSQLiteDatabase) -> Unit) {
        context.deleteDatabase(name)
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        entities(version).forEach { create(db, it) }
                        seed(db)
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase
        helper.close()
    }

    private fun open() = Room.databaseBuilder(context, AppDatabase::class.java, name)
        .addMigrations(MIGRATION_21_22, MIGRATION_22_23)
        .allowMainThreadQueries()
        .build()

    /** Opens the file (running the migration), reads every start, and checks `sync_progress` is gone. */
    private fun migrate(): List<SyncStartRow> = runBlocking {
        val db = open()
        try {
            val tables = db.openHelper.writableDatabase
                .query("SELECT name FROM sqlite_master WHERE type = 'table'")
                .use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
            assertFalse("sync_progress is dropped", "sync_progress" in tables)
            assertEquals(23, db.openHelper.writableDatabase.version)
            db.syncStartDao().all().sortedWith(compareBy({ it.network }, { it.walletId }))
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }

    @Test
    fun `each row keeps the lower of its start and a nonzero saved point`() {
        write { db ->
            db.execSQL("INSERT INTO sync_progress VALUES ('zero-saved', 'TESTNET', 1000, 0, 11)")
            db.execSQL("INSERT INTO sync_progress VALUES ('saved-below', 'TESTNET', 1000, 500, 12)")
            db.execSQL("INSERT INTO sync_progress VALUES ('saved-above', 'TESTNET', 1000, 2000, 13)")
            db.execSQL("INSERT INTO sync_progress VALUES ('start-zero', 'TESTNET', 0, 300, 14)")
            db.execSQL("INSERT INTO sync_progress VALUES ('saved-below', 'MAINNET', 18000000, 17500000, 15)")
        }

        assertEquals(
            listOf(
                SyncStartRow("saved-below", "MAINNET", 17_500_000L, 15L),
                SyncStartRow("saved-above", "TESTNET", 1_000L, 13L),
                SyncStartRow("saved-below", "TESTNET", 500L, 12L),
                SyncStartRow("start-zero", "TESTNET", 0L, 14L),
                SyncStartRow("zero-saved", "TESTNET", 1_000L, 11L),
            ),
            migrate(),
        )
    }

    @Test
    fun `an empty sync_progress gives an empty sync_start`() {
        write { }

        assertEquals(emptyList<SyncStartRow>(), migrate())
    }

    @Test
    fun `a file with no sync_progress table still migrates`() {
        write { db -> db.execSQL("DROP TABLE sync_progress") }

        assertEquals(emptyList<SyncStartRow>(), migrate())
    }

    @Test
    fun `an existing sync_start row is only ever lowered`() {
        write { db ->
            db.execSQL(SyncStartMigration.CREATE_TABLE)
            db.execSQL("INSERT INTO sync_start VALUES ('w1', 'TESTNET', 7000, 1)")
            db.execSQL("INSERT INTO sync_start VALUES ('w3', 'TESTNET', 100, 4)")
            db.execSQL("INSERT INTO sync_progress VALUES ('w3', 'TESTNET', 1000, 500, 5)")
            db.execSQL("INSERT INTO sync_progress VALUES ('w1', 'TESTNET', 1000, 500, 2)")
            db.execSQL("INSERT INTO sync_progress VALUES ('w2', 'TESTNET', 1000, 500, 3)")
        }

        assertEquals(
            // w1 falls to the copied 500; w3's lower start stays; w2 is copied.
            listOf(
                SyncStartRow("w1", "TESTNET", 500L, 1L),
                SyncStartRow("w2", "TESTNET", 500L, 3L),
                SyncStartRow("w3", "TESTNET", 100L, 4L),
            ),
            migrate(),
        )
    }

    @Test
    fun `a v21 file walks 21 to 22 to 23 and keeps every start`() {
        write(version = 21) { db ->
            db.execSQL("INSERT INTO sync_progress VALUES ('w1', 'MAINNET', 7000, 7500, 1)")
            db.execSQL("INSERT INTO sync_progress VALUES ('w1', 'TESTNET', 900, 600, 2)")
            db.execSQL("INSERT INTO balance_cache VALUES ('w1', 'MAINNET', 'ckb1a', '0x174876e800', '1000.00000000', '0x10', 5)")
        }

        assertEquals(
            listOf(SyncStartRow("w1", "MAINNET", 7_000L, 1L), SyncStartRow("w1", "TESTNET", 600L, 2L)),
            migrate(),
        )
    }
}
