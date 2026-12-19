package com.rjnr.pocketnode.ui.util

import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.gateway.SyncProgress
import com.rjnr.pocketnode.data.sync.contract.SyncProgressTracker
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The sync estimate is worded from `etaSeconds` through resources, never from the
 * shared English `etaDisplay`. The English must stay exactly what the shared
 * `formatEta` says, bucket for bucket, so the two cannot drift apart.
 */
class SyncEtaCopyTest {

    private val samples = listOf(
        0L, 1L, 2L, 59L, 60L, 61L, 119L, 120L, 3_599L, 3_600L, 3_601L, 7_199L, 7_200L, 86_400L, 1_000_000L,
    )

    @Test
    fun `every bucket reads exactly as the shared formatEta`() {
        samples.forEach { seconds ->
            assertEquals(
                "at $seconds s",
                SyncProgressTracker.formatEta(seconds),
                UiMessageText.resolve(syncEtaMessage(seconds)),
            )
        }
    }

    @Test
    fun `unknown seconds read as calculating`() {
        assertEquals(UiMessage.Resource(R.string.sync_eta_calculating), syncEtaMessage(null))
        assertEquals("Calculating...", UiMessageText.resolve(syncEtaMessage(null)))
    }

    @Test
    fun `buckets pick the plural by the count shown`() {
        assertEquals(UiMessage.Plural(R.plurals.sync_eta_seconds, 59), syncEtaMessage(59))
        assertEquals(UiMessage.Plural(R.plurals.sync_eta_minutes, 1), syncEtaMessage(60))
        assertEquals(UiMessage.Plural(R.plurals.sync_eta_minutes, 59), syncEtaMessage(3_599))
        assertEquals(UiMessage.Plural(R.plurals.sync_eta_hours, 1), syncEtaMessage(3_600))
    }

    @Test
    fun `the notification words the seconds and ignores the English display`() {
        val progress = SyncProgress(isSyncing = true, etaDisplay = "RAW ENGLISH", etaSeconds = 300)
        assertEquals("~5 min remaining", UiMessageText.resolve(syncNotificationText(progress)))
        val measuring = SyncProgress(isSyncing = true, etaDisplay = "RAW ENGLISH", etaSeconds = null)
        assertEquals("Calculating...", UiMessageText.resolve(syncNotificationText(measuring)))
    }
}
