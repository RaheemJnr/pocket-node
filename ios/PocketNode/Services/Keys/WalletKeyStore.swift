import CryptoKit
import Foundation
import os
import Security

/// Why reading or writing the wallet failed. Every case is terminal for the
/// operation: the store never falls back to a weaker path.
enum WalletKeyStoreError: Error, Equatable {
    /// No wallet is stored.
    case notFound
    /// The user failed to authenticate, or biometry is locked out. The wallet is
    /// intact; another attempt can succeed.
    case authenticationFailed
    /// The user dismissed the prompt. Distinct from `.authenticationFailed` so
    /// callers can stay silent instead of showing an error.
    case authenticationCancelled
    /// The system or the app cancelled the prompt, not the user. Callers say
    /// so (``AuthCopy/interrupted``) instead of going quiet.
    case authenticationInterrupted
    /// A wallet is stored but the wrapping key that protects it is absent, so it
    /// can never be decrypted again. Seen if the key is ever lost while the
    /// envelope survives, for example a Keychain restore that dropped the Secure
    /// Enclave key. Recovery means restoring from the mnemonic, so this must
    /// never be confused with `.notFound` (nothing to restore) or
    /// `.authenticationFailed` (worth another attempt).
    case keyInvalidated
    /// The envelope is malformed, the ciphertext did not authenticate, or the
    /// decrypted bytes are not a bundle. Tampering and truncation both land here.
    case corrupt
    /// The wrapping key is there and the ECIES decrypt refused the wrapped
    /// data key twice in a row (``KeyWrapperError/decryptionFailed(_:)``):
    /// most likely not the key that wrapped it, but a refusal that may not
    /// repeat, so it never counts as structural.
    case keyRefused
    /// ``WalletKeyStore/replaceUnusableKeys(for:with:allowingSuspended:)``
    /// was asked to replace key material that is not confirmed unusable:
    /// absent, still usable, or a Keychain that could not be read. Also a
    /// ``WalletKeyStore/delete(walletID:)`` of a wallet still on the legacy
    /// key. Nothing was written.
    case notReplaceable
    /// The Keychain refused an operation.
    case keychain(OSStatus)
    /// The Secure Enclave refused an operation for a reason that is neither
    /// authentication nor corruption.
    case wrapping(String)
    /// A new wallet's keys cannot be stored while the legacy envelope is
    /// still waiting to be adopted by the existing wallet
    /// (``WalletKeyStore/migrateLegacyKeysIfNeeded(metadata:)``). Retryable.
    case migrationPending
    /// The id's slot already holds an envelope. Nothing was written.
    case slotOccupied
    /// The reinstall wipe (``InstallMarker``) has not completed, so nothing
    /// may be created or adopted yet. Retryable on a later launch.
    case installCleanupPending
    /// The reinstall check found a fresh install but could not write its
    /// setup file although protected data is available (a full disk, most
    /// likely). Retryable once storage is freed.
    case installSetupUnwritable
    /// ``WalletKeyStore/eraseAllKeyMaterial()`` deleted what it could, but
    /// an envelope account still reads back (or the read back was refused).
    /// The erase stops there; nothing after it may run.
    case keysRemain
}

extension WalletKeyStoreError {
    /// Whether this failure, from decrypting the envelope, proves the keys
    /// will never decrypt on this device. An allowlist:
    /// - ``keyInvalidated``: the wrapping key is confirmed absent
    ///   (`errSecItemNotFound` while the envelope exists).
    /// - ``keyRefused``: the ECIES decrypt refused the wrapped data key twice
    ///   (``KeyWrapperError/decryptionFailed(_:)``). Proof enough to retire
    ///   the envelope as ``WalletKeyEnvelope/RetireReason/keyRefused``, which
    ///   only ever offers a retry or the wallet's own phrase.
    /// - ``corrupt``: the envelope does not parse, or the data key came out
    ///   but the AES-GCM box did not authenticate or the bundle did not
    ///   decode.
    ///
    /// Nothing else is proof: no other Keychain status, no error from
    /// another domain (CryptoTokenKit, say), no `LAError`, no cancellation,
    /// no refused interaction. Those are worth another try.
    var provesKeysUnusable: Bool {
        switch self {
        case .keyInvalidated, .corrupt, .keyRefused:
            return true
        case .notFound, .authenticationFailed, .authenticationCancelled, .authenticationInterrupted, .notReplaceable, .keychain, .wrapping,
             .migrationPending, .slotOccupied, .installCleanupPending, .installSetupUnwritable, .keysRemain:
            return false
        }
    }
}

/// Whether the wallet's key envelope is in the Keychain.
enum KeyMaterialPresence: Equatable, Sendable {
    case present
    /// The Keychain was readable and holds no envelope.
    case absent
    /// The Keychain could not be read, so nothing is known either way.
    case unknown
}

/// What a prompt-free look at the stored key material says about it.
///
/// Read by ``WalletKeyStore/keyHealth(for:)`` without decrypting or signing
/// anything, so it never asks for Face ID, Touch ID or the passcode, and
/// only from what is stored: the envelope records its wrapping key's label,
/// so a different key under the same tag reads as ``invalidated`` at once;
/// and a decrypt that proves the keys unusable
/// (``WalletKeyStoreError/provesKeysUnusable``) retires the envelope in
/// place with its reason, so that proof reads from storage, across
/// launches, with the original data kept: ``invalidated`` for a structural
/// proof, ``suspended`` for a decrypt refusal that may not repeat.
enum KeyHealth: Equatable, Sendable {
    /// The envelope is there and parses, and its Secure Enclave wrapping key
    /// is there too.
    case usable
    /// The Keychain answered and holds no envelope.
    case absent
    /// The envelope is there but can never be decrypted again: its wrapping
    /// key is confirmed gone or is not the key it was made with, the
    /// envelope does not parse, or it was retired (a decrypt proved it
    /// unusable, or a replacement is under way).
    case invalidated
    /// The envelope was retired after a decrypt refusal that may not repeat
    /// (or for no recorded reason), and its wrapping key is present with a
    /// readable label. Restorable with the wallet's own phrase, or by a
    /// decrypt that works (which binds it back), but never enough to replace
    /// the keys with no record to check a phrase against.
    case suspended
    /// The Keychain refused a lookup (for example before the first device
    /// unlock), so nothing is known either way. Never treated as absent or
    /// invalidated.
    case unknown
}

/// The wallets' key material at rest.
///
/// Layout, mirroring the Android Keystore V2 design:
/// 1. The bundle JSON is encrypted with AES-256-GCM under a random 32-byte data
///    key, with a fresh 12-byte nonce per write.
/// 2. The data key is wrapped by a Secure Enclave P-256 key. Unwrapping it is
///    what asks for Face ID, Touch ID or the device passcode.
/// 3. Both halves go into one ``WalletKeyEnvelope`` written as a single Keychain
///    item, so a write either lands whole or not at all.
///
/// Nothing in the Keychain is usable without the Enclave, and the Enclave key
/// cannot be exported, so a Keychain dump off the device yields nothing.
///
/// One slot per wallet, addressed by its ``WalletKeyID``: the envelope at
/// `wallet.envelope.<id>` under a Secure Enclave key of its own at
/// `<legacy tag>.wallet.<id>`. A device from before per-wallet keys has one
/// envelope at `wallet.envelope` under the legacy tag; the migration
/// (``migrateLegacyKeysIfNeeded(metadata:)``) adopts it for the first wallet
/// as `wallet.envelope.adopted.<id>`, still under the legacy tag, and the
/// wallet moves to its own tag on its next key replacement. Every read goes
/// through ``KeySlotRouter``, which tolerates every intermediate state.
///
/// An actor because two callers must not interleave a write with a read, and the
/// Keychain and Enclave calls block; they have no business on the main actor.
/// The migration is synchronous inside it, so no load, rebind or retire can
/// interleave with a migration step.
actor WalletKeyStore {
    private let keychain: any KeyValueStoring
    private let wrappers: any KeyWrapperProviding
    private let installClearance: @Sendable () -> InstallClearance
    /// How many wallets `wallet.json` lists (``WalletStore/listedWallets(at:)``),
    /// asked before every route: the legacy envelope only routes beside a
    /// list of at most one wallet (``KeySlotRouter``, rule 3).
    private let listedWallets: @Sendable () -> WalletStore.ListedWallets
    private var lastMigrationOutcome: LegacyKeyMigration.Outcome?
    private static let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "WalletKeyStore")

    /// The points in ``replaceUnusableKeys(for:with:allowingSuspended:)``
    /// where a test can make the process "die": the replacement stops there
    /// with no rollback. `retired`, `oldKeyDeleted` and `wrapped` are the
    /// in-place replacement of a per-wallet slot; `oldKeyDeleted`,
    /// `freshKeyWrapped` and `perWalletCommitted` the write-then-swap away
    /// from a legacy-tag slot.
    enum ReplacementStep: Sendable {
        case retired
        case oldKeyDeleted
        case wrapped
        case freshKeyWrapped
        case perWalletCommitted
    }

    /// The points in ``migrateLegacyKeysIfNeeded(metadata:)`` where a test
    /// can make the process "die", each right after one Keychain operation.
    enum MigrationStep: Sendable {
        case copied
        case verified
        case legacyDeleted
        case foreignDeleted
        case adoptedDeleted
    }

    #if DEBUG
    struct SimulatedKill: Error {}

    private var killAfter: ReplacementStep?
    private var migrationKillAfter: MigrationStep?

    /// Test hook: the next replacement stops after `step`, as a killed
    /// process would. Compiled out of release builds.
    func simulateKill(after step: ReplacementStep?) {
        killAfter = step
    }

    /// Test hook: the next migration pass stops after `step`, as a killed
    /// process would, and reports ``LegacyKeyMigration/Outcome/waiting(_:)``.
    /// Compiled out of release builds.
    func simulateMigrationKill(after step: MigrationStep?) {
        migrationKillAfter = step
    }
    #endif

    /// - Parameter installClearance: whether the reinstall wipe has
    ///   completed, finishing it first if it has not
    ///   (``InstallMarker/ensureCleared(keychain:wrappers:)``). Asked inside
    ///   the actor before every guard that depends on it, so a wipe the
    ///   launch had to defer (a locked Keychain) is retried in the same
    ///   process once the Keychain answers. Until it is
    ///   ``InstallClearance/cleared`` nothing is stored and nothing is
    ///   adopted, so stale items from a previous install never become a
    ///   wallet and a new wallet is never wiped by a later launch.
    /// - Parameter listedWallets: how many wallets `wallet.json` lists. The
    ///   app passes ``WalletStore/listedWallets(at:)`` over the real file.
    ///   The default (no list) routes exactly as a single-wallet device always
    ///   has, and leaves the restore beside unmatched keys open.
    init(
        keychain: any KeyValueStoring = KeychainStore(),
        wrappers: any KeyWrapperProviding = SecureEnclaveKeyWrapperProvider(),
        installClearance: @escaping @Sendable () -> InstallClearance,
        listedWallets: @escaping @Sendable () -> WalletStore.ListedWallets = { .none }
    ) {
        self.keychain = keychain
        self.wrappers = wrappers
        self.installClearance = installClearance
        self.listedWallets = listedWallets
    }

    /// The same with a yes/no answer: false is ``InstallClearance/pending``.
    init(
        keychain: any KeyValueStoring = KeychainStore(),
        wrappers: any KeyWrapperProviding = SecureEnclaveKeyWrapperProvider(),
        ensureInstallCleared: @escaping @Sendable () -> Bool = { true },
        listedWallets: @escaping @Sendable () -> WalletStore.ListedWallets = { .none }
    ) {
        self.init(
            keychain: keychain,
            wrappers: wrappers,
            installClearance: { ensureInstallCleared() ? .cleared : .pending },
            listedWallets: listedWallets
        )
    }

    /// Whether the legacy envelope may route for an id with no envelope of
    /// its own: only beside no list or a one-wallet list. A list of several
    /// wallets, or one whose size is unknown, is false.
    private var legacyMayRoute: Bool {
        switch listedWallets() {
        case .none, .one: return true
        case .many, .unknown: return false
        }
    }

    /// Throws the refusal that says why, unless the install is cleared.
    private func requireInstallCleared() throws {
        switch installClearance() {
        case .cleared:
            return
        case .pending:
            throw WalletKeyStoreError.installCleanupPending
        case .setupFilesUnwritable:
            throw WalletKeyStoreError.installSetupUnwritable
        }
    }

    // MARK: - Presence

    /// Whether any wallet's keys are stored. Checks only that some envelope
    /// account exists, so it never prompts. A refused lookup reads as false.
    var hasAnyWallet: Bool {
        anyEnvelopePresence == .present
    }

    /// Whether any envelope is stored, keeping a lookup the Keychain refused
    /// apart from a confirmed absence. ``hasAnyWallet`` folds both into false,
    /// which is right for "may a new wallet be created" but not for "have this
    /// wallet's keys gone missing": a launch before the first device unlock
    /// cannot read the Keychain, and that must not be mistaken for a wallet
    /// whose keys were left behind by a backup restore. Never prompts.
    var anyEnvelopePresence: KeyMaterialPresence {
        WalletKeyAccount.anyEnvelopePresence(in: keychain)
    }

    /// Who the stored keys belong to, for the paths with no record to name a
    /// wallet. Never prompts.
    func soleOwner() -> SoleKeyOwner {
        KeySlotRouter.soleOwner(inventory())
    }

    /// Whether the reinstall wipe has completed, finishing it first if it can
    /// now. The paths that write keys or a record from keys already stored
    /// refuse until it has.
    var isInstallCleared: Bool {
        installClearance() == .cleared
    }

    /// ``isInstallCleared`` with the reason, for a caller that tells the
    /// user why it cannot go ahead.
    var installClearanceState: InstallClearance {
        installClearance()
    }

    /// Keys with no record that no single wallet provably owns (the legacy
    /// envelope beside another envelope, or several wallets' envelopes),
    /// which only installing an older build over a newer one leaves. The
    /// one way forward is a phrase restore under a new id
    /// (``storeBesideUnmatchedKeys(_:for:)``); nothing here is ever deleted.
    func hasUnmatchedKeys() -> Bool {
        KeySlotRouter.hasUnmatchedKeys(inventory())
    }

    /// ``hasUnmatchedKeys()``, keeping an inventory the Keychain refused
    /// (nil) apart from a confirmed answer, for a caller that must only act
    /// on one: the unmatched-keys restore leaves its screen only once the
    /// state is confirmed resolved.
    func unmatchedKeysState() -> Bool? {
        let inventory = inventory()
        guard case .present = inventory else { return nil }
        return KeySlotRouter.hasUnmatchedKeys(inventory)
    }

    /// Whether `id` still routes to an envelope holding exactly `envelope`.
    /// For a caller that opened `envelope` (``loadWithEnvelope(for:reason:)``)
    /// and awaited since, before it records anything about `id`: a migration
    /// pass may have moved the keys meanwhile. Never prompts.
    func routes(_ id: WalletKeyID, toEnvelope envelope: Data) -> Bool {
        guard case .slot(let slot) = route(for: id),
              let current = try? keychain.get(account: slot.account)
        else { return false }
        return current == envelope
    }

    // MARK: - Health

    /// ``keyHealth(for:)`` for the paths with no record: absent with no
    /// envelope at all, the sole owner's health, the legacy envelope's while
    /// nothing has adopted it, and unknown when the owner cannot be told.
    var soleKeyHealth: KeyHealth {
        let inventory = inventory()
        switch KeySlotRouter.soleOwner(inventory) {
        case .none:
            return .absent
        case .wallet(let id):
            guard case .slot(let slot) = KeySlotRouter.route(for: id, inventory: inventory, legacyMayRoute: legacyMayRoute)
            else { return .unknown }
            return health(of: slot)
        case .legacyUnadopted:
            return health(account: WalletKeyAccount.legacyEnvelope, wrapper: legacyWrapper)
        case .ambiguous, .unknown:
            return .unknown
        }
    }

    /// The state of wallet `id`'s key material, without a prompt: the
    /// envelope its route names is read as plain Keychain data (it carries
    /// no access control of its own) and only parsed, and the wrapping key's
    /// label is read as an attribute (``KeyWrapping/keyLabel``), never used.
    /// Any Keychain status other than success or not found, and an inventory
    /// that cannot be read, is ``KeyHealth/unknown``.
    ///
    /// | envelope | wrapping key | health |
    /// |---|---|---|
    /// | none | any | absent |
    /// | does not parse | any | invalidated |
    /// | version 2, label L | label L | usable |
    /// | version 2, label L | another real label | invalidated |
    /// | retired, structural reason | present | invalidated |
    /// | retired, key refused or no recorded reason | present | suspended |
    /// | version 1 (no label) | present | usable |
    /// | any that parses | absent | invalidated |
    /// | any that parses | lookup refused | unknown |
    func keyHealth(for id: WalletKeyID) -> KeyHealth {
        guard case .slot(let slot) = route(for: id) else { return .unknown }
        return health(of: slot)
    }

    private func health(of slot: KeySlot) -> KeyHealth {
        health(account: slot.account, wrapper: wrapper(for: slot))
    }

    private func health(account: String, wrapper: any KeyWrapping) -> KeyHealth {
        let stored: Data?
        do {
            stored = try keychain.get(account: account)
        } catch {
            return .unknown
        }
        guard let stored else { return .absent }
        guard let envelope = try? WalletKeyEnvelope.decode(stored) else { return .invalidated }
        switch wrapper.keyLabel {
        case .absent:
            return .invalidated
        case .unknown:
            // A version 1 envelope only ever asked whether the key exists,
            // and a key with no readable label still exists.
            guard envelope.keyLabel == nil, wrapper.keyPresence == .present else { return .unknown }
            return .usable
        case .label(let label):
            guard let recorded = envelope.keyLabel else { return .usable }
            if recorded == label { return .usable }
            switch WalletKeyEnvelope.retireReason(of: recorded) {
            case .structural:
                return .invalidated
            case .keyRefused, .unspecified:
                return .suspended
            case nil:
                return .invalidated
            }
        }
    }

    // MARK: - Retiring and rebinding

    /// Retires `envelope` for a caller that decrypted it (through
    /// ``loadWithEnvelope(for:reason:)``) and found the bundle unusable: no
    /// valid private key in it, the same structural proof as a bundle that
    /// does not decode. Compare and retire: nothing happens if the envelope
    /// `id` routes to is no longer the one that failed (the caller awaited in
    /// between). A migration that landed meanwhile moved identical bytes, so
    /// the comparison still holds at the adopted account.
    func retireUnusableBundle(ifStill envelope: Data, for id: WalletKeyID) {
        guard case .slot(let slot) = route(for: id) else { return }
        retire(envelope, reason: .structural, in: slot)
    }

    /// Rewrites `expected` in place under the retired label for `reason`,
    /// keeping its wrapped key and ciphertext, if it is still the envelope
    /// stored in `slot`. Best effort: an envelope that does not parse already
    /// reads as invalidated, and a failed write leaves the state as it was (a
    /// retry, never a replace).
    private func retire(_ expected: Data, reason: WalletKeyEnvelope.RetireReason, in slot: KeySlot) {
        guard let current = try? keychain.get(account: slot.account), current == expected,
              let retired = WalletKeyEnvelope.retired(expected, reason: reason), retired != expected
        else { return }
        try? keychain.set(retired, account: slot.account)
    }

    /// After a successful decrypt: an envelope that does not carry the label
    /// of the key that just opened it (version 1, or one retired by mistake)
    /// is rewritten in place with that label, read prompt-free. Only when the
    /// label reads; on any other answer it is left as it is.
    ///
    /// Returns the envelope as stored afterwards: the rebound bytes if the
    /// write landed, otherwise `stored`, so a caller comparing against the
    /// stored envelope later compares against what is really there.
    private func rebindIfNeeded(_ stored: Data, in slot: KeySlot) -> Data {
        guard let decoded = try? WalletKeyEnvelope.decode(stored),
              case .label(let current) = wrapper(for: slot).keyLabel,
              decoded.keyLabel != current
        else { return stored }
        let rebound = WalletKeyEnvelope.encode(
            wrappedDataKey: decoded.wrappedDataKey,
            ciphertext: decoded.ciphertext,
            keyLabel: current
        )
        do {
            try keychain.set(rebound, account: slot.account)
            return rebound
        } catch {
            return stored
        }
    }

    // MARK: - Replacing unusable keys

    /// Replaces wallet `id`'s key material, which ``keyHealth(for:)``
    /// confirms is ``KeyHealth/invalidated``, with `bundle`, under a fresh
    /// wrapping key at `id`'s own per-wallet tag.
    ///
    /// Only on structural invalidation (key absent, a real label mismatch, a
    /// structural retirement, or an envelope that does not parse), re-checked
    /// here inside the actor. `allowingSuspended` also accepts
    /// ``KeyHealth/suspended``, and only the restore for a known wallet
    /// passes it, after its phrase has derived that wallet's addresses: the
    /// import with no record never does.
    ///
    /// **A per-wallet slot** is replaced in place, and the order keeps an
    /// envelope in the Keychain at every step, so a process killed at any
    /// point leaves a state that reads as invalidated, never as a usable
    /// pair that cannot decrypt:
    /// 1. The old envelope is retired in place: rewritten with
    ///    ``WalletKeyEnvelope/retiredKeyLabel``, which matches no key. (An
    ///    envelope that does not parse is left as it is; it already reads as
    ///    invalidated.)
    /// 2. The old wrapping key at the wallet's tag is deleted. It can decrypt
    ///    nothing, and a second key under the same tag would make every later
    ///    lookup ambiguous.
    /// 3. A fresh key is created and wraps the new data key.
    /// 4. The new envelope, carrying the fresh key's label, overwrites the
    ///    retired one in a single Keychain update.
    ///
    /// Stopping after 1, 2 or 3 leaves the retired (or unparseable) envelope,
    /// so the restore is offered again: a structural state is retired as
    /// structural and reads as invalidated whatever key is under the tag; a
    /// suspended one keeps its key-refused (or unrecorded) reason and reads
    /// as suspended while a key is present, invalidated once it is gone. A
    /// failed write at 4 deletes the fresh key as well, best effort; the
    /// retired envelope reads the same way even if that delete fails.
    ///
    /// **A legacy-tag slot** (`wallet.envelope` or the adopted envelope) is
    /// replaced by write-then-swap, with the old pair untouched until the
    /// commit:
    /// 1. Any stray key at the wallet's per-wallet tag is deleted (no
    ///    per-wallet envelope exists, so it wraps nothing).
    /// 2. A fresh key there wraps the new data key.
    /// 3. `wallet.envelope.<id>` is written: the commit. A failed write
    ///    deletes the fresh key.
    /// 4. Best effort: the legacy envelope and the adopted one are deleted,
    ///    then the legacy-tag key once no legacy or adopted envelope remains.
    ///
    /// Stopping before 3 leaves the old slot routed and still unusable, so the
    /// restore is offered again; after 3, the per-wallet envelope wins the
    /// route and the migration clears the leftovers.
    func replaceUnusableKeys(for id: WalletKeyID, with bundle: WalletKeyBundle, allowingSuspended: Bool = false) throws {
        // Keys a previous install left behind are not this install's to
        // replace: the pending wipe would delete the new ones next launch.
        try requireInstallCleared()
        let inventory = inventory()
        guard case .present(let observed) = inventory,
              case .slot(let slot) = KeySlotRouter.route(for: id, inventory: inventory, legacyMayRoute: legacyMayRoute)
        else {
            throw WalletKeyStoreError.notReplaceable
        }
        let health = health(of: slot)
        guard health == .invalidated || (allowingSuspended && health == .suspended) else {
            throw WalletKeyStoreError.notReplaceable
        }

        var dataKey = try Self.randomDataKey()
        defer { dataKey.secureZero() }
        var plaintext = try Self.encode(bundle)
        defer { plaintext.secureZero() }
        let ciphertext = try Self.seal(plaintext, with: dataKey)

        let perWalletAccount = WalletKeyAccount.envelope(for: id)
        let perWalletWrapper = wrappers.wrapper(forTag: wrappers.namespace.perWalletTag(id))

        switch slot.tagKind {
        case .perWallet:
            // A structural state stays structural if the replacement stops
            // part way; a suspended one keeps the reason it already carries.
            if let current = try read(perWalletAccount),
               let retired = WalletKeyEnvelope.retired(current, reason: Self.retireReason(keeping: current, health: health)),
               retired != current {
                do {
                    try keychain.set(retired, account: perWalletAccount)
                } catch {
                    throw Self.map(error)
                }
            }
            try checkpoint(.retired)

        case .legacy:
            // Route rule 2 already sends a wallet with a per-wallet envelope
            // there; this is the confirmation the swap depends on.
            guard !observed.perWallet.contains(id) else { throw WalletKeyStoreError.notReplaceable }
        }

        // The wallet's own tag: the old key of a per-wallet slot, or a stray
        // key with no envelope for a legacy-tag one.
        do {
            try perWalletWrapper.deleteKey()
        } catch {
            throw Self.map(error)
        }
        try checkpoint(.oldKeyDeleted)

        // `wrap` creates the fresh key before it encrypts, so it can fail with
        // the key already made (no public half, encryption refused). Nothing
        // routes to it yet, and it is removed as well, best effort.
        let wrappedDataKey: Data
        do {
            wrappedDataKey = try Self.mapWrapperErrors { try perWalletWrapper.wrap(dataKey) }
        } catch {
            try? perWalletWrapper.deleteKey()
            throw error
        }
        try checkpoint(slot.tagKind == .perWallet ? .wrapped : .freshKeyWrapped)
        let envelope = WalletKeyEnvelope.encode(
            wrappedDataKey: wrappedDataKey,
            ciphertext: ciphertext,
            keyLabel: Self.currentKeyLabel(of: perWalletWrapper)
        )

        do {
            try keychain.set(envelope, account: perWalletAccount)
        } catch {
            try? perWalletWrapper.deleteKey()
            throw Self.map(error)
        }

        guard slot.tagKind == .legacy else { return }
        try checkpoint(.perWalletCommitted)
        removeLegacyPair(of: id, from: observed)
    }

    /// After a legacy-tag slot was swapped for a per-wallet one: the legacy
    /// and adopted envelopes go, then the legacy-tag key once nothing is left
    /// for it to wrap. Best effort; the migration retries whatever is left.
    private func removeLegacyPair(of id: WalletKeyID, from observed: EnvelopeInventory) {
        if observed.legacy {
            try? keychain.delete(account: WalletKeyAccount.legacyEnvelope)
        }
        if observed.adopted.contains(id) {
            try? keychain.delete(account: WalletKeyAccount.adopted(for: id))
        }
        guard case .present(let after) = inventory(),
              !after.malformed, !after.legacy, after.adopted.isEmpty
        else { return }
        try? legacyWrapper.deleteKey()
    }

    private static func retireReason(keeping current: Data, health: KeyHealth) -> WalletKeyEnvelope.RetireReason {
        guard health == .suspended else { return .structural }
        let recorded = (try? WalletKeyEnvelope.decode(current))?.keyLabel
        return WalletKeyEnvelope.retireReason(of: recorded) ?? .keyRefused
    }

    /// Where ``simulateKill(after:)`` stops a replacement. A no-op outside
    /// debug builds.
    private func checkpoint(_ step: ReplacementStep) throws {
        #if DEBUG
        if let killAfter, killAfter == step {
            self.killAfter = nil
            throw SimulatedKill()
        }
        #endif
    }

    /// The label of the key that just wrapped, for the envelope to record.
    /// Nil if it cannot be read, which writes a version 1 envelope (the
    /// existence check) rather than failing the write.
    private static func currentKeyLabel(of wrapper: any KeyWrapping) -> Data? {
        guard case .label(let label) = wrapper.keyLabel else { return nil }
        return label
    }

    // MARK: - Storing a new wallet

    /// Encrypts and stores `bundle` as wallet `id`, under a fresh key at
    /// `id`'s own tag. One Keychain write, so there is no half-stored state to
    /// roll back: either the new envelope is in place or nothing is.
    ///
    /// Refused, with nothing touched, while the reinstall wipe has not
    /// completed (``WalletKeyStoreError/installCleanupPending``), when the
    /// envelope inventory cannot be read (``WalletKeyStoreError/keychain(_:)``,
    /// before any wrapping key is even looked up), while the legacy envelope
    /// waits to be adopted (``WalletKeyStoreError/migrationPending``: a second
    /// wallet can never be created beside it), and when `id`'s own or adopted
    /// envelope exists (``WalletKeyStoreError/slotOccupied``). Other wallets'
    /// slots are never read or written.
    func store(_ bundle: WalletKeyBundle, for id: WalletKeyID) throws {
        try requireInstallCleared()
        let inventory = try readInventory()
        guard !inventory.legacy else { throw WalletKeyStoreError.migrationPending }
        guard !inventory.perWallet.contains(id), !inventory.adopted.contains(id) else {
            throw WalletKeyStoreError.slotOccupied
        }
        try writeNewSlot(bundle, for: id)
    }

    /// ``store(_:for:)`` for a wallet added beside the ones already listed.
    ///
    /// The same guards, with one difference: the legacy envelope may stay
    /// when every id in `listed` already has its own per-wallet envelope. The
    /// legacy envelope then routes for none of them, and once the new wallet
    /// is committed the list holds more than one, so it routes for nothing
    /// (``KeySlotRouter``, rule 3). With a listed wallet still on the legacy
    /// key it is ``WalletKeyStoreError/migrationPending``, as for
    /// ``store(_:for:)``.
    func storeAdditional(_ bundle: WalletKeyBundle, for id: WalletKeyID, listed: Set<WalletKeyID>) throws {
        try requireInstallCleared()
        let inventory = try readInventory()
        if inventory.legacy {
            guard listed.isSubset(of: inventory.perWallet) else { throw WalletKeyStoreError.migrationPending }
        }
        guard !inventory.perWallet.contains(id), !inventory.adopted.contains(id) else {
            throw WalletKeyStoreError.slotOccupied
        }
        try writeNewSlot(bundle, for: id)
    }

    /// Whether `id` has an envelope of its own, without a prompt:
    /// ``KeyMaterialPresence/present`` for `wallet.envelope.<id>` or
    /// `wallet.envelope.adopted.<id>`; ``KeyMaterialPresence/absent`` when
    /// the inventory reads and neither exists; ``KeyMaterialPresence/unknown``
    /// when the lookup was refused, or a malformed account is there and `id`
    /// has no exact account. The legacy envelope never counts: it is not any
    /// one id's.
    func envelopePresence(for id: WalletKeyID) -> KeyMaterialPresence {
        guard case .present(let inventory) = inventory() else { return .unknown }
        if inventory.perWallet.contains(id) || inventory.adopted.contains(id) { return .present }
        return inventory.malformed ? .unknown : .absent
    }

    /// The ids with a per-wallet or adopted envelope that are not in `ids`,
    /// or nil when the inventory cannot be read. Prompt-free and for
    /// reporting only: keys with no record beside a list are never deleted.
    func unlistedKeyIDs(listedOrPending ids: Set<WalletKeyID>) -> Set<WalletKeyID>? {
        guard case .present(let inventory) = inventory() else { return nil }
        return inventory.perWallet.union(inventory.adopted).subtracting(ids)
    }

    /// Erases every wallet's key material on this device, for Forgot PIN.
    ///
    /// In one actor-synchronous run, so no load, retire or migration step
    /// can interleave:
    /// 1. every item of the key service goes (`deleteAll`);
    /// 2. the Secure Enclave keys go: the legacy-tag key and every owned
    ///    per-wallet tag (``KeyMaterialSweep``). The tag list is asked for
    ///    twice before it is given up on; a stray Enclave key with no
    ///    envelope decrypts nothing;
    /// 3. the account list must read back empty, else
    ///    ``WalletKeyStoreError/keysRemain``.
    ///
    /// Not gated on the reinstall check: erasing is never unsafe.
    func eraseAllKeyMaterial() throws {
        do {
            try keychain.deleteAll()
        } catch {
            throw Self.map(error)
        }
        let tags = (try? wrappers.storedTags()) ?? (try? wrappers.storedTags())
        if tags == nil {
            Self.logger.error("eraseAllKeyMaterial: the Secure Enclave tag list was refused; only the legacy key is removed")
        }
        KeyMaterialSweep.deleteOwnedKeys(wrappers: wrappers, tags: tags ?? [])
        guard let remaining = try? keychain.accounts(), remaining.isEmpty else {
            throw WalletKeyStoreError.keysRemain
        }
        lastMigrationOutcome = nil
    }

    /// ``store(_:for:)`` for the one state where a legacy envelope may stay
    /// beside a new wallet: keys with no record that no wallet provably owns
    /// (``hasUnmatchedKeys()``). The recovery phrase's keys go to a new id's
    /// own slot; the legacy, per-wallet and adopted envelopes already there
    /// are left exactly as they are, as leftovers. Refused (``WalletKeyStoreError/notReplaceable``)
    /// in any other state, where ``store(_:for:)`` is the only way in.
    func storeBesideUnmatchedKeys(_ bundle: WalletKeyBundle, for id: WalletKeyID) throws {
        try requireInstallCleared()
        // Only with no wallet list at all: keys with no record beside a list
        // are reported, never restored over here. Its one caller already
        // requires no metadata; this is the second barrier.
        guard listedWallets() == .none else { throw WalletKeyStoreError.notReplaceable }
        // A malformed account is one of the unmatched states; it stays
        // exactly where it is, like every other leftover.
        let inventory = try readInventoryAllowingMalformed()
        guard KeySlotRouter.hasUnmatchedKeys(.present(inventory)) else {
            throw WalletKeyStoreError.notReplaceable
        }
        guard !inventory.perWallet.contains(id), !inventory.adopted.contains(id) else {
            throw WalletKeyStoreError.slotOccupied
        }
        try writeNewSlot(bundle, for: id)
    }

    /// The write both store paths share, once their guards have passed.
    private func writeNewSlot(_ bundle: WalletKeyBundle, for id: WalletKeyID) throws {
        // With no envelope at `id`, a key under its tag belongs to nothing
        // (left over from an earlier wallet, or a write that never landed).
        // The new wallet gets a key of its own rather than inheriting it.
        let wrapper = wrappers.wrapper(forTag: wrappers.namespace.perWalletTag(id))
        do {
            try wrapper.deleteKey()
        } catch {
            throw Self.map(error)
        }

        var dataKey = try Self.randomDataKey()
        defer { dataKey.secureZero() }

        var plaintext = try Self.encode(bundle)
        defer { plaintext.secureZero() }

        let ciphertext = try Self.seal(plaintext, with: dataKey)

        let wrappedDataKey: Data
        do {
            wrappedDataKey = try Self.mapWrapperErrors { try wrapper.wrap(dataKey) }
        } catch {
            try? wrapper.deleteKey()
            throw error
        }
        let envelope = WalletKeyEnvelope.encode(
            wrappedDataKey: wrappedDataKey,
            ciphertext: ciphertext,
            keyLabel: Self.currentKeyLabel(of: wrapper)
        )

        do {
            try keychain.set(envelope, account: WalletKeyAccount.envelope(for: id))
        } catch {
            // No envelope landed, so the fresh key wraps nothing.
            try? wrapper.deleteKey()
            throw Self.map(error)
        }
    }

    // MARK: - Reading

    /// Decrypts and returns wallet `id`'s keys, prompting for biometrics or
    /// the device passcode with `reason` as the system prompt's text.
    ///
    /// A ciphertext or bundle that fails after a good unwrap retires the
    /// envelope as structural, and a repeated decrypt refusal as key refused,
    /// so ``keyHealth(for:)`` reads the proof from storage and the launch gate
    /// offers the restore. An absent key is left to ``keyHealth(for:)``'s live
    /// check. Any other failure changes nothing. A success binds a version 1
    /// (or retired) envelope to the key that just opened it.
    func load(for id: WalletKeyID, reason: String) throws -> WalletKeyBundle {
        try loadWithEnvelope(for: id, reason: reason).bundle
    }

    /// ``load(for:reason:)`` through the biometric context the caller's auth
    /// step evaluated, so the unwrap does not raise a second Face ID prompt.
    func load(for id: WalletKeyID, reason: String, authContext: EvaluatedAuthContext?) throws -> WalletKeyBundle {
        try open(try resolvedSlot(for: id), reason: reason, authContext: authContext).bundle
    }

    /// ``load(for:reason:)``, also returning the envelope bytes it opened, for
    /// a caller that may find the bundle unusable and retire exactly that
    /// envelope (``retireUnusableBundle(ifStill:for:)``).
    func loadWithEnvelope(for id: WalletKeyID, reason: String) throws -> (bundle: WalletKeyBundle, envelope: Data) {
        try open(try resolvedSlot(for: id), reason: reason)
    }

    /// Decrypts `id`'s keys from its own exact account only:
    /// `wallet.envelope.<id>`, else `wallet.envelope.adopted.<id>`. Never
    /// through the router's legacy rule, so the legacy envelope, which may be
    /// another wallet's keys, is never read under `id`. For keys with no
    /// record, whose owner nothing else proves. ``WalletKeyStoreError/notFound``
    /// when neither account exists.
    func loadExact(for id: WalletKeyID, reason: String) throws -> WalletKeyBundle {
        let inventory = try readInventoryAllowingMalformed()
        let slot: KeySlot
        if inventory.perWallet.contains(id) {
            slot = KeySlot(account: WalletKeyAccount.envelope(for: id), tagKind: .perWallet, walletID: id)
        } else if inventory.adopted.contains(id) {
            slot = KeySlot(account: WalletKeyAccount.adopted(for: id), tagKind: .legacy, walletID: id)
        } else {
            throw WalletKeyStoreError.notFound
        }
        return try open(slot, reason: reason).bundle
    }

    /// Whether the legacy envelope (`wallet.envelope`) is there, prompt-free.
    /// ``KeyMaterialPresence/unknown`` when the inventory cannot be read or
    /// holds an account this build cannot parse.
    var legacyEnvelopePresence: KeyMaterialPresence {
        guard case .present(let inventory) = inventory(), !inventory.malformed else { return .unknown }
        return inventory.legacy ? .present : .absent
    }

    private func open(_ slot: KeySlot, reason: String, authContext: EvaluatedAuthContext? = nil) throws -> (bundle: WalletKeyBundle, envelope: Data) {
        guard let stored = try read(slot.account) else {
            throw WalletKeyStoreError.notFound
        }
        let bundle: WalletKeyBundle
        do {
            bundle = try decrypt(stored, with: wrapper(for: slot), reason: reason, authContext: authContext)
        } catch let error as WalletKeyStoreError {
            // Only what a stored mark adds anything to is retired. An absent
            // key (`keyInvalidated`) is not: ``keyHealth(for:)`` already
            // reads a key that is really gone as invalidated, live, and a
            // lookup that missed once must not mark a working key's envelope
            // for good.
            switch error {
            case .corrupt:
                retire(stored, reason: .structural, in: slot)
            case .keyRefused:
                retire(stored, reason: .keyRefused, in: slot)
            default:
                break
            }
            throw error
        }
        let current = rebindIfNeeded(stored, in: slot)
        return (bundle, current)
    }

    private func decrypt(_ stored: Data, with wrapper: any KeyWrapping, reason: String, authContext: EvaluatedAuthContext? = nil) throws -> WalletKeyBundle {
        let envelope = try WalletKeyEnvelope.decode(stored)

        // The wallet exists, so an absent wrapping key here is a stranded
        // wallet: `map` turns that into `.keyInvalidated`, never `.notFound`.
        var dataKey = try Self.mapWrapperErrors { try wrapper.unwrap(envelope.wrappedDataKey, reason: reason, context: authContext) }
        defer { dataKey.secureZero() }

        var plaintext: Data
        do {
            let box = try AES.GCM.SealedBox(combined: envelope.ciphertext)
            plaintext = try AES.GCM.open(box, using: SymmetricKey(data: dataKey))
        } catch {
            throw WalletKeyStoreError.corrupt
        }
        defer { plaintext.secureZero() }

        do {
            return try JSONDecoder().decode(WalletKeyBundle.self, from: plaintext)
        } catch {
            throw WalletKeyStoreError.corrupt
        }
    }

    // MARK: - Deleting

    /// Removes wallet `id`'s per-wallet envelope and the Enclave key that
    /// protects it.
    ///
    /// The envelope goes first. If the key delete then fails, what is left is
    /// a stray key with no envelope: it decrypts nothing, reads as no wallet,
    /// and the next store at this id deletes it before wrapping. The other
    /// order could leave an envelope whose key is gone, which reads as
    /// invalidated keys. Each step tolerates not found.
    ///
    /// Refused for an inventory that cannot be read, and with
    /// ``WalletKeyStoreError/notReplaceable`` for a wallet still on the legacy
    /// key (`wallet.envelope` or its adopted envelope): the legacy pair is
    /// never deleted through here. Only `id`'s own account and tag are
    /// touched.
    func delete(walletID id: WalletKeyID) throws {
        let slot = try resolvedSlot(for: id)
        guard slot.tagKind == .perWallet else { throw WalletKeyStoreError.notReplaceable }
        do {
            try keychain.delete(account: slot.account)
            try wrapper(for: slot).deleteKey()
        } catch {
            throw Self.map(error)
        }
    }

    /// Deletes a REMOVED wallet's keys: exact accounts only, never routed.
    ///
    /// The order is the wallet's own Secure Enclave key first, then
    /// `wallet.envelope.<id>`, then `wallet.envelope.adopted.<id>`. A run
    /// that stops part way therefore leaves the envelope present, so the
    /// planner (``RemovedWalletPlanner``) tries again instead of orphaning
    /// an Enclave key that no envelope names. `errSecItemNotFound` is
    /// tolerated at every step, so the call is idempotent.
    ///
    /// Never touches `wallet.envelope` or the legacy-tag Secure Enclave key:
    /// they may belong to another wallet, and `LegacyKeyMigration` owns their
    /// cleanup. For an adopted slot only the adopted account goes; the legacy
    /// tag it is wrapped under stays.
    ///
    /// Refused with ``WalletKeyStoreError/notReplaceable``, before any
    /// Keychain call, when `id` is in `mustKeep`: the caller passes the keys
    /// of every listed and pending wallet, read under the write lock, so a
    /// listed wallet's envelope can never be deleted here.
    ///
    /// - Returns: whether `id` still has an envelope afterwards, as
    ///   ``envelopePresence(for:)`` reads it.
    @discardableResult
    func deleteRemovedWalletKeys(_ id: WalletKeyID, mustKeep: Set<WalletKeyID>) throws -> KeyMaterialPresence {
        guard !mustKeep.contains(id) else { throw WalletKeyStoreError.notReplaceable }
        do {
            try wrappers.wrapper(forTag: wrappers.namespace.perWalletTag(id)).deleteKey()
            try keychain.delete(account: WalletKeyAccount.envelope(for: id))
            try keychain.delete(account: WalletKeyAccount.adopted(for: id))
        } catch {
            throw Self.map(error)
        }
        return envelopePresence(for: id)
    }

    // MARK: - Legacy key migration

    /// The most migration steps one pass takes before giving up until the
    /// next trigger. A full adoption is two (copy, delete), plus cleanups.
    private static let migrationStepLimit = 8

    /// Adopts the legacy envelope for the wallet `metadata` names, or cleans
    /// up what an earlier pass, an interrupted replacement or an older build
    /// left behind. See ``LegacyKeyMigration`` for the rules.
    ///
    /// Await-free and prompt-free: one Keychain operation per step,
    /// re-observing before every step, all inside this actor. Safe to call on
    /// every launch, reroute and return to the front: on a migrated or
    /// per-wallet-only device it does nothing, with no writes. A locked
    /// device refuses the lookups and the pass waits; that is never read as
    /// absent keys.
    @discardableResult
    func migrateLegacyKeysIfNeeded(metadata: LegacyKeyMigration.Metadata) -> LegacyKeyMigration.Outcome {
        let outcome = runMigration(metadata: metadata)
        lastMigrationOutcome = outcome
        return outcome
    }

    private func runMigration(metadata: LegacyKeyMigration.Metadata) -> LegacyKeyMigration.Outcome {
        var minted: WalletKeyID?
        var adoptedBy: WalletKeyID?
        var changed = false

        for _ in 0..<Self.migrationStepLimit {
            let (observed, observedTarget) = observeMigration(metadata: metadata, minted: minted)
            var target = observedTarget
            var step = LegacyKeyMigration.nextStep(observed, target: target)
            if step == .mintTarget {
                // Kept for this pass only. If the copy does not land, nothing
                // records it and the next pass mints again; once it lands,
                // the adopted account's name is the record.
                let fresh = WalletKeyID.random()
                minted = fresh
                target = fresh
                step = LegacyKeyMigration.nextStep(observed, target: fresh)
            }

            switch step {
            case .nothingToDo:
                guard changed else { return .notNeeded }
                return adoptedBy.map { .migrated($0) } ?? .cleaned
            case .wait(let reason):
                return .waiting(reason)
            case .mintTarget:
                return .waiting(.ambiguous)
            case .copyLegacy(let id):
                guard case .present(let legacy) = observed.legacyBytes else { return .waiting(.unreadable) }
                let account = WalletKeyAccount.adopted(for: id)
                do {
                    try keychain.set(legacy, account: account)
                } catch {
                    return .waiting(.unreadable)
                }
                changed = true
                if migrationKilled(after: .copied) { return .waiting(.unreadable) }
                guard let readBack = try? keychain.get(account: account), readBack == legacy else {
                    return .waiting(.unreadable)
                }
                if migrationKilled(after: .verified) { return .waiting(.unreadable) }
            case .deleteLegacy:
                do {
                    try keychain.delete(account: WalletKeyAccount.legacyEnvelope)
                } catch {
                    return .waiting(.unreadable)
                }
                changed = true
                // Beside a usable per-wallet envelope this is a cleanup; only
                // the commit of a copy is an adoption.
                if let target, case .present(let inventory) = observed.inventory, !inventory.perWallet.contains(target) {
                    adoptedBy = target
                }
                if migrationKilled(after: .legacyDeleted) { return .waiting(.unreadable) }
            case .deleteForeignAdopted(let other):
                do {
                    try keychain.delete(account: WalletKeyAccount.adopted(for: other))
                } catch {
                    return .waiting(.unreadable)
                }
                changed = true
                if migrationKilled(after: .foreignDeleted) { return .waiting(.unreadable) }
            case .deleteAdopted(let id):
                do {
                    try keychain.delete(account: WalletKeyAccount.adopted(for: id))
                } catch {
                    return .waiting(.unreadable)
                }
                changed = true
                if migrationKilled(after: .adoptedDeleted) { return .waiting(.unreadable) }
            case .deleteOrphanLegacyKey:
                do {
                    try legacyWrapper.deleteKey()
                } catch {
                    return .waiting(.unreadable)
                }
                changed = true
            }
        }
        return .waiting(.unreadable)
    }

    /// One observation for the planner, and the target it was taken for.
    /// Nothing is read before the reinstall wipe has completed.
    private func observeMigration(
        metadata: LegacyKeyMigration.Metadata,
        minted: WalletKeyID?
    ) -> (LegacyKeyMigration.Observed, WalletKeyID?) {
        var observed = LegacyKeyMigration.Observed(
            installCleared: installClearance() == .cleared,
            inventory: .unknown,
            legacyBytes: .unknown,
            adoptedBytes: [:],
            targetPerWalletHealth: nil,
            legacyKeyLabel: .unknown,
            metadata: metadata
        )
        guard observed.installCleared else { return (observed, nil) }
        observed.inventory = inventory()
        guard case .present(let inventory) = observed.inventory else { return (observed, nil) }

        observed.legacyKeyLabel = legacyWrapper.keyLabel
        observed.legacyBytes = inventory.legacy ? lookup(WalletKeyAccount.legacyEnvelope) : .absent
        for id in inventory.adopted {
            observed.adoptedBytes[id] = lookup(WalletKeyAccount.adopted(for: id))
        }
        let target = LegacyKeyMigration.target(observed) ?? minted
        if let target, inventory.perWallet.contains(target) {
            observed.targetPerWalletHealth = health(
                account: WalletKeyAccount.envelope(for: target),
                wrapper: wrappers.wrapper(forTag: wrappers.namespace.perWalletTag(target))
            )
        }
        return (observed, target)
    }

    /// Where ``simulateMigrationKill(after:)`` stops a pass. Always false
    /// outside debug builds.
    private func migrationKilled(after step: MigrationStep) -> Bool {
        #if DEBUG
        if let migrationKillAfter, migrationKillAfter == step {
            self.migrationKillAfter = nil
            return true
        }
        #endif
        return false
    }

    #if DEBUG
    /// Debug-only summary for the maintainer's on-device check: where `id`
    /// routes (E per-wallet, A adopted, L legacy, or unknown) and with which
    /// tag, whether that key is really in the Enclave, which envelopes exist,
    /// how many owned keys the Enclave lists, and the last migration outcome.
    /// Ids are not secret. Never returns key material, and is not wired to
    /// any UI.
    func diagnostics(for id: WalletKeyID?) -> String {
        let inventory = inventory()
        var route = "none"
        var tagKind = "none"
        var hardwareBacked = false
        var wrappingKeyPresent = false
        if let id {
            switch KeySlotRouter.route(for: id, inventory: inventory, legacyMayRoute: legacyMayRoute) {
            case .unknown:
                route = "unknown"
            case .slot(let slot):
                switch WalletKeyAccount.parse(slot.account) {
                case .legacy: route = "L"
                case .adopted: route = "A"
                case .perWallet: route = "E"
                case .malformed, nil: route = "unknown"
                }
                tagKind = slot.tagKind == .legacy ? "legacy" : "perWallet"
                let wrapper = wrapper(for: slot)
                hardwareBacked = wrapper.isHardwareBacked
                wrappingKeyPresent = wrapper.hasKey
            }
        }
        let storedTags = (try? wrappers.storedTags()).map { String($0.count) } ?? "unknown"
        let envelopes: String
        switch inventory {
        case .present(let inventory):
            let adopted = inventory.adopted.map(\.rawValue).sorted().joined(separator: ",")
            let perWallet = inventory.perWallet.map(\.rawValue).sorted().joined(separator: ",")
            envelopes = """
                L present: \(inventory.legacy)
                A ids: [\(adopted)]
                E ids: [\(perWallet)]
                malformed: \(inventory.malformed)
                """
        case .absent, .unknown:
            envelopes = "envelopes: unknown"
        }
        let migration = lastMigrationOutcome.map { String(describing: $0) } ?? "not run"
        return """
            WalletKeyStore diagnostics
            wallet: \(id?.rawValue ?? "none")
            route: \(route)
            tag kind: \(tagKind)
            hardwareBacked: \(hardwareBacked)
            wrappingKey present: \(wrappingKeyPresent)
            \(envelopes)
            storedTags: \(storedTags)
            last migration: \(migration)
            """
    }
    #endif

    /// Whether using `id`'s key makes iOS raise its own Face ID / passcode
    /// prompt: true for a Secure Enclave key, false for a software key (the
    /// simulator) or when the key cannot be found. A lookup of the key
    /// reference only: it never uses the key and never prompts.
    func keyRaisesOwnPrompt(for id: WalletKeyID) -> Bool {
        guard let slot = try? resolvedSlot(for: id) else { return false }
        return wrapper(for: slot).isHardwareBacked
    }

    // MARK: - Slots

    private var legacyWrapper: any KeyWrapping {
        wrappers.wrapper(forTag: wrappers.namespace.legacyTag)
    }

    /// The wrapping key a slot's envelope is wrapped by: decided by the
    /// account's kind, never by which keys are present.
    private func wrapper(for slot: KeySlot) -> any KeyWrapping {
        switch slot.tagKind {
        case .legacy:
            return legacyWrapper
        case .perWallet:
            return wrappers.wrapper(forTag: wrappers.namespace.perWalletTag(slot.walletID))
        }
    }

    private func inventory() -> Lookup<EnvelopeInventory> {
        guard let accounts = try? keychain.accounts() else { return .unknown }
        return .present(EnvelopeInventory(accounts: accounts))
    }

    /// The inventory, or the Keychain status that refused it. A malformed
    /// account is reported as `errSecDecode`: nothing about ids can be
    /// trusted while it is there.
    private func readInventory() throws -> EnvelopeInventory {
        let inventory = try readInventoryAllowingMalformed()
        guard !inventory.malformed else { throw WalletKeyStoreError.keychain(errSecDecode) }
        return inventory
    }

    /// The inventory as listed, malformed accounts included: for routing,
    /// which can still name an id's own exact account beside them.
    private func readInventoryAllowingMalformed() throws -> EnvelopeInventory {
        let accounts: [String]
        do {
            accounts = try keychain.accounts()
        } catch {
            throw Self.map(error)
        }
        return EnvelopeInventory(accounts: accounts)
    }

    private func route(for id: WalletKeyID) -> KeySlotRoute {
        KeySlotRouter.route(for: id, inventory: inventory(), legacyMayRoute: legacyMayRoute)
    }

    /// `id`'s slot, or the Keychain failure that kept it from being routed.
    private func resolvedSlot(for id: WalletKeyID) throws -> KeySlot {
        let inventory = try readInventoryAllowingMalformed()
        guard case .slot(let slot) = KeySlotRouter.route(
            for: id,
            inventory: .present(inventory),
            legacyMayRoute: legacyMayRoute
        ) else {
            throw WalletKeyStoreError.keychain(errSecDecode)
        }
        return slot
    }

    private func lookup(_ account: String) -> Lookup<Data> {
        do {
            guard let data = try keychain.get(account: account) else { return .absent }
            return .present(data)
        } catch {
            return .unknown
        }
    }

    // MARK: - Internals

    private func read(_ account: String) throws -> Data? {
        do {
            return try keychain.get(account: account)
        } catch {
            throw Self.map(error)
        }
    }

    private static func randomDataKey() throws -> Data {
        var bytes = [UInt8](repeating: 0, count: 32)
        let status = SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes)
        guard status == errSecSuccess else { throw WalletKeyStoreError.keychain(OSStatus(status)) }
        let key = Data(bytes)
        // `Data.init` copied the bytes, so wipe the staging array immediately.
        // The caller zeroes `key` itself once it is wrapped.
        bytes.resetBytes(in: 0..<bytes.count)
        return key
    }

    private static func seal(_ plaintext: Data, with dataKey: Data) throws -> Data {
        do {
            let box = try AES.GCM.seal(plaintext, using: SymmetricKey(data: dataKey), nonce: AES.GCM.Nonce())
            guard let combined = box.combined else { throw WalletKeyStoreError.corrupt }
            return combined
        } catch let error as WalletKeyStoreError {
            throw error
        } catch {
            throw WalletKeyStoreError.corrupt
        }
    }

    private static func encode(_ bundle: WalletKeyBundle) throws -> Data {
        do {
            return try JSONEncoder().encode(bundle)
        } catch {
            throw WalletKeyStoreError.corrupt
        }
    }

    private static func mapWrapperErrors<T>(_ body: () throws -> T) throws -> T {
        do {
            return try body()
        } catch {
            throw map(error)
        }
    }

    private static func map(_ error: Error) -> WalletKeyStoreError {
        switch error {
        case let error as WalletKeyStoreError:
            return error
        case let error as KeychainError:
            return .keychain(error.status)
        case let error as KeyWrapperError:
            switch error {
            case .keyNotFound:
                // A wrapping key is only ever looked for because a wallet needs
                // it, so its absence is a stranded wallet, not an absent one.
                return .keyInvalidated
            case .decryptionFailed:
                // The key is there and refused this envelope twice.
                return .keyRefused
            case .authenticationCancelled:
                return .authenticationCancelled
            case .authenticationInterrupted:
                return .authenticationInterrupted
            case .authenticationFailed:
                return .authenticationFailed
            case .keyCreationFailed(let status), .deleteFailed(let status):
                return .keychain(status)
            case .operationFailed(let message):
                return .wrapping(message)
            }
        default:
            return .wrapping(String(describing: type(of: error)))
        }
    }
}

extension Data {
    /// Overwrites this buffer in place.
    ///
    /// It reaches only the bytes this `Data` owns. The decrypted bundle is
    /// zeroed here, but the `String` fields of the ``WalletKeyBundle`` decoded
    /// out of it are not: Swift `String` storage is copy-on-write and owned by
    /// the standard library, with no supported way to wipe it. Those copies live
    /// until they are released and the memory is reused, which is why the
    /// plaintext bundle is handed to callers and never cached.
    mutating func secureZero() {
        withUnsafeMutableBytes { raw in
            guard let base = raw.baseAddress, raw.count > 0 else { return }
            memset_s(base, raw.count, 0, raw.count)
        }
    }
}

extension Array where Element == UInt8 {
    fileprivate mutating func resetBytes(in range: Range<Int>) {
        withUnsafeMutableBytes { raw in
            guard let base = raw.baseAddress, raw.count > 0 else { return }
            memset_s(base.advanced(by: range.lowerBound), range.count, 0, range.count)
        }
    }
}
