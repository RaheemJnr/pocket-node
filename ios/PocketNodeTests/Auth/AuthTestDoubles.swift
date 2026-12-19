import Foundation

@testable import PocketNode

/// A biometric sensor whose answer the test decides.
///
/// `AuthService`'s branching is the thing under test, and a real `LAContext`
/// cannot be driven from a unit test: the simulator has no sensor, and even
/// with one the prompt needs a human.
final class StubBiometrics: BiometricAuthenticating, @unchecked Sendable {
    private let lock = NSLock()
    private var _availability: BiometricAvailability
    private var _result: Result<Void, BiometricError>
    private var _prompts = 0

    init(
        availability: BiometricAvailability = .faceID,
        result: Result<Void, BiometricError> = .success(Void())
    ) {
        self._availability = availability
        self._result = result
    }

    var availability: BiometricAvailability {
        lock.lock()
        defer { lock.unlock() }
        return _availability
    }

    /// How many times ``authenticate(reason:)`` was called, so a test can prove
    /// a path did not prompt at all.
    var prompts: Int {
        lock.lock()
        defer { lock.unlock() }
        return _prompts
    }

    func set(availability: BiometricAvailability) {
        lock.lock()
        defer { lock.unlock() }
        _availability = availability
    }

    func set(result: Result<Void, BiometricError>) {
        lock.lock()
        defer { lock.unlock() }
        _result = result
    }

    /// How long the "prompt" stays up before answering, like a real sensor
    /// sheet. Zero answers at once.
    var promptDuration: Duration {
        get {
            lock.lock()
            defer { lock.unlock() }
            return _promptDuration
        }
        set {
            lock.lock()
            defer { lock.unlock() }
            _promptDuration = newValue
        }
    }

    private var _promptDuration: Duration = .zero
    private var _isHolding = false
    private var _held: [CheckedContinuation<Void, Never>] = []

    /// Keeps every prompt up until ``releasePrompt()``, so a test can change
    /// what is stored while the sheet is still on screen. More than one
    /// prompt can be held; the release answers them all.
    func holdPrompt() {
        lock.lock()
        defer { lock.unlock() }
        _isHolding = true
    }

    /// Answers every prompt held by ``holdPrompt()``.
    func releasePrompt() {
        lock.lock()
        _isHolding = false
        let held = _held
        _held = []
        lock.unlock()
        held.forEach { $0.resume() }
    }

    func authenticate(reason: String) async -> Result<Void, BiometricError> {
        // Taken through synchronous helpers: `NSLock.lock()` is unavailable
        // from an async context, since holding one across a suspension would
        // block the cooperative pool.
        let result = recordPromptAndAnswer()
        await withCheckedContinuation { continuation in
            parkIfHolding(continuation)
        }
        let duration = promptDuration
        if duration > .zero {
            try? await Task.sleep(for: duration)
        }
        return result
    }

    private func parkIfHolding(_ continuation: CheckedContinuation<Void, Never>) {
        lock.lock()
        guard _isHolding else {
            lock.unlock()
            continuation.resume()
            return
        }
        _held.append(continuation)
        lock.unlock()
    }

    private func recordPromptAndAnswer() -> Result<Void, BiometricError> {
        lock.lock()
        defer { lock.unlock() }
        _prompts += 1
        return _result
    }
}

/// A clock the test moves by hand, so the lockout schedule can be exercised
/// without waiting out 30 real seconds (or the hour at eight failures).
final class TestClock: @unchecked Sendable {
    private let lock = NSLock()
    private var millis: Int64

    init(millis: Int64 = 1_700_000_000_000) {
        self.millis = millis
    }

    var now: Int64 {
        lock.lock()
        defer { lock.unlock() }
        return millis
    }

    func advance(seconds: Int64) {
        lock.lock()
        defer { lock.unlock() }
        millis += seconds * 1000
    }

    /// Passed to `PinService` as its epoch-millis source.
    var source: @Sendable () -> Int64 {
        { [self] in now }
    }
}

/// A store whose reads all fail with a chosen status, over a real Keychain
/// service that may already hold a PIN.
///
/// This is the `errSecInteractionNotAllowed` case: a
/// `WhenPasscodeSetThisDeviceOnly` item is unreadable until the device has been
/// unlocked once since boot, which a prewarm or background launch can hit. The
/// PIN really is there; the process just cannot see it yet.
final class UnreadableKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var status: OSStatus?
    private let real: KeychainStore

    init(service: String, status: OSStatus? = errSecInteractionNotAllowed) {
        self.real = KeychainStore(service: service)
        self.status = status
    }

    /// Passing nil lets reads through again, as they would be after the user
    /// unlocks the device.
    func failReads(_ status: OSStatus?) {
        lock.lock()
        defer { lock.unlock() }
        self.status = status
    }

    private var currentStatus: OSStatus? {
        lock.lock()
        defer { lock.unlock() }
        return status
    }

    func set(_ data: Data, account: String) throws {
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        if let currentStatus { throw KeychainError(status: currentStatus) }
        return try real.get(account: account)
    }

    func contains(account: String) throws -> Bool {
        if let currentStatus { throw KeychainError(status: currentStatus) }
        return try real.contains(account: account)
    }

    func delete(account: String) throws {
        try real.delete(account: account)
    }

    func deleteAll() throws {
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        if let currentStatus { throw KeychainError(status: currentStatus) }
        return try real.accounts()
    }
}

/// A store where reads fail for some accounts and work for others.
///
/// One field of the PIN state going unreadable while the rest is fine is not a
/// contrived case: Keychain items are independent, and a partial failure is
/// what a transient error looks like. The salt is the one that matters, because
/// the shared policy silently replaces a `nil` one.
final class SelectiveReadKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var failingAccounts: Set<String> = []
    private let real: KeychainStore

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    func failReads(to accounts: Set<String>) {
        lock.lock()
        defer { lock.unlock() }
        failingAccounts = accounts
    }

    /// Reads straight through, ignoring the failure script, so a test can check
    /// what is really stored while reads are still being refused.
    func rawGet(account: String) throws -> Data? {
        try real.get(account: account)
    }

    private func shouldFail(_ account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return failingAccounts.contains(account)
    }

    func set(_ data: Data, account: String) throws {
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        if shouldFail(account) { throw KeychainError(status: errSecInteractionNotAllowed) }
        return try real.get(account: account)
    }

    func contains(account: String) throws -> Bool {
        if shouldFail(account) { throw KeychainError(status: errSecInteractionNotAllowed) }
        return try real.contains(account: account)
    }

    func delete(account: String) throws {
        try real.delete(account: account)
    }

    func deleteAll() throws {
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        try real.accounts()
    }
}

/// A store that records the order in which accounts are written, so the
/// ordering rules in `KeychainPinStore.apply` can be asserted directly instead
/// of inferred from fault injection.
final class RecordingKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var _writes: [String] = []
    private let real: KeychainStore

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    /// Accounts written or deleted, oldest first. The write probe is filtered
    /// out: it is not part of the edit being asserted.
    var writes: [String] {
        lock.lock()
        defer { lock.unlock() }
        return _writes.filter { $0 != PinAccount.writeProbe }
    }

    func reset() {
        lock.lock()
        defer { lock.unlock() }
        _writes = []
    }

    private func record(_ account: String) {
        lock.lock()
        defer { lock.unlock() }
        _writes.append(account)
    }

    func set(_ data: Data, account: String) throws {
        record(account)
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        try real.get(account: account)
    }

    func contains(account: String) throws -> Bool {
        try real.contains(account: account)
    }

    func delete(account: String) throws {
        record(account)
        try real.delete(account: account)
    }

    func deleteAll() throws {
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        try real.accounts()
    }
}

/// A store that refuses one nominated write, and optionally every delete.
///
/// Used for the partial-write cases: exactly one field of an edit is lost,
/// which is what an interrupted `SecItemAdd` would look like, and the cleanup
/// path can then be tested both when it works and when it does not.
final class ScriptedKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private var failingAccounts: Set<String> = []
    private var deletesFail = false
    private let real: KeychainStore

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    func failWrites(to accounts: Set<String>) {
        lock.lock()
        defer { lock.unlock() }
        failingAccounts = accounts
    }

    func failDeletes(_ fail: Bool) {
        lock.lock()
        defer { lock.unlock() }
        deletesFail = fail
    }

    private func shouldFailWrite(_ account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return failingAccounts.contains(account)
    }

    private var shouldFailDelete: Bool {
        lock.lock()
        defer { lock.unlock() }
        return deletesFail
    }

    func set(_ data: Data, account: String) throws {
        if shouldFailWrite(account) { throw KeychainError(status: errSecIO) }
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        try real.get(account: account)
    }

    func contains(account: String) throws -> Bool {
        try real.contains(account: account)
    }

    func delete(account: String) throws {
        if shouldFailDelete { throw KeychainError(status: errSecIO) }
        try real.delete(account: account)
    }

    func deleteAll() throws {
        if shouldFailDelete { throw KeychainError(status: errSecIO) }
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        try real.accounts()
    }
}

extension Argon2Cost {
    /// Argon2id at the floor the RFC allows for `p = 1`, so a test can afford
    /// dozens of verifies. Production cost (64 MiB, t=3) takes over a second
    /// per hash in a debug build, which would put the lockout tests in the
    /// minutes.
    ///
    /// It changes the derived hash, so a store written with these parameters
    /// only verifies against these parameters. That is fine here: every test
    /// starts from an empty throwaway Keychain service.
    static let testing = Argon2Cost(iterations: 1, memoryKib: 8, parallelism: 1, tagLength: 32)
}

/// A store that can park the next PIN verification part way through, so a
/// test can background the app while the KDF would still be running.
///
/// `PinPolicyActor.verify` opens with a write probe, and nothing else writes
/// that account, so holding the probe holds exactly one verify. The probe is
/// parked on a semaphore: the store is synchronous, and the thread it blocks
/// is the policy actor's, not the main actor the test runs on.
final class HoldingKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private let real: KeychainStore
    private let gate = DispatchSemaphore(value: 0)
    private var _isHolding = false
    private var _isParked = false

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    /// Parks the next verify at its write probe until ``release()``.
    func holdNextVerify() {
        lock.lock()
        defer { lock.unlock() }
        _isHolding = true
    }

    /// True once a verify is parked.
    var isParked: Bool {
        lock.lock()
        defer { lock.unlock() }
        return _isParked
    }

    /// Lets the parked verify carry on.
    func release() {
        gate.signal()
    }

    private func shouldPark(_ account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard _isHolding, account == PinAccount.writeProbe else { return false }
        _isHolding = false
        _isParked = true
        return true
    }

    func set(_ data: Data, account: String) throws {
        if shouldPark(account) { gate.wait() }
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        try real.get(account: account)
    }

    func contains(account: String) throws -> Bool {
        try real.contains(account: account)
    }

    func delete(account: String) throws {
        try real.delete(account: account)
    }

    func deleteAll() throws {
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        try real.accounts()
    }
}

/// A store that refuses writes by position, so a PIN change can be cut off
/// after any step of its write sequence.
///
/// Counting starts when ``arm(...)`` is called, so setting the PIN up first
/// costs nothing. Sets and deletes both count; the write probe's scratch item
/// is exempt, because a probe that failed would end `verify` before a single
/// real write and test nothing about the ordering.
final class PositionalFailureKeyValueStore: KeyValueStoring, @unchecked Sendable {
    enum Rule {
        /// Every write from the `index`th (0 based, counted after arming) on is
        /// refused: the store dies part way through, as a crash would.
        case failFrom(Int)
        /// Only the `index`th write is refused; the rest land.
        case failOnly(Int)
    }

    private let lock = NSLock()
    private let real: KeychainStore
    private var rule: Rule?
    private var count = 0
    private var _log: [String] = []

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    func arm(_ rule: Rule) {
        lock.lock()
        defer { lock.unlock() }
        self.rule = rule
        count = 0
        _log = []
    }

    /// The real writes seen since arming, as "set:account" / "delete:account".
    var log: [String] {
        lock.lock()
        defer { lock.unlock() }
        return _log
    }

    private func shouldRefuse(_ account: String, _ kind: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard let rule, account != PinAccount.writeProbe else { return false }
        let index = count
        count += 1
        _log.append("\(kind):\(account)")
        switch rule {
        case .failFrom(let from): return index >= from
        case .failOnly(let only): return index == only
        }
    }

    func set(_ data: Data, account: String) throws {
        if shouldRefuse(account, "set") { throw KeychainError(status: errSecIO) }
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        try real.get(account: account)
    }

    func contains(account: String) throws -> Bool {
        try real.contains(account: account)
    }

    func delete(account: String) throws {
        if shouldRefuse(account, "delete") { throw KeychainError(status: errSecIO) }
        try real.delete(account: account)
    }

    func deleteAll() throws {
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        try real.accounts()
    }
}

/// A store whose hash write is refused and which then stops answering reads
/// of the hash, so a PIN change cannot tell what is stored afterwards.
final class UnreadableAfterRefusedHashKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private let real: KeychainStore
    private var armed = false
    private var unreadable = false

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    func arm() {
        lock.lock()
        defer { lock.unlock() }
        armed = true
    }

    private var isUnreadable: Bool {
        lock.lock()
        defer { lock.unlock() }
        return unreadable
    }

    private func refuseIfArmed(_ account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard armed, account == PinAccount.hash else { return false }
        unreadable = true
        return true
    }

    func set(_ data: Data, account: String) throws {
        if refuseIfArmed(account) { throw KeychainError(status: errSecIO) }
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        if isUnreadable, account == PinAccount.hash { throw KeychainError(status: errSecInteractionNotAllowed) }
        return try real.get(account: account)
    }

    func contains(account: String) throws -> Bool {
        if isUnreadable, account == PinAccount.hash { throw KeychainError(status: errSecInteractionNotAllowed) }
        return try real.contains(account: account)
    }

    func delete(account: String) throws {
        try real.delete(account: account)
    }

    func deleteAll() throws {
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        try real.accounts()
    }
}

/// A store where exactly one read of the salt fails (the `n`th after arming),
/// optionally with the hash or salt write refused as well.
///
/// The salt is read more than once by one operation (a probe, then the policy),
/// so a transient failure can land on the read that matters even though the
/// probe saw a clean store.
final class SaltReadFlakyKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private let real: KeychainStore
    private var failingRead: Int?
    private var saltReads = 0
    private var refused: Set<String> = []
    private var failHashAfterSalt = false
    private var hashReadPending = false

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    /// Fails the `n`th (1 based) salt read counted from now. With
    /// `thenFailingHashRead`, the first hash read after that failed one fails
    /// too: two transient failures in a row.
    func failSaltRead(_ n: Int, refusingWritesTo accounts: Set<String> = [], thenFailingHashRead: Bool = false) {
        lock.lock()
        defer { lock.unlock() }
        failingRead = n
        saltReads = 0
        refused = accounts
        failHashAfterSalt = thenFailingHashRead
        hashReadPending = false
    }

    private func hashReadShouldFail(_ account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard account == PinAccount.hash, hashReadPending else { return false }
        hashReadPending = false
        return true
    }

    private func readShouldFail(_ account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard account == PinAccount.salt, let failingRead else { return false }
        saltReads += 1
        let fails = saltReads == failingRead
        if fails, failHashAfterSalt { hashReadPending = true }
        return fails
    }

    private func writeShouldFail(_ account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return refused.contains(account)
    }

    func set(_ data: Data, account: String) throws {
        if writeShouldFail(account) { throw KeychainError(status: errSecIO) }
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? {
        if readShouldFail(account) || hashReadShouldFail(account) {
            throw KeychainError(status: errSecInteractionNotAllowed)
        }
        return try real.get(account: account)
    }

    func contains(account: String) throws -> Bool {
        try real.contains(account: account)
    }

    func delete(account: String) throws {
        try real.delete(account: account)
    }

    func deleteAll() throws {
        try real.deleteAll()
    }

    func accounts() throws -> [String] {
        try real.accounts()
    }
}

/// A store that parks the next write to one account until released, so a test
/// can act between a change's gate check and its first write.
final class ParkOnWriteKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private let real: KeychainStore
    private let gate = DispatchSemaphore(value: 0)
    private var target: String?
    private var _isParked = false

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    func parkNextWrite(to account: String) {
        lock.lock()
        defer { lock.unlock() }
        target = account
    }

    var isParked: Bool {
        lock.lock()
        defer { lock.unlock() }
        return _isParked
    }

    func release() {
        gate.signal()
    }

    private func shouldPark(_ account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        guard account == target else { return false }
        target = nil
        _isParked = true
        return true
    }

    func set(_ data: Data, account: String) throws {
        if shouldPark(account) { gate.wait() }
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? { try real.get(account: account) }
    func contains(account: String) throws -> Bool { try real.contains(account: account) }
    func delete(account: String) throws { try real.delete(account: account) }
    func deleteAll() throws { try real.deleteAll() }
    func accounts() throws -> [String] { try real.accounts() }
}

/// A store whose next presence check fails and whose chosen writes are
/// refused: a first-time PIN set that reads as "unknown" and then loses its
/// salt write.
final class PresenceFlakyKeyValueStore: KeyValueStoring, @unchecked Sendable {
    private let lock = NSLock()
    private let real: KeychainStore
    private var failContains = false
    private var refused: Set<String> = []

    init(service: String) {
        self.real = KeychainStore(service: service)
    }

    func arm(refusingWritesTo accounts: Set<String>) {
        lock.lock()
        defer { lock.unlock() }
        failContains = true
        refused = accounts
    }

    private func takeContainsFailure() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        defer { failContains = false }
        return failContains
    }

    private func refuses(_ account: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return refused.contains(account)
    }

    func set(_ data: Data, account: String) throws {
        if refuses(account) { throw KeychainError(status: errSecIO) }
        try real.set(data, account: account)
    }

    func get(account: String) throws -> Data? { try real.get(account: account) }

    func contains(account: String) throws -> Bool {
        if account == PinAccount.hash, takeContainsFailure() {
            throw KeychainError(status: errSecInteractionNotAllowed)
        }
        return try real.contains(account: account)
    }

    func delete(account: String) throws { try real.delete(account: account) }
    func deleteAll() throws { try real.deleteAll() }
    func accounts() throws -> [String] { try real.accounts() }
}
