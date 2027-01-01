import Foundation

/// Every word Home shows that is not a name, an address or an amount.
enum HomeCopy {
    static var walletFallbackName: String {
        String(localized: "home.wallet_fallback_name", defaultValue: "Wallet", comment: "Home header and wallet switcher: shown when the wallet has no name yet")
    }
    static var noAddressYet: String {
        String(localized: "home.no_address_yet", defaultValue: "No address yet", comment: "Home header: the wallet has no address yet")
    }
    static var readingBalance: String {
        String(localized: "home.reading_balance", defaultValue: "Reading your balance", comment: "Home balance card while the first balance loads")
    }
    static var lastKnownBalance: String {
        String(localized: "home.last_known_balance", defaultValue: "Last known balance, checking for a newer one", comment: "Home balance card: the cached balance is shown while a fresh one loads")
    }
    static func lastKnownBalance(asOfBlock block: String) -> String {
        String(localized: "home.last_known_balance_as_of", defaultValue: "Last known balance, as of block \(block)", comment: "Home balance card while there are no peers. The argument is an already formatted block number")
    }
    static func fiatUsd(_ amount: String) -> String {
        String(localized: "home.fiat_usd", defaultValue: "≈ $\(amount) USD", comment: "Home balance card: the balance's value in US dollars. The argument is an already formatted amount")
    }
    static var fiatUnavailable: String {
        String(localized: "home.fiat_unavailable", defaultValue: "≈ - USD", comment: "Home balance card: the US dollar value while there is no price")
    }
    static var offline: String {
        String(localized: "home.offline", defaultValue: "Offline", comment: "Home sync card: the light client has no peers")
    }
    static var syncTitle: String {
        String(localized: "home.sync_title", defaultValue: "Sync", comment: "Home sync card title, and the sync mode sheet's title")
    }
    static var change: String {
        String(localized: "home.sync_change", defaultValue: "Change", comment: "Home sync card: button that opens the sync mode sheet")
    }
    static var syncExplainer: String {
        String(localized: "home.sync_explainer", defaultValue: "Your phone checks the blockchain itself. Tell it how far back to look and it will start.", comment: "Home sync card before a sync mode is chosen")
    }
    static var chooseSyncDepth: String {
        String(localized: "home.choose_sync_depth", defaultValue: "Choose how far back to sync", comment: "Home sync card: button that opens the sync mode sheet")
    }
    static var starting: String {
        String(localized: "home.starting", defaultValue: "Starting...", comment: "Button label while a sync start is being applied")
    }
    static var startingUp: String {
        String(localized: "home.starting_up", defaultValue: "Starting up, looking for peers", comment: "Home sync card: the light client is starting")
    }
    static var notRegistered: String {
        String(localized: "home.not_registered", defaultValue: "Not registered yet", comment: "Home sync card: the wallet is not registered with the light client yet")
    }
    static var retry: String {
        String(localized: "home.sync_retry", defaultValue: "Retry", comment: "Home sync card: retry a failed sync start")
    }
    static func catchingUp(from: String, to: String) -> String {
        String(localized: "home.catching_up", defaultValue: "Catching up from \(from) to \(to)", comment: "Home sync card progress. Both arguments are already formatted block numbers")
    }
    static func percent(_ value: Int) -> String {
        String(localized: "home.sync_percent", defaultValue: "\(value)%", comment: "Home sync card progress percentage. The argument is a whole number from 0 to 100")
    }
    static var synced: String {
        String(localized: "home.synced", defaultValue: "Synced", comment: "Home sync card: caught up with the chain")
    }
    static var backupTitle: String {
        String(localized: "home.backup_title", defaultValue: "Back up your wallet", comment: "Home backup reminder card title")
    }
    static var backupBody: String {
        String(localized: "home.backup_body", defaultValue: "Your recovery phrase is the only way to restore this wallet. Write it down before you receive funds.", comment: "Home backup reminder card body")
    }
    static var send: String {
        String(localized: "home.action_send", defaultValue: "Send", comment: "Home action button")
    }
    static var receive: String {
        String(localized: "home.action_receive", defaultValue: "Receive", comment: "Home action button, and the Receive screen's title")
    }
    static var activity: String {
        String(localized: "home.action_activity", defaultValue: "Activity", comment: "Home action button, and the Activity screen's title")
    }

    /// The sync estimate beside the percentage, worded from the seconds the
    /// shared core measured (its English `etaDisplay` stays for logs). Nil
    /// before the first reading. Same buckets as `SyncProgressTracker.formatEta`.
    static func eta(_ status: SyncStatus) -> String? {
        guard !status.etaDisplay.isEmpty else { return nil }
        guard status.isSyncing else { return synced }
        guard let seconds = status.etaSeconds else {
            return String(localized: "home.eta.calculating", defaultValue: "Calculating...", comment: "Home sync card: the time left is still being measured")
        }
        if seconds < 60 {
            return String(localized: "home.eta.seconds", defaultValue: "~\(seconds)s remaining", comment: "Home sync card: time left in seconds; the s abbreviates seconds")
        }
        if seconds < 3_600 {
            let minutes = seconds / 60
            return String(localized: "home.eta.minutes", defaultValue: "~\(minutes) min remaining", comment: "Home sync card: time left in minutes")
        }
        let hours = seconds / 3_600
        return String(localized: "home.eta.hours", defaultValue: "~\(hours) hr remaining", comment: "Home sync card: time left in hours")
    }
}
