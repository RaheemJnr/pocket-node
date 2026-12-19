import Foundation

/// The id that names one wallet's key slot: its Keychain envelope account and
/// its Secure Enclave wrapping-key tag.
///
/// It is the wallet's ``WalletRecord/id`` used verbatim. 1 to 64 characters
/// from `[A-Za-z0-9-]`, never case-folded or otherwise normalised: iOS mints
/// uppercase UUIDs, Android lowercase ones, and the debug seed is
/// `ui-test-wallet`, and each must address exactly the slot its record names.
///
/// `.` is excluded so the account and tag names built from it parse back
/// unambiguously (``WalletKeyAccount/parse(_:)``). That does not make ids
/// prefix-free (`abc` is a prefix of `abcd`), so nothing ever matches or
/// deletes by id prefix: every lookup and delete names an exact account or tag.
///
/// Ids are not secret and may appear in diagnostics.
struct WalletKeyID: Hashable, Sendable, CustomStringConvertible {
    let rawValue: String

    static let maxLength = 64

    init?(_ raw: some StringProtocol) {
        let utf8 = raw.utf8
        guard (1...Self.maxLength).contains(utf8.count),
              utf8.allSatisfy(Self.isAllowed)
        else { return nil }
        self.rawValue = String(raw)
    }

    /// A fresh id for a new wallet: an uppercase UUID, as iOS has always
    /// minted record ids.
    static func random() -> WalletKeyID {
        // A UUID string is 36 characters of hex digits and hyphens, so this
        // can never fail.
        WalletKeyID(UUID().uuidString)!
    }

    var description: String { rawValue }

    private static func isAllowed(_ byte: UInt8) -> Bool {
        switch byte {
        case UInt8(ascii: "A")...UInt8(ascii: "Z"),
             UInt8(ascii: "a")...UInt8(ascii: "z"),
             UInt8(ascii: "0")...UInt8(ascii: "9"),
             UInt8(ascii: "-"):
            return true
        default:
            return false
        }
    }
}

extension WalletRecord {
    /// The key slot this record names, or nil for an id that cannot name one
    /// (which a launch treats as unreadable metadata, never as absent keys).
    var keyID: WalletKeyID? { WalletKeyID(id) }
}
