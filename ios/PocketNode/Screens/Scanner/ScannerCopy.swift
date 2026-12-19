import Foundation

/// Every word the QR scanner shows.
enum ScannerCopy {
    static var title: String {
        String(localized: "scanner.title", defaultValue: "Scan a CKB address", comment: "QR scanner heading")
    }
    static var accessOffTitle: String {
        String(localized: "scanner.access_off_title", defaultValue: "Camera access is off", comment: "QR scanner: camera permission denied")
    }
    static var accessOffBody: String {
        String(localized: "scanner.access_off_body", defaultValue: "Turn on camera access in Settings to scan a QR code, or paste an address below.", comment: "QR scanner: camera permission denied")
    }
    static var openSettings: String {
        String(localized: "scanner.open_settings", defaultValue: "Open Settings", comment: "QR scanner: button that opens iPhone Settings")
    }
    static var unavailableTitle: String {
        String(localized: "scanner.unavailable_title", defaultValue: "Camera not available", comment: "QR scanner: no camera on this device")
    }
    static var unavailableBody: String {
        String(localized: "scanner.unavailable_body", defaultValue: "Paste an address below instead.", comment: "QR scanner: no camera on this device")
    }
    static var pastePlaceholder: String {
        String(localized: "scanner.paste_placeholder", defaultValue: "Paste a CKB address", comment: "QR scanner: placeholder of the paste field")
    }
    static var useAddress: String {
        String(localized: "scanner.use_address", defaultValue: "Use address", comment: "QR scanner: button that uses the pasted address")
    }
    static var cameraNotConfigured: String {
        String(localized: "scanner.camera_not_configured", defaultValue: "Camera could not be configured", comment: "QR scanner: the camera could not be set up")
    }
    static var noAddress: String {
        String(localized: "scanner.no_address", defaultValue: "No CKB address in this code", comment: "QR scanner: the code holds no address")
    }
    static var invalidAddress: String {
        String(localized: "scanner.invalid_address", defaultValue: "Not a valid CKB address", comment: "QR scanner: the address does not decode")
    }
    static func wrongNetwork(scanned: String, selected: String) -> String {
        String(localized: "scanner.wrong_network", defaultValue: "This is a \(scanned) address but the wallet is on \(selected)", comment: "QR scanner: the address is for the other network. The arguments are mainnet or testnet")
    }
    static func unknownNetwork(selected: String) -> String {
        String(localized: "scanner.unknown_network", defaultValue: "This address is on a different network but the wallet is on \(selected)", comment: "QR scanner: the address network is not known. The argument is mainnet or testnet")
    }
    static var mainnet: String {
        String(localized: "scanner.network_mainnet", defaultValue: "mainnet", comment: "Network name inside a sentence, lowercase")
    }
    static var testnet: String {
        String(localized: "scanner.network_testnet", defaultValue: "testnet", comment: "Network name inside a sentence, lowercase")
    }
}
