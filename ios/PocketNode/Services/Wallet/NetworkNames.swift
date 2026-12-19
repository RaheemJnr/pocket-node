import Foundation

/// A network's name as a screen shows it, from the catalog.
///
/// The shared `NetworkType.name` ("MAINNET") and the lowercased form stored
/// beside contacts and passed around as an identifier are English: they never
/// go into a sentence as they are. An unknown identifier reads as given, so a
/// future network still shows something.
enum NetworkNames {
    /// "mainnet" or "testnet" inside a sentence (Android
    /// `common_network_*_in_sentence`).
    static func inSentence(_ identifier: String) -> String {
        switch identifier.lowercased() {
        case "mainnet": return ScannerCopy.mainnet
        case "testnet": return ScannerCopy.testnet
        default: return identifier
        }
    }

    /// "Mainnet" or "Testnet" as a name on its own (Android `localizedName`).
    static func title(_ identifier: String) -> String {
        switch identifier.lowercased() {
        case "mainnet": return DaoCopy.networkMainnet
        case "testnet": return DaoCopy.networkTestnet
        default: return identifier
        }
    }
}
