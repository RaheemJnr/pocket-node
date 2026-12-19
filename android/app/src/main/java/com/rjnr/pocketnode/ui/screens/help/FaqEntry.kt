package com.rjnr.pocketnode.ui.screens.help

import androidx.annotation.StringRes
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.help.FaqAnchor
import com.rjnr.pocketnode.data.help.HelpCatalog

data class FaqEntry(
    val anchor: String,
    @StringRes val titleRes: Int,
    @StringRes val bodyRes: Int,
)

object FaqEntries {
    /** In the shared [HelpCatalog.faq] order; the anchors are the shared [FaqAnchor] ids. */
    val v1: List<FaqEntry> = HelpCatalog.faq.map { anchor ->
        val (title, body) = strings(anchor)
        FaqEntry(anchor.id, title, body)
    }

    fun byAnchor(anchor: String): FaqEntry? = v1.firstOrNull { it.anchor == anchor }

    /** Exhaustive, so a new shared anchor without Android strings does not compile. */
    private fun strings(anchor: FaqAnchor): Pair<Int, Int> = when (anchor) {
        FaqAnchor.SYNC -> R.string.faq_sync_title to R.string.faq_sync_body
        FaqAnchor.SYNC_MODE -> R.string.faq_sync_mode_title to R.string.faq_sync_mode_body
        FaqAnchor.BLOCK_HEIGHT -> R.string.faq_block_height_title to R.string.faq_block_height_body
        FaqAnchor.ACTIVITY -> R.string.faq_activity_title to R.string.faq_activity_body
        FaqAnchor.PENDING -> R.string.faq_pending_title to R.string.faq_pending_body
        FaqAnchor.CONFIRMATIONS -> R.string.faq_confirmations_title to R.string.faq_confirmations_body
        FaqAnchor.BALANCE_DELAY -> R.string.faq_balance_delay_title to R.string.faq_balance_delay_body
        FaqAnchor.SAFE_DURING_SYNC -> R.string.faq_safe_during_sync_title to R.string.faq_safe_during_sync_body
        FaqAnchor.CLOSE_DURING_SYNC -> R.string.faq_close_during_sync_title to R.string.faq_close_during_sync_body
        FaqAnchor.INTERNET_REQUIRED -> R.string.faq_internet_required_title to R.string.faq_internet_required_body
        FaqAnchor.IMPORTED_FUNDS -> R.string.faq_imported_funds_title to R.string.faq_imported_funds_body
        FaqAnchor.NOTIFICATIONS -> R.string.faq_notifications_title to R.string.faq_notifications_body
    }
}
