import Foundation

/// Every word the Settings screen shows that is not owned by a feature's own copy.
enum SettingsCopy {
    static var backUpWallet: String {
        String(localized: "settings.back_up_wallet", defaultValue: "Back up wallet", comment: "Settings row that opens the recovery phrase backup")
    }
    static var sectionSecurity: String {
        String(localized: "settings.section_security", defaultValue: "Security", comment: "Settings section header")
    }
    static var securityFooter: String {
        String(localized: "settings.security_footer", defaultValue: "Your recovery phrase is shown only after you confirm it is you.", comment: "Settings security section footer")
    }
    static var securityPinFooter: String {
        String(localized: "settings.security_pin_footer", defaultValue: "Pocket Node always asks for a PIN. Forgot it? Use Forgot PIN on the lock screen.", comment: "Settings security section footer, second line")
    }
    static var passcodeRemovalWarning: String {
        String(localized: "security.passcode_removal_warning", defaultValue: "If you turn off this iPhone's passcode, iOS deletes the wallet key on this iPhone. Keep your recovery phrase safe: it is how you restore the wallet.", comment: "Warning on the backup step, the import screen and Settings Security: turning off the device passcode makes iOS delete the wallet key stored on this iPhone. Keep 'recovery phrase' consistent with the rest of the app. Machine translation, needs native review.")
    }
    static var changePin: String {
        String(localized: "settings.change_pin", defaultValue: "Change PIN", comment: "Settings row that opens Change PIN")
    }
    static var title: String {
        String(localized: "settings.title", defaultValue: "Settings", comment: "Settings screen title, and the toolbar button that opens it")
    }
    static var sectionWallet: String {
        String(localized: "settings.section_wallet", defaultValue: "Wallet", comment: "Settings section header")
    }
    static func unlockWith(_ sensor: String) -> String {
        String(localized: "settings.unlock_with", defaultValue: "Unlock with \(sensor)", comment: "Settings toggle. The argument is Face ID, Touch ID or Biometrics")
    }
    static func unlockAppWith(_ sensor: String) -> String {
        String(localized: "settings.unlock_app_with", defaultValue: "Unlock the app with \(sensor)", comment: "Settings toggle for unlocking the app itself. The argument is Face ID, Touch ID or Biometrics")
    }
    static func biometricKeyFooter(_ sensor: String) -> String {
        String(localized: "settings.biometric_key_footer", defaultValue: "Sending, staking and revealing your recovery phrase always ask iOS for \(sensor) or your passcode.", comment: "Footer under the app unlock switch: sends, DAO actions and phrase reveals always use the iOS prompt, whatever this switch says. The argument is Face ID, Touch ID or Biometrics")
    }
    static var sectionSyncNetwork: String {
        String(localized: "settings.section_sync_network", defaultValue: "Sync & network", comment: "Settings section header")
    }
    static var sectionPrivacyServices: String {
        String(localized: "settings.section_privacy_services", defaultValue: "Privacy & services", comment: "Settings section header")
    }
    static var fiatPrice: String {
        String(localized: "settings.fiat_price", defaultValue: "Fiat price", comment: "Settings toggle for showing the balance in US dollars")
    }
    static var fiatPriceFooter: String {
        String(localized: "settings.fiat_price_footer", defaultValue: "Run by CoinGecko and Binance. Shows your balance in USD, on Mainnet only.", comment: "Footer under the fiat price switch: who is contacted. CoinGecko and Binance are service names")
    }
    static var networkServicesNote: String {
        String(localized: "settings.network_services_note", defaultValue: "These services see your IP address.", comment: "Settings Privacy & services footer")
    }
    static var sectionHelpAbout: String {
        String(localized: "settings.section_help_about", defaultValue: "Help & about", comment: "Settings section header")
    }
    static var syncOptions: String {
        String(localized: "settings.sync_options", defaultValue: "Sync options", comment: "Settings row that opens the sync mode sheet. Its value is the chosen mode")
    }
    static var version: String {
        String(localized: "settings.version", defaultValue: "Version", comment: "Settings row label. Its value is the app version and build number")
    }
    static var openSource: String {
        String(localized: "settings.open_source", defaultValue: "Open source", comment: "Settings row that opens the app's source code")
    }
    static var sourceHost: String {
        String(localized: "settings.source_host", defaultValue: "GitHub", comment: "Badge beside the Open source row: the site it opens")
    }
    static var privacyPolicy: String {
        String(localized: "settings.privacy_policy", defaultValue: "Privacy policy", comment: "Settings row that opens the privacy policy web page")
    }
}
