import Foundation

/// Every word the recovery phrase backup and its verify quiz show.
enum BackupCopy {
    static var title: String {
        String(localized: "backup.title", defaultValue: "Back up your wallet", comment: "Backup screen heading")
    }
    static var intro: String {
        String(localized: "backup.intro", defaultValue: "Your recovery phrase is the only way to restore this wallet on another device. Anyone who has it can spend your funds, so keep it private and never share it.", comment: "Backup screen intro")
    }
    static var reveal: String {
        String(localized: "backup.reveal", defaultValue: "Reveal recovery phrase", comment: "Backup screen button that shows the phrase after Face ID or the PIN")
    }
    static var noPhraseTitle: String {
        String(localized: "backup.no_phrase_title", defaultValue: "No recovery phrase", comment: "Backup screen for a wallet imported from a private key")
    }
    static var noPhraseBody: String {
        String(localized: "backup.no_phrase_body", defaultValue: "This wallet was imported from a private key and has no recovery phrase.", comment: "Backup screen for a wallet imported from a private key")
    }
    static var writtenDown: String {
        String(localized: "backup.written_down", defaultValue: "I have written it down", comment: "Backup screen button after the phrase is shown")
    }
    static var verifyIntro: String {
        String(localized: "backup.verify_intro", defaultValue: "Select the correct word for each position to verify your backup.", comment: "Verify quiz intro")
    }
    static var verify: String {
        String(localized: "backup.verify", defaultValue: "Verify", comment: "Verify quiz submit button")
    }
    static var verifiedTitle: String {
        String(localized: "backup.verified_title", defaultValue: "Backup verified", comment: "Backup done screen title")
    }
    static var verifiedBody: String {
        String(localized: "backup.verified_body", defaultValue: "Your recovery phrase is confirmed. Keep it somewhere safe and offline.", comment: "Backup done screen body")
    }
    static func writeDown(_ count: Int) -> String {
        String(localized: "backup.write_down", defaultValue: "Write these \(count) words down in order. Never share them with anyone.", comment: "Backup screen warning above the phrase. The argument is the number of words, 12 or 24")
    }
    static func wordNumber(_ position: Int) -> String {
        String(localized: "backup.word_number", defaultValue: "Word #\(position)", comment: "Verify quiz: which word to pick. The argument is the word's position, counting from 1")
    }
}
