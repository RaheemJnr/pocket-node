import Foundation

/// The launch-time decisions about the stored wallet and its PIN, in one place
/// so they can be tested over throwaway stores rather than only through
/// `AppContainer`, which always opens the real ones.
///
/// It owns the session (`PinService`, `AuthService`) because two of its jobs
/// have to run before the session reads the PIN store: clearing a PIN left
/// with no wallet, and setting aside a `wallet.json` that cannot be decoded.
@MainActor
final class LaunchGate {
    let pinService: PinService
    let auth: AuthService
    /// The lock every wallet write flow holds (see ``WalletWriteLock``),
    /// shared with `WalletCreator` and Forgot PIN.
    let writeLock: WalletWriteLock

    private let walletStore: WalletStore
    private let walletKeyStore: WalletKeyStore
    private let keyKeychain: any KeyValueStoring
    private let pinKeychain: any KeyValueStoring
    private let preferences: UserDefaultsPreferences
    private let skipsOnboarding: Bool
    private let now: () -> Int64
    private let activityGuard: WalletActivityGuard

    /// Run after a restore-screen switch has written, with the new active id:
    /// hides what belonged to the wallet left behind (a payment status, a DAO
    /// draft). Set by `AppContainer`, which owns those objects.
    var afterSwitchAway: @MainActor (String) -> Void = { _ in }
    /// Deletes a removed wallet's rows from the databases of both networks
    /// and answers with the networks (`"mainnet"`, `"testnet"`) that
    /// succeeded. Set by `AppContainer`, which owns the sync layer. The
    /// default purges nothing, so a gate with no sync layer never marks a
    /// network purged.
    var purgeRemovedWalletData: @MainActor (String) async -> Set<String> = { _ in [] }
    /// Clears what a removed wallet left in memory or preferences outside its
    /// key slot: its per-wallet settings, DAO claims and draft, restore hint.
    /// Idempotent. Set by `AppContainer`.
    var clearRemovedWalletState: @MainActor (String) -> Void = { _ in }
    /// Removals still running (see ``RemovalsInFlight``): the settle skips
    /// these tombstones whole, keys and rows. Shared with `WalletRemover` by
    /// `AppContainer`.
    var removalsInFlight = RemovalsInFlight()
    /// Keys with no record beside the list are logged once per launch.
    private var didReportUnlistedKeys = false

    /// - Parameter skipsOnboarding: the debug `POCKETNODE_SKIP_ONBOARDING`
    ///   hook, for the UI tests that drive the wallet shell over a seeded,
    ///   key-less, PIN-less wallet. Always false in release builds.
    init(
        walletStore: WalletStore,
        walletKeyStore: WalletKeyStore,
        keyKeychain: any KeyValueStoring,
        pinKeychain: any KeyValueStoring,
        preferences: UserDefaultsPreferences,
        biometrics: any BiometricAuthenticating,
        pinCost: Argon2Cost = .production,
        skipsOnboarding: Bool = false,
        writeLock: WalletWriteLock = WalletWriteLock(),
        activityGuard: WalletActivityGuard = WalletActivityGuard(),
        now: @escaping () -> Int64 = { Int64((Date().timeIntervalSince1970 * 1000).rounded()) }
    ) {
        self.writeLock = writeLock
        self.activityGuard = activityGuard
        self.now = now
        self.walletStore = walletStore
        self.walletKeyStore = walletKeyStore
        self.keyKeychain = keyKeychain
        self.pinKeychain = pinKeychain
        self.preferences = preferences
        self.skipsOnboarding = skipsOnboarding

        // Both before `PinService` seeds its state from the store, so the
        // first frame already reflects them. The record goes first: once a
        // corrupt record is out of the way, a PIN in front of it is orphaned.
        Self.setAsideUndecodableRecordIfWalletless(walletStore: walletStore, keyKeychain: keyKeychain)
        // `AppContainer`'s fresh-install PIN wipe is not retried if it fails,
        // and a PIN left with no wallet would refuse every PIN the next
        // onboarding tries to set.
        OrphanedPin.removeIfOrphaned(
            walletMetadataExists: walletStore.hasWallet,
            keyKeychain: keyKeychain,
            pinKeychain: pinKeychain,
            preferences: preferences
        )

        let pinService = PinService(keychain: pinKeychain, cost: pinCost)
        self.pinService = pinService
        self.auth = AuthService(pin: pinService, biometrics: biometrics, preferences: preferences)
    }

    // MARK: - Launch

    /// Whether onboarding has already been completed: metadata or a key
    /// envelope. A device with only one of them is mid-failure rather than
    /// fresh: ``launchDestination`` resumes its onboarding rather than
    /// starting over at Welcome.
    var hasWallet: Bool {
        get async {
            if walletStore.hasWallet { return true }
            return await walletKeyStore.hasAnyWallet
        }
    }

    /// Where this launch lands: see
    /// ``OnboardingViewModel/launchDestination(hasWallet:pinPresence:record:)``.
    ///
    /// The PIN is read through the session (``AuthService/refresh()``), the
    /// same source ``needsSecuritySetup`` reads, so the two cannot disagree
    /// and leave `RootView` on a screen neither one routes away from.
    ///
    /// No metadata and a key envelope the Keychain could not look up (a
    /// launch before the first device unlock) is not a walletless device when
    /// a PIN is there or may be: the envelope may well exist. Welcome would
    /// let the user start a wallet that `prepareNewWallet` then refuses for
    /// as long as that PIN stands, so the launch goes to the lock screen
    /// instead, as for any other wallet behind a PIN.
    var launchDestination: OnboardingViewModel.LaunchDestination {
        get async {
            Self.setAsideUndecodableRecordIfWalletless(walletStore: walletStore, keyKeychain: keyKeychain)
            await auth.refresh()
            let hasWallet = await self.hasWallet
            if hasWallet && skipsOnboarding { return .wallet }
            let pinPresence: PinPresence = auth.state == .noPin ? .absent : pinService.pinPresence
            if !hasWallet, pinPresence != .absent {
                let envelope = await walletKeyStore.anyEnvelopePresence
                if envelope == .unknown { return .wallet }
            }
            let record = walletStore.load()
            let destination = OnboardingViewModel.launchDestination(
                hasWallet: hasWallet,
                pinPresence: pinPresence,
                record: record
            )
            // The backup step reads the phrase from the keys of the wallet
            // its record names; with no record (or an id that names no key
            // slot) it could only fail. Keys no record can match go to their
            // restore. Anything else (keys that cannot be read yet, a
            // migration still finishing) goes to the wallet phase's
            // stand-in, which never shows the shell without a PIN and asks
            // again on every return to the front, where the rebuild or the
            // restore takes over once the keys answer.
            if destination == .onboarding(.backup), record?.keyID == nil {
                let applies = await UnmatchedKeysRestore.applies(keyStore: walletKeyStore, walletStore: walletStore)
                return applies == true ? .recoverUnmatchedKeys : .wallet
            }
            return destination
        }
    }

    /// True while the session reports no PIN. The wallet shell must not be
    /// shown in that state; `RootView` sends it to the unfinished onboarding
    /// step instead (``reroute()``).
    var needsSecuritySetup: Bool {
        !skipsOnboarding && auth.state == .noPin
    }

    /// Where the wallet phase should go instead, or nil to stay. Called when
    /// the session changes while the wallet shell (or its blank stand-in) is
    /// up, and when the app comes back to the front. Re-reads the PIN first,
    /// so a stale session cannot hold the shell on a blank screen.
    ///
    /// The provisional wallet is checked first: a launch that found no
    /// metadata and a key envelope it could not look up went behind the lock
    /// on the chance a wallet is there (``launchDestination``). Once the
    /// lookup answers that there is none, the device starts over the way a
    /// cold launch would, instead of leaving an unlocked user on an empty
    /// wallet shell until the next restart.
    func reroute() async -> OnboardingViewModel.LaunchDestination? {
        if let startOver = await startOverIfNoWalletAfterAll() { return startOver }
        await auth.refresh()
        guard needsSecuritySetup else { return nil }
        let destination = await launchDestination
        return destination == .wallet ? nil : destination
    }

    /// What to do with a wallet phase that has no metadata behind it.
    enum ProvisionalWalletCheck: Equatable {
        /// Keep the wallet phase: there is metadata (readable or not), the
        /// key envelope is there (keys without metadata are rebuilt or
        /// replaced through ``LaunchGate/restoreRoute(pending:)``, which runs
        /// first), or the lookup still cannot answer and is asked again next
        /// time.
        case stay
        /// No metadata and no envelope, both confirmed: there is no wallet.
        case startOver
    }

    /// The decision on its own, from what the stores answered.
    ///
    /// - Parameters:
    ///   - metadataExists: whether `wallet.json` is on disk. A file that is
    ///     there but cannot be read counts as existing: a failed read is not
    ///     an absence.
    ///   - envelope: the key envelope lookup.
    static func provisionalWalletCheck(metadataExists: Bool, envelope: KeyMaterialPresence) -> ProvisionalWalletCheck {
        guard !metadataExists, envelope == .absent else { return .stay }
        return .startOver
    }

    /// Carries out ``provisionalWalletCheck(metadataExists:envelope:)``. On
    /// ``ProvisionalWalletCheck/startOver`` it does what a cold launch does
    /// for no wallet: the orphaned PIN cleanup (which itself deletes only on
    /// a confirmed absent envelope and absent metadata), then the launch
    /// decision, which lands on Welcome. If the PIN cannot be cleared,
    /// Welcome says so when a wallet is started, as at launch.
    private func startOverIfNoWalletAfterAll() async -> OnboardingViewModel.LaunchDestination? {
        guard !skipsOnboarding else { return nil }
        let envelope = await walletKeyStore.anyEnvelopePresence
        let check = Self.provisionalWalletCheck(
            metadataExists: walletStore.hasWallet,
            envelope: envelope
        )
        guard check == .startOver else { return nil }
        OrphanedPin.removeIfOrphaned(
            walletMetadataExists: walletStore.hasWallet,
            keyKeychain: keyKeychain,
            pinKeychain: pinKeychain,
            preferences: preferences
        )
        let destination = await launchDestination
        return destination == .wallet ? nil : destination
    }

    // MARK: - Starting sync

    /// Whether the sync layer may be pointed at the active wallet now.
    ///
    /// Only a wallet that is really there: its record can be read, its keys
    /// read as ``KeyHealth/usable``, its PIN is set and no recovery is
    /// waiting for it. Sync reads no key material, so this is not a security
    /// gate. It keeps the node from registering a wallet whose onboarding was
    /// cut short, whose keys did not come across with a device backup, or
    /// whose keys were invalidated or suspended, on the way to the screen
    /// that deals with it.
    ///
    /// - Parameters:
    ///   - record: the stored wallet, or nil when there is none or it cannot
    ///     be read yet (data protection before the first device unlock).
    ///   - health: the stored keys' ``KeyHealth``. Only ``KeyHealth/usable``
    ///     syncs; ``KeyHealth/unknown`` waits for a later call that can
    ///     answer, and ``KeyHealth/suspended`` or ``KeyHealth/invalidated``
    ///     wait for the recovery `RootView` routes to.
    ///   - needsSecuritySetup: ``needsSecuritySetup``.
    ///   - pendingRestore: whether `RootView` is holding a recovery.
    static func maySync(
        record: WalletRecord?,
        health: KeyHealth,
        needsSecuritySetup: Bool,
        pendingRestore: Bool
    ) -> Bool {
        record != nil && health == .usable && !needsSecuritySetup && !pendingRestore
    }

    /// Carries out ``maySync(record:health:needsSecuritySetup:pendingRestore:)``
    /// over the stores. `RootView` asks it whenever it lands in, or stays in,
    /// the wallet phase: at launch, after onboarding, after a recovery, and on
    /// every reroute (session change, return to the front), so a wallet that
    /// could not be read at first starts syncing once it can.
    ///
    /// The `POCKETNODE_SKIP_ONBOARDING` wallet has no keys and no PIN on
    /// purpose, and the wallet shell UI tests need it synced, so with that
    /// hook a readable record is enough.
    func maySync(pendingRestore: Bool) async -> Bool {
        let record = walletStore.load()
        if skipsOnboarding { return record != nil }
        guard let record else { return false }
        await walletKeyStore.migrateLegacyKeysIfNeeded(metadata: .from(walletStore.loadState()))
        let health = await keyHealth(for: record)
        return Self.maySync(
            record: record,
            health: health,
            needsSecuritySetup: needsSecuritySetup,
            pendingRestore: pendingRestore
        )
    }

    // MARK: - Recovering keys and metadata

    /// What the root should do about a wallet whose keys or metadata cannot
    /// be used as they are.
    ///
    /// A backup restored onto a new phone brings `wallet.json` back without
    /// the `ThisDeviceOnly` Keychain items; a change to Face ID or the
    /// passcode can leave the envelope behind without its Secure Enclave key;
    /// and a crash or a lost file can leave keys with no metadata. Each of
    /// those would otherwise open a wallet shell that shows an address it can
    /// never spend from, or none at all.
    enum Recovery: Equatable {
        /// Metadata, and key material confirmed absent: restore the keys for
        /// this wallet (its phrase must derive its addresses).
        case keysMissing(WalletRecord)
        /// Metadata, and an envelope that can never be decrypted again:
        /// restore the keys for this wallet the same way, replacing the
        /// unusable envelope.
        case keysInvalidated(WalletRecord)
        /// Usable keys with missing or undecodable metadata: rebuild
        /// `wallet.json` from the keys, with no input from the user.
        case rebuildMetadata
        /// Unusable keys with missing or undecodable metadata: nothing to
        /// check a phrase against, so import any phrase over the dead keys.
        /// Only on structural invalidation, never for suspended keys.
        case replaceKeys
        /// Metadata, and an envelope retired after a refusal that may not
        /// repeat (``KeyHealth/suspended``): the same restore as
        /// ``keysInvalidated(_:)``, plus "Try unlocking again", which
        /// decrypts once more and brings the wallet back if it works.
        case keysSuspended(WalletRecord)
        /// Keys with no metadata that no single wallet provably owns (the
        /// legacy envelope beside another wallet's: an older build installed
        /// over a newer one). Nothing can be rebuilt or deleted, so the way
        /// out is a phrase restore under a new id, beside the keys already
        /// here (``WalletCreator/restoreUnmatchedKeys(words:name:)``).
        case unmatchedKeys

        /// Stable while the same recovery stays pending, for `RootView`'s
        /// retry task.
        var id: String {
            switch self {
            case .keysMissing(let record): return "missing-\(record.id)"
            case .keysInvalidated(let record): return "invalidated-\(record.id)"
            case .rebuildMetadata: return "rebuild"
            case .replaceKeys: return "replace"
            case .keysSuspended(let record): return "suspended-\(record.id)"
            case .unmatchedKeys: return "unmatched"
            }
        }
    }

    /// The routing `RootView` carries out for a ``Recovery``.
    enum RestoreRoute: Equatable {
        /// Start this recovery now.
        case restore(Recovery)
        /// Keep this recovery pending: behind the lock screen until the
        /// session is unlocked, or until the Keychain can answer again.
        case hold(Recovery)
        /// Nothing to recover; carry on with the PIN routing.
        case none
    }

    /// What `wallet.json` holds, as far as the launch can tell.
    enum MetadataState: Equatable {
        /// The ACTIVE wallet's record. With several wallets only the active
        /// one routes: a non-active wallet whose keys are broken never
        /// blocks the app (``walletHealth()`` reports it).
        case record(WalletRecord)
        /// No file.
        case missing
        /// A file that reads but does not decode.
        case undecodable
        /// A file that cannot be read (data protection while the device is
        /// locked): nothing is known about it.
        case unreadable
    }

    /// The recovery a given state calls for, before the PIN is considered.
    enum RecoveryDecision: Equatable {
        case recover(Recovery)
        /// Nothing is known well enough to act on: keep what is pending, if
        /// anything, and ask again on the next trigger.
        case wait
        case none
    }

    /// The decision table, from what the stores answered.
    ///
    /// | keys \ metadata | record             | missing / undecodable | unreadable |
    /// |-----------------|--------------------|-----------------------|------------|
    /// | usable          | none               | rebuildMetadata       | wait       |
    /// | absent          | keysMissing        | none (walletless)     | wait       |
    /// | invalidated     | keysInvalidated    | replaceKeys           | wait       |
    /// | suspended       | keysSuspended      | rebuildMetadata       | wait       |
    /// | unknown         | wait               | wait                  | wait       |
    ///
    /// An unknown key health is never read as absent or invalidated, so a
    /// Keychain that refuses a lookup never routes to a restore or an import
    /// and never deletes anything.
    static func recoveryDecision(metadata: MetadataState, health: KeyHealth) -> RecoveryDecision {
        if health == .unknown { return .wait }
        switch metadata {
        case .unreadable:
            return .wait
        case .record(let record):
            switch health {
            case .usable, .unknown: return .none
            case .absent: return .recover(.keysMissing(record))
            case .invalidated: return .recover(.keysInvalidated(record))
            case .suspended: return .recover(.keysSuspended(record))
            }
        case .missing, .undecodable:
            switch health {
            case .usable: return .recover(.rebuildMetadata)
            // The rebuild decrypts once more: a decrypt that works binds the
            // envelope back and writes the record. The import over the keys
            // is never offered for a refusal that may not repeat.
            case .suspended: return .recover(.rebuildMetadata)
            case .invalidated: return .recover(.replaceKeys)
            case .absent, .unknown: return .none
            }
        }
    }

    /// Decides the recovery routing from what is stored, for `RootView` to
    /// carry out. Asked at launch and on every reroute of the wallet phase.
    ///
    /// Every recovery waits behind the lock screen while a PIN stands in
    /// front of the wallet (``mayStartRestore(pinPresence:sessionUnlocked:)``):
    /// the restore screens name the wallet and show its address, and
    /// rebuilding the metadata decrypts the keys.
    ///
    /// - Parameter pending: the recovery `RootView` is already holding, if
    ///   any. A Keychain lookup that fails right after an unlock says nothing
    ///   about the keys, so it keeps that recovery pending rather than
    ///   dropping it; only a state that answers ends it.
    func restoreRoute(pending: Recovery? = nil) async -> RestoreRoute {
        // The metadata-only wallet `POCKETNODE_SKIP_ONBOARDING` seeds for
        // the wallet shell UI tests has no keys on purpose.
        if skipsOnboarding { return .none }
        // Before any health is read, so a legacy device is read through the
        // slot it is migrating to. Prompt-free; a pass that has to wait
        // leaves every read on a usable slot and runs again next time.
        await walletKeyStore.migrateLegacyKeysIfNeeded(metadata: .from(walletStore.loadState()))
        // Before the health read too, so a wallet whose add finished its
        // keys but not its list write is listed (non-active) before
        // anything routes. Prompt-free.
        await settlePendingWallets()
        // Then a removed wallet's leftovers: its keys, then its rows.
        await settleRemovedWallets()
        await reportUnlistedKeysOnce()
        let metadata = metadataState
        let health: KeyHealth
        var unmatched = false
        if case .record(let record) = metadata {
            health = await keyHealth(for: record)
        } else {
            health = await walletKeyStore.soleKeyHealth
            if metadata != .unreadable {
                let applies = await UnmatchedKeysRestore.applies(keyStore: walletKeyStore, walletStore: walletStore)
                unmatched = applies == true
            }
        }
        let decision = unmatched
            ? RecoveryDecision.recover(.unmatchedKeys)
            : Self.recoveryDecision(metadata: metadata, health: health)
        switch decision {
        case .none:
            return .none
        case .wait:
            return pending.map { .hold($0) } ?? .none
        case .recover(let recovery):
            let mayStart = Self.mayStartRestore(
                pinPresence: pinService.pinPresence,
                sessionUnlocked: auth.state == .unlocked
            )
            return mayStart ? .restore(recovery) : .hold(recovery)
        }
    }

    private var metadataState: MetadataState {
        if let record = walletStore.load() { return .record(record) }
        if !walletStore.hasWallet { return .missing }
        return walletStore.hasUndecodableRecord ? .undecodable : .unreadable
    }

    /// `record`'s key health. A record whose id cannot name a key slot is
    /// ``KeyHealth/unknown``: never absent, so it never routes to a restore.
    private func keyHealth(for record: WalletRecord) async -> KeyHealth {
        guard let id = record.keyID else { return .unknown }
        return await walletKeyStore.keyHealth(for: id)
    }

    /// What follows an attempt to rebuild the metadata.
    enum RebuildOutcome: Equatable {
        /// `wallet.json` is back; carry on with the PIN routing.
        case rebuilt
        /// The decrypt failed with a structural proof on the allowlist
        /// (``WalletKeyStoreError/provesKeysUnusable``: the key absent, or a
        /// ciphertext or bundle that fails after a good unwrap), and the key
        /// store now reads the keys as ``KeyHealth/invalidated``: replace
        /// them, as for ``Recovery/replaceKeys``. A refused decrypt only
        /// suspends the keys and is a retry.
        case keysUnusable
        /// The prompt was dismissed or failed, or a write failed. Worth
        /// another try, but only when the user asks: retrying on a timer
        /// would put the system prompt up again and again.
        case retryOnRequest
        /// The secure storage is not ready yet: the reinstall wipe has not
        /// completed, or the legacy keys are still being moved
        /// (``WalletKeyStoreError/installCleanupPending``,
        /// ``WalletKeyStoreError/migrationPending``). A retry once the
        /// iPhone is unlocked can succeed; it never counts as a failed
        /// attempt and never leads to the reinstall hint, since deleting the
        /// app is exactly the wrong advice for keys that are fine.
        case storageNotReady
    }

    /// Classifies the result of ``WalletCreator/rebuildMetadata(reason:)``
    /// (nil for success, otherwise the error it threw) by what the key store
    /// reports right after it.
    ///
    /// Keyed on the health rather than on the error alone, so the route can
    /// never disagree with what the replacement will accept: the store marks
    /// the keys invalidated on exactly the failures that prove them
    /// unusable, and ``WalletCreator/replaceUnusableKeys(words:name:)``
    /// requires that same health. A failure the store does not count (a
    /// dismissed prompt) stays a retry.
    static func rebuildOutcome(error: Error?, healthAfter: KeyHealth) -> RebuildOutcome {
        guard let error else { return .rebuilt }
        if let creation = error as? WalletCreationError, creation.isStorageNotReady {
            return .storageNotReady
        }
        return healthAfter == .invalidated ? .keysUnusable : .retryOnRequest
    }

    /// ``rebuildOutcome(error:healthAfter:)`` with the health read now.
    func rebuildOutcome(error: Error?) async -> RebuildOutcome {
        let health = await walletKeyStore.soleKeyHealth
        return Self.rebuildOutcome(error: error, healthAfter: health)
    }

    /// Whether a restore may open now or must wait behind the lock screen.
    ///
    /// The restore screen names the wallet and shows its address, so when a
    /// PIN survived (or cannot be read yet) it waits until the session has
    /// been unlocked with it. With a confirmed absent PIN there is nothing to
    /// wait for.
    static func mayStartRestore(pinPresence: PinPresence, sessionUnlocked: Bool) -> Bool {
        pinPresence == .absent || sessionUnlocked
    }

    // MARK: - Several wallets

    /// Finishes or drops the adds the pending-add journal still holds
    /// (``PendingWalletPlanner``): a wallet whose keys landed is listed as a
    /// non-active wallet, one whose keys never landed is dropped from the
    /// journal. Never a prompt and never a key action.
    ///
    /// Only when the wallet write lock is free, so it can never commit or
    /// drop an add that is still running. Errors are swallowed: the next
    /// reroute asks again.
    func settlePendingWallets() async {
        _ = await writeLock.withLockIfFree {
            await self.settlePendingWalletsLocked()
        }
    }

    private func settlePendingWalletsLocked() async {
        guard case .loaded(_, isReadOnly: false) = walletStore.loadState() else { return }
        let pending = walletStore.pendingAdds()
        guard !pending.isEmpty else { return }
        for entry in pending {
            let envelope: KeyMaterialPresence
            if let id = entry.keyID {
                envelope = await walletKeyStore.envelopePresence(for: id)
            } else {
                envelope = .absent
            }
            // Re-planned against a fresh read: the list may have moved while
            // the Keychain answered.
            guard case .loaded(let list, isReadOnly: false) = walletStore.loadState(),
                  let current = walletStore.pendingAdds().first(where: { $0.id == entry.id })
            else { continue }
            let action = PendingWalletPlanner.plan(
                pending: current,
                listedIds: Set(list.records.map(\.id)),
                envelope: envelope
            )
            switch action {
            case .commit(let id):
                try? walletStore.commitAdd(id: id)
            case .discard(let id):
                try? walletStore.abandonAdd(id: id)
            case .wait:
                continue
            }
        }
    }

    /// Finishes the cleanup of wallets removed from the list
    /// (``RemovedWalletPlanner``): their keys, then their database rows on
    /// both networks, then the tombstone. Never a prompt.
    ///
    /// Only when the wallet write lock is free, so it never races a removal
    /// or an add that is still running; a held lock simply means the next
    /// reroute asks again. Errors are swallowed for the same reason.
    func settleRemovedWallets(purging: Bool = true) async {
        _ = await writeLock.withLockIfFree {
            await self.settleRemovedWalletsLocked(purging: purging)
        }
    }

    /// The most steps one pass takes for one tombstone: delete the keys,
    /// mark them gone, purge, drop. Each step is its own await-then-act
    /// round, so the whole cleanup of a wallet finishes in one pass.
    private static let removedWalletStepLimit = 5

    /// The body of ``settleRemovedWallets()``, run holding the lock. Takes no
    /// lock itself: a flow that already holds it calls this directly.
    func settleRemovedWalletsLocked(purging: Bool = true) async {
        guard case .loaded(_, isReadOnly: false) = walletStore.loadState() else { return }
        for entry in walletStore.removedWallets() {
            for _ in 0..<Self.removedWalletStepLimit {
                guard await settleRemovedWalletStep(id: entry.id, purging: purging) else { break }
            }
        }
    }

    /// One round for one tombstone: every Keychain await first, then a
    /// synchronous re-read of the list and the tombstone, then exactly one
    /// action. True when the action made progress and another round may
    /// follow.
    private func settleRemovedWalletStep(id: String, purging: Bool) async -> Bool {
        // A removal still running owns this tombstone: nothing is deleted
        // until it says the sync layer has moved off the wallet.
        guard !removalsInFlight.contains(id) else { return false }
        let keyID = WalletKeyID(id)
        let envelope: KeyMaterialPresence
        if let keyID {
            envelope = await walletKeyStore.envelopePresence(for: keyID)
        } else {
            // An id that cannot name a key slot has no keys to delete.
            envelope = .absent
        }
        // Read again after the await: only what is checked now is acted on.
        guard !removalsInFlight.contains(id) else { return false }
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState(),
              let current = walletStore.removedWallets().first(where: { $0.id == id })
        else { return false }
        let pending = walletStore.pendingAdds()
        let named = Set(list.records.map(\.id)).union(pending.map(\.id))
        let action = RemovedWalletPlanner.plan(
            tombstone: current,
            listedOrPendingIds: named,
            envelope: envelope,
            openNetwork: preferences.getSelectedNetwork().name.lowercased()
        )
        switch action {
        case .dropTombstone(let id):
            return (try? walletStore.dropRemoved(id: id)) != nil
        case .markKeysGone(let id):
            return (try? walletStore.markRemoved(id: id, keysGone: true)) != nil
        case .deleteKeys(let id):
            guard let keyID else { return false }
            // The keys of every listed and pending wallet: the key store
            // refuses to delete any of them.
            let mustKeep = Set((list.records + pending).compactMap(\.keyID))
            let after: KeyMaterialPresence
            do {
                after = try await walletKeyStore.deleteRemovedWalletKeys(keyID, mustKeep: mustKeep)
            } catch {
                return false
            }
            guard after == .absent else { return false }
            return (try? walletStore.markRemoved(id: id, keysGone: true)) != nil
        case .purge(let id, _):
            // A pass that may not purge (the sync move timed out) leaves the
            // rows and the tombstone for the next launch.
            guard purging, !removalsInFlight.isPurgeDeferred(id) else { return false }
            clearRemovedWalletState(id)
            let purged = await purgeRemovedWalletData(id)
            // Progress only when a network newly succeeded, so a network that
            // keeps failing ends the pass instead of looping.
            guard !purged.subtracting(current.purgedNetworks).isEmpty else { return false }
            return (try? walletStore.markRemoved(id: id, purged: purged)) != nil
        case .wait:
            return false
        }
    }

    /// One wallet's prompt-free key health.
    struct WalletHealth: Equatable {
        let record: WalletRecord
        let health: KeyHealth
    }

    /// Every listed wallet's key health, prompt-free: the active wallet
    /// first, then the others in list order. Empty with no readable list.
    /// Reporting only: a non-active wallet's broken keys never route.
    func walletHealth() async -> [WalletHealth] {
        guard case .loaded(let list, _) = walletStore.loadState() else { return [] }
        let ordered = [list.active] + list.records.filter { $0.id != list.activeWalletId }
        var result: [WalletHealth] = []
        for record in ordered {
            result.append(WalletHealth(record: record, health: await keyHealth(for: record)))
        }
        return result
    }

    /// Key ids with an envelope on this device that no listed or pending
    /// wallet names, or nil when there is no readable list or the Keychain
    /// cannot answer. What a downgrade that saved the list leaves behind.
    /// Reported only, never acted on: such keys are never deleted while a
    /// list exists (`WalletCreator.adoptUnlistedKeys` brings one back).
    func unlistedKeyIDs() async -> Set<WalletKeyID>? {
        await UnlistedKeys.ids(keyStore: walletKeyStore, walletStore: walletStore)
    }

    /// Logs how many unlisted keys there are, once per launch.
    private func reportUnlistedKeysOnce() async {
        guard !didReportUnlistedKeys else { return }
        guard let unlisted = await unlistedKeyIDs() else { return }
        didReportUnlistedKeys = true
        if !unlisted.isEmpty {
            NSLog("W/LaunchGate: %d key envelope(s) on this device belong to no listed wallet; kept", unlisted.count)
        }
    }

    /// The other listed wallets a restore screen for `broken` may switch to:
    /// every one whose key health is known, usable or broken. A broken one
    /// counts because a device whose passcode was removed loses every
    /// wallet's keys at once, and each must still reach its own restore.
    func switchTargets(from broken: WalletRecord) async -> [WalletHealth] {
        await walletHealth().filter { $0.record.id != broken.id && $0.health != .unknown }
    }

    /// "Use a different wallet" on the restore screen: makes `target` the
    /// active wallet in place of `broken`, under the write lock. Re-checks
    /// after the tap, and writes nothing on any mismatch: the list is one
    /// this build may write; `broken` is still active and its keys are still
    /// absent, invalidated or suspended; `target` is listed, is not `broken`,
    /// and its key health is known.
    ///
    /// Takes the wallet-change hold first, so it is refused (``SwitchAwayResult/busy(_:)``,
    /// nothing written) while a payment or a DAO operation is running, and
    /// no payment or DAO operation starts under it. After the write it runs
    /// ``afterSwitchAway``; the caller then routes again, which rebuilds Home.
    func switchAwayResult(from broken: String, to target: String) async -> SwitchAwayResult {
        do {
            return try await writeLock.withLock(timeout: switchAwayLockTimeout) {
                await switchAwayLocked(from: broken, to: target)
            }
        } catch {
            // Another wallet flow held the lock past the wait (a prompt, say).
            return .busy(.walletChange)
        }
    }

    /// How long a switch away waits for another wallet flow before it reports
    /// busy. A test shortens it, so it is settable in debug builds only.
    #if DEBUG
    var switchAwayLockTimeout: Duration = .seconds(3)
    #else
    let switchAwayLockTimeout: Duration = .seconds(3)
    #endif

    /// The body of ``switchAwayResult(from:to:)``, run holding the lock.
    private func switchAwayLocked(from broken: String, to target: String) async -> SwitchAwayResult {
        guard let hold = activityGuard.tryBegin(.walletChange) else {
            return .busy(activityGuard.blockingReason ?? .walletChange)
        }
        defer { activityGuard.end(hold) }
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState(),
              list.activeWalletId == broken,
              target != broken,
              let targetRecord = list.records.first(where: { $0.id == target })
        else { return .refused }
        let brokenHealth = await keyHealth(for: list.active)
        guard [.absent, .invalidated, .suspended].contains(brokenHealth) else { return .refused }
        let targetHealth = await keyHealth(for: targetRecord)
        guard targetHealth != .unknown else { return .refused }
        // Read again after the awaits: only the state checked is written.
        guard case .loaded(let again, isReadOnly: false) = walletStore.loadState(),
              again.activeWalletId == broken,
              again.records.contains(where: { $0.id == target })
        else { return .refused }
        do {
            try walletStore.setActive(target, now: now())
        } catch {
            return .refused
        }
        afterSwitchAway(target)
        return .switched
    }

    /// ``switchAwayResult(from:to:)`` as a yes or no.
    func switchAway(from broken: String, to target: String) async -> Bool {
        await switchAwayResult(from: broken, to: target) == .switched
    }

    /// Whether a wallet may be added beside the ones listed now: a PIN is
    /// set, the session is unlocked with it, no security setup is pending,
    /// and the list is one this build may write.
    func mayAddWallet() async -> Bool {
        await refreshForWalletChange()
        return mayChangeWalletsNow
    }

    /// The prompt-free awaits ``mayChangeWalletsNow`` depends on, done before
    /// the write lock is taken so the check under it can be synchronous.
    func refreshForWalletChange() async {
        await auth.refresh()
    }

    /// The synchronous half of ``mayAddWallet()``: the same conditions,
    /// read from what ``refreshForWalletChange()`` last loaded. A wallet
    /// switch calls it inside the lock, with no await before the write.
    var mayChangeWalletsNow: Bool {
        guard pinService.pinPresence == .present,
              auth.state == .unlocked,
              !needsSecuritySetup,
              case .loaded(_, isReadOnly: false) = walletStore.loadState()
        else { return false }
        return true
    }

    /// One wallet's key health, prompt-free, or nil when it is not listed or
    /// the list cannot be read. What a wallet switch asks about its target.
    func health(ofWallet id: String) async -> KeyHealth? {
        guard let record = walletStore.record(id: id) else { return nil }
        return await keyHealth(for: record)
    }

    // MARK: - Starting a new wallet

    /// Clears what an earlier install may have left behind and reports
    /// whether a new wallet may be created now.
    ///
    /// False while a PIN is stored (or cannot be read) and the session has
    /// not been unlocked with it: the wallet would be created, the PIN step
    /// would then refuse to replace that PIN, and the next launch would ask
    /// for a PIN the user never chose. Onboarding refuses to start the wallet
    /// instead, with a message that says what to do.
    func prepareNewWallet() async -> Bool {
        if OrphanedPin.removeIfOrphaned(
            walletMetadataExists: walletStore.hasWallet,
            keyKeychain: keyKeychain,
            pinKeychain: pinKeychain,
            preferences: preferences
        ) {
            await auth.refresh()
        } else {
            await pinService.refresh()
        }
        return pinService.pinPresence == .absent || auth.state == .unlocked
    }

    // MARK: - Corrupt metadata

    /// A `wallet.json` that cannot be decoded, with a key envelope the
    /// Keychain confirms is absent, is not a wallet: there is no record to
    /// show and no key to back up or restore, and leaving it in place would
    /// resume onboarding at a backup step that can never read a phrase. It is
    /// moved aside so the device reads as walletless. Never done while the
    /// envelope is present or cannot be read.
    private static func setAsideUndecodableRecordIfWalletless(
        walletStore: WalletStore,
        keyKeychain: any KeyValueStoring
    ) {
        guard walletStore.hasUndecodableRecord else { return }
        // Any envelope counts (legacy, per-wallet, adopted or malformed), and
        // a refused lookup is not an absence.
        guard WalletKeyAccount.anyEnvelopePresence(in: keyKeychain) == .absent else { return }
        try? walletStore.setAsideUndecodableRecord()
    }
}
