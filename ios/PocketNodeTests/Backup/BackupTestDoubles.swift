import Foundation

@testable import PocketNode

/// A key store whose answer the test controls, so `BackupViewModel` can be
/// exercised without a Keychain, a Secure Enclave, or a Face ID prompt.
final class StubWalletKeyReader: WalletKeyReading, @unchecked Sendable {
    private let lock = NSLock()
    private var _result: Result<WalletKeyBundle, Error>
    private var _loadCount = 0

    init(result: Result<WalletKeyBundle, Error> = .success(WalletKeyBundle(privateKeyHex: "00", mnemonic: nil))) {
        self._result = result
    }

    /// How many times `load(for:reason:)` was called, so a test can prove the
    /// onboarding exemption skipped the gate but still read the bundle (or
    /// the reverse: the gate blocked before this was ever reached).
    var loadCount: Int {
        lock.lock()
        defer { lock.unlock() }
        return _loadCount
    }

    func set(result: Result<WalletKeyBundle, Error>) {
        lock.lock()
        defer { lock.unlock() }
        _result = result
    }

    /// Runs inside `load(for:reason:)` before it answers, standing in for
    /// whatever happens while the real read is suspended on a Face ID or
    /// passcode prompt (the app going to the background, the session locking).
    var whileLoading: (@Sendable () async -> Void)? {
        get {
            lock.lock()
            defer { lock.unlock() }
            return _whileLoading
        }
        set {
            lock.lock()
            defer { lock.unlock() }
            _whileLoading = newValue
        }
    }
    private var _whileLoading: (@Sendable () async -> Void)?

    func load(for id: WalletKeyID, reason: String) async throws -> WalletKeyBundle {
        try await load(for: id, reason: reason, authContext: nil)
    }

    /// The contexts the loads were handed, in order.
    var receivedContexts: [EvaluatedAuthContext?] {
        lock.lock()
        defer { lock.unlock() }
        return _receivedContexts
    }
    private var _receivedContexts: [EvaluatedAuthContext?] = []

    func load(for id: WalletKeyID, reason: String, authContext: EvaluatedAuthContext?) async throws -> WalletKeyBundle {
        record(authContext)
        if let whileLoading {
            await whileLoading()
        }
        return try recordLoadAndAnswer()
    }

    private func record(_ context: EvaluatedAuthContext?) {
        lock.lock()
        defer { lock.unlock() }
        _receivedContexts.append(context)
    }

    /// Taken through a synchronous helper: `NSLock.lock()` is unavailable from
    /// an async context, since holding one across a suspension would block
    /// the cooperative pool.
    private func recordLoadAndAnswer() throws -> WalletKeyBundle {
        lock.lock()
        defer { lock.unlock() }
        _loadCount += 1
        return try _result.get()
    }
}

enum StubWalletKeyReaderError: Error {
    case unreadable
}

/// An `AuthGating` stub whose answer and call count the test controls, so the
/// gate can be exercised without a PIN pad or a biometric prompt.
@MainActor
final class StubAuthGate: AuthGating {
    private(set) var requestCount = 0
    /// How many of those arrived through ``requireKeyAuthGrant(reason:)``, the
    /// path for actions that unwrap the wallet key right after.
    private(set) var keyRequestCount = 0
    /// The key id the last key-path request named.
    private(set) var lastKeyID: WalletKeyID?
    private(set) var lastReason: String?
    var granted = true
    var lockGeneration = 0
    /// Runs while the prompt is "up", before it answers.
    var whilePrompting: (() -> Void)?

    /// When set, ``requireAuthGrant(reason:)`` answers this instead of
    /// deriving the answer from ``granted``.
    var grantOverride: AuthGrant?

    func requireAuth(reason: String) async -> Bool {
        requestCount += 1
        lastReason = reason
        whilePrompting?()
        return granted
    }

    func requireKeyAuthGrant(reason: String, keyID: WalletKeyID?) async -> AuthGrant {
        keyRequestCount += 1
        lastKeyID = keyID
        return await requireAuthGrant(reason: reason)
    }

    func requireAuthGrant(reason: String) async -> AuthGrant {
        guard let grantOverride else { return await requireAuth(reason: reason) ? .granted(nil) : .declined }
        requestCount += 1
        lastReason = reason
        whilePrompting?()
        return grantOverride
    }
}

/// A `WalletRecordStoring` double holding one record (the active one) whose
/// reads and `update` behavior the test controls, so `BackupViewModel`'s
/// save-failure paths (H1: a missing record, a throwing save) can be
/// exercised without a real file on disk.
final class StubWalletRecordStore: WalletRecordStoring {
    var recordToLoad: WalletRecord?
    var saveError: Error?
    private(set) var savedRecords: [WalletRecord] = []
    /// Runs inside every `record(id:)` read, after the answer is computed,
    /// so a test can change the store between two reads.
    var onRecordRead: (() -> Void)?

    func load() -> WalletRecord? {
        recordToLoad
    }

    func record(id: String) -> WalletRecord? {
        let answer = recordToLoad?.id == id ? recordToLoad : nil
        onRecordRead?()
        return answer
    }

    func update(id: String, _ change: (WalletRecord) -> WalletRecord) throws {
        if let saveError {
            throw saveError
        }
        guard let current = recordToLoad, current.id == id else {
            throw WalletStoreError.walletIdMismatch
        }
        let changed = change(current)
        savedRecords.append(changed)
        recordToLoad = changed
    }
}

enum StubWalletRecordStoreError: Error {
    case saveFailed
}
