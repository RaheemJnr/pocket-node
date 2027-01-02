import Foundation

/// What Forgot PIN needs from the sync stack: stop touching the wallets, then
/// drop what was stored about them. `SyncService` conforms.
@MainActor
protocol LocalWalletDataErasing: AnyObject {
    /// Stop every poll, activation and read for the wallets, and forget
    /// them, so nothing writes about them again in this process.
    func quiesceForErase() async
    /// Delete the wallets' rows from the local database. Best effort.
    func eraseLocalData() async
}

/// Forgot PIN: erases every wallet on this iPhone, with its keys and its
/// PIN, so the user can start over and restore from a recovery phrase.
///
/// Erased: every wallet record and pending add, every key envelope and the
/// Secure Enclave keys, the wallets' local database rows, their per-wallet
/// sync settings, the app error journal, the PIN with its lockout counters,
/// the biometric opt-in, and a network switch still waiting for a restart.
/// Kept: the reinstall marker (``InstallMarker``, hazard 9), the
/// light client's chain data, and contacts.
///
/// ## Order
///
/// Keys, then metadata, then data, then the PIN, and each step must succeed
/// before the next runs. The PIN goes last and only on structural proof
/// (``OrphanedPin``: no metadata and no envelope), so no state ever exists
/// with a wallet or keys but no PIN: PIN setup is never offered over a live
/// wallet. A run that stops part way leaves:
/// - after the keys: a record with no keys behind the surviving PIN, which
///   routes to its restore, and the lock screen offers Forgot PIN again;
/// - after the metadata or the data: no wallet and a PIN, which
///   ``OrphanedPin`` clears at the next launch or reroute.
///
/// Nothing ever resumes an erase on its own: every run follows a fresh
/// confirmation in ``ForgotPinViewModel``.
@MainActor
final class LocalWalletReset {
    /// What the confirmation shows, read only after the device owner has
    /// authenticated. Two counts and a flag, nothing that names a wallet.
    struct Summary: Equatable {
        /// Distinct wallets known from the list and the key envelopes.
        let walletCount: Int
        /// Phrase wallets in the list never backed up.
        let notBackedUp: Int
        /// False when the counts may fall short: the list is missing,
        /// unreadable, undecodable or a newer build's, the Keychain could
        /// not be read, or keys exist that no listed wallet names. The
        /// confirmation then speaks of every wallet on this iPhone.
        let isComplete: Bool

        init(walletCount: Int, notBackedUp: Int, isComplete: Bool = true) {
            self.walletCount = walletCount
            self.notBackedUp = notBackedUp
            self.isComplete = isComplete
        }
    }

    enum Failure: Error, Equatable {
        /// Protected data is not available (the iPhone is locked).
        case deviceLocked
        /// Another wallet write held the lock for too long. Nothing was
        /// removed.
        case busy
        /// The key material did not read back gone.
        case keysRemain
        /// `wallet.json` is still there.
        case walletFileRemains
        /// The PIN could not be proven orphaned and removed.
        case pinRemains
    }

    private let walletStore: WalletStore
    private let walletKeyStore: WalletKeyStore
    private let keyKeychain: any KeyValueStoring
    private let pinKeychain: any KeyValueStoring
    private let preferences: UserDefaultsPreferences
    private let auth: AuthService
    private let data: any LocalWalletDataErasing
    private let writeLock: WalletWriteLock
    private let protectedDataAvailable: @MainActor () -> Bool
    private let clearMemory: @MainActor () -> Void
    /// Drops the queued background launches (the wallet event notifications'
    /// refresh and processing tasks) and every shown or pending wallet
    /// notification: there is nothing left to run them for.
    private let cancelBackground: @MainActor () -> Void
    /// Empties the app error journal: its entries are about the erased wallets.
    private let clearJournal: @MainActor () -> Void
    /// Told as soon as the pending network switch is dropped, so what the app
    /// holds in memory follows even if a later step fails.
    private let networkChoiceCleared: @MainActor () -> Void
    private let lockTimeout: Duration

    init(
        walletStore: WalletStore,
        walletKeyStore: WalletKeyStore,
        keyKeychain: any KeyValueStoring,
        pinKeychain: any KeyValueStoring,
        preferences: UserDefaultsPreferences,
        auth: AuthService,
        data: any LocalWalletDataErasing,
        writeLock: WalletWriteLock,
        protectedDataAvailable: @escaping @MainActor () -> Bool = { ProtectedDataMonitor.shared.isAvailable },
        clearMemory: @escaping @MainActor () -> Void,
        cancelBackground: @escaping @MainActor () -> Void = {},
        clearJournal: @escaping @MainActor () -> Void,
        networkChoiceCleared: @escaping @MainActor () -> Void = {},
        lockTimeout: Duration = .seconds(10)
    ) {
        self.walletStore = walletStore
        self.walletKeyStore = walletKeyStore
        self.keyKeychain = keyKeychain
        self.pinKeychain = pinKeychain
        self.preferences = preferences
        self.auth = auth
        self.data = data
        self.writeLock = writeLock
        self.protectedDataAvailable = protectedDataAvailable
        self.clearMemory = clearMemory
        self.cancelBackground = cancelBackground
        self.clearJournal = clearJournal
        self.networkChoiceCleared = networkChoiceCleared
        self.lockTimeout = lockTimeout
    }

    /// What the erase would remove: the distinct wallet ids the list and the
    /// key envelopes name together, how many listed phrase wallets were never
    /// backed up, and whether that is the whole story (``Summary/isComplete``).
    /// Prompt-free.
    func summary() async -> Summary {
        var ids = Set<String>()
        var notBackedUp = 0
        var listComplete = false
        if case .loaded(let list, let isReadOnly) = walletStore.loadState() {
            let wallets = list.records + (isReadOnly ? [] : walletStore.pendingAdds())
            ids.formUnion(wallets.map(\.id))
            notBackedUp = wallets.filter { $0.hasOwnPhrase && !$0.mnemonicBackedUp }.count
            listComplete = !isReadOnly
        }
        // Every per-wallet and adopted envelope id (none is excluded).
        let envelopes = await walletKeyStore.unlistedKeyIDs(listedOrPending: [])
        let envelopeIds = Set((envelopes ?? []).map(\.rawValue))
        let unlisted = envelopeIds.subtracting(ids)
        ids.formUnion(envelopeIds)
        let legacy = await walletKeyStore.legacyEnvelopePresence
        let complete = listComplete && envelopes != nil && unlisted.isEmpty && legacy != .unknown
        return Summary(walletCount: ids.count, notBackedUp: notBackedUp, isComplete: complete && !ids.isEmpty)
    }

    /// Runs the erase. Throws a ``Failure`` naming the step that did not
    /// finish; every step before it has completed and none after it ran.
    func eraseEverything() async throws {
        guard protectedDataAvailable() else { throw Failure.deviceLocked }
        do {
            try await writeLock.withLock(timeout: lockTimeout) {
                try await self.eraseLocked()
            }
        } catch is WalletWriteLock.TimedOut {
            throw Failure.busy
        }
    }

    private func eraseLocked() async throws {
        await data.quiesceForErase()
        // No wallet will be left to watch, and nothing may carry the old install's consent over:
        // the opt-in goes, the queued launches go, and so does every shown or pending
        // notification (the closure removes those).
        preferences.resetEventNotifications()
        cancelBackground()

        // 1. Keys.
        do {
            try await walletKeyStore.eraseAllKeyMaterial()
        } catch {
            throw Failure.keysRemain
        }

        // 2. Metadata.
        do {
            try walletStore.delete()
        } catch {
            throw Failure.walletFileRemains
        }
        let aside = walletStore.fileURL.deletingLastPathComponent().appendingPathComponent("wallet.unreadable.json")
        try? FileManager.default.removeItem(at: aside)
        guard InstallMarker.presence(of: walletStore.fileURL, fileManager: .default) == .absent else {
            throw Failure.walletFileRemains
        }
        // Every per-wallet setting on both networks, whatever ids it names:
        // on every run that gets this far, so a retry whose list is already
        // gone still clears them.
        preferences.clearAllWalletSettings()

        // 3. Data. Best effort: rows left behind are keyed by ids that never
        // return.
        await data.eraseLocalData()
        clearJournal()
        preferences.clearPendingNetwork()
        networkChoiceCleared()

        // 4. The PIN, last, and only once it provably guards nothing.
        if KeychainPinStore.pinPresence(keychain: pinKeychain) != .absent {
            let removed = OrphanedPin.removeIfOrphaned(
                walletMetadataExists: walletStore.hasWallet,
                keyKeychain: keyKeychain,
                pinKeychain: pinKeychain,
                preferences: preferences
            )
            guard removed else { throw Failure.pinRemains }
        }

        preferences.isBiometricEnabled = false
        await auth.refresh()
        clearMemory()
    }
}
