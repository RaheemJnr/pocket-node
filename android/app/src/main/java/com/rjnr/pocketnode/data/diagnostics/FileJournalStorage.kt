package com.rjnr.pocketnode.data.diagnostics

import java.io.File

/**
 * [JournalStorage] on a single file. Android passes `filesDir/error_journal.log`, the file the
 * Android-only journal wrote before it moved to the shared core, so existing entries survive.
 * UTF-8, as `File.writeText` was before.
 */
class FileJournalStorage(private val file: File) : JournalStorage {

    override fun read(): String? = if (file.exists()) file.readText() else null

    override fun write(text: String) {
        file.writeText(text)
    }

    override fun delete() {
        file.delete()
    }

    companion object {
        const val FILE_NAME = "error_journal.log"
    }
}
