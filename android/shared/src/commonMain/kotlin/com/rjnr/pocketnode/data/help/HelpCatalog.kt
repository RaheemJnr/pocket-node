package com.rjnr.pocketnode.data.help

/**
 * FAQ entries, in display order. [id] is the stable deep-link anchor (`faq?anchor=<id>` on
 * Android) and the base of each platform's string keys: `faq_<id>_title` / `faq_<id>_body` in
 * Android resources, the same names in the iOS catalog.
 */
enum class FaqAnchor(val id: String) {
    SYNC("sync"),
    SYNC_MODE("sync_mode"),
    BLOCK_HEIGHT("block_height"),
    ACTIVITY("activity"),
    PENDING("pending"),
    CONFIRMATIONS("confirmations"),
    BALANCE_DELAY("balance_delay"),
    SAFE_DURING_SYNC("safe_during_sync"),
    CLOSE_DURING_SYNC("close_during_sync"),
    INTERNET_REQUIRED("internet_required"),
    IMPORTED_FUNDS("imported_funds"),
    NOTIFICATIONS("notifications");

    companion object {
        fun fromId(id: String): FaqAnchor? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Topics behind the in-context `?` help icons. [key] is the base of the string keys
 * (`edu_<key>_title` / `edu_<key>_body` on Android) and [faqAnchor] is where "Open FAQ" lands.
 *
 * Several topics can share an anchor (the four sync modes all open [FaqAnchor.SYNC_MODE]); the
 * reverse does not hold, some FAQ entries are reached only from the FAQ list or from another
 * entry's text.
 */
enum class HelpTopic(val key: String, val faqAnchor: FaqAnchor) {
    SYNC("sync", FaqAnchor.SYNC),
    SYNC_MODE_NEW("sync_mode_new", FaqAnchor.SYNC_MODE),
    SYNC_MODE_RECENT("sync_mode_recent", FaqAnchor.SYNC_MODE),
    SYNC_MODE_CUSTOM("sync_mode_custom", FaqAnchor.SYNC_MODE),
    SYNC_MODE_FULL("sync_mode_full", FaqAnchor.SYNC_MODE),
    BLOCK_HEIGHT("block_height", FaqAnchor.BLOCK_HEIGHT),
    ACTIVITY("activity", FaqAnchor.ACTIVITY),
}

/** The help content both apps show, without the text (strings stay per platform). */
object HelpCatalog {
    /** FAQ entries in display order. */
    val faq: List<FaqAnchor> = FaqAnchor.entries

    /** Every education topic, in declaration order. */
    val topics: List<HelpTopic> = HelpTopic.entries
}
