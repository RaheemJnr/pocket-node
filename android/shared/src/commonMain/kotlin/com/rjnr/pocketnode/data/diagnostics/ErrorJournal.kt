package com.rjnr.pocketnode.data.diagnostics

import com.rjnr.pocketnode.core.log.Logger
import com.rjnr.pocketnode.core.time.Clock
import com.rjnr.pocketnode.core.time.TimeZoneOffset
import com.rjnr.pocketnode.util.redactAddress
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Instant

/** What went wrong under the journal lock, logged after it is released. */
private typealias Problems = MutableList<Pair<String, Throwable>>

/**
 * Persistent in-app error journal (Alex, Telegram 2026-07).
 *
 * Release builds strip android.util.Log via proguard, so when a user hits a
 * real failure (a rejected send, most importantly) there is NOTHING in their
 * exported logs: the one moment we need diagnostics is the one moment they
 * don't exist. This journal records app-level failures to a small store,
 * independent of the platform log, and Node Status renders it with a
 * copy-all action ([dump]) so a user can paste the exact reason into a bug
 * report.
 *
 * Privacy: callers must not record key material. The most common message is
 * a raw exception text, so the journal scrubs it itself, on the way in and on
 * the way out ([redact]):
 *  - a `ckb1`/`ckt1` address keeps an 8-character prefix and a 5-character
 *    suffix ([redactAddress]);
 *  - a standalone 20-byte hex value (`0x` + 40 hex, a blake160 lock args,
 *    which determines the address) keeps `0x` and 4 hex digits;
 *  - amounts (a number after need/have/amount/balance/capacity, quoted, in
 *    parentheses or wrapped in `Some(...)` or not, or a number followed by
 *    CKB/shannon(s)) become `[amount]`.
 * 32-byte transaction hashes and outpoints are public chain data and are the
 * diagnostic payload we need, so they are kept as is.
 *
 * Storage format (unchanged from the Android-only journal, so existing files
 * still read): one entry per line, `atMs<TAB>tag<TAB>message`, with tabs and
 * line breaks in the message flattened to spaces. At most [MAX_ENTRIES]
 * entries are kept (oldest dropped first) and each message is cut to
 * [MAX_MESSAGE_LEN] characters. A stored file that still holds unredacted
 * text (written before redaction existed) is rewritten once, redacted, the
 * first time it is read.
 *
 * A read that fails is not an empty journal. It is retried on every later call,
 * and nothing is written over the stored file until a read has succeeded (or
 * the storage has answered that nothing is stored). What is recorded meanwhile
 * is held in memory, shown by [entries], and added after the stored entries by
 * the first call that can read; it is lost if the app closes before that.
 * [clear] is the user's own request and deletes the file either way.
 *
 * Every public method is blocking (Swift can call it), safe to call from
 * any thread, and never throws. `commonMain` has no `synchronized`, so the
 * lock is a coroutines [Mutex] entered through `runBlocking`: a waiting
 * caller parks its thread (no busy spin, so a main-thread caller does not
 * burn CPU or starve a lower-priority holder on iOS). The lock is held only
 * across the few-kilobyte storage read or write. It is not reentrant, so the
 * [logger] is never called while it is held (a logger that itself records
 * into the journal cannot deadlock), and a [JournalStorage] must not call
 * back into the journal.
 */
class ErrorJournal(
    private val storage: JournalStorage,
    private val clock: Clock,
    private val logger: Logger,
    private val timeZone: TimeZoneOffset = TimeZoneOffset.UTC,
) {

    data class Entry(val atMs: Long, val tag: String, val message: String)

    private val lock = Mutex()

    private var cache: MutableList<Entry>? = null

    /** Recorded while the stored file could not be read; merged into it once it can. */
    private val unread = mutableListOf<Entry>()

    fun record(tag: String, message: String) {
        val entry = runCatching { Entry(clock.nowMs(), tag, redact(message).take(MAX_MESSAGE_LEN)) }
            .getOrElse { logger.w(TAG, "journal record failed", it); return }
        val problems = locked { problems ->
            val stored = load(problems)
            val entries = stored ?: unread
            entries.add(entry)
            entries.trim()
            if (stored != null) {
                runCatching { storage.write(encode(entries)) }
                    .onFailure { problems += "journal record failed" to it }
            }
        }
        problems.log()
    }

    /** Oldest first. */
    fun entries(): List<Entry> {
        var snapshot: List<Entry> = emptyList()
        locked { problems -> snapshot = (load(problems) ?: unread).toList() }.log()
        return snapshot
    }

    fun clear() {
        locked { problems ->
            cache = mutableListOf()
            unread.clear()
            runCatching { storage.delete() }.onFailure { problems += "journal clear failed" to it }
        }.log()
    }

    /**
     * The copy-all text, the one export format both apps paste: newest first,
     * one line per entry, `[yyyy-MM-dd HH:mm:ss] tag: message`, in the device
     * time zone ([timeZone]).
     */
    fun dump(): String = entries().asReversed().joinToString("\n") { e ->
        "[${formatLocal(e.atMs, timeZone.offsetMs(e.atMs))}] ${e.tag}: ${e.message}"
    }

    /** Runs [block] under the lock and hands back what went wrong, to log after release. */
    private fun locked(block: (Problems) -> Unit): Problems {
        val problems: Problems = mutableListOf()
        runCatching { runBlocking { lock.withLock { block(problems) } } }
            .onFailure { problems += "journal access failed" to it }
        return problems
    }

    private fun Problems.log() {
        forEach { (msg, t) -> runCatching { logger.w(TAG, msg, t) } }
    }

    /** Call with the lock held. Null when the stored file could not be read. */
    private fun load(problems: Problems): MutableList<Entry>? {
        cache?.let { return it }
        val read = runCatching { storage.read() }
            .onFailure { problems += "journal read failed" to it }
        if (read.isFailure) return null
        val decoded = read.getOrNull()?.let { decode(it) }
        val loaded = decoded?.entries.orEmpty().toMutableList()
        // Redacted: full addresses or amounts from an older build, not to be left on disk.
        val rewrite = decoded?.redacted == true || unread.isNotEmpty()
        loaded.addAll(unread)
        unread.clear()
        loaded.trim()
        if (rewrite) {
            runCatching { storage.write(encode(loaded)) }
                .onFailure { problems += "journal rewrite failed" to it }
        }
        cache = loaded
        return loaded
    }

    private fun MutableList<Entry>.trim() {
        while (size > MAX_ENTRIES) removeAt(0)
    }

    internal class Decoded(val entries: List<Entry>, val redacted: Boolean)

    companion object {
        private const val TAG = "ErrorJournal"
        const val MAX_ENTRIES = 50
        const val MAX_MESSAGE_LEN = 2_000

        /**
         * A CKB address: human-readable part `ckb` (mainnet) or `ckt`
         * (testnet), separator `1`, then 20 or more letters and digits. Any
         * letter or digit counts, not only the bech32 alphabet, so a mistyped
         * address (the "Invalid address: ..." messages) is redacted whole
         * instead of leaking everything after the typo.
         */
        private val ADDRESS = Regex("(?:ckb|ckt)1[0-9a-z]{20,}", RegexOption.IGNORE_CASE)

        /**
         * A standalone 20-byte hex value: a blake160 lock args, from which the
         * address follows. Exactly 40 hex digits with no letter or digit on
         * either side, so a 32-byte hash (64 digits) never matches.
         */
        private val LOCK_ARGS = Regex("(?<![0-9A-Za-z])0x[0-9a-fA-F]{40}(?![0-9A-Za-z])")

        /**
         * A number after a word that names an amount: "Need 123", "have: 0x1f", "capacity 61",
         * the quoted forms a JSON body carries (`"capacity":"0x1f"`, `capacity '61'`), and the
         * forms CKB's own errors use: `capacity (0x1f)`, `capacity: Some(61)`, `Capacity(61)`.
         * An underscore may come before the word (`occupied_capacity`).
         */
        private val AMOUNT_AFTER_WORD = Regex(
            "(?<![0-9A-Za-z])(need(?:\\s+at\\s+least)?|have|amount|balance|capacity)" +
                "((?:\\\\?[\"'])?\\s*[:=]?\\s*(?:(?:some|capacity)?\\(\\s*)*(?:\\\\?[\"'])?)" +
                "(0x[0-9a-f]+|\\d+(?:[,_]\\d+)*(?:\\.\\d+)?)(?![0-9a-z])",
            RegexOption.IGNORE_CASE,
        )

        /** A number followed by a unit: "100.5 CKB", "6100000000 shannons". */
        private val AMOUNT_WITH_UNIT = Regex(
            "(?<![0-9A-Za-z.,_])\\d+(?:[,_]\\d+)*(?:\\.\\d+)?(\\s*)(ckb|shannons?)\\b",
            RegexOption.IGNORE_CASE,
        )

        const val AMOUNT_PLACEHOLDER = "[amount]"

        /** Scrub addresses, lock args and amounts from [text]; see the class doc. */
        internal fun redact(text: String): String {
            var out = ADDRESS.replace(text) { it.value.redactAddress() }
            out = LOCK_ARGS.replace(out) { "${it.value.take(6)}…" }
            out = AMOUNT_AFTER_WORD.replace(out) {
                "${it.groupValues[1]}${it.groupValues[2]}$AMOUNT_PLACEHOLDER"
            }
            out = AMOUNT_WITH_UNIT.replace(out) {
                "$AMOUNT_PLACEHOLDER${it.groupValues[1]}${it.groupValues[2]}"
            }
            return out
        }

        /**
         * Lines with fewer than three fields or a non-numeric time are skipped.
         * [Decoded.redacted] is true when redaction changed any message.
         */
        internal fun decode(text: String): Decoded {
            var changed = false
            val entries = text.lines().mapNotNull { line ->
                val parts = line.split('\t', limit = 3)
                if (parts.size != 3) return@mapNotNull null
                val at = parts[0].toLongOrNull() ?: return@mapNotNull null
                val message = redact(parts[2])
                if (message != parts[2]) changed = true
                Entry(at, parts[1], message)
            }
            return Decoded(entries, changed)
        }

        internal fun encode(entries: List<Entry>): String = entries.joinToString("\n") { e ->
            "${e.atMs}\t${e.tag}\t${flatten(e.message)}"
        }

        private fun flatten(message: String): String =
            message.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')

        /** `yyyy-MM-dd HH:mm:ss` of [atMs] shifted by [offsetMs]. */
        internal fun formatLocal(atMs: Long, offsetMs: Long): String {
            val local = (atMs + offsetMs).floorDiv(1000L) * 1000L
            // "2023-11-14T22:13:20Z" -> "2023-11-14 22:13:20"
            return Instant.fromEpochMilliseconds(local).toString().take(19).replace('T', ' ')
        }
    }
}
