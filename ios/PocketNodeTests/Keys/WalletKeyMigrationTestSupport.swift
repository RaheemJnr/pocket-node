import Foundation
import Security
import XCTest

@testable import PocketNode

/// A Keychain double that can refuse any single kind of operation on chosen
/// accounts, or hand back altered bytes, and records every write and delete.
final class ScriptableKeychain: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private let real: KeychainStore
    private var _failAccounts = false
    private var _failGets: Set<String> = []
    private var _failSets: Set<String> = []
    private var _failSetPrefix: String?
    private var _failDeletes: Set<String> = []
    private var _alterReads: Set<String> = []
    private var _mutations: [String] = []

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    func script(
        failAccounts: Bool = false,
        failGets: Set<String> = [],
        failSets: Set<String> = [],
        failSetsWithPrefix: String? = nil,
        failDeletes: Set<String> = [],
        alterReads: Set<String> = []
    ) {
        lock.lock(); defer { lock.unlock() }
        _failAccounts = failAccounts
        _failGets = failGets
        _failSets = failSets
        _failSetPrefix = failSetsWithPrefix
        _failDeletes = failDeletes
        _alterReads = alterReads
    }

    /// Every `set` and `delete`, as "set:<account>" / "delete:<account>".
    var mutations: [String] {
        lock.lock(); defer { lock.unlock() }
        return _mutations
    }

    func resetMutations() {
        lock.lock(); defer { lock.unlock() }
        _mutations = []
    }

    private func check<T>(_ body: (ScriptableKeychain) -> T) -> T {
        lock.lock(); defer { lock.unlock() }
        return body(self)
    }

    func set(_ data: Data, account: String) throws {
        let fail = check { $0._failSets.contains(account) || ($0._failSetPrefix.map { account.hasPrefix($0) } ?? false) }
        if fail { throw KeychainError(status: errSecIO) }
        lock.lock(); _mutations.append("set:\(account)"); lock.unlock()
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        let (fail, alter) = check { ($0._failGets.contains(account), $0._alterReads.contains(account)) }
        if fail { throw KeychainError(status: errSecInteractionNotAllowed) }
        guard let data = try real.get(account: account) else { return nil }
        return alter ? data + Data([0xFF]) : data
    }

    func contains(account: String) throws -> Bool {
        let fail = check { $0._failGets.contains(account) }
        if fail { throw KeychainError(status: errSecInteractionNotAllowed) }
        return try real.contains(account: account)
    }

    func delete(account: String) throws {
        let fail = check { $0._failDeletes.contains(account) }
        if fail { throw KeychainError(status: errSecIO) }
        lock.lock(); _mutations.append("delete:\(account)"); lock.unlock()
        try real.delete(account: account)
    }

    func deleteAll() throws {
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        let fail = check { $0._failAccounts }
        if fail { throw KeychainError(status: errSecInteractionNotAllowed) }
        return try real.accounts()
    }

    /// Straight to the Keychain, ignoring the script.
    func raw(_ account: String) -> Data? {
        try? real.get(account: account)
    }

    func rawAccounts() -> [String] {
        (try? real.accounts()) ?? []
    }
}

/// A real wrapper that counts key deletes.
final class CountingKeyWrapper: KeyWrapping, @unchecked Sendable {
    private let real: SecureEnclaveKeyWrapper
    private let lock = NSLock()
    private var _deletes = 0

    init(tag: String) { real = SecureEnclaveKeyWrapper(tag: tag) }

    var deletes: Int { lock.lock(); defer { lock.unlock() }; return _deletes }

    var isHardwareBacked: Bool { real.isHardwareBacked }
    var hasKey: Bool { real.hasKey }
    var keyPresence: KeyMaterialPresence { real.keyPresence }
    var keyLabel: WrappingKeyLabel { real.keyLabel }
    func wrap(_ dataKey: Data) throws -> Data { try real.wrap(dataKey) }
    func unwrap(_ wrapped: Data, reason: String) throws -> Data { try real.unwrap(wrapped, reason: reason) }
    func deleteKey() throws {
        lock.lock(); _deletes += 1; lock.unlock()
        try real.deleteKey()
    }
}

/// Builds the states an older build leaves behind, with the real crypto.
struct LegacyFixtures {
    let keychainService: String
    let wrappers: TestKeyWrappers

    static let bundle = WalletKeyBundle(privateKeyHex: "b217d9a18ff657c99872cc11a2fa2aa3e970cef8c6faa7d6e424bf057cb3707b", mnemonic: nil)
    static let otherBundle = WalletKeyBundle(privateKeyHex: String(repeating: "1", count: 64), mnemonic: nil)

    var legacyKey: SecureEnclaveKeyWrapper { SecureEnclaveKeyWrapper(tag: wrappers.legacyTag) }

    /// Encrypts `bundle` under the key at the legacy tag (made if absent,
    /// reused if present) and writes it to `wallet.envelope`, exactly as a
    /// build before per-wallet keys stored a wallet: the store's own code,
    /// pointed at the legacy key through a throwaway slot.
    func plantLegacy(_ bundle: WalletKeyBundle = Self.bundle, version1: Bool = false) async throws {
        let seed = WalletKeyID("seed-\(UUID().uuidString.prefix(8))")!
        let seedWrappers = TestKeyWrappers(namespace: wrappers.namespace)
        seedWrappers.use(NonDeletingWrapper(legacyKey), forTag: wrappers.namespace.perWalletTag(seed))
        let plain = KeychainStore(service: keychainService)
        // A store refuses while the legacy envelope exists: move it aside.
        let existing = try plain.get(account: WalletKeyAccount.legacyEnvelope)
        try plain.delete(account: WalletKeyAccount.legacyEnvelope)
        do {
            try await WalletKeyStore(keychain: plain, wrappers: seedWrappers).store(bundle, for: seed)
        } catch {
            if let existing { try plain.set(existing, account: WalletKeyAccount.legacyEnvelope) }
            throw error
        }
        var bytes = try XCTUnwrap(plain.get(account: WalletKeyAccount.envelope(for: seed)))
        try plain.delete(account: WalletKeyAccount.envelope(for: seed))
        if version1 {
            let decoded = try WalletKeyEnvelope.decode(bytes)
            bytes = WalletKeyEnvelope.encode(wrappedDataKey: decoded.wrappedDataKey, ciphertext: decoded.ciphertext)
        }
        try plain.set(bytes, account: WalletKeyAccount.legacyEnvelope)
    }

    /// Replaces the key at the legacy tag with a new one: what an older
    /// build's restore, or a changed enrolment, leaves.
    func replaceLegacyKey() throws {
        try legacyKey.deleteKey()
        _ = try legacyKey.wrap(Data(repeating: 0x01, count: 32))
    }
}

/// A real wrapper whose delete does nothing, so a fixture can store through
/// an existing key without the store's stray-key delete removing it.
final class NonDeletingWrapper: KeyWrapping, @unchecked Sendable {
    private let real: SecureEnclaveKeyWrapper
    init(_ real: SecureEnclaveKeyWrapper) { self.real = real }
    var isHardwareBacked: Bool { real.isHardwareBacked }
    var hasKey: Bool { real.hasKey }
    var keyPresence: KeyMaterialPresence { real.keyPresence }
    var keyLabel: WrappingKeyLabel { real.keyLabel }
    func wrap(_ dataKey: Data) throws -> Data { try real.wrap(dataKey) }
    func unwrap(_ wrapped: Data, reason: String) throws -> Data { try real.unwrap(wrapped, reason: reason) }
    func deleteKey() throws {}
}
