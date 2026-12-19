import Foundation

/// Every word the security checklist shows, and the Home banner's variant of
/// its title. Android's `security_checklist_*` and `security_banner_*` strings,
/// reworded where Android's text is not true on iOS.
enum SecurityCopy {
    static var title: String {
        String(localized: "security.checklist_title", defaultValue: "Security Setup", comment: "Security checklist screen title, and the Settings row that opens it")
    }
    static func progress(completed: Int, total: Int) -> String {
        String(localized: "security.checklist_progress", defaultValue: "\(completed) of \(total) complete", comment: "Security checklist header. The arguments are how many items are done and how many there are")
    }
    static var pinTitle: String {
        String(localized: "security.checklist_pin_title", defaultValue: "App PIN", comment: "Security checklist item: the PIN that locks the app")
    }
    static var pinDescription: String {
        String(localized: "security.checklist_pin_description", defaultValue: "Asks for your PIN whenever Pocket Node opens and before anything sensitive.", comment: "Security checklist item: what the app PIN does")
    }
    static var phraseTitle: String {
        String(localized: "security.checklist_phrase_title", defaultValue: "Recovery phrase", comment: "Security checklist item: the recovery phrase")
    }
    static var phraseDescription: String {
        String(localized: "security.checklist_phrase_description", defaultValue: "Write down your recovery phrase so you can restore your wallet if this device is lost", comment: "Security checklist item: why to back up the recovery phrase")
    }
    static var backUp: String {
        String(localized: "security.checklist_back_up", defaultValue: "Back up", comment: "Security checklist: button that opens the recovery phrase backup")
    }
    static var complete: String {
        String(localized: "security.checklist_complete", defaultValue: "Done", comment: "Security checklist: accessibility label of a finished item")
    }
    static var incomplete: String {
        String(localized: "security.checklist_incomplete", defaultValue: "Not done", comment: "Security checklist: accessibility label of an unfinished item")
    }
    static var secureWalletBannerBody: String {
        String(localized: "security.banner_secure_wallet_body", defaultValue: "No PIN is set and your recovery phrase is not backed up. Open Security Setup to finish both.", comment: "Home banner body when more than the recovery phrase backup is missing")
    }
    static var secureWalletBanner: String {
        String(localized: "security.banner_secure_wallet", defaultValue: "Secure your wallet", comment: "Home banner title when more than the recovery phrase backup is missing")
    }
}
