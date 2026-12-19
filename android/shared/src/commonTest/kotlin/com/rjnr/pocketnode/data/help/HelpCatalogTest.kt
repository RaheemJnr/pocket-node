package com.rjnr.pocketnode.data.help

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HelpCatalogTest {

    @Test
    fun faqOrderIsPinned() {
        // The order both FAQ screens list entries in. Changing it is a product decision.
        assertEquals(
            listOf(
                "sync", "sync_mode", "block_height", "activity", "pending", "confirmations",
                "balance_delay", "safe_during_sync", "close_during_sync", "internet_required",
                "imported_funds", "notifications",
            ),
            HelpCatalog.faq.map { it.id },
        )
    }

    @Test
    fun anchorsAndTopicKeysAreUniqueAndKeySafe() {
        val ids = HelpCatalog.faq.map { it.id }
        assertEquals(ids.size, ids.toSet().size, "duplicate FAQ anchor in $ids")
        val keys = HelpCatalog.topics.map { it.key }
        assertEquals(keys.size, keys.toSet().size, "duplicate topic key in $keys")
        val keySafe = Regex("[a-z][a-z0-9_]*")
        (ids + keys).forEach { assertTrue(keySafe.matches(it), "not usable in a string key: $it") }
    }

    @Test
    fun everyTopicOpensAnEntryInTheFaq() {
        for (topic in HelpCatalog.topics) {
            assertTrue(topic.faqAnchor in HelpCatalog.faq, "$topic opens ${topic.faqAnchor}, not listed")
        }
    }

    @Test
    fun topicAnchorsArePinned() {
        assertEquals(
            mapOf(
                "sync" to "sync",
                "sync_mode_new" to "sync_mode",
                "sync_mode_recent" to "sync_mode",
                "sync_mode_custom" to "sync_mode",
                "sync_mode_full" to "sync_mode",
                "block_height" to "block_height",
                "activity" to "activity",
            ),
            HelpCatalog.topics.associate { it.key to it.faqAnchor.id },
        )
    }

    @Test
    fun fromIdResolvesEveryAnchorAndRejectsUnknown() {
        for (anchor in FaqAnchor.entries) assertEquals(anchor, FaqAnchor.fromId(anchor.id))
        assertNull(FaqAnchor.fromId("nope"))
    }
}
