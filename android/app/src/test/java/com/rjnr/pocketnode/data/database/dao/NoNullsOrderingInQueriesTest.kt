package com.rjnr.pocketnode.data.database.dao

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * `NULLS LAST` / `NULLS FIRST` need SQLite 3.30, which Android 8 to 10 (and some
 * 11 builds) do not ship, so a query using them throws at run time on those
 * devices. Order with `col IS NULL, col ...` instead. This scans every `@Query`
 * string in the app and the shared core.
 */
class NoNullsOrderingInQueriesTest {

    private val queryBlock = Regex("@Query\\((.*?)\\)\\s*\\n\\s*(?:suspend\\s+)?fun", RegexOption.DOT_MATCHES_ALL)
    private val nullsOrdering = Regex("NULLS\\s+(LAST|FIRST)", RegexOption.IGNORE_CASE)

    private fun kotlinFiles(root: String): List<File> =
        File(root).takeIf { it.isDirectory }?.walkTopDown()?.filter { it.extension == "kt" }?.toList()
            ?: error("source root not found: $root (cwd ${File(".").absolutePath})")

    @Test
    fun `no Room query uses NULLS LAST or NULLS FIRST`() {
        val files = kotlinFiles("src/main") + kotlinFiles("../shared/src/commonMain")
        val queries = files.flatMap { f -> queryBlock.findAll(f.readText()).map { f to it.groupValues[1] }.toList() }
        assertTrue("scan found no @Query strings, the guard is not looking at the sources", queries.size > 20)
        val offenders = queries.filter { nullsOrdering.containsMatchIn(it.second) }.map { it.first.path }
        assertTrue("NULLS LAST/FIRST in @Query: $offenders", offenders.isEmpty())
    }
}
