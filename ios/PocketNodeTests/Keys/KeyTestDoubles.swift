import Foundation
import Security

@testable import PocketNode

/// The wallet ids the key tests use. ``id`` is also the record id most
/// fixtures write (`"w1"`), so a record and its keys share a slot.
enum TestWallet {
    static let id = WalletKeyID("w1")!
    static let other = WalletKeyID("w2")!
}

/// One wrapping key per tag, real by default, with per-tag overrides (a
/// ``StubKeyWrapper`` to inject failures, or a specific wrapper a test holds).
/// Records every tag asked for, so a test can prove a path never even
/// constructed a wrapper.
final class TestKeyWrappers: KeyWrapperProviding, @unchecked Sendable {
    let namespace: WrappingKeyNamespace
    private let lock = NSLock()
    private var overrides: [String: any KeyWrapping]
    private var _requestedTags: [String] = []
    private var _storedTagsFailure: KeychainError?
    private var _scriptedStoredTags: [String]?

    init(namespace: WrappingKeyNamespace, overrides: [String: any KeyWrapping] = [:]) {
        self.namespace = namespace
        self.overrides = overrides
    }

    /// A throwaway namespace, never matched by production's `owns`.
    convenience init() {
        self.init(namespace: WrappingKeyNamespace(legacyTag: "com.rjnr.pocketnode.tests.wrapper.\(UUID().uuidString)"))
    }

    var requestedTags: [String] {
        lock.lock(); defer { lock.unlock() }
        return _requestedTags
    }

    func resetRequests() {
        lock.lock(); defer { lock.unlock() }
        _requestedTags = []
    }

    /// Serves `wrapper` for `tag` from now on.
    func use(_ wrapper: any KeyWrapping, forTag tag: String) {
        lock.lock(); defer { lock.unlock() }
        overrides[tag] = wrapper
    }

    /// A ``StubKeyWrapper`` over the real key at `tag`, installed for it.
    @discardableResult
    func stub(forTag tag: String) -> StubKeyWrapper {
        lock.lock(); defer { lock.unlock() }
        if let existing = overrides[tag] as? StubKeyWrapper { return existing }
        let stub = StubKeyWrapper(tag: tag)
        overrides[tag] = stub
        return stub
    }

    var legacyTag: String { namespace.legacyTag }
    func perWalletTag(_ id: WalletKeyID = TestWallet.id) -> String { namespace.perWalletTag(id) }
    var legacy: any KeyWrapping { wrapper(forTag: legacyTag) }
    func perWallet(_ id: WalletKeyID = TestWallet.id) -> any KeyWrapping { wrapper(forTag: perWalletTag(id)) }

    func failStoredTags(_ failure: KeychainError?) {
        lock.lock(); defer { lock.unlock() }
        _storedTagsFailure = failure
    }

    /// Replaces the real inventory with this list (nil goes back to it).
    func scriptStoredTags(_ tags: [String]?) {
        lock.lock(); defer { lock.unlock() }
        _scriptedStoredTags = tags
    }

    func wrapper(forTag tag: String) -> any KeyWrapping {
        lock.lock(); defer { lock.unlock() }
        _requestedTags.append(tag)
        return overrides[tag] ?? SecureEnclaveKeyWrapper(tag: tag)
    }

    /// The next `count` tag listings fail with `failure`, then they work again.
    func failStoredTags(_ failure: KeychainError, times count: Int) {
        lock.lock(); defer { lock.unlock() }
        _storedTagsFailuresLeft = count
        _storedTagsCountedFailure = failure
    }

    private var _storedTagsFailuresLeft = 0
    private var _storedTagsCountedFailure: KeychainError?

    func storedTags() throws -> [String] {
        lock.lock()
        let failure = _storedTagsFailure
        let scripted = _scriptedStoredTags
        var counted: KeychainError?
        if _storedTagsFailuresLeft > 0 {
            _storedTagsFailuresLeft -= 1
            counted = _storedTagsCountedFailure
        }
        lock.unlock()
        if let counted { throw counted }
        if let failure { throw failure }
        if let scripted { return scripted }
        return try SecureEnclaveKeyWrapperProvider(namespace: namespace).storedTags()
    }

    /// Deletes every key this namespace owns, for tearDown.
    func deleteAllKeys(ids: [WalletKeyID] = [TestWallet.id, TestWallet.other]) {
        try? SecureEnclaveKeyWrapper(tag: legacyTag).deleteKey()
        for id in ids { try? SecureEnclaveKeyWrapper(tag: perWalletTag(id)).deleteKey() }
        for tag in (try? SecureEnclaveKeyWrapperProvider(namespace: namespace).storedTags()) ?? [] {
            try? SecureEnclaveKeyWrapper(tag: tag).deleteKey()
        }
    }
}

extension WalletKeyStore {
    /// The single-wallet shape every test written before per-wallet keys
    /// uses: `wrapper` is the key at ``TestWallet/id``'s own tag, so
    /// `store`, `load` and `replaceUnusableKeys` for that id go through it
    /// exactly as they went through the one wrapper before. Other ids get
    /// real keys at their own tags under a namespace no test shares.
    init(keychain: any KeyValueStoring, wrapper: any KeyWrapping, ensureInstallCleared: @escaping @Sendable () -> Bool = { true }) {
        let wrappers = TestKeyWrappers(namespace: WrappingKeyNamespace(legacyTag: "com.rjnr.pocketnode.tests.compat-legacy"))
        wrappers.use(wrapper, forTag: wrappers.perWalletTag(TestWallet.id))
        self.init(keychain: keychain, wrappers: wrappers, ensureInstallCleared: ensureInstallCleared)
    }
}


/// A wrapping key that can be told to fail, so the store's fail-closed paths can
/// be exercised without a real biometric prompt. Everything it is not told to
/// fail is delegated to a real wrapper, so the crypto stays real.
final class StubKeyWrapper: KeyWrapping, @unchecked Sendable {
    /// Guards the mutable state: `KeyWrapping` is `Sendable` and the store calls
    /// this from its actor's executor.
    private let lock = NSLock()
    private var failure: KeyWrapperError?
    private var queuedDecryptFailures: [KeyWrapperError] = []
    private var _decryptAttempts = 0
    private var pretendKeyIsMissing = false
    private var presenceOverride: KeyMaterialPresence?
    private var _beforeUnwrap: (@Sendable () -> Void)?
    private var _afterWrap: (@Sendable () -> Void)?
    private var _failAfterCreatingKey: KeyWrapperError?

    /// When set, `wrap` lets the real wrapper create the key and wrap, then
    /// throws this: a wrap that failed after the key was made.
    var failAfterCreatingKey: KeyWrapperError? {
        get { lock.lock(); defer { lock.unlock() }; return _failAfterCreatingKey }
        set { lock.lock(); defer { lock.unlock() }; _failAfterCreatingKey = newValue }
    }

    /// Runs inside `unwrap`, before the real one: stands in for whatever
    /// happens while the system prompt is up.
    var beforeUnwrap: (@Sendable () -> Void)? {
        get { lock.lock(); defer { lock.unlock() }; return _beforeUnwrap }
        set { lock.lock(); defer { lock.unlock() }; _beforeUnwrap = newValue }
    }

    /// Runs right after a successful `wrap`.
    var afterWrap: (@Sendable () -> Void)? {
        get { lock.lock(); defer { lock.unlock() }; return _afterWrap }
        set { lock.lock(); defer { lock.unlock() }; _afterWrap = newValue }
    }
    private let real: SecureEnclaveKeyWrapper

    init(tag: String) {
        self.real = SecureEnclaveKeyWrapper(tag: tag)
    }

    /// The next decrypt attempts fail with these, one each, before the real
    /// decrypt runs again. Each counts as one attempt of the retry in
    /// ``SecureEnclaveKeyWrapper/retryingDecryptionFailureOnce(_:)``.
    func failNextDecrypts(_ failures: [KeyWrapperError]) {
        lock.lock()
        defer { lock.unlock() }
        queuedDecryptFailures = failures
    }

    /// How many decrypt attempts `unwrap` has made.
    var decryptAttempts: Int {
        lock.lock()
        defer { lock.unlock() }
        return _decryptAttempts
    }

    private func nextDecryptFailure() -> KeyWrapperError? {
        lock.lock()
        defer { lock.unlock() }
        _decryptAttempts += 1
        return queuedDecryptFailures.isEmpty ? nil : queuedDecryptFailures.removeFirst()
    }

    func fail(with error: KeyWrapperError?) {
        lock.lock()
        defer { lock.unlock() }
        failure = error
    }

    /// Simulates a wrapping key that has gone missing while a wallet envelope
    /// is still stored: `hasKey` goes false and using it reports `keyNotFound`.
    func simulateMissingKey(_ missing: Bool) {
        lock.lock()
        defer { lock.unlock() }
        pretendKeyIsMissing = missing
        failure = missing ? .keyNotFound : nil
    }

    /// Forces what ``keyPresence`` answers, for a lookup the Keychain refuses.
    /// Nil goes back to the real key.
    func overridePresence(_ presence: KeyMaterialPresence?) {
        lock.lock()
        defer { lock.unlock() }
        presenceOverride = presence
    }

    private var currentPresenceOverride: KeyMaterialPresence? {
        lock.lock()
        defer { lock.unlock() }
        return presenceOverride
    }

    private var currentFailure: KeyWrapperError? {
        lock.lock()
        defer { lock.unlock() }
        return failure
    }

    private var keyIsMissing: Bool {
        lock.lock()
        defer { lock.unlock() }
        return pretendKeyIsMissing
    }

    var isHardwareBacked: Bool { real.isHardwareBacked }

    var hasKey: Bool { keyIsMissing ? false : real.hasKey }

    var keyPresence: KeyMaterialPresence {
        if let currentPresenceOverride { return currentPresenceOverride }
        return keyIsMissing ? .absent : real.keyPresence
    }

    var keyLabel: WrappingKeyLabel {
        if let currentPresenceOverride {
            switch currentPresenceOverride {
            case .absent: return .absent
            case .unknown: return .unknown
            case .present: break
            }
        }
        return keyIsMissing ? .absent : real.keyLabel
    }

    func wrap(_ dataKey: Data) throws -> Data {
        if let currentFailure { throw currentFailure }
        let wrapped = try real.wrap(dataKey)
        if let failAfterCreatingKey { throw failAfterCreatingKey }
        afterWrap?()
        return wrapped
    }

    /// Goes through the same retry the real wrapper uses, so a failure that
    /// does not repeat is absorbed exactly as on a device.
    /// The contexts `unwrap(_:reason:context:)` was handed, in order.
    var receivedContexts: [EvaluatedAuthContext?] {
        lock.lock(); defer { lock.unlock() }
        return _receivedContexts
    }
    private var _receivedContexts: [EvaluatedAuthContext?] = []

    func unwrap(_ wrapped: Data, reason: String, context: EvaluatedAuthContext?) throws -> Data {
        lock.lock()
        _receivedContexts.append(context)
        lock.unlock()
        return try unwrap(wrapped, reason: reason)
    }

    func unwrap(_ wrapped: Data, reason: String) throws -> Data {
        beforeUnwrap?()
        return try SecureEnclaveKeyWrapper.retryingDecryptionFailureOnce {
            if let queued = nextDecryptFailure() { throw queued }
            if let currentFailure { throw currentFailure }
            return try real.unwrap(wrapped, reason: reason)
        }
    }

    func deleteKey() throws {
        if let currentFailure, case .deleteFailed = currentFailure { throw currentFailure }
        try real.deleteKey()
    }
}

/// A store that can be told to refuse writes or deletes, to prove the wallet
/// already on the device survives a failed one. Reads always work, so the test
/// can check what is still there.
final class FailingKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var writesFail = false
    private var deletesFail = false
    private let real: KeychainStore

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    func failWrites(_ fail: Bool) {
        lock.lock()
        defer { lock.unlock() }
        writesFail = fail
    }

    func failDeletes(_ fail: Bool) {
        lock.lock()
        defer { lock.unlock() }
        deletesFail = fail
    }

    private var isWriteFailing: Bool {
        lock.lock()
        defer { lock.unlock() }
        return writesFail
    }

    private var isDeleteFailing: Bool {
        lock.lock()
        defer { lock.unlock() }
        return deletesFail
    }

    func set(_ data: Data, account: String) throws {
        if isWriteFailing { throw KeychainError(status: errSecIO) }
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        try real.get(account: account)
    }

    func contains(account: String) throws -> Bool {
        try real.contains(account: account)
    }

    func delete(account: String) throws {
        if isDeleteFailing { throw KeychainError(status: errSecIO) }
        try real.delete(account: account)
    }

    func deleteAll() throws {
        if isDeleteFailing { throw KeychainError(status: errSecIO) }
        if isDeleteAllIgnored { return }
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        if let status = accountsFailureStatus { throw KeychainError(status: status) }
        return try real.accounts()
    }

    private var _accountsFailure: OSStatus?
    private var _deleteAllIgnored = false

    /// Makes ``accounts()`` throw this status (nil lets it through), as a
    /// locked device does.
    func failAccounts(_ status: OSStatus?) {
        lock.lock()
        defer { lock.unlock() }
        _accountsFailure = status
    }

    /// Makes `deleteAll` report success without deleting anything: a wipe
    /// whose read-back must catch it.
    func ignoreDeleteAll(_ ignore: Bool) {
        lock.lock()
        defer { lock.unlock() }
        _deleteAllIgnored = ignore
    }

    private var accountsFailureStatus: OSStatus? {
        lock.lock()
        defer { lock.unlock() }
        return _accountsFailure
    }

    private var isDeleteAllIgnored: Bool {
        lock.lock()
        defer { lock.unlock() }
        return _deleteAllIgnored
    }
}
