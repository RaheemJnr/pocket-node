@preconcurrency import PocketNodeCore
import SwiftUI

/// A topic behind one of the in-context `?` buttons.
///
/// The topic list, its order and the FAQ entry each one links to come from the
/// shared `HelpCatalog` (the same one Android builds its `EducationTopic` on);
/// only the words live here, as `edu.<key>_title` / `edu.<key>_body` in the
/// string catalog.
struct EducationTopic: Identifiable, Hashable {
    let topic: HelpTopic

    var id: String { topic.key }
    var title: String { EducationCopy.title(for: topic) }
    var body: String { EducationCopy.body(for: topic) }
    /// The FAQ entry "Open FAQ" lands on.
    var faqAnchor: String { topic.faqAnchor.id }

    // Computed, not stored: the shared enums are Kotlin classes, which Swift 6
    // does not treat as `Sendable`, so a stored static would be shared mutable
    // state as far as the compiler is concerned.
    static var sync: EducationTopic { EducationTopic(topic: .sync) }
    static var blockHeight: EducationTopic { EducationTopic(topic: .blockHeight) }
    static var activity: EducationTopic { EducationTopic(topic: .activity) }

    /// Every topic, in the shared catalog's order.
    static var all: [EducationTopic] {
        HelpCatalog.shared.topics.map { EducationTopic(topic: $0) }
    }

    /// The topic for one sync mode's `?` button.
    static func syncMode(_ mode: SyncMode) -> EducationTopic {
        if mode == .theNewWallet { return EducationTopic(topic: .syncModeNew) }
        if mode == .recent { return EducationTopic(topic: .syncModeRecent) }
        if mode == .custom { return EducationTopic(topic: .syncModeCustom) }
        if mode == .fullHistory { return EducationTopic(topic: .syncModeFull) }
        return .sync
    }
}

/// The words of every education topic. One literal key per topic, because the
/// string-catalog scan reads literals; `HelpCatalogCopyTests` checks that every
/// topic the shared catalog lists is answered here, in every language.
enum EducationCopy {
    static var openFaq: String {
        String(localized: "edu.open_faq", defaultValue: "Open FAQ", comment: "Education sheet button that opens the FAQ at the matching entry")
    }
    static var gotIt: String {
        String(localized: "edu.got_it", defaultValue: "Got it", comment: "Education sheet button that closes it")
    }
    static var helpLabel: String {
        String(localized: "common.help", defaultValue: "Help", comment: "Accessibility label of a question-mark button that explains the thing beside it")
    }

    static func title(for topic: HelpTopic) -> String {
        switch topic.key {
        case "sync":
            return String(localized: "edu.sync_title", defaultValue: "Why is the app syncing?", comment: "Education topic title")
        case "sync_mode_new":
            return String(localized: "edu.sync_mode_new_title", defaultValue: "New wallet", comment: "Education topic title")
        case "sync_mode_recent":
            return String(localized: "edu.sync_mode_recent_title", defaultValue: "Recent activity", comment: "Education topic title")
        case "sync_mode_custom":
            return String(localized: "edu.sync_mode_custom_title", defaultValue: "From a specific block", comment: "Education topic title")
        case "sync_mode_full":
            return String(localized: "edu.sync_mode_full_title", defaultValue: "All history", comment: "Education topic title")
        case "block_height":
            return String(localized: "edu.block_height_title", defaultValue: "What is a block height?", comment: "Education topic title")
        case "activity":
            return String(localized: "edu.activity_title", defaultValue: "About transactions", comment: "Education topic title")
        default:
            return ""
        }
    }

    static func body(for topic: HelpTopic) -> String {
        switch topic.key {
        case "sync":
            return String(localized: "edu.sync_body", defaultValue: "Your phone is checking the blockchain itself, no middleman server. The first sync takes about 2 minutes; after that, updates are quick.", comment: "Education topic body")
        case "sync_mode_new":
            return String(localized: "edu.sync_mode_new_body", defaultValue: "Pick this if you have never received CKB before. Instant, no past activity to find.", comment: "Education topic body")
        case "sync_mode_recent":
            return String(localized: "edu.sync_mode_recent_body", defaultValue: "Pick this if you used a CKB wallet in the last month. Takes about 2 minutes; finds activity from the last 30 days.", comment: "Education topic body")
        case "sync_mode_custom":
            return String(localized: "edu.sync_mode_custom_body", defaultValue: "Pick this if you know roughly when your first CKB transaction was. You will enter a block number; you can look it up on a CKB explorer.", comment: "Education topic body")
        case "sync_mode_full":
            return String(localized: "edu.sync_mode_full_body", defaultValue: "Pick this only if you need every transaction since CKB launched. Slow, can take hours on mainnet.", comment: "Education topic body")
        case "block_height":
            return String(localized: "edu.block_height_body", defaultValue: "A block is one batch of transactions on the blockchain. The block height is just the count of how many blocks exist so far. Higher numbers are more recent.", comment: "Education topic body")
        case "activity":
            return String(localized: "edu.activity_body", defaultValue: "Sent and received transactions appear here. A transaction shows as Pending while its network outcome is unresolved. Confirmation time varies. Tap a row to see details.", comment: "Education topic body")
        default:
            return ""
        }
    }
}
