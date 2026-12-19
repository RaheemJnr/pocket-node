package com.rjnr.pocketnode.core.time

/**
 * The device time zone's offset from UTC at a given instant, injected because `commonMain` has
 * no time zone database (and this module does not depend on kotlinx-datetime).
 *
 * Taking the instant lets daylight saving time apply per timestamp, the way
 * `java.text.SimpleDateFormat` did. Android answers with `TimeZone.getDefault().getOffset(atMs)`,
 * iOS with `TimeZone.current.secondsFromGMT(for:) * 1000`.
 *
 * Implementations must be safe to call from any thread.
 */
fun interface TimeZoneOffset {
    /** Milliseconds to add to UTC at [atMs] (epoch milliseconds) to get local wall-clock time. */
    fun offsetMs(atMs: Long): Long

    companion object {
        val UTC: TimeZoneOffset = TimeZoneOffset { 0L }
    }
}
