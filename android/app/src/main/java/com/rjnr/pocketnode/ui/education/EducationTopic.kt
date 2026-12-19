package com.rjnr.pocketnode.ui.education

import androidx.annotation.StringRes
import com.rjnr.pocketnode.R
import com.rjnr.pocketnode.data.help.HelpTopic

/**
 * Topics surfaced by `?` icons across the app. Each topic carries its own
 * localized title/body string resources; the FAQ anchor comes from the shared
 * [HelpTopic] so both apps link the same topic to the same entry.
 *
 * Enum (not sealed class) so `rememberSaveable` default Saver handles it
 * by name without needing a custom `Saver`.
 */
enum class EducationTopic(
    @StringRes val titleRes: Int,
    @StringRes val bodyRes: Int,
    /** The shared topic: its string-key base and its FAQ anchor. */
    val topic: HelpTopic,
) {
    Sync(R.string.edu_sync_title, R.string.edu_sync_body, HelpTopic.SYNC),
    SyncModeNew(R.string.edu_sync_mode_new_title, R.string.edu_sync_mode_new_body, HelpTopic.SYNC_MODE_NEW),
    SyncModeRecent(R.string.edu_sync_mode_recent_title, R.string.edu_sync_mode_recent_body, HelpTopic.SYNC_MODE_RECENT),
    SyncModeCustom(R.string.edu_sync_mode_custom_title, R.string.edu_sync_mode_custom_body, HelpTopic.SYNC_MODE_CUSTOM),
    SyncModeFull(R.string.edu_sync_mode_full_title, R.string.edu_sync_mode_full_body, HelpTopic.SYNC_MODE_FULL),
    BlockHeight(R.string.edu_block_height_title, R.string.edu_block_height_body, HelpTopic.BLOCK_HEIGHT),
    Activity(R.string.edu_activity_title, R.string.edu_activity_body, HelpTopic.ACTIVITY);

    /** Stable FAQ anchor for deep-linking, from the shared [HelpTopic]. */
    val faqAnchor: String get() = topic.faqAnchor.id

    companion object {
        /** Direct alias for `entries`; some call sites prefer a verb-noun name. */
        val all: List<EducationTopic> = entries

        /** Exhaustive, so a new shared [HelpTopic] without an Android topic does not compile. */
        fun of(topic: HelpTopic): EducationTopic = when (topic) {
            HelpTopic.SYNC -> Sync
            HelpTopic.SYNC_MODE_NEW -> SyncModeNew
            HelpTopic.SYNC_MODE_RECENT -> SyncModeRecent
            HelpTopic.SYNC_MODE_CUSTOM -> SyncModeCustom
            HelpTopic.SYNC_MODE_FULL -> SyncModeFull
            HelpTopic.BLOCK_HEIGHT -> BlockHeight
            HelpTopic.ACTIVITY -> Activity
        }
    }
}
