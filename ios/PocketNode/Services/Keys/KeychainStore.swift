import Foundation
import Security

/// A Keychain failure, carrying the raw `OSStatus` so callers can fail closed on
/// a specific code rather than on a string.
struct KeychainError: Error, Equatable, CustomStringConvertible {
    let status: OSStatus

    var message: String {
        (SecCopyErrorMessageString(status, nil) as String?) ?? "unknown Keychain error"
    }

    var description: String { "KeychainError(\(status)): \(message)" }
}

/// Byte storage addressed by account name.
///
/// `WalletKeyStore` depends on this rather than on `KeychainStore` directly, so
/// its fail-closed paths can be tested against a store that refuses to write.
/// The only production conformer is ``KeychainStore``.
protocol KeyValueStoring: Sendable {
    func set(_ data: Data, account: String) throws
    func get(account: String) throws -> Data?
    func contains(account: String) throws -> Bool
    func delete(account: String) throws
    func deleteAll() throws
    /// Every account name in this service, or `[]` when it holds none.
    /// Attributes only, never data, so it never prompts. Throws on any
    /// Keychain status other than success or not found (for example while
    /// the device is locked), so a refused lookup is never read as empty.
    func accounts() throws -> [String]
}

/// The generic-password accounts that hold wallet envelopes.
///
/// One item per wallet, not two: the Keychain gives no transaction across
/// items, so a wrapped data key and its ciphertext stored separately can be
/// left mismatched by a crash or a partial failure, and a mismatch is
/// unrecoverable. Both halves therefore travel in one envelope written by one
/// `SecItemAdd`/`SecItemUpdate`.
///
/// Three kinds of account, all in the one service:
/// - `wallet.envelope`, the legacy envelope every build before per-wallet
///   keys wrote, wrapped by the key at the legacy Secure Enclave tag.
/// - `wallet.envelope.<id>`, a wallet's own envelope, wrapped by the key at
///   its own per-wallet tag.
/// - `wallet.envelope.adopted.<id>`, the legacy envelope moved byte for byte
///   to a wallet's id by the migration. Still wrapped by the key at the
///   legacy tag: the account name records which tag that is.
///
/// Anything else under the `wallet.envelope.` prefix is malformed. It still
/// counts as an envelope for presence (``isEnvelope(_:)``), so a device is
/// never read as walletless because of a name this build does not know.
enum WalletKeyAccount {
    /// The legacy envelope. Renamed from `envelope` (same value) so every
    /// direct reader had to be revisited when wallets got their own slots.
    static let legacyEnvelope = "wallet.envelope"
    static let perWalletPrefix = "wallet.envelope."
    static let adoptedPrefix = "wallet.envelope.adopted."
    private static let adoptedMarker = "adopted."

    /// A wallet's own envelope: `wallet.envelope.<id>`.
    static func envelope(for id: WalletKeyID) -> String {
        perWalletPrefix + id.rawValue
    }

    /// The legacy envelope adopted by a wallet: `wallet.envelope.adopted.<id>`.
    static func adopted(for id: WalletKeyID) -> String {
        adoptedPrefix + id.rawValue
    }

    /// Whether `account` is any envelope at all, malformed ones included. The
    /// one predicate every presence check uses.
    static func isEnvelope(_ account: String) -> Bool {
        account == legacyEnvelope || account.hasPrefix(perWalletPrefix)
    }

    enum Parsed: Equatable, Sendable {
        case legacy
        case perWallet(WalletKeyID)
        case adopted(WalletKeyID)
        case malformed
    }

    /// What `account` names, or nil when it is not an envelope account.
    static func parse(_ account: String) -> Parsed? {
        if account == legacyEnvelope { return .legacy }
        guard account.hasPrefix(perWalletPrefix) else { return nil }
        let remainder = account.dropFirst(perWalletPrefix.count)
        if remainder.hasPrefix(adoptedMarker) {
            return WalletKeyID(remainder.dropFirst(adoptedMarker.count)).map(Parsed.adopted) ?? .malformed
        }
        return WalletKeyID(remainder).map(Parsed.perWallet) ?? .malformed
    }

    /// Whether any envelope is stored, keeping a Keychain that refused the
    /// lookup (``KeyMaterialPresence/unknown``) apart from a confirmed
    /// absence. Never prompts. Read by everything that must not mistake a
    /// wallet for no wallet: the orphaned-PIN cleanup, the set-aside of an
    /// undecodable record, and the reinstall marker's callers.
    static func anyEnvelopePresence(in keychain: any KeyValueStoring) -> KeyMaterialPresence {
        do {
            return try keychain.accounts().contains(where: isEnvelope) ? .present : .absent
        } catch {
            return .unknown
        }
    }
}

/// Generic-password storage for the wallets' encrypted envelopes.
///
/// Every item is `kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly`: it never
/// leaves the device, is never part of an iTunes/iCloud backup, and is
/// readable only while the device is unlocked (not merely once it has been
/// unlocked since boot), so a launch or background task on a locked device
/// sees every lookup refused.
/// Synchronization is explicitly off so nothing reaches the iCloud Keychain.
///
/// Nothing stored here is plaintext key material: the bundle is AES-256-GCM
/// ciphertext and the data key is wrapped by the Secure Enclave. The Keychain
/// attributes are defence in depth, not the only protection.
struct KeychainStore: KeyValueStoring {
    static let defaultService = "com.rjnr.pocketnode.keys"

    let service: String

    /// Overridable so tests can use a throwaway service and never touch the real
    /// one. Production always uses ``defaultService``.
    init(service: String = KeychainStore.defaultService) {
        self.service = service
    }

    /// Writes `data` for `account`, replacing any existing item.
    ///
    /// Update first, then add: both are single Keychain operations, so an item
    /// is never left partially written.
    func set(_ data: Data, account: String) throws {
        let update: [String: Any] = [
            kSecValueData as String: data,
            kSecAttrAccessible as String: kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly,
        ]
        let updateStatus = SecItemUpdate(query(account: account) as CFDictionary, update as CFDictionary)
        if updateStatus == errSecSuccess { return }
        guard updateStatus == errSecItemNotFound else { throw KeychainError(status: updateStatus) }

        var add = query(account: account)
        add[kSecValueData as String] = data
        add[kSecAttrAccessible as String] = kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly
        let addStatus = SecItemAdd(add as CFDictionary, nil)
        guard addStatus == errSecSuccess else { throw KeychainError(status: addStatus) }
    }

    /// Reads `account`, or nil when there is no such item. Never prompts.
    func get(account: String) throws -> Data? {
        var lookup = query(account: account)
        lookup[kSecReturnData as String] = true
        lookup[kSecMatchLimit as String] = kSecMatchLimitOne

        var result: CFTypeRef?
        let status = SecItemCopyMatching(lookup as CFDictionary, &result)
        switch status {
        case errSecSuccess:
            return result as? Data
        case errSecItemNotFound:
            return nil
        default:
            throw KeychainError(status: status)
        }
    }

    /// Whether `account` exists, without copying its data out.
    func contains(account: String) throws -> Bool {
        var lookup = query(account: account)
        lookup[kSecMatchLimit as String] = kSecMatchLimitOne

        let status = SecItemCopyMatching(lookup as CFDictionary, nil)
        switch status {
        case errSecSuccess:
            return true
        case errSecItemNotFound:
            return false
        default:
            throw KeychainError(status: status)
        }
    }

    /// Removes `account`. Deleting something that is not there is a success.
    func delete(account: String) throws {
        let status = SecItemDelete(query(account: account) as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw KeychainError(status: status)
        }
    }

    /// Removes every item for this service, synchronizable or not, so the
    /// reinstall wipe cannot leave an item from an older build behind.
    func deleteAll() throws {
        let all: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrSynchronizable as String: kSecAttrSynchronizableAny,
        ]
        let status = SecItemDelete(all as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else {
            throw KeychainError(status: status)
        }
    }

    /// Every account in this service: `kSecMatchLimitAll` with attributes
    /// only, over the same non-synchronizable items the other calls address.
    func accounts() throws -> [String] {
        let lookup: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrSynchronizable as String: false,
            kSecMatchLimit as String: kSecMatchLimitAll,
            kSecReturnAttributes as String: true,
        ]
        var result: CFTypeRef?
        let status = SecItemCopyMatching(lookup as CFDictionary, &result)
        switch status {
        case errSecSuccess:
            guard let items = result as? [[String: Any]] else { return [] }
            return items.compactMap { $0[kSecAttrAccount as String] as? String }
        case errSecItemNotFound:
            return []
        default:
            throw KeychainError(status: status)
        }
    }

    private func query(account: String) -> [String: Any] {
        [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: account,
            kSecAttrSynchronizable as String: false,
        ]
    }
}
