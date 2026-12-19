package com.rjnr.pocketnode.data.diagnostics

import com.rjnr.pocketnode.core.log.NoopLogger
import com.rjnr.pocketnode.core.time.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The journal moved from the app to the shared core. Entries a user already has in
 * `filesDir/error_journal.log` must still show on Node Status, and an older build must still be
 * able to read what the new one writes.
 */
class FileJournalStorageCompatTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val clock = Clock { 1_700_000_100_000L }

    private data class LegacyEntry(val atMs: Long, val tag: String, val message: String)

    /** The Android-only journal's `persist`, verbatim. */
    private fun legacyWrite(file: File, entries: List<LegacyEntry>) {
        file.writeText(
            entries.joinToString("\n") { e ->
                "${e.atMs}\t${e.tag}\t${e.message.replace('\n', ' ').replace('\t', ' ')}"
            }
        )
    }

    /** The Android-only journal's `load`, verbatim. */
    private fun legacyRead(file: File): List<LegacyEntry> {
        val loaded = mutableListOf<LegacyEntry>()
        if (file.exists()) {
            file.readLines().forEach { line ->
                val parts = line.split('\t', limit = 3)
                if (parts.size == 3) {
                    val at = parts[0].toLongOrNull() ?: return@forEach
                    loaded.add(LegacyEntry(at, parts[1], parts[2]))
                }
            }
        }
        return loaded
    }

    private fun file() = File(tmp.root, FileJournalStorage.FILE_NAME)

    @Test
    fun `entries written by the old journal read back after the move`() {
        val f = file()
        legacyWrite(
            f,
            listOf(
                LegacyEntry(1_700_000_000_000, "send", "Could not broadcast: TransactionFailedToResolve"),
                LegacyEntry(1_700_000_001_000, "send", "multi\nline\twith tab, emoji 😀 and é"),
            ),
        )

        val journal = ErrorJournal(FileJournalStorage(f), clock, NoopLogger)

        assertEquals(
            listOf(
                ErrorJournal.Entry(1_700_000_000_000, "send", "Could not broadcast: TransactionFailedToResolve"),
                ErrorJournal.Entry(1_700_000_001_000, "send", "multi line with tab, emoji 😀 and é"),
            ),
            journal.entries(),
        )
    }

    @Test
    fun `new entries append to the old file and the old reader still parses it`() {
        val f = file()
        legacyWrite(f, listOf(LegacyEntry(1_700_000_000_000, "send", "old")))

        ErrorJournal(FileJournalStorage(f), clock, NoopLogger).record("send", "new\none")

        assertEquals(
            listOf(
                LegacyEntry(1_700_000_000_000, "send", "old"),
                LegacyEntry(1_700_000_100_000, "send", "new one"),
            ),
            legacyRead(f),
        )
    }

    @Test
    fun `missing file reads as empty and clear deletes the file`() {
        val f = file()
        val journal = ErrorJournal(FileJournalStorage(f), clock, NoopLogger)
        assertTrue(journal.entries().isEmpty())

        journal.record("send", "x")
        assertTrue(f.exists())
        journal.clear()
        assertFalse(f.exists())
        assertTrue(ErrorJournal(FileJournalStorage(f), clock, NoopLogger).entries().isEmpty())
    }
}
