import Foundation

/// The words the root navigation shows: the launch failures, the toolbar and
/// the privacy shield.
enum RootCopy {
    static var rebuildFailed: String {
        String(localized: "root.rebuild_failed", defaultValue: "Could not read your wallet keys to restore its details.", comment: "Launch screen: the wallet list could not be rebuilt from the keys")
    }
    static var keysUnreadable: String {
        String(localized: "root.keys_unreadable", defaultValue: "Could not read your wallet keys. Close the app and open it again.", comment: "Launch screen: the keys could not be read")
    }
    static var nodeStatus: String {
        String(localized: "root.node_status", defaultValue: "Node status", comment: "Home toolbar button that opens Node Status")
    }
    static var hiddenWhileRecording: String {
        String(localized: "root.hidden_while_recording", defaultValue: "Hidden while the screen is being recorded or mirrored.", comment: "Privacy shield over the app while the screen is recorded")
    }
}
