package com.rjnr.pocketnode.data.diagnostics

/**
 * Where [ErrorJournal] keeps its text.
 *
 * The journal owns the format (one entry per line, tab-separated, see [ErrorJournal]); the
 * storage only moves the whole text in and out. Android keeps it in `filesDir/error_journal.log`
 * so entries written before the journal moved to the shared core survive; iOS keeps it in a file
 * under Application Support.
 *
 * ## Blocking, not suspending
 *
 * Swift cannot implement a Kotlin `suspend` function, so every method blocks. The journal is a
 * handful of kilobytes at most (50 entries of at most 2,000 characters), so a call is short.
 * Throw on an I/O failure; the journal catches and logs it and never lets it reach the caller.
 */
interface JournalStorage {

    /** The stored text, or null when nothing has been stored yet. */
    @Throws(Exception::class)
    fun read(): String?

    /** Replace the stored text with [text]. */
    @Throws(Exception::class)
    fun write(text: String)

    /** Remove the stored text. A no-op when there is none. */
    @Throws(Exception::class)
    fun delete()
}
