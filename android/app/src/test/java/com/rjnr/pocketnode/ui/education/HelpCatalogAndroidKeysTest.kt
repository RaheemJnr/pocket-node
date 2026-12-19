package com.rjnr.pocketnode.ui.education

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.help.HelpCatalog
import com.rjnr.pocketnode.ui.screens.help.FaqEntries
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Every shared help anchor and topic resolves to Android strings named after it
 * (`faq_<id>_title/_body`, `edu_<key>_title/_body`), and the Android lists are exactly the shared
 * ones. iOS gets the same names in its catalog.
 */
class HelpCatalogAndroidKeysTest {

    private fun stringId(name: String): Int =
        runCatching { R.string::class.java.getField(name).getInt(null) }
            .getOrElse { throw AssertionError("missing Android string $name") }

    @Test
    fun `every FAQ anchor has its title and body strings and FaqEntries uses them`() {
        assertEquals(HelpCatalog.faq.map { it.id }, FaqEntries.v1.map { it.anchor })
        for (anchor in HelpCatalog.faq) {
            val entry = FaqEntries.byAnchor(anchor.id)!!
            assertEquals(anchor.id, stringId("faq_${anchor.id}_title"), entry.titleRes)
            assertEquals(anchor.id, stringId("faq_${anchor.id}_body"), entry.bodyRes)
        }
    }

    @Test
    fun `every help topic has one EducationTopic with its strings and anchor`() {
        assertEquals(HelpCatalog.topics, EducationTopic.all.map { it.topic })
        for (topic in HelpCatalog.topics) assertEquals(topic, EducationTopic.of(topic).topic)
        for (topic in EducationTopic.all) {
            val key = topic.topic.key
            assertEquals(key, stringId("edu_${key}_title"), topic.titleRes)
            assertEquals(key, stringId("edu_${key}_body"), topic.bodyRes)
            assertEquals(key, topic.topic.faqAnchor.id, topic.faqAnchor)
        }
    }
}
