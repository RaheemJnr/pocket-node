import Foundation
@preconcurrency import PocketNodeCore
import Security

extension WalletCreationError {
    /// A prompt the system or app cancelled, not the user and not a failed
    /// key read. Said out loud, never counted as a failed attempt.
    var isInterruption: Bool {
        self == .keyReadFailed(.authenticationInterrupted) || self == .keyStorageFailed(.authenticationInterrupted)
    }
}

/// Why a wallet could not be created or imported.
///
/// Every case is terminal for the attempt and carries no secret material: the
/// bad word, the bad key and the phrase itself never reach an error value, so
/// nothing sensitive can escape through a message, a log or a crash report.
enum WalletCreationError: Error, Equatable {
    /// A wallet is already on this device. iOS is single-wallet until M3, and
    /// creating a second one would strand the first (one Keychain envelope,
    /// one `wallet.json`).
    case walletAlreadyExists
    /// Not 12 or 24 words. Only those two lengths can be generated.
    case invalidWordCount
    /// Not a BIP-39 phrase: wrong length, an off-list word, or a checksum
    /// that does not match.
    case invalidMnemonic
    /// Not a usable secp256k1 private key: not 32 bytes of hex, zero, or at or
    /// above the curve order.
    case invalidPrivateKey
    /// The Keychain or the Secure Enclave refused to store the key material.
    case keyStorageFailed(WalletKeyStoreError)
    /// The key material was stored but the metadata file was not.
    case metadataStorageFailed
    /// A restore was given a valid phrase or key, but it is not the one for
    /// the wallet being restored: it derives a different address, or it is a
    /// phrase for a raw-key wallet (or the reverse).
    case doesNotMatchWallet
    /// Rebuilding the metadata could not read the key material. Carries why,
    /// so the caller can tell keys that will never decrypt again
    /// (`.keyInvalidated`, `.corrupt`) from a prompt that was dismissed or
    /// failed and is worth another try.
    case keyReadFailed(WalletKeyStoreError)
    /// The restore for unmatched keys found they are no longer unmatched (a
    /// migration finished, or a record appeared). Nothing was written; the
    /// launch routing decides again instead of this screen refusing.
    case unmatchedKeysResolved
    /// A wallet cannot be added beside the others now: the session is
    /// locked, there is no PIN, or the wallet list is missing, unreadable or
    /// a newer build's. Nothing was written.
    case cannotAddWallet
    /// The phrase or key is a wallet already on this device, under `name`.
    /// Nothing was written.
    case walletAlreadyImported(name: String)
    /// The phrase or key is a listed wallet whose keys need restoring (absent,
    /// invalidated or suspended). The restore for that record is the way in.
    case walletNeedsRestore(recordId: String)
    /// The added wallet's keys are stored and journalled, but the list write
    /// failed. Nothing is deleted: the wallet is listed (non-active) the next
    /// time the app comes to the front.
    case addedPendingSave
    /// The phrase or key is a wallet whose add is still in the pending-add
    /// journal (its keys could not be checked yet). Nothing was written.
    case walletBeingAdded
    /// An added wallet needs a typed name and none was given. Nothing was
    /// written.
    case nameRequired
    /// An added wallet's typed name is longer than ``WalletNames/maxLength``.
    /// Nothing was written.
    case nameTooLong
    /// Another listed wallet already has the typed name (ignoring case).
    /// Nothing was written.
    case duplicateName
    /// Another wallet flow held the wallet write lock past the three second
    /// wait (a prompt that stayed up, say). Nothing was written.
    case walletChangeBusy
    /// The wallet an account is being added to was removed, replaced or
    /// changed while the prompt was up (or is no longer listed). Nothing was
    /// written.
    case parentChanged
    /// The wallet cannot have accounts added: it has no recovery phrase of
    /// its own, is itself an account, or its keys do not work right now.
    /// Nothing was written.
    case parentIneligible
    /// An account's index is outside what a hardened BIP-44 level can hold
    /// (negative, or 2^31 and above): a damaged or later-version record.
    /// Nothing was derived or written.
    case invalidAccountIndex
}

extension WalletCreationError {
    /// The secure storage is not ready yet, through no fault of the keys:
    /// the reinstall wipe has not completed, or the legacy keys are still
    /// being moved to their own slot. A retry once the iPhone is unlocked
    /// can succeed; it is never a reason to reinstall.
    var isStorageNotReady: Bool {
        switch self {
        case .keyStorageFailed(.installCleanupPending), .keyStorageFailed(.migrationPending),
             .keyStorageFailed(.installSetupUnwritable):
            return true
        default:
            return false
        }
    }
}

/// The one rule for whether the restore beside unmatched keys applies,
/// shared by the launch routing that offers it (`LaunchGate`) and the
/// restore that carries it out (``WalletCreator/restoreUnmatchedKeys(words:name:)``),
/// so the launch can never offer a restore the creator would refuse.
enum UnmatchedKeysRestore {
    /// True when the keys are unmatched (``WalletKeyStore/hasUnmatchedKeys()``)
    /// and `wallet.json` is missing or does not decode; false when either is
    /// confirmed otherwise (a decodable record, even one whose id names no
    /// slot, or an unreadable file, which may be a record); nil while the
    /// Keychain cannot answer.
    @MainActor
    static func applies(keyStore: WalletKeyStore, walletStore: WalletStore) async -> Bool? {
        let state = await keyStore.unmatchedKeysState()
        guard let unmatched = state else { return nil }
        return unmatched && (!walletStore.hasWallet || walletStore.hasUndecodableRecord)
    }
}

/// The one rule for keys with no record beside the list, shared by the
/// launch report (`LaunchGate.unlistedKeyIDs()`) and the adoption that brings
/// them back (``WalletCreator/adoptUnlistedKeys(id:reason:)``), so the two
/// can never disagree about which keys are unlisted.
enum UnlistedKeys {
    /// Key ids with a per-wallet or adopted envelope that no listed or
    /// pending wallet names. Nil with no readable list, or while the
    /// Keychain cannot answer. Prompt-free; reporting only.
    @MainActor
    static func ids(keyStore: WalletKeyStore, walletStore: WalletStore) async -> Set<WalletKeyID>? {
        guard case .loaded(let list, _) = walletStore.loadState() else { return nil }
        // A removed wallet's keys wait for the launch settle to delete them:
        // they are neither listed nor adoptable meanwhile.
        let named = Set((list.records + walletStore.pendingAdds()).compactMap(\.keyID))
            .union(walletStore.removedWallets().compactMap { WalletKeyID($0.id) })
        return await keyStore.unlistedKeyIDs(listedOrPending: named)
    }
}

/// How a wallet created beside the others gets its sync start.
///
/// The start is pinned to the tip read at creation, on the network the node
/// is on: a new wallet then sees everything sent to it from that block on,
/// even before its first registration (a plain new-wallet start is the tip
/// at registration time, which would hide anything received earlier). With
/// no tip known the start is a plain new wallet. The other network cannot be
/// read, so it gets a plain new-wallet start: a height from one network is
/// meaningless on the other.
struct SyncStartPinning {
    let preferences: any SyncPreferences
    /// The network the app is on, the one the tip belongs to.
    let network: @MainActor () -> NetworkType
    /// The node's tip, or nil while it has none.
    let tipHeight: @MainActor () async -> Int64?

    @MainActor
    func pin(walletId: String, tip: Int64?) {
        let open = network()
        if let tip, tip > 0 {
            preferences.setSyncMode(mode: .custom, network: open, walletId: walletId)
            preferences.setCustomBlockHeight(height: KotlinLong(longLong: tip), network: open, walletId: walletId)
        } else {
            preferences.setSyncMode(mode: .theNewWallet, network: open, walletId: walletId)
        }
        let other: NetworkType = open == .mainnet ? .testnet : .mainnet
        preferences.setSyncMode(mode: .theNewWallet, network: other, walletId: walletId)
    }
}

/// The tip a created wallet's start is pinned to (nil: none was known).
struct SyncStartPin {
    let tip: Int64?
}

/// A wallet that has just been created or imported.
///
/// ``mnemonic`` is non-empty only for a freshly generated wallet, and only so
/// the backup step can show it once. Nothing else may retain it.
struct CreatedWallet: Equatable, Sendable {
    let record: WalletRecord
    let mnemonic: [String]
    /// For an imported phrase: the account slots (1 through 10) derived while
    /// the words were in memory. Public lock args only, no key. They have
    /// already been handed to ``SubAccountSupport/recordCandidates``; kept
    /// here so a caller and a test can see what was recorded. Empty for every
    /// other path.
    var discovery: [DiscoveryCandidate] = []
}

/// Creates, imports, adds and restores wallets.
///
/// The first wallet comes from ``createWallet(wordCount:name:)``,
/// ``importMnemonic(words:name:)`` or ``importPrivateKey(hex:name:)``, which
/// refuse once any wallet exists. Every later one is added beside it through
/// the `add` entries, as a non-active wallet. Every public entry that writes
/// holds the wallet write lock (``WalletWriteLock``) for its whole run.
///
/// The three entry points mirror Android's `WalletRepository.createWallet`,
/// `importFromMnemonic` and `importRawKey`, down to the `type`,
/// `derivationPath` and `mnemonicBackedUp` each one records:
///
/// | path             | type       | derivationPath      | mnemonicBackedUp |
/// |------------------|------------|---------------------|------------------|
/// | create           | `mnemonic` | `m/44'/309'/0'/0/0` | `false`          |
/// | import phrase    | `mnemonic` | `m/44'/309'/0'/0/0` | `true`           |
/// | import raw key   | `raw_key`  | `nil`               | `false`          |
///
/// A phrase the user has just typed in is by definition one they hold, so the
/// import path skips the backup step; a generated one has not been written
/// down yet, which is what `false` there means.
///
/// `@MainActor` so it can hold the main-actor ``WalletStore``, but every byte
/// of derivation happens in ``derive(words:)`` / ``derive(privateKey:)``, which
/// are `nonisolated async` and so run off the main actor. Only `Sendable`
/// values cross back: strings and addresses, never a `KotlinByteArray`.
@MainActor
final class WalletCreator {
    /// Android's `KeyManager.WALLET_TYPE_MNEMONIC`.
    static let typeMnemonic = "mnemonic"
    /// Android's `KeyManager.WALLET_TYPE_RAW_KEY`.
    static let typeRawKey = "raw_key"
    /// The BIP-44 path `Bip32.deriveCkbPrivateKey` walks with its defaults.
    static let derivationPath = "m/44'/309'/0'/0/0"
    /// Used when the user leaves the name field empty, matching Android's
    /// `OnboardingViewModel.createNewWallet`.
    static var defaultName: String { OnboardingCopy.defaultWalletName }

    private let keyStore: WalletKeyStore
    private let walletStore: WalletStore
    private let now: @Sendable () -> Int64
    private let newWalletID: @Sendable () -> WalletKeyID
    /// Held by every public entry that writes keys or the list. The entries
    /// never call one another, so the lock is never taken twice.
    private let writeLock: WalletWriteLock
    /// Whether a wallet may be added now (`LaunchGate.mayAddWallet()`).
    private let mayAdd: @MainActor () async -> Bool
    /// How long a tap-initiated write (an add, a bring back) waits for the
    /// lock before it reports busy.
    private let lockTimeout: Duration
    /// Where a created wallet's sync start is pinned, or nil to leave it
    /// unset (see ``SyncStartPinning``).
    private let syncStart: SyncStartPinning?
    /// What a new sub-account copies from its parent, or nil to copy nothing.
    private let subAccounts: SubAccountSupport?
    /// Unlocks a parent's keys for a new account. The key store's own load
    /// (the system prompt) in production; a test substitutes it to act while
    /// the prompt would be up.
    private let unlockParent: (@MainActor (WalletKeyID, String) async throws -> WalletKeyBundle)?

    /// - Parameter newWalletID: mints the id of a new wallet, before its keys
    ///   are written, so the record and the key slot always share it. Tests
    ///   pin it; production mints a random uppercase UUID.
    /// - Parameter writeLock: the wallet write lock, shared with `LaunchGate`
    ///   and Forgot PIN.
    /// - Parameter mayAdd: whether a wallet may be added beside the others;
    ///   no by default, so only a caller that says so can add.
    /// - Parameter syncStart: how a wallet created beside the others gets its
    ///   sync start; nil writes nothing.
    /// - Parameter subAccounts: what a new sub-account copies from its
    ///   parent; nil copies nothing.
    init(
        keyStore: WalletKeyStore,
        walletStore: WalletStore,
        now: @escaping @Sendable () -> Int64 = { Int64((Date().timeIntervalSince1970 * 1000).rounded()) },
        newWalletID: @escaping @Sendable () -> WalletKeyID = { WalletKeyID.random() },
        writeLock: WalletWriteLock = WalletWriteLock(),
        mayAdd: @escaping @MainActor () async -> Bool = { false },
        syncStart: SyncStartPinning? = nil,
        subAccounts: SubAccountSupport? = nil,
        unlockParent: (@MainActor (WalletKeyID, String) async throws -> WalletKeyBundle)? = nil,
        lockTimeout: Duration = .seconds(3)
    ) {
        self.keyStore = keyStore
        self.walletStore = walletStore
        self.now = now
        self.newWalletID = newWalletID
        self.writeLock = writeLock
        self.mayAdd = mayAdd
        self.syncStart = syncStart
        self.subAccounts = subAccounts
        self.unlockParent = unlockParent
        self.lockTimeout = lockTimeout
    }

    /// Runs `body` holding the write lock, waiting at most ``lockTimeout``
    /// to GET it (W1): a tap stuck behind another flow's prompt reports
    /// ``WalletCreationError/walletChangeBusy`` instead of applying minutes
    /// later. The wait is all that is bounded: a prompt inside `body` takes
    /// as long as the user takes.
    private func withUILock<T>(_ body: @MainActor () async throws -> T) async throws -> T {
        do {
            return try await writeLock.withLock(timeout: lockTimeout, body)
        } catch is WalletWriteLock.TimedOut {
            throw WalletCreationError.walletChangeBusy
        }
    }

    /// Generates a wallet and stores it.
    ///
    /// The returned words are the only copy outside the Keychain. They exist
    /// for the backup screen to show once and must not be retained past it.
    func createWallet(wordCount: Int, name: String) async throws -> CreatedWallet {
        try await writeLock.withLock {
            guard wordCount == 12 || wordCount == 24 else {
                throw WalletCreationError.invalidWordCount
            }
            try await refuseIfWalletExists()

            let words = Bip39.shared.generate(wordCount: Int32(wordCount), entropy: SecureRandomEntropySource())
            let derived = await Self.derive(words: words)
            let record = try await persist(derived, name: name, type: Self.typeMnemonic, backedUp: false)
            // A generated phrase has no past activity: no scan to offer later.
            subAccounts?.markScanNotNeeded(record.id)
            return CreatedWallet(record: record, mnemonic: words)
        }
    }

    /// Imports a BIP-39 phrase.
    ///
    /// `words` is normalised the way Android's `AddWalletViewModel` does it,
    /// trim then lowercase, before validation: a phrase pasted out of a notes
    /// app routinely arrives capitalised or padded.
    @discardableResult
    func importMnemonic(words: [String], name: String) async throws -> CreatedWallet {
        try await writeLock.withLock {
            let normalised = Self.normalise(words)
            guard Bip39.shared.validate(words: normalised) else {
                throw WalletCreationError.invalidMnemonic
            }
            try await refuseIfWalletExists()

            let derived = await Self.derive(words: normalised)
            let discovery = await Self.discoveryCandidates(words: normalised)
            // The user just typed the phrase in, so they hold it. Same reasoning as
            // Android's `MnemonicImportScreen`, which passes mnemonicBackedUp: true.
            let record = try await persist(derived, name: name, type: Self.typeMnemonic, backedUp: true)
            // After the save, never before: a wallet that was not listed has
            // nothing to find accounts for. Best effort.
            await subAccounts?.recordCandidates(record.id, discovery)
            return CreatedWallet(record: record, mnemonic: [], discovery: discovery)
        }
    }

    /// Imports a raw 32-byte private key, with or without a `0x` prefix.
    ///
    /// The wallet has no phrase, so there is nothing to back up and no
    /// derivation path to record.
    @discardableResult
    func importPrivateKey(hex: String, name: String) async throws -> CreatedWallet {
        try await writeLock.withLock {
            guard var bytes = Self.decodePrivateKey(hex) else {
                throw WalletCreationError.invalidPrivateKey
            }
            // `from` copies the values out, and `bytes` is uniquely referenced by
            // the time it returns, so this wipe reaches the real buffer rather than
            // a copy-on-write duplicate of it.
            let privateKey = KotlinByteArray.from(bytes)
            bytes.wipe()
            defer { privateKey.zeroOut() }

            try await refuseIfWalletExists()

            // Not moved off the main actor, unlike the phrase path: this is one
            // scalar multiply and one blake2b, with no PBKDF2 in front of it.
            let derived = Self.describe(privateKey: privateKey, mnemonic: nil)
            let record = try await persist(derived, name: name, type: Self.typeRawKey, backedUp: false)
            return CreatedWallet(record: record, mnemonic: [])
        }
    }

    // MARK: - Adding a wallet beside the others

    /// Generates a wallet and adds it beside the ones already listed, as a
    /// NON-active wallet. The first wallet is never made here: that is
    /// ``createWallet(wordCount:name:)``, which refuses once any exists.
    ///
    /// The returned words are the only copy outside the Keychain, as for
    /// ``createWallet(wordCount:name:)``. The record is not backed up, so
    /// the backup reminder covers the phrase.
    func addCreatedWallet(wordCount: Int, name: String) async throws -> CreatedWallet {
        // Read before the lock is taken: a node that is slow to answer must
        // not hold the wallet write lock (a switch tap would report busy).
        let tip = await syncStart?.tipHeight()
        return try await withUILock {
            guard wordCount == 12 || wordCount == 24 else {
                throw WalletCreationError.invalidWordCount
            }
            try await refuseUnlessMayAdd()
            let words = Bip39.shared.generate(wordCount: Int32(wordCount), entropy: SecureRandomEntropySource())
            let derived = await Self.derive(words: words)
            let record = try await persistAdditional(
                derived,
                name: name,
                type: Self.typeMnemonic,
                backedUp: false,
                pinsSyncStart: SyncStartPin(tip: tip)
            )
            subAccounts?.markScanNotNeeded(record.id)
            return CreatedWallet(record: record, mnemonic: words)
        }
    }

    /// Adds a wallet from a BIP-39 phrase beside the ones already listed, as
    /// a NON-active wallet. Backed up: the user just typed the phrase in.
    @discardableResult
    func addImportedWallet(words: [String], name: String) async throws -> CreatedWallet {
        try await withUILock {
            let normalised = Self.normalise(words)
            guard Bip39.shared.validate(words: normalised) else {
                throw WalletCreationError.invalidMnemonic
            }
            try await refuseUnlessMayAdd()
            let derived = await Self.derive(words: normalised)
            let discovery = await Self.discoveryCandidates(words: normalised)
            // An add whose list write fails (``WalletCreationError/addedPendingSave``)
            // throws here and records nothing: its "Scan for accounts" does it later.
            let record = try await persistAdditional(derived, name: name, type: Self.typeMnemonic, backedUp: true)
            await subAccounts?.recordCandidates(record.id, discovery)
            return CreatedWallet(record: record, mnemonic: [], discovery: discovery)
        }
    }

    /// Adds a wallet from a raw private key beside the ones already listed,
    /// as a NON-active wallet.
    @discardableResult
    func addImportedWallet(privateKeyHex hex: String, name: String) async throws -> CreatedWallet {
        try await withUILock {
            guard var bytes = Self.decodePrivateKey(hex) else {
                throw WalletCreationError.invalidPrivateKey
            }
            let privateKey = KotlinByteArray.from(bytes)
            bytes.wipe()
            defer { privateKey.zeroOut() }
            try await refuseUnlessMayAdd()
            let derived = Self.describe(privateKey: privateKey, mnemonic: nil)
            let record = try await persistAdditional(derived, name: name, type: Self.typeRawKey, backedUp: false)
            return CreatedWallet(record: record, mnemonic: [])
        }
    }

    /// The gates in front of every add: the caller's own (a PIN, an unlocked
    /// session, a list this build may write), then the reinstall check.
    private func refuseUnlessMayAdd() async throws {
        guard await mayAdd() else { throw WalletCreationError.cannotAddWallet }
        try await refuseUntilInstallCleared()
    }

    /// Journal, then keys, then the list, for a wallet added beside others.
    ///
    /// 1. The list must be one this build may write, and the wallet must not
    ///    be listed or pending already (by address).
    /// 2. The record goes into the pending-add journal under a fresh id.
    /// 3. The keys are stored under that id. On failure the journal entry is
    ///    dropped; no envelope landed (the key write is one Keychain item).
    /// 4. The journal entry moves into the list, non-active. On failure
    ///    NOTHING is deleted: the keys stay, the journal keeps the record,
    ///    and the next settle (`LaunchGate.settlePendingWallets()`) lists it.
    ///    Deleting key material on a failure that may not repeat is never
    ///    the answer.
    ///
    /// No prompt anywhere: the Secure Enclave wrap uses the public key.
    private func persistAdditional(
        _ derived: Derived,
        name: String,
        type: String,
        backedUp: Bool,
        pinsSyncStart: SyncStartPin? = nil,
        placement: SubAccountPlacement? = nil
    ) async throws -> WalletRecord {
        await keyStore.migrateLegacyKeysIfNeeded(metadata: .from(walletStore.loadState()))
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else {
            throw WalletCreationError.cannotAddWallet
        }
        let pending = walletStore.pendingAdds()
        try await refuseDuplicate(derived, list: list, pending: pending)
        // A typed name is required and unique. Checked after the address
        // duplicate, so a phrase already here reports that first.
        let typedName: String
        if let placement, name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            // An account's own default never fails on a clash: it takes a suffix.
            typedName = WalletNames.accountDefault(
                index: placement.accountIndex,
                parentName: placement.parent.name,
                among: list.records + pending
            )
        } else {
            switch WalletNames.check(name, among: list.records + pending) {
            case .ok(let trimmed): typedName = trimmed
            case .empty: throw WalletCreationError.nameRequired
            case .tooLong: throw WalletCreationError.nameTooLong
            case .duplicate: throw WalletCreationError.duplicateName
            }
        }

        // Re-minted against listed, pending AND removed ids: a removed
        // wallet's id is never reused while its tombstone stands.
        let taken = Set((list.records + walletStore.pendingAdds()).map(\.id))
            .union(walletStore.removedWallets().map(\.id))
        var id = newWalletID()
        if taken.contains(id.rawValue) { id = newWalletID() }
        let record = makeRecord(id: id, derived, name: typedName, type: type, backedUp: backedUp, placement: placement)
        // W2: the last thing before the write, with no await between this
        // read and the journal. The parent is still the wallet the keys were
        // unlocked for, and the account is still free.
        if let placement { try checkPlacement(placement) }
        do {
            try walletStore.beginAdd(record)
        } catch {
            throw WalletCreationError.metadataStorageFailed
        }

        let bundle = WalletKeyBundle(privateKeyHex: derived.privateKeyHex, mnemonic: derived.mnemonic)
        do {
            try await keyStore.storeAdditional(bundle, for: id, listed: Set(list.records.compactMap(\.keyID)))
        } catch {
            try? walletStore.abandonAdd(id: id.rawValue)
            if let keyError = error as? WalletKeyStoreError {
                throw WalletCreationError.keyStorageFailed(keyError)
            }
            throw error
        }

        // Before the commit, so a wallet the list shows already has its
        // start. A kill between the two leaves a mode for a wallet the next
        // settle lists: harmless.
        if let pin = pinsSyncStart { syncStart?.pin(walletId: id.rawValue, tip: pin.tip) }
        // An account starts where its parent does, and the same: copied
        // before the commit for the same reason.
        if let placement { subAccounts?.copySyncChoice(from: placement.parent.id, to: id.rawValue) }

        do {
            try walletStore.commitAdd(id: id.rawValue)
        } catch {
            throw WalletCreationError.addedPendingSave
        }
        return walletStore.record(id: id.rawValue) ?? record
    }

    /// Refuses a phrase or key whose addresses are already on this device:
    /// ``WalletCreationError/walletNeedsRestore(recordId:)`` for a listed
    /// wallet whose keys need restoring, otherwise
    /// ``WalletCreationError/walletAlreadyImported(name:)``.
    private func refuseDuplicate(_ derived: Derived, list: WalletList, pending: [WalletRecord]) async throws {
        func matches(_ record: WalletRecord) -> Bool {
            record.mainnetAddress == derived.mainnetAddress || record.testnetAddress == derived.testnetAddress
        }
        if let listed = list.records.first(where: matches) {
            let health = await keyHealth(for: listed)
            if Self.allowsRestore(health) {
                throw WalletCreationError.walletNeedsRestore(recordId: listed.id)
            }
            throw WalletCreationError.walletAlreadyImported(name: listed.name)
        }
        if pending.contains(where: matches) {
            // Not a wallet the user can see yet: say it is still being added
            // rather than "already on this iPhone".
            throw WalletCreationError.walletBeingAdded
        }
    }

    // MARK: - Sub-accounts

    /// What the keys prompt for a new account says.
    static var addAccountReason: String { String(localized: "wallets.add_account_reason", defaultValue: "Unlock to add an account", comment: "Face ID prompt reason when deriving a sub-account") }

    /// Adds the next account under `parentId`, from that wallet's recovery
    /// phrase, as a NON-active wallet (the add flow opens it afterwards).
    ///
    /// 1. The parent must be listed, a phrase wallet of its own (not itself
    ///    an account) and have working keys, else
    ///    ``WalletCreationError/parentIneligible``.
    /// 2. The parent's keys are unlocked (one prompt, ``addAccountReason``).
    /// 3. The parent is read again and must be the same wallet (id, both
    ///    addresses, creation time; a rename is fine), else
    ///    ``WalletCreationError/parentChanged``.
    /// 4. The account index is 1 plus the highest index among the parent's
    ///    listed AND pending accounts. An account removed from the top
    ///    frees its index for the next one, as on Android.
    /// 5. ``addSubAccountsLocked(parent:words:requests:)`` derives it off the
    ///    main actor, wipes the seed, stores the account's private key only
    ///    (no phrase: the parent holds it) and lists it.
    ///
    /// `name` blank or nil gives "Sub-account N" (N the account index),
    /// suffixed if taken. A typed name follows the rename rules.
    @discardableResult
    func addSubAccount(parentId: String, name: String?) async throws -> WalletRecord {
        try await withUILock {
            try await refuseUnlessMayAdd()
            let first = try await eligibleParent(parentId)
            guard let parentKeyID = first.keyID else { throw WalletCreationError.parentIneligible }

            var words = try await phrase(ofParent: parentKeyID)
            defer { words.removeAll() }

            // The prompt can stay up a while (W2): the parent is read again.
            let parent = try sameParent(as: first)
            let index = Self.nextAccountIndex(for: parent.id, among: listedAndPendingRecords())
            let added = try await addSubAccountsLocked(
                parent: parent,
                words: words,
                requests: [SubAccountRequest(accountIndex: index, name: name)]
            )
            guard let record = added.first else { throw WalletCreationError.metadataStorageFailed }
            return record
        }
    }

    /// The lock-free core of adding accounts: the caller holds the wallet
    /// write lock and has unlocked the parent's phrase (`words`). Takes no
    /// lock itself (W3), so a flow that already holds it (a restore of
    /// several discovered accounts) can call it once per batch.
    ///
    /// For each request, in order: derive the account off the main actor,
    /// refuse a duplicate address, re-read the parent and the index right
    /// before the write, store the account's private key only, list it, then
    /// copy the parent's sync progress and mark its candidate restored (both
    /// best effort). Stops at the first failure, keeping the accounts
    /// already added.
    func addSubAccountsLocked(
        parent: WalletRecord,
        words: [String],
        requests: [SubAccountRequest]
    ) async throws -> [WalletRecord] {
        // The phrase must be this parent's own: account 0 is its address.
        let own = await Self.derive(words: words, accountIndex: 0, storingPhrase: false)
        guard own.mainnetAddress == parent.mainnetAddress, own.testnetAddress == parent.testnetAddress else {
            throw WalletCreationError.doesNotMatchWallet
        }
        var added: [WalletRecord] = []
        for request in requests {
            guard Self.isValidAccountIndex(request.accountIndex), request.accountIndex >= 1 else {
                throw WalletCreationError.invalidAccountIndex
            }
            // Read right before the write: an account already listed or
            // pending at this index is not made again.
            if request.skipsIfPresent,
               listedAndPendingRecords().contains(where: {
                   $0.parentWalletId == parent.id && $0.accountIndex == request.accountIndex
               }) {
                continue
            }
            let derived = await Self.derive(words: words, accountIndex: request.accountIndex, storingPhrase: false)
            let record = try await persistAdditional(
                derived,
                name: request.name ?? "",
                type: Self.typeMnemonic,
                backedUp: false,
                placement: SubAccountPlacement(parent: parent, accountIndex: request.accountIndex)
            )
            // Only a discovered account inherits the parent's progress: its
            // script was scanned alongside the parent's. A manual add has no
            // progress row, so it registers from the copied mode's start and
            // rescans the parent's window once.
            if request.inheritsProgress { await subAccounts?.copyProgress(parent.id, record.id, request.accountIndex) }
            await subAccounts?.markCandidateRestored(parent.id, request.accountIndex)
            added.append(record)
        }
        return added
    }

    /// Restores the accounts of `parentId` that discovery found, as
    /// NON-active wallets that take the parent's sync progress.
    ///
    /// One wait for the write lock and ONE prompt for the parent's phrase,
    /// however many accounts there are. Nothing to restore (every found index
    /// already listed or pending) returns an empty list without a prompt. The
    /// found indices are read again after the prompt and each is checked once
    /// more as its turn comes, so an account added meanwhile is skipped, never
    /// duplicated. A dismissed prompt writes nothing. A failure part-way keeps
    /// the accounts already added.
    ///
    /// - Returns: the accounts added, in index order.
    @discardableResult
    func restoreDiscoveredAccounts(parentId: String) async throws -> [WalletRecord] {
        try await withUILock {
            try await refuseUnlessMayAdd()
            let first = try await eligibleParent(parentId)
            // Nothing to restore: no prompt for it.
            guard !(await missingFoundIndices(for: first)).isEmpty, let parentKeyID = first.keyID else { return [] }

            var words = try await phrase(ofParent: parentKeyID)
            defer { words.removeAll() }

            // The prompt can stay up a while (W2): the parent and the found
            // indices are read again.
            let parent = try sameParent(as: first)
            let indices = await missingFoundIndices(for: parent)
            guard !indices.isEmpty else { return [] }
            return try await addSubAccountsLocked(
                parent: parent,
                words: words,
                requests: indices.map {
                    SubAccountRequest(accountIndex: $0, name: nil, inheritsProgress: true, skipsIfPresent: true)
                }
            )
        }
    }

    /// The found account indices for `parent` that are not listed or pending
    /// as its accounts, ascending.
    private func missingFoundIndices(for parent: WalletRecord) async -> [Int] {
        let found = await subAccounts?.foundIndices(parent.id) ?? []
        let taken = Set(listedAndPendingRecords().filter { $0.parentWalletId == parent.id }.map(\.accountIndex))
        return Set(found).filter { $0 >= 1 && !taken.contains($0) }.sorted()
    }

    /// What the keys prompt for a scan says.
    static var scanAccountsReason: String { String(localized: "wallets.scan_accounts_reason", defaultValue: "Unlock to scan for accounts", comment: "Face ID prompt reason when scanning for sub-accounts") }

    /// "Scan for accounts": derives `parentId`'s account slots (1 through 10)
    /// from its recovery phrase, behind the prompt, and records them on both
    /// networks. For a wallet that has none on record: one added while its
    /// list write failed, or imported before discovery existed. The slots
    /// found with past activity show up once the wallet has synced.
    ///
    /// - Returns: the slots recorded.
    @discardableResult
    func scanForAccounts(parentId: String) async throws -> [DiscoveryCandidate] {
        try await withUILock {
            try await refuseUnlessMayAdd()
            let first = try await eligibleParent(parentId)
            guard let parentKeyID = first.keyID else { throw WalletCreationError.parentIneligible }

            var words = try await phrase(ofParent: parentKeyID, reason: Self.scanAccountsReason)
            defer { words.removeAll() }

            let parent = try sameParent(as: first)
            // The phrase must be this wallet's own.
            let own = await Self.derive(words: words, accountIndex: 0, storingPhrase: false)
            guard own.mainnetAddress == parent.mainnetAddress, own.testnetAddress == parent.testnetAddress else {
                throw WalletCreationError.doesNotMatchWallet
            }
            let candidates = await Self.discoveryCandidates(words: words)
            await subAccounts?.recordCandidates(parent.id, candidates)
            return candidates
        }
    }

    /// Whether `index` fits a hardened BIP-44 account level.
    static func isValidAccountIndex(_ index: Int) -> Bool {
        index >= 0 && index <= Int(Int32.max)
    }

    /// 1 plus the highest account index among `parentId`'s children in
    /// `records` (listed and pending together); 1 with none.
    static func nextAccountIndex(for parentId: String, among records: [WalletRecord]) -> Int {
        let highest = records.filter { $0.parentWalletId == parentId }.map(\.accountIndex).max() ?? 0
        return highest + 1
    }

    /// The name of the wallet `record` is an account of, if that wallet is
    /// still listed.
    func parentName(of record: WalletRecord) -> String? {
        guard let parentId = record.parentWalletId else { return nil }
        return walletStore.record(id: parentId)?.name
    }

    /// Every listed record and every record still in the pending-add journal.
    private func listedAndPendingRecords() -> [WalletRecord] {
        var records = walletStore.pendingAdds()
        if case .loaded(let list, _) = walletStore.loadState() { records += list.records }
        return records
    }

    /// The listed parent for a new account, if it may have one.
    private func eligibleParent(_ id: String) async throws -> WalletRecord {
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else {
            throw WalletCreationError.cannotAddWallet
        }
        guard let parent = list.records.first(where: { $0.id == id }) else {
            throw WalletCreationError.parentChanged
        }
        guard parent.hasOwnPhrase, parent.type == Self.typeMnemonic else {
            throw WalletCreationError.parentIneligible
        }
        guard await keyHealth(for: parent) == .usable else { throw WalletCreationError.parentIneligible }
        // The health read awaited: the record is the one read just now.
        return try sameParent(as: parent)
    }

    /// The parent as it is listed now, if it is the same wallet as `before`.
    private func sameParent(as before: WalletRecord) throws -> WalletRecord {
        guard let now = walletStore.record(id: before.id), WalletIdentity(now) == WalletIdentity(before) else {
            throw WalletCreationError.parentChanged
        }
        guard now.hasOwnPhrase else { throw WalletCreationError.parentIneligible }
        return now
    }

    /// The parent's recovery phrase, behind the system prompt.
    private func phrase(ofParent id: WalletKeyID, reason: String = WalletCreator.addAccountReason) async throws -> [String] {
        let bundle: WalletKeyBundle
        do {
            if let unlockParent {
                bundle = try await unlockParent(id, reason)
            } else {
                bundle = try await keyStore.load(for: id, reason: reason)
            }
        } catch let error as WalletKeyStoreError {
            throw WalletCreationError.keyReadFailed(error)
        }
        guard let mnemonic = bundle.mnemonic else { throw WalletCreationError.keyReadFailed(.corrupt) }
        let words = Self.splitPhrase(mnemonic)
        guard !words.isEmpty else { throw WalletCreationError.keyReadFailed(.corrupt) }
        return words
    }

    /// W2: right before an account's journal write. The parent is still the
    /// wallet the phrase was unlocked for, and no listed or pending account
    /// of it has this index. Synchronous.
    private func checkPlacement(_ placement: SubAccountPlacement) throws {
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else {
            throw WalletCreationError.cannotAddWallet
        }
        guard let parent = list.records.first(where: { $0.id == placement.parent.id }),
              WalletIdentity(parent) == WalletIdentity(placement.parent),
              parent.hasOwnPhrase
        else { throw WalletCreationError.parentChanged }
        let taken = (list.records + walletStore.pendingAdds()).contains {
            $0.parentWalletId == parent.id && $0.accountIndex == placement.accountIndex
        }
        if taken { throw WalletCreationError.parentChanged }
    }

    // MARK: - Keys whose record is gone

    /// Brings back keys that have an envelope on this device but no record
    /// in the list (what a downgrade that saved the list leaves), as a
    /// NON-active wallet named ``defaultName``, not backed up.
    ///
    /// Decrypts them (the system prompt `reason` labels) from `id`'s own
    /// exact account only (``WalletKeyStore/loadExact(for:reason:)``), never
    /// the legacy envelope, derives the addresses, refuses a wallet already
    /// listed, then journals and lists it in one add.
    ///
    /// Refused (``WalletCreationError/cannotAddWallet``) unless the list is
    /// one this build may write and `id` is still unlisted, read again after
    /// the prompt. Refused while the legacy envelope is there
    /// (``WalletKeyStoreError/migrationPending``) or the Keychain cannot say:
    /// listing a second wallet beside it would stop it routing for the wallet
    /// it may still belong to. Never deletes anything.
    @discardableResult
    func adoptUnlistedKeys(id: WalletKeyID, reason: String) async throws -> WalletRecord {
        try await withUILock {
            try await refuseUntilInstallCleared()
            try await refuseBesideTheLegacyEnvelope()
            guard try await isUnlisted(id) else { throw WalletCreationError.cannotAddWallet }

            let bundle: WalletKeyBundle
            do {
                bundle = try await keyStore.loadExact(for: id, reason: reason)
            } catch let error as WalletKeyStoreError {
                throw WalletCreationError.keyReadFailed(error)
            }
            guard var bytes = Self.decodePrivateKey(bundle.privateKeyHex) else {
                throw WalletCreationError.keyReadFailed(.corrupt)
            }
            let privateKey = KotlinByteArray.from(bytes)
            bytes.wipe()
            defer { privateKey.zeroOut() }
            let words = bundle.mnemonic.map { $0.split(separator: " ").map(String.init) }
            let derived = Self.describe(privateKey: privateKey, mnemonic: words)

            // The prompt can stay up a while: everything is read again.
            try await refuseBesideTheLegacyEnvelope()
            guard try await isUnlisted(id),
                  case .loaded(let list, isReadOnly: false) = walletStore.loadState()
            else { throw WalletCreationError.cannotAddWallet }
            try await refuseDuplicate(derived, list: list, pending: walletStore.pendingAdds())

            // The app's own default never fails on a clash: it takes a suffix.
            let record = makeRecord(
                id: id,
                derived,
                name: WalletNames.uniqueDefault(Self.defaultName, among: list.records + walletStore.pendingAdds()),
                type: words == nil ? Self.typeRawKey : Self.typeMnemonic,
                backedUp: false
            )
            do {
                try walletStore.beginAdd(record)
            } catch {
                throw WalletCreationError.metadataStorageFailed
            }
            do {
                try walletStore.commitAdd(id: id.rawValue)
            } catch {
                throw WalletCreationError.addedPendingSave
            }
            return walletStore.record(id: id.rawValue) ?? record
        }
    }

    /// Whether `id`'s keys are on this device with no listed or pending
    /// record, beside a list this build may write. Throws a retryable
    /// storage failure while the Keychain cannot answer.
    private func isUnlisted(_ id: WalletKeyID) async throws -> Bool {
        guard case .loaded(_, isReadOnly: false) = walletStore.loadState() else { return false }
        guard let unlisted = await UnlistedKeys.ids(keyStore: keyStore, walletStore: walletStore) else {
            throw WalletCreationError.keyStorageFailed(.keychain(errSecInteractionNotAllowed))
        }
        return unlisted.contains(id)
    }

    /// Refuses while the legacy envelope is there (retryable: the migration
    /// moves it) or while the Keychain cannot say whether it is.
    private func refuseBesideTheLegacyEnvelope() async throws {
        let presence = await keyStore.legacyEnvelopePresence
        switch presence {
        case .absent:
            return
        case .present:
            throw WalletCreationError.keyStorageFailed(.migrationPending)
        case .unknown:
            throw WalletCreationError.keyStorageFailed(.keychain(errSecInteractionNotAllowed))
        }
    }

    // MARK: - Restoring a wallet whose keys are missing

    /// Puts the keys back under a wallet whose metadata survived without them,
    /// which is what a backup restored onto a new device leaves: `wallet.json`
    /// comes back, the `ThisDeviceOnly` Keychain envelope does not.
    ///
    /// Only the phrase for that exact wallet is accepted: it must derive both
    /// of `record`'s addresses, so a restore can never swap in a different
    /// wallet under the old name. The record keeps its id, name, addresses
    /// and creation time; `mnemonicBackedUp` becomes true, since the user has
    /// just typed the phrase in.
    ///
    /// Also the way back for a wallet whose envelope is still here but can
    /// never be decrypted again (``KeyHealth/invalidated``: its Secure Enclave
    /// key is gone or is not the key it was made with).
    /// The same exact-address check applies, and the new key material then
    /// replaces the unusable envelope in place
    /// (``WalletKeyStore/replaceUnusableKeys(with:)``). Refused for keys that
    /// are usable or that the Keychain cannot read, so this can never
    /// overwrite keys that still work.
    @discardableResult
    func restoreMnemonic(words: [String], replacing record: WalletRecord) async throws -> CreatedWallet {
        try await writeLock.withLock {
            let normalised = Self.normalise(words)
            guard Bip39.shared.validate(words: normalised) else {
                throw WalletCreationError.invalidMnemonic
            }
            guard record.type == Self.typeMnemonic else {
                throw WalletCreationError.doesNotMatchWallet
            }
            let health = try await keyHealthAllowingRestore(record)

            // An account restores from its parent's phrase: derived at its own
            // index, stored without the phrase, its backup flag left alone.
            let isAccount = record.parentWalletId != nil
            guard Self.isValidAccountIndex(record.accountIndex) else {
                throw WalletCreationError.invalidAccountIndex
            }
            let derived = await Self.derive(
                words: normalised,
                accountIndex: record.accountIndex,
                storingPhrase: !isAccount
            )
            return try await persistRestored(
                derived,
                replacing: record,
                backedUp: isAccount ? record.mnemonicBackedUp : true,
                health: health
            )
        }
    }

    /// ``restoreMnemonic(words:replacing:)`` for a raw-key wallet.
    @discardableResult
    func restorePrivateKey(hex: String, replacing record: WalletRecord) async throws -> CreatedWallet {
        try await writeLock.withLock {
            guard var bytes = Self.decodePrivateKey(hex) else {
                throw WalletCreationError.invalidPrivateKey
            }
            let privateKey = KotlinByteArray.from(bytes)
            bytes.wipe()
            defer { privateKey.zeroOut() }

            guard record.type == Self.typeRawKey else {
                throw WalletCreationError.doesNotMatchWallet
            }
            let health = try await keyHealthAllowingRestore(record)

            let derived = Self.describe(privateKey: privateKey, mnemonic: nil)
            return try await persistRestored(
                derived,
                replacing: record,
                backedUp: record.mnemonicBackedUp,
                health: health
            )
        }
    }

    /// The listed wallet `id`, if its key material is confirmed absent (the
    /// state a backup restored onto a new device leaves), unusable or
    /// suspended. A Keychain that cannot be read is none of those, so it
    /// answers nil, as does an id that is not listed.
    func walletNeedingRestore(id: String) async -> WalletRecord? {
        guard let record = walletStore.record(id: id) else { return nil }
        let health = await keyHealth(for: record)
        guard Self.allowsRestore(health) else { return nil }
        return record
    }

    /// The key health a restore for a known wallet may go ahead on: absent,
    /// invalidated, or suspended. Safe for suspended keys because the
    /// phrase must derive this wallet's own addresses.
    private func keyHealthAllowingRestore(_ record: WalletRecord) async throws -> KeyHealth {
        let health = await keyHealth(for: record)
        guard Self.allowsRestore(health) else {
            throw WalletCreationError.walletAlreadyExists
        }
        return health
    }

    /// `record`'s key health. A record whose id cannot name a key slot is
    /// ``KeyHealth/unknown``, which allows no restore and no replacement.
    private func keyHealth(for record: WalletRecord) async -> KeyHealth {
        guard let id = record.keyID else { return .unknown }
        return await keyStore.keyHealth(for: id)
    }

    private static func allowsRestore(_ health: KeyHealth) -> Bool {
        health == .absent || health == .invalidated || health == .suspended
    }

    // MARK: - Trying the keys again

    /// Decrypts the keys once more, for a wallet whose envelope is
    /// ``KeyHealth/suspended`` (retired after a refusal that may not
    /// repeat). A decrypt that works binds the envelope back to its key
    /// (``WalletKeyStore/load(reason:)``).
    ///
    /// Success is reported only if the keys then read as
    /// ``KeyHealth/usable`` (the re-bind landed) and they derive `record`'s
    /// own addresses. Otherwise this throws and the restore screen stays:
    /// ``WalletCreationError/keyReadFailed(_:)`` for a decrypt that failed or
    /// keys that still do not read usable, ``WalletCreationError/doesNotMatchWallet``
    /// for keys that belong to another wallet.
    func retryUnlock(reason: String, matching record: WalletRecord) async throws {
        try await writeLock.withLock {
            guard let id = record.keyID else {
                throw WalletCreationError.keyReadFailed(.notFound)
            }
            let bundle: WalletKeyBundle
            do {
                bundle = try await keyStore.load(for: id, reason: reason)
            } catch let error as WalletKeyStoreError {
                throw WalletCreationError.keyReadFailed(error)
            }
            // The prompt can stay up a while: the record must still be listed.
            guard walletStore.record(id: record.id) != nil else {
                throw WalletCreationError.doesNotMatchWallet
            }
            let health = await keyStore.keyHealth(for: id)
            guard health == .usable else {
                throw WalletCreationError.keyReadFailed(.keyRefused)
            }
            guard var bytes = Self.decodePrivateKey(bundle.privateKeyHex) else {
                throw WalletCreationError.keyReadFailed(.corrupt)
            }
            let privateKey = KotlinByteArray.from(bytes)
            bytes.wipe()
            defer { privateKey.zeroOut() }
            let derived = Self.describe(privateKey: privateKey, mnemonic: nil)
            guard derived.mainnetAddress == record.mainnetAddress,
                  derived.testnetAddress == record.testnetAddress
            else {
                throw WalletCreationError.doesNotMatchWallet
            }
        }
    }

    // MARK: - Unusable keys with no metadata

    /// Imports any phrase over key material that can never be decrypted
    /// again, on a device whose metadata is missing or undecodable. With no
    /// record there is no address to check a phrase against, so whatever the
    /// user enters becomes the wallet; the old envelope is replaced in place
    /// (``WalletKeyStore/replaceUnusableKeys(with:)``) and the PIN is not
    /// touched. Refused unless the keys are confirmed
    /// ``KeyHealth/invalidated`` and no readable record exists, so it can
    /// never swap a working wallet or a wallet with a record for another one.
    @discardableResult
    func replaceUnusableKeys(words: [String], name: String) async throws -> CreatedWallet {
        try await writeLock.withLock {
            let normalised = Self.normalise(words)
            guard Bip39.shared.validate(words: normalised) else {
                throw WalletCreationError.invalidMnemonic
            }
            try await refuseUnlessUnusableWithoutMetadata()

            let derived = await Self.derive(words: normalised)
            let record = try await persistReplacing(derived, name: name, type: Self.typeMnemonic, backedUp: true)
            return CreatedWallet(record: record, mnemonic: [])
        }
    }

    /// ``replaceUnusableKeys(words:name:)`` for a raw private key.
    @discardableResult
    func replaceUnusableKeys(privateKeyHex hex: String, name: String) async throws -> CreatedWallet {
        try await writeLock.withLock {
            guard var bytes = Self.decodePrivateKey(hex) else {
                throw WalletCreationError.invalidPrivateKey
            }
            let privateKey = KotlinByteArray.from(bytes)
            bytes.wipe()
            defer { privateKey.zeroOut() }

            try await refuseUnlessUnusableWithoutMetadata()

            let derived = Self.describe(privateKey: privateKey, mnemonic: nil)
            let record = try await persistReplacing(derived, name: name, type: Self.typeRawKey, backedUp: false)
            return CreatedWallet(record: record, mnemonic: [])
        }
    }

    private func refuseUnlessUnusableWithoutMetadata() async throws {
        await keyStore.migrateLegacyKeysIfNeeded(metadata: .from(walletStore.loadState()))
        let health = await keyStore.soleKeyHealth
        guard health == .invalidated, metadataIsMissingOrUndecodable else {
            throw WalletCreationError.walletAlreadyExists
        }
    }

    /// No `wallet.json`, or one that reads but does not decode. A file the
    /// data protection class keeps unreadable is neither: nothing is known
    /// about it.
    private var metadataIsMissingOrUndecodable: Bool {
        !walletStore.hasWallet || walletStore.hasUndecodableRecord
    }

    /// The id of the keys on a device with no record to name them: the one
    /// wallet that owns them. Anything else is not safe to name and stays a
    /// retryable failure.
    ///
    /// A legacy envelope nothing has adopted yet is refused too, never given
    /// an id here: the migration is the only thing that mints an id for it,
    /// so a pass that lands meanwhile can never adopt it under a different
    /// one than the record this path would write. The callers run the
    /// migration first, so this only happens while it cannot land.
    private func soleKeyOwnerID() async throws -> WalletKeyID {
        let owner = await keyStore.soleOwner()
        switch owner {
        case .wallet(let id):
            return id
        case .legacyUnadopted, .none, .ambiguous, .unknown:
            throw WalletCreationError.keyStorageFailed(.migrationPending)
        }
    }

    /// Refuses, retryably, while the reinstall wipe has not completed: keys
    /// still in the Keychain may be a previous install's, and the pending
    /// wipe would delete anything written now on the next launch.
    private func refuseUntilInstallCleared() async throws {
        let clearance = await keyStore.installClearanceState
        switch clearance {
        case .cleared:
            return
        case .pending:
            throw WalletCreationError.keyStorageFailed(.installCleanupPending)
        case .setupFilesUnwritable:
            throw WalletCreationError.keyStorageFailed(.installSetupUnwritable)
        }
    }

    /// Keys first (replacing the unusable envelope), then the record.
    ///
    /// An undecodable `wallet.json` that cannot be set aside is never written
    /// over: that is ``WalletCreationError/metadataStorageFailed``, with the
    /// new keys in place (the launch gate then rebuilds the record from them
    /// once the file can be moved). A record that cannot be saved does not
    /// roll the keys back either: the old
    /// ones could decrypt nothing, and deleting the new ones would only put
    /// the device back where it was. The launch gate then finds usable keys
    /// with no metadata and rebuilds the record from them
    /// (``rebuildMetadata(reason:)``), so the import still counts.
    private func persistReplacing(
        _ derived: Derived,
        name: String,
        type: String,
        backedUp: Bool
    ) async throws -> WalletRecord {
        try await refuseUntilInstallCleared()
        await keyStore.migrateLegacyKeysIfNeeded(metadata: .from(walletStore.loadState()))
        let id = try await soleKeyOwnerID()
        let bundle = WalletKeyBundle(privateKeyHex: derived.privateKeyHex, mnemonic: derived.mnemonic)
        do {
            try await keyStore.replaceUnusableKeys(for: id, with: bundle)
        } catch let error as WalletKeyStoreError {
            throw WalletCreationError.keyStorageFailed(error)
        }

        let record = makeRecord(id: id, derived, name: name, type: type, backedUp: backedUp)
        try setAsideUndecodableRecordIfAny()
        try? walletStore.save(record)
        return record
    }

    // MARK: - Keys no wallet can be matched to

    /// Restores a wallet from its phrase on a device whose keys have no
    /// record and no single provable owner (``WalletKeyStore/hasUnmatchedKeys()``):
    /// the legacy envelope beside another wallet's, which only installing an
    /// older build over a newer one leaves. The phrase's keys go to a new id
    /// of their own and the record names that id; every envelope already
    /// there is left exactly as it is. Refused in any other state.
    @discardableResult
    func restoreUnmatchedKeys(words: [String], name: String) async throws -> CreatedWallet {
        try await writeLock.withLock {
            let normalised = Self.normalise(words)
            guard Bip39.shared.validate(words: normalised) else {
                throw WalletCreationError.invalidMnemonic
            }
            try await refuseUnlessUnmatchedWithoutMetadata()

            let derived = await Self.derive(words: normalised)
            let record = try await persistBesideUnmatchedKeys(derived, name: name, type: Self.typeMnemonic, backedUp: true)
            return CreatedWallet(record: record, mnemonic: [])
        }
    }

    /// ``restoreUnmatchedKeys(words:name:)`` for a raw private key.
    @discardableResult
    func restoreUnmatchedKeys(privateKeyHex hex: String, name: String) async throws -> CreatedWallet {
        try await writeLock.withLock {
            guard var bytes = Self.decodePrivateKey(hex) else {
                throw WalletCreationError.invalidPrivateKey
            }
            let privateKey = KotlinByteArray.from(bytes)
            bytes.wipe()
            defer { privateKey.zeroOut() }

            try await refuseUnlessUnmatchedWithoutMetadata()

            let derived = Self.describe(privateKey: privateKey, mnemonic: nil)
            let record = try await persistBesideUnmatchedKeys(derived, name: name, type: Self.typeRawKey, backedUp: false)
            return CreatedWallet(record: record, mnemonic: [])
        }
    }

    /// Refuses unless the keys are still unmatched and there is still no
    /// record. A state that has moved on (a migration finished meanwhile, a
    /// record appeared) is ``WalletCreationError/unmatchedKeysResolved``, so
    /// the screen hands back to the launch routing (a rebuild, say) instead
    /// of showing a refusal it offers no way past. A Keychain that cannot be
    /// read is a retryable storage failure.
    private func refuseUnlessUnmatchedWithoutMetadata() async throws {
        try await refuseUntilInstallCleared()
        await keyStore.migrateLegacyKeysIfNeeded(metadata: .from(walletStore.loadState()))
        let applies = await UnmatchedKeysRestore.applies(keyStore: keyStore, walletStore: walletStore)
        guard let applies else {
            throw WalletCreationError.keyStorageFailed(.keychain(errSecInteractionNotAllowed))
        }
        guard applies else {
            throw WalletCreationError.unmatchedKeysResolved
        }
    }

    /// Whether the unmatched-keys restore is still the way forward: false
    /// only once the keys are confirmed matched or a record exists, nil
    /// while the Keychain cannot answer. For the restore screen's recheck
    /// when the app comes back to the front.
    func unmatchedKeysRemain() async -> Bool? {
        await keyStore.migrateLegacyKeysIfNeeded(metadata: .from(walletStore.loadState()))
        return await UnmatchedKeysRestore.applies(keyStore: keyStore, walletStore: walletStore)
    }

    /// Keys under a fresh id, then the record, all or nothing as in
    /// ``persist(_:name:type:backedUp:)``: a record that cannot be saved
    /// removes the new slot again, leaving the device as it was.
    private func persistBesideUnmatchedKeys(
        _ derived: Derived,
        name: String,
        type: String,
        backedUp: Bool
    ) async throws -> WalletRecord {
        let id = newWalletID()
        let bundle = WalletKeyBundle(privateKeyHex: derived.privateKeyHex, mnemonic: derived.mnemonic)
        do {
            try await keyStore.storeBesideUnmatchedKeys(bundle, for: id)
        } catch let error as WalletKeyStoreError {
            throw WalletCreationError.keyStorageFailed(error)
        }

        let record = makeRecord(id: id, derived, name: name, type: type, backedUp: backedUp)
        do {
            try setAsideUndecodableRecordIfAny()
            try walletStore.save(record)
        } catch {
            try? await keyStore.delete(walletID: id)
            throw WalletCreationError.metadataStorageFailed
        }
        return record
    }

    // MARK: - Usable keys with no metadata

    /// Writes `wallet.json` again from the key material, for usable keys
    /// whose metadata is missing or does not decode. Nothing is asked of the
    /// user beyond the system prompt `reason` labels (decrypting the bundle
    /// needs Face ID, Touch ID or the passcode on a device), which is why the
    /// launch gate runs this only once a PIN in front of the wallet has been
    /// answered.
    ///
    /// The record gets a new id, ``defaultName``, the type the bundle implies
    /// (a phrase means `mnemonic`, none means `raw_key`), the addresses
    /// derived from the private key, and `mnemonicBackedUp = false`, so the
    /// backup reminder shows again for a phrase. Addresses for both networks
    /// are always recorded, so the app's current network needs no input.
    /// An undecodable `wallet.json` is set aside first, as the launch gate
    /// does for one with no keys; if it cannot be, nothing is written over it.
    /// The metadata is checked again after the prompt, so a record that
    /// appeared meanwhile is never overwritten.
    ///
    /// Refused unless the keys are ``KeyHealth/usable`` or
    /// ``KeyHealth/suspended`` (the rebuild is then the retry: a decrypt
    /// that works binds the envelope back) and there is no readable record.
    /// A failure to read the keys is ``WalletCreationError/keyReadFailed(_:)``.
    @discardableResult
    func rebuildMetadata(reason: String) async throws -> WalletRecord {
        try await writeLock.withLock { try await rebuildMetadataLocked(reason: reason) }
    }

    private func rebuildMetadataLocked(reason: String) async throws -> WalletRecord {
        try await refuseUntilInstallCleared()
        await keyStore.migrateLegacyKeysIfNeeded(metadata: .from(walletStore.loadState()))
        let health = await keyStore.soleKeyHealth
        guard health == .usable || health == .suspended, metadataIsMissingOrUndecodable else {
            throw WalletCreationError.walletAlreadyExists
        }
        // The rebuilt record takes the id the keys are stored under, so the
        // two can never disagree.
        let id = try await soleKeyOwnerID()

        let bundle: WalletKeyBundle
        let opened: Data
        do {
            (bundle, opened) = try await keyStore.loadWithEnvelope(for: id, reason: reason)
        } catch let error as WalletKeyStoreError {
            throw WalletCreationError.keyReadFailed(error)
        }
        guard var bytes = Self.decodePrivateKey(bundle.privateKeyHex) else {
            // The bundle decrypted but holds no usable key: as unusable as a
            // ciphertext that does not authenticate. Only the envelope that
            // was opened is retired, if it is still the one stored.
            await keyStore.retireUnusableBundle(ifStill: opened, for: id)
            throw WalletCreationError.keyReadFailed(.corrupt)
        }
        let privateKey = KotlinByteArray.from(bytes)
        bytes.wipe()
        defer { privateKey.zeroOut() }

        let words = bundle.mnemonic.map { $0.split(separator: " ").map(String.init) }
        let derived = Self.describe(privateKey: privateKey, mnemonic: words)
        let record = makeRecord(
            id: id,
            derived,
            name: Self.defaultName,
            type: words == nil ? Self.typeRawKey : Self.typeMnemonic,
            backedUp: false
        )
        // The prompt can stay up for a while: a record written meanwhile
        // (another path, or a restore) is never overwritten.
        guard metadataIsMissingOrUndecodable else {
            throw WalletCreationError.walletAlreadyExists
        }
        // Nor is a record written for an id the keys no longer live under: a
        // migration pass that ran while the prompt was up may have moved
        // them. Retryable; the next attempt reads where they are now.
        let stillRouted = await keyStore.routes(id, toEnvelope: opened)
        guard stillRouted else {
            throw WalletCreationError.keyStorageFailed(.migrationPending)
        }
        try setAsideUndecodableRecordIfAny()
        do {
            try walletStore.save(record)
        } catch {
            throw WalletCreationError.metadataStorageFailed
        }
        return record
    }

    /// The restore counterpart of ``persist(_:name:type:backedUp:)``: the
    /// addresses are checked against the record before anything is written,
    /// then the keys, then the record.
    ///
    /// Unlike a fresh create, a record that cannot be saved does not roll the
    /// keys back. The `wallet.json` already on disk describes exactly these
    /// keys (the addresses were just checked against it), so the wallet is
    /// whole without the save, which only carries `mnemonicBackedUp`. Deleting
    /// the keys again would risk the opposite failure, an envelope left
    /// behind without its wrapping key, which strands the wallet for good. So
    /// the restore succeeds with the record as it was; at worst the backup
    /// reminder shows for a phrase the user has just typed in.
    private func persistRestored(
        _ derived: Derived,
        replacing record: WalletRecord,
        backedUp: Bool,
        health: KeyHealth
    ) async throws -> CreatedWallet {
        guard derived.mainnetAddress == record.mainnetAddress,
              derived.testnetAddress == record.testnetAddress
        else {
            throw WalletCreationError.doesNotMatchWallet
        }
        // Its health was read through this id, so it is always there.
        guard let id = record.keyID else { throw WalletCreationError.walletAlreadyExists }
        // The phrase derivation awaited: the record must still be listed
        // before any key is written (an erase may have removed it).
        guard walletStore.record(id: record.id) != nil else {
            throw WalletCreationError.doesNotMatchWallet
        }

        if health == .invalidated || health == .suspended {
            let bundle = WalletKeyBundle(privateKeyHex: derived.privateKeyHex, mnemonic: derived.mnemonic)
            do {
                // The phrase has derived this wallet's addresses, so a
                // suspended envelope may be replaced here (never in the
                // import with no record).
                try await keyStore.replaceUnusableKeys(for: id, with: bundle, allowingSuspended: true)
            } catch let error as WalletKeyStoreError {
                throw WalletCreationError.keyStorageFailed(error)
            }
        } else {
            try await storeKeys(derived, for: id)
        }

        // Only this record's flag changes, every other field of the stored
        // record carried over. `update` never creates a list and never adds
        // a wallet, so a list removed meanwhile stays removed.
        do {
            try walletStore.update(id: record.id) { $0.with(mnemonicBackedUp: backedUp) }
        } catch {
            return CreatedWallet(record: record, mnemonic: [])
        }
        return CreatedWallet(record: walletStore.record(id: record.id) ?? record.with(mnemonicBackedUp: backedUp), mnemonic: [])
    }

    // MARK: - Storage

    private func refuseIfWalletExists() async throws {
        // First, so a reinstall wipe the launch had to defer runs now: the
        // keys it would remove are a previous install's, and they must not
        // read as a wallet that blocks this one.
        try await refuseUntilInstallCleared()
        let keysPresent = await keyStore.hasAnyWallet
        if keysPresent || walletStore.hasWallet {
            throw WalletCreationError.walletAlreadyExists
        }
    }

    /// Key material first, then metadata, and all or nothing.
    ///
    /// Key material goes first because metadata with no envelope would be a
    /// wallet the app believes in and can never spend from. But a half-written
    /// wallet is not something to leave behind either: an orphan envelope makes
    /// ``refuseIfWalletExists`` refuse every retry, and `LaunchGate.hasWallet`
    /// counts it as a wallet on the next launch, so the user is stuck with a
    /// wallet that has no metadata and no way back to a fresh start. So a
    /// failed metadata write
    /// deletes the envelope it just wrote and reports the failure, leaving the
    /// device exactly as it was before the attempt.
    ///
    /// The id is minted first, so the keys are stored under the same id the
    /// record carries, and the rollback deletes only that id's slot.
    private func persist(
        _ derived: Derived,
        name: String,
        type: String,
        backedUp: Bool
    ) async throws -> WalletRecord {
        let id = newWalletID()
        try await storeKeys(derived, for: id)

        let record = makeRecord(id: id, derived, name: name, type: type, backedUp: backedUp)
        do {
            try walletStore.save(record)
        } catch {
            // Best effort: if the rollback itself fails there is nothing more
            // this can do, and reporting the original failure is still right.
            // The key material is a phrase the user has not seen yet (create)
            // or one they already hold (import), so dropping it loses nothing.
            try? await keyStore.delete(walletID: id)
            throw WalletCreationError.metadataStorageFailed
        }
        return record
    }

    private func makeRecord(
        id: WalletKeyID,
        _ derived: Derived,
        name: String,
        type: String,
        backedUp: Bool,
        placement: SubAccountPlacement? = nil
    ) -> WalletRecord {
        WalletRecord(
            id: id.rawValue,
            name: Self.sanitise(name),
            type: type,
            derivationPath: placement?.derivationPath ?? (type == Self.typeRawKey ? nil : Self.derivationPath),
            mainnetAddress: derived.mainnetAddress,
            testnetAddress: derived.testnetAddress,
            mnemonicBackedUp: backedUp,
            createdAt: now(),
            parentWalletId: placement?.parent.id,
            accountIndex: placement?.accountIndex ?? 0
        )
    }

    /// Moves an undecodable `wallet.json` aside before a new record is
    /// written. If it cannot be moved, nothing may be written over it, so
    /// that is ``WalletCreationError/metadataStorageFailed``.
    private func setAsideUndecodableRecordIfAny() throws {
        guard walletStore.hasUndecodableRecord else { return }
        do {
            try walletStore.setAsideUndecodableRecord()
        } catch {
            throw WalletCreationError.metadataStorageFailed
        }
    }

    private func storeKeys(_ derived: Derived, for id: WalletKeyID) async throws {
        let bundle = WalletKeyBundle(privateKeyHex: derived.privateKeyHex, mnemonic: derived.mnemonic)
        do {
            try await keyStore.store(bundle, for: id)
        } catch let error as WalletKeyStoreError {
            throw WalletCreationError.keyStorageFailed(error)
        }
    }

    // MARK: - Derivation

    /// Everything derivation produces that is safe to hand back to the main
    /// actor: `Sendable` values only, with the key bytes already gone.
    struct Derived: Sendable {
        let privateKeyHex: String
        let mnemonic: String?
        let mainnetAddress: String
        let testnetAddress: String
    }

    /// Phrase to seed to key to addresses, off the main actor.
    ///
    /// The seed and the private-key buffers are zeroed before this returns.
    /// What survives is the hex string and the phrase, and those are Swift
    /// `String`s: their storage is owned by the standard library, copy-on-write,
    /// and has no supported way to be wiped, so they live until they are
    /// released and the memory is reused. The same limitation `WalletKeyStore`
    /// documents. They are handed straight to the store, which encrypts them,
    /// and are never cached.
    ///
    /// `accountIndex` is the BIP-44 account in `m/44'/309'/N'/0/0`; 0 is a
    /// wallet's own key. `storingPhrase` is whether the result carries the
    /// phrase for the key bundle: an account (N above 0) stores its private
    /// key only, because the phrase belongs to its parent.
    nonisolated static func derive(words: [String], accountIndex: Int = 0, storingPhrase: Bool = true) async -> Derived {
        let seed = Bip39.shared.toSeed(words: words, passphrase: "")
        defer { seed.zeroOut() }
        let privateKey = Bip32.shared.deriveCkbPrivateKey(
            seed: seed,
            // Callers check the range first (``isValidAccountIndex(_:)``); the
            // clamp only keeps a stray value from trapping.
            accountIndex: Int32(clamping: accountIndex),
            chainIndex: 0,
            addressIndex: 0
        )
        defer { privateKey.zeroOut() }
        return describe(privateKey: privateKey, mnemonic: storingPhrase ? words : nil)
    }

    /// The lock args of accounts 1 through ``AccountDiscoveryPlan/candidateWindow``
    /// for `words`, off the main actor. One seed, one key at a time, each key
    /// and the seed zeroed before this returns; only the public args leave.
    nonisolated static func discoveryCandidates(words: [String]) async -> [DiscoveryCandidate] {
        let seed = Bip39.shared.toSeed(words: words, passphrase: "")
        defer { seed.zeroOut() }
        var result: [DiscoveryCandidate] = []
        for index in 1...AccountDiscoveryPlan.candidateWindow {
            let privateKey = Bip32.shared.deriveCkbPrivateKey(
                seed: seed,
                accountIndex: Int32(index),
                chainIndex: 0,
                addressIndex: 0
            )
            let args = WalletDerivation.shared.walletInfo(privateKey: privateKey).script.args
            privateKey.zeroOut()
            result.append(DiscoveryCandidate(accountIndex: index, scriptArgs: args))
        }
        return result
    }

    /// Shared tail of both derivations.
    ///
    /// The hex encoding comes from the shared `WalletDerivation` rather than
    /// from a Swift formatter, so the stored bundle is byte-identical to the
    /// one Android writes for the same key.
    private nonisolated static func describe(privateKey: KotlinByteArray, mnemonic: [String]?) -> Derived {
        let info = WalletDerivation.shared.walletInfo(privateKey: privateKey)
        let bundle = WalletDerivation.shared.encodePlaintextBundle(privateKey: privateKey, mnemonic: mnemonic)
        return Derived(
            privateKeyHex: bundle.privateKeyHex,
            mnemonic: bundle.mnemonic,
            mainnetAddress: info.mainnetAddress,
            testnetAddress: info.testnetAddress
        )
    }

    // MARK: - Input handling

    /// The BIP-39 English wordlist as a set, for the import screen's per-word
    /// check. Built once from the shared core rather than shipped again in
    /// Swift, so the two platforms cannot disagree about what a word is.
    ///
    /// Main-actor isolated because it is only ever read while laying out the
    /// import screen, and that keeps the one-time build off any other thread.
    @MainActor
    static let wordlist: Set<String> = Set(Bip39.shared.WORDLIST)

    /// Whether `word`, already normalised, is on the BIP-39 English list.
    @MainActor
    static func isWord(_ word: String) -> Bool {
        wordlist.contains(word)
    }

    /// The first entry in `words` that is filled in but not a BIP-39 word.
    ///
    /// The import screen points at it and refuses to submit while it is there.
    /// A word the list does not contain and a phrase whose checksum does not
    /// add up are different mistakes with different fixes, and only the first
    /// can be attributed to a particular word, so it is worth saying which.
    /// Empty entries are not reported: the user has simply not finished.
    @MainActor
    static func offListWordIndex(in words: [String]) -> Int? {
        normalise(words).firstIndex { !$0.isEmpty && !isWord($0) }
    }

    /// Trim and lowercase every word, matching Android's `AddWalletViewModel`.
    static func normalise(_ words: [String]) -> [String] {
        words.map { $0.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
    }

    /// Splits pasted text on any whitespace, the way Android's `pasteMnemonic`
    /// does, so a phrase copied with newlines or double spaces still fills in.
    static func splitPhrase(_ text: String) -> [String] {
        normalise(text.split(whereSeparator: { $0.isWhitespace }).map(String.init))
            .filter { !$0.isEmpty }
    }

    private static func sanitise(_ name: String) -> String {
        let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? defaultName : trimmed
    }

    /// Order of the secp256k1 group, big-endian. A private key must be below it
    /// and non-zero.
    private static let curveOrder: [UInt8] = [
        0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF,
        0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFE,
        0xBA, 0xAE, 0xDC, 0xE6, 0xAF, 0x48, 0xA0, 0x3B,
        0xBF, 0xD2, 0x5E, 0x8C, 0xD0, 0x36, 0x41, 0x41,
    ]

    /// Decodes `hex` into a private key, or `nil` if it is not one.
    ///
    /// The range check is done here rather than by catching a failure out of
    /// the shared core: `WalletDerivation.publicKey` is not exported with an
    /// `NSError` out-parameter, so the Kotlin `IllegalArgumentException` an
    /// invalid scalar raises would terminate the process instead of reaching a
    /// Swift `catch`. Screening the two values libsecp256k1 rejects (zero, and
    /// at or above the group order) keeps every reachable input valid by the
    /// time it crosses the bridge. It is a plain unsigned byte compare, the
    /// same one `Bip32.isValidPrivateScalar` makes on the Kotlin side.
    static func decodePrivateKey(_ hex: String) -> [UInt8]? {
        var digits = Substring(hex.trimmingCharacters(in: .whitespacesAndNewlines))
        if digits.hasPrefix("0x") || digits.hasPrefix("0X") {
            digits = digits.dropFirst(2)
        }
        guard digits.count == 64 else { return nil }

        // Every character is checked before any of it is decoded. Swift's
        // `UInt8(_:radix:)` is an integer parser, not a hex-pair reader: it
        // accepts a leading sign, so a pasted "+f" repeated 32 times would
        // otherwise pass the length check and silently import as 0x0f0f…,
        // which is a different wallet from the one the user meant.
        var bytes = [UInt8]()
        bytes.reserveCapacity(32)
        var high: UInt8?
        for character in digits {
            // ASCII as well as hex: `hexDigitValue` also answers for fullwidth
            // and other Unicode digit forms, and a private key is written in
            // 0-9 a-f A-F or it is not a private key.
            guard character.isASCII, let nibble = character.hexDigitValue else { return nil }
            if let first = high {
                bytes.append(first << 4 | UInt8(nibble))
                high = nil
            } else {
                high = UInt8(nibble)
            }
        }
        guard high == nil, bytes.count == 32 else { return nil }

        guard bytes.contains(where: { $0 != 0 }) else { return nil }
        for (value, limit) in zip(bytes, curveOrder) where value != limit {
            return value < limit ? bytes : nil
        }
        return nil // exactly the group order, which is not a valid scalar either
    }
}

extension Array where Element == UInt8 {
    /// Overwrites this buffer in place. Named apart from the `Data` and
    /// `KotlinByteArray` helpers so the call site says which buffer it means.
    mutating func wipe() {
        withUnsafeMutableBytes { raw in
            guard let base = raw.baseAddress, raw.count > 0 else { return }
            memset_s(base, raw.count, 0, raw.count)
        }
    }
}
