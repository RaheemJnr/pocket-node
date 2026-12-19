package com.rjnr.pocketnode.data.storage

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Guards the rule that the shared database's DAO, wallet, sub-account and contact tables
 * are column-for-column copies of the Android app's. It compares the exported Room schema
 * JSON of the Android database (`AppDatabase`, v21) with the shared one (v4), table by
 * table: create statement, fields (name, affinity, nullability, default), primary key,
 * indices and foreign keys.
 *
 * Without it a drifting column would pass every other test, because Room silently
 * regenerates the shared schema JSON on the next build.
 *
 * The Android side is the fresh-install shape (`22.json`) on purpose. An Android database
 * that was migrated from an old version carries column DEFAULTs on `wallets` (added by
 * MIGRATION_2_3 and MIGRATION_3_4) that a fresh install does not, and Room does not
 * validate defaults the entity does not declare, so the entity shape is the contract.
 *
 * Bump [ANDROID_VERSION] and [SHARED_VERSION] together with the schema they track.
 */
class SchemaParityTest {

    @Test
    fun `mirrored tables match the Android schema`() {
        val android = tables(File(root, "app/schemas/com.rjnr.pocketnode.data.database.AppDatabase/$ANDROID_VERSION.json"))
        val shared = tables(File(root, "shared/schemas/com.rjnr.pocketnode.data.storage.PocketNodeCoreDatabase/$SHARED_VERSION.json"))

        val problems = mutableListOf<String>()
        for (table in MIRRORED) {
            val a = android[table]
            val s = shared[table]
            if (a == null || s == null) {
                problems += "$table: missing from ${if (a == null) "Android" else "shared"} schema"
                continue
            }
            compare(problems, table, "createSql", a["createSql"], s["createSql"])
            compare(problems, table, "fields", fields(a), fields(s))
            compare(problems, table, "primaryKey", a["primaryKey"], s["primaryKey"])
            compare(problems, table, "indices", indices(a), indices(s))
            compare(problems, table, "foreignKeys", a["foreignKeys"], s["foreignKeys"])
        }
        assertEquals(emptyList<String>(), problems, "shared tables drifted from the Android schema")
    }

    @Test
    fun `the schema files are found`() {
        assertNotNull(tables(File(root, "app/schemas/com.rjnr.pocketnode.data.database.AppDatabase/$ANDROID_VERSION.json"))["wallets"])
    }

    private fun compare(problems: MutableList<String>, table: String, part: String, android: Any?, shared: Any?) {
        if (android != shared) problems += "$table.$part differs:\n    android: $android\n    shared:  $shared"
    }

    private fun fields(table: JsonObject): List<List<Any?>> =
        (table["fields"]?.jsonArray ?: JsonArray(emptyList())).map { f ->
            val o = f.jsonObject
            listOf(o["columnName"], o["affinity"], o["notNull"], o["defaultValue"])
        }

    private fun indices(table: JsonObject): List<List<Any?>> =
        (table["indices"]?.jsonArray ?: JsonArray(emptyList())).map { i ->
            val o = i.jsonObject
            listOf(o["name"], o["unique"], o["columnNames"], o["createSql"])
        }.sortedBy { it[0].toString() }

    private fun tables(file: File): Map<String, JsonObject> {
        check(file.isFile) { "schema file not found: ${file.path}" }
        val entities: JsonElement = Json.parseToJsonElement(file.readText())
            .jsonObject.getValue("database").jsonObject.getValue("entities")
        return entities.jsonArray.associate { it.jsonObject.getValue("tableName").toString().trim('"') to it.jsonObject }
    }

    /** The `android` directory: walk up from the test's working directory until `app/schemas` shows up. */
    private val root: File = generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
        .firstOrNull { File(it, "app/schemas").isDirectory && File(it, "shared/schemas").isDirectory }
        ?: error("cannot find the android project directory from ${System.getProperty("user.dir")}")

    private companion object {
        const val ANDROID_VERSION = 22
        const val SHARED_VERSION = 5
        val MIRRORED = listOf(
            "dao_cells", "header_cache", "pending_dao_unlocks", "pending_dao_withdraws",
            "wallets", "sub_account_candidates", "contacts", "event_watch", "event_claims",
        )
    }
}
