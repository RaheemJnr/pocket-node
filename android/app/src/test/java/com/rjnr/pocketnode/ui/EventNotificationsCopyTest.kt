package com.rjnr.pocketnode.ui

import com.rjnr.pocketnode.ui.screens.help.FaqEntries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The notification opt-in copy matches the approved text and carries no em dash. The unit tests
 * run without Android resources, so this reads `strings.xml` as text.
 */
class EventNotificationsCopyTest {

    private val strings: Map<String, String> = run {
        val xml = File("src/main/res/values/strings.xml").readText()
        Regex("""<string name="([^"]+)"[^>]*>(.*?)</string>""", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml)
            .associate { m ->
                m.groupValues[1] to m.groupValues[2]
                    .replace("\\n", "\n").replace("\\'", "'").replace("\\\"", "\"")
            }
    }

    private fun str(name: String): String = strings[name] ?: error("missing string $name")

    private val approved = mapOf(
        "event_notifications_section" to "Notifications",
        "event_notifications_switch" to "Wallet notifications",
        "event_notifications_blurb" to
            "Tells you when CKB arrives or a Nervos DAO withdrawal is ready to unlock. " +
            "Checks run in the background, so they can be late.",
        "event_notifications_bg_sync_off" to
            "Turn on Background Sync so these checks can run while the app is closed.",
        "event_notifications_denied" to "Wallet notifications need notification permission.",
        "event_notifications_system_off" to "Off in Android settings.",
        "event_notifications_open_settings" to "Open settings",
        "event_notifications_card_title" to "Get notified when CKB arrives?",
        "event_notifications_card_body" to
            "Pocket Node can tell you about received CKB and Nervos DAO unlocks while the app is closed.",
        "event_notifications_card_turn_on" to "Turn on",
        "event_notifications_card_no_thanks" to "No thanks",
    )

    @Test
    fun stringsMatchTheApprovedCopy() {
        for ((name, expected) in approved) assertEquals(name, expected, str(name))
    }

    @Test
    fun noNewStringContainsAnEmDash() {
        val names = approved.keys + "faq_notifications_title" + "faq_notifications_body"
        for (name in names) assertFalse(name, str(name).contains('—'))
    }

    @Test
    fun faqEntryExplainsPrivacyAndTheOwnSendCaveat() {
        val entry = FaqEntries.byAnchor("notifications")
        assertNotNull(entry)
        val body = str("faq_notifications_body")
        assertTrue(body.contains("never show amounts or wallet names"))
        assertTrue(body.contains("older than where this wallet started syncing"))
        assertTrue(body.contains("CKB received"))
        assertFalse("no claim about network traffic", body.contains("never sends"))
    }
}
