package com.rjnr.pocketnode.data.diagnostics

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JournalFileStorageTest {

    private class FakeFile : JournalFile {
        var text: String? = null
        var failing = false
        override fun exists() = text != null
        override fun readText() = if (failing) null else text
        override fun writeText(text: String): Boolean {
            if (!failing) this.text = text
            return !failing
        }
        override fun deleteFile(): Boolean {
            if (!failing) text = null
            return !failing
        }
    }

    private class RecordingLogger : Logger {
        val warnings = mutableListOf<String>()
        override fun d(tag: String, msg: String) {}
        override fun i(tag: String, msg: String) {}
        override fun w(tag: String, msg: String, t: Throwable?) { warnings += msg }
        override fun e(tag: String, msg: String, t: Throwable?) {}
    }

    private val file = FakeFile()
    private val logger = RecordingLogger()

    private fun journal() = ErrorJournal(
        storage = JournalFileStorage(file),
        clock = object : Clock { override fun nowMs() = 1_000L },
        logger = logger,
    )

    @Test fun roundTripAndClear() {
        assertNull(JournalFileStorage(file).read())
        journal().record("send", "error")
        assertEquals(listOf("error"), journal().entries().map { it.message })

        journal().clear()

        assertNull(file.text)
        assertTrue(logger.warnings.isEmpty())
    }

    @Test fun failuresThrow() {
        file.text = "stored"
        file.failing = true
        val storage = JournalFileStorage(file)

        assertFailsWith<IllegalStateException> { storage.read() }
        assertFailsWith<IllegalStateException> { storage.write("new") }
        assertFailsWith<IllegalStateException> { storage.delete() }
    }

    @Test fun aFailedWriteIsLoggedAndTheEntryStaysInMemory() {
        file.failing = true
        val journal = journal()

        journal.record("send", "error")

        assertEquals(listOf("error"), journal.entries().map { it.message })
        assertEquals(listOf("journal record failed"), logger.warnings)
    }

    @Test fun aFailedReadAndDeleteAreLogged() {
        file.text = "1\tsend\terror"
        file.failing = true
        val journal = journal()

        assertTrue(journal.entries().isEmpty())
        journal.clear()

        assertEquals(listOf("journal read failed", "journal clear failed"), logger.warnings)
    }
}
