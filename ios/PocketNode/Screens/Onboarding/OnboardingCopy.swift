import Foundation

/// Every word the onboarding, create, import and restore screens show that is not a name, an address or a message from ``OnboardingViewModel``.
enum OnboardingCopy {
    static var createIntro: String {
        String(localized: "onboarding.create.intro", defaultValue: "Your recovery phrase is the only way to restore this wallet. It is generated on this device and never leaves it.", comment: "Create wallet screen intro")
    }
    static var phraseLength: String {
        String(localized: "onboarding.phrase_length", defaultValue: "Recovery phrase length", comment: "Label of the 12 or 24 word picker")
    }
    static var words12: String {
        String(localized: "onboarding.words_12", defaultValue: "12 words", comment: "Recovery phrase length option")
    }
    static var words24: String {
        String(localized: "onboarding.words_24", defaultValue: "24 words", comment: "Recovery phrase length option")
    }
    static var words12Hint: String {
        String(localized: "onboarding.create.words_12_hint", defaultValue: "12 words. The usual choice, and what most wallets produce.", comment: "Create wallet: hint under the picker when 12 words is chosen")
    }
    static var words24Hint: String {
        String(localized: "onboarding.create.words_24_hint", defaultValue: "24 words. More to write down, for no practical gain in safety.", comment: "Create wallet: hint under the picker when 24 words is chosen")
    }
    static var walletName: String {
        String(localized: "onboarding.wallet_name", defaultValue: "Wallet name", comment: "Label and placeholder of the wallet name field")
    }
    static var nameHintAdd: String {
        String(localized: "onboarding.create.name_hint_add", defaultValue: "Every wallet needs its own name.", comment: "Create wallet, adding a second wallet: hint under the name field")
    }
    static var nameHintFirst: String {
        String(localized: "onboarding.create.name_hint_first", defaultValue: "Give this wallet a label so you can spot it if you add more later.", comment: "Create wallet, first wallet: hint under the name field")
    }
    static var createWallet: String {
        String(localized: "onboarding.create.title", defaultValue: "Create wallet", comment: "Create wallet screen title and its button")
    }

    static var defaultImportedName: String {
        String(localized: "onboarding.default_imported_name", defaultValue: "Imported Wallet", comment: "Default name of an imported wallet, editable")
    }
    static var importMode: String {
        String(localized: "onboarding.import.mode", defaultValue: "What are you importing", comment: "Accessibility label of the phrase or key picker")
    }
    static var modePhrase: String {
        String(localized: "onboarding.import.mode_phrase", defaultValue: "Recovery phrase", comment: "Import picker option")
    }
    static var modeKey: String {
        String(localized: "onboarding.import.mode_key", defaultValue: "Private key", comment: "Import picker option, and the label above the private key field")
    }
    static var restoreWallet: String {
        String(localized: "onboarding.restore_wallet", defaultValue: "Restore wallet", comment: "Restore screen title and button")
    }
    static var importWallet: String {
        String(localized: "onboarding.import_wallet", defaultValue: "Import wallet", comment: "Import screen title and button")
    }
    static var restoreLostWarning: String {
        String(localized: "onboarding.restore.lost_warning", defaultValue: "If it is lost, this wallet cannot be restored here.", comment: "Restore screen: warning under the explanation")
    }
    static var restoreAWallet: String {
        String(localized: "onboarding.restore.header", defaultValue: "Restore a wallet", comment: "Restore screen header when no wallet is named")
    }
    static var restoreUnsupported: String {
        String(localized: "onboarding.restore.unsupported", defaultValue: "This version of Pocket Node cannot restore this kind of wallet. Update the app and try again.", comment: "Restore screen for a wallet type this version cannot restore")
    }
    static var clipboardEmpty: String {
        String(localized: "onboarding.import.clipboard_empty", defaultValue: "The clipboard has no recovery phrase in it.", comment: "Paste refused")
    }
    static var keyHint: String {
        String(localized: "onboarding.import.key_hint", defaultValue: "64 hexadecimal characters, with or without the 0x prefix. A wallet imported this way has no recovery phrase.", comment: "Hint under the private key field")
    }

    static var secureTitle: String {
        String(localized: "onboarding.pin_setup_title", defaultValue: "Secure your wallet", comment: "Title of the PIN setup step")
    }
    static var notificationsTitle: String {
        String(localized: "onboarding.notifications_title", defaultValue: "Notifications", comment: "Title of the notifications step")
    }
    static var backupTitle: String {
        String(localized: "onboarding.backup_title", defaultValue: "Recovery phrase", comment: "Title of the recovery phrase step")
    }
    static var back: String {
        String(localized: "onboarding.back", defaultValue: "Back", comment: "Toolbar button back to the welcome screen")
    }
    static var lock: String {
        String(localized: "onboarding.lock", defaultValue: "Lock", comment: "Toolbar button that locks the app")
    }
    static var welcomeTitle: String {
        String(localized: "onboarding.welcome.title", defaultValue: "Welcome to Pocket Node", comment: "Welcome screen title")
    }
    static var welcomeSubtitle: String {
        String(localized: "onboarding.welcome.subtitle", defaultValue: "Secure, private, on-device CKB management.", comment: "Welcome screen subtitle")
    }
    static var createNewTitle: String {
        String(localized: "onboarding.welcome.create_title", defaultValue: "Create new wallet", comment: "Welcome screen option")
    }
    static var createNewBody: String {
        String(localized: "onboarding.welcome.create_body", defaultValue: "Generate a new wallet with a 12 or 24 word recovery phrase.", comment: "Welcome screen option description")
    }
    static var importExistingTitle: String {
        String(localized: "onboarding.welcome.import_title", defaultValue: "Import existing wallet", comment: "Welcome screen option")
    }
    static var importExistingBody: String {
        String(localized: "onboarding.welcome.import_body", defaultValue: "Restore with your recovery phrase or a private key.", comment: "Welcome screen option description")
    }
    static var welcomeFooter: String {
        String(localized: "onboarding.welcome.footer", defaultValue: "Your keys, your crypto. Data stays on your device.", comment: "Welcome screen footnote")
    }
    static func restoreNamed(_ name: String) -> String {
        String(localized: "onboarding.restore.named_title", defaultValue: "Restore \(name)", comment: "Restore screen heading. The argument is the wallet's name")
    }
    static func badWord(_ position: Int) -> String {
        String(localized: "onboarding.import.bad_word", defaultValue: "Word \(position) is not on the recovery phrase word list.", comment: "Recovery phrase field error. The argument is the word's position, counting from 1")
    }
    static var defaultWalletName: String {
        String(localized: "onboarding.default_wallet_name", defaultValue: "My Wallet", comment: "Default name of a new wallet, editable")
    }
}
