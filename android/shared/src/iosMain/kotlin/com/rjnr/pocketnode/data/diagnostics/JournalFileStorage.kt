package com.rjnr.pocketnode.data.diagnostics

/**
 * The file behind the iPhone journal, as Swift can implement it.
 *
 * Swift cannot declare [JournalStorage]'s `read`, a throwing method with an
 * optional result, so it implements this instead: nothing here throws, and a
 * failure is a null or false result. [JournalFileStorage] turns those back
 * into the exceptions the journal expects.
 */
interface JournalFile {

    /** Whether anything is stored. */
    fun exists(): Boolean

    /** The stored text, or null when it could not be read. Asked only when [exists]. */
    fun readText(): String?

    /** Replace the stored text with [text]; false when that failed. */
    fun writeText(text: String): Boolean

    /** Remove the stored text, a no-op when there is none; false when that failed. */
    fun deleteFile(): Boolean
}

/** The shared [JournalStorage] over a [JournalFile]. */
class JournalFileStorage(private val file: JournalFile) : JournalStorage {

    override fun read(): String? {
        if (!file.exists()) return null
        return checkNotNull(file.readText()) { "journal file could not be read" }
    }

    override fun write(text: String) {
        check(file.writeText(text)) { "journal file could not be written" }
    }

    override fun delete() {
        check(file.deleteFile()) { "journal file could not be deleted" }
    }
}
