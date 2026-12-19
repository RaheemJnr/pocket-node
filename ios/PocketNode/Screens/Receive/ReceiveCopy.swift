import Foundation

/// Every word the Receive screen shows that is not the address.
enum ReceiveCopy {
    static var title: String {
        String(localized: "receive.title", defaultValue: "Receive CKB", comment: "Receive screen heading")
    }
    static var mainnetHeading: String {
        String(localized: "receive.mainnet_heading", defaultValue: "CKB Mainnet Address", comment: "Receive screen: heading above a mainnet address")
    }
    static var testnetHeading: String {
        String(localized: "receive.testnet_heading", defaultValue: "CKB Testnet Address", comment: "Receive screen: heading above a testnet address")
    }
    static var share: String {
        String(localized: "receive.share", defaultValue: "Share", comment: "Receive screen: button that shares the address")
    }
    static var shareHint: String {
        String(localized: "receive.share_hint", defaultValue: "Share this address to receive CKB tokens", comment: "Receive screen footnote")
    }
    static var qrCode: String {
        String(localized: "receive.qr_code", defaultValue: "QR code", comment: "Accessibility label of the address QR code")
    }
    static var noWallet: String {
        String(localized: "receive.no_wallet", defaultValue: "No wallet yet", comment: "Receive screen when there is no wallet to show")
    }
    static var copied: String {
        String(localized: "receive.copied", defaultValue: "Copied", comment: "Receive screen: the copy button right after copying")
    }
    static var copyAddress: String {
        String(localized: "receive.copy_address", defaultValue: "Copy Address", comment: "Receive screen: button that copies the address")
    }
    static var protectTitle: String {
        String(localized: "receive.protect_title", defaultValue: "Protect your wallet", comment: "Receive screen alert title: the wallet is not backed up or has no PIN")
    }
    static var backUpNow: String {
        String(localized: "receive.back_up_now", defaultValue: "Back up now", comment: "Receive screen alert button")
    }
    static var backupNeeded: String {
        String(localized: "receive.backup_needed", defaultValue: "You haven't backed up your recovery phrase yet. If you lose this device, your funds will be unrecoverable.", comment: "Receive screen alert message: no backup yet")
    }
    static var pinNeeded: String {
        String(localized: "receive.pin_needed", defaultValue: "You haven't set a PIN to protect this wallet yet. Set one so your funds are safe if you lose this device.", comment: "Receive screen alert message: no PIN yet")
    }
}
