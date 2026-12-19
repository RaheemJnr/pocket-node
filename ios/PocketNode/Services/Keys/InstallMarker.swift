import Foundation
import os

/// Reinstall hygiene.
///
/// Keychain items outlive the app on iOS: deleting Pocket Node and installing it
/// again leaves the previous wallet's envelope and wrapping key behind. A fresh
/// install must not inherit them, or a new owner of the phone would be looking
/// at someone else's wallet state, and our own onboarding would see a wallet it
/// never created.
///
/// The app container does not survive deletion while the Keychain does, so a
/// fresh install is one where three things in the container are all
/// confirmed absent, each read successfully:
/// 1. the `UserDefaults` marker (``defaultsKey``);
/// 2. the file marker (``fileMarkerName``) in `Application Support/PocketNode`,
///    beside `wallet.json` and under the same backup exclusion;
/// 3. `wallet.json` itself. It may hold a list of wallets (a version 2
///    document, see `WalletStore`); its presence still means at least one
///    wallet. Invariant I1: the file exists exactly when the list is
///    non-empty. `WalletStore` refuses to write an empty list and only its
///    `delete()` removes the file, so a wallet's record is never absent while
///    the file is being rewritten (the write is an atomic replace).
///
/// `UserDefaults` alone is not enough: a launch before the first unlock (a
/// prewarm) can read it as empty on a device that has a wallet, and the same
/// process can go on to read the Keychain once the user unlocks. Any one of
/// the two files present proves the install is not fresh, and then nothing
/// is wiped and the marker is recorded as far as it safely can be (the file
/// marker first, the defaults only once protected data is available, see
/// hazard 8). Any of them unreadable
/// proves nothing: no wipe, no record, ask again later.
///
/// ## Hazards
///
/// This type deletes wallets. These changes would make it delete a live one,
/// or let a reinstall inherit one; none of them looks dangerous in a diff:
///
/// 1. **Renaming ``defaultsKey`` or ``fileMarkerName``, or moving either.**
///    The marker would read as absent on a device that has one. The other
///    signals still stand between that and a wipe, but each rename removes
///    one. If either has to change, migrate the old one across first.
/// 2. **Moving the defaults.** Passing an App Group suite, or any
///    `UserDefaults` other than the one the marker was written to, has the
///    same effect as a rename.
/// 3. **Shipping without the call.** If `AppContainer` stops invoking
///    ``check(keychain:wrappers:)`` (or the key store stops retrying it
///    through ``ensureRecorded(keychain:wrappers:)``), nothing fails visibly;
///    a reinstall simply inherits the previous install's wallet.
/// 4. **Narrowing the sweep.** Wallet keys live under a whole family of
///    Secure Enclave tags (``WrappingKeyNamespace``: the legacy tag and one per
///    wallet) and a family of envelope accounts in one service. The wipe must
///    cover all of them: the service-wide `deleteAll`, and every owned tag.
/// 5. **Recording without the read-back.** The marker depends on
///    `accounts()` reading back empty after the wipe. Recording on a
///    `deleteAll` that only claimed success could mark a device whose old
///    envelopes are still there.
/// 6. **Wiping on a signal that could not be read.** A Keychain that refuses
///    the lookup, or a file whose presence cannot be confirmed either way,
///    never wipes and never records. `UserDefaults` can read empty on a
///    device that has a wallet, so "unknown" must never be treated as
///    "fresh".
/// 7. **Dropping a signal.** The wipe needs all three "fresh install" signals.
///    Wiping on the defaults alone is exactly the prewarm hazard above.
/// 8. **Writing the defaults too early.** A `UserDefaults` write while its
///    plist cannot be read (a prewarm before the first unlock) can replace
///    it and lose every preference. The defaults marker is written only after
///    the file marker is in place and protected data is available.
/// 9. **Clearing the marker from Forgot PIN.** The erase removes every
///    wallet, key and the PIN, but never the marker: with it cleared, a
///    later launch would read as a fresh install and its wipe would delete a
///    wallet created right after the erase.
///
/// Accepted limit: an install recorded only in `UserDefaults` (before the file
/// marker existed) that also has no `wallet.json` reads, under a stale-empty
/// defaults read, exactly like a reinstall. Released builds always keep
/// `wallet.json` beside a wallet's keys, so this needs a record lost on top of
/// a prewarm before its first launch on this build writes the file marker.
///
/// ``currentVersion`` exists so a later release can re-run the wipe deliberately
/// by bumping it. Bumping it wipes every device on upgrade, so it is a decision,
/// not a tidy-up.
/// Whether the key store may create or adopt keys yet.
enum InstallClearance: Equatable, Sendable {
    /// The install is known not to be a fresh one with leftovers to wipe.
    case cleared
    /// Not yet: something could not be read (a locked device), or the wipe
    /// did not complete. Retried on the next guard.
    case pending
    /// A fresh install whose setup file (the file marker) cannot be written
    /// although protected data is available: most likely a full disk. Not
    /// something an unlock fixes.
    case setupFilesUnwritable
}

struct InstallMarker {
    static let defaultsKey = "com.rjnr.pocketnode.installMarkerVersion"

    /// The file marker, in the app's own folder beside `wallet.json`.
    static let fileMarkerName = "install-marker"

    /// The wallet list's file name, signal 3. `WalletStore` names its file
    /// with this same constant, so the two can never look at different files
    /// (hazard 1 applies to it as much as to the markers).
    static let walletFileName = "wallet.json"

    /// The marker this build writes. A stored value below it means the wipe has
    /// not run for this generation of the store.
    ///
    /// The key was renamed from `installMarker` to `installMarkerVersion` on
    /// purpose while nothing had shipped: dev devices carrying the earlier
    /// two-item layout read as unmarked and get wiped once, which is exactly
    /// what should happen to a store whose format no longer exists.
    static let currentVersion = 1

    /// What one look at the install found.
    enum Check: Equatable {
        /// The marker was already recorded.
        case recorded
        /// The defaults read empty, but a file in the container proves the
        /// install is not fresh. Nothing wiped; the marker recorded as far
        /// as it safely can be (file first, defaults with protected data).
        case notFresh
        /// All three signals confirmed absent: a fresh install. Recorded once
        /// any previous install's key material was wiped; `wiped` says whether
        /// there was any.
        case fresh(wiped: Bool)
        /// Something could not be read (a signal, or the Keychain), or the
        /// wipe did not complete. Nothing recorded; ask again later.
        case pending
        /// A fresh install whose file marker could not be written although
        /// protected data is available (most likely a full disk). Not
        /// cleared: without the file marker a later check could not tell a
        /// new wallet from a leftover. Logged; the user is told to free up
        /// storage, which an unlock would not fix.
        case setupFilesUnwritable
    }

    private let defaults: UserDefaults
    private let directory: URL
    private let fileManager: FileManager
    private let protectedDataAvailable: @Sendable () -> Bool

    /// - Parameters:
    ///   - directory: the app's own folder, where `wallet.json` and the file
    ///     marker live. Tests pass a throwaway one.
    ///   - protectedDataAvailable: whether `UserDefaults` may be written. A
    ///     write while its plist cannot be read (a prewarm launch before the
    ///     first unlock) can replace it and lose every preference, so the
    ///     defaults marker is only ever written when this says yes.
    init(
        defaults: UserDefaults = .standard,
        directory: URL = AppDirectories.url(),
        fileManager: FileManager = .default,
        protectedDataAvailable: @escaping @Sendable () -> Bool = { ProtectedDataMonitor.shared.isAvailable }
    ) {
        self.defaults = defaults
        self.directory = directory
        self.fileManager = fileManager
        self.protectedDataAvailable = protectedDataAvailable
    }

    private var fileMarkerURL: URL { directory.appendingPathComponent(Self.fileMarkerName) }
    /// Internal so a test can pin it to `WalletStore.fileURL`.
    var walletFileURL: URL { directory.appendingPathComponent(Self.walletFileName) }

    /// The marker version stored on this device, or 0 when there is none.
    var storedVersion: Int {
        defaults.integer(forKey: Self.defaultsKey)
    }

    /// Whether this install has already been recorded for the current version.
    var isRecorded: Bool {
        storedVersion >= Self.currentVersion
    }

    /// ``check(keychain:wrappers:)``, reporting only whether it deleted
    /// anything.
    @discardableResult
    func wipeIfFreshInstall(keychain: any KeyValueStoring, wrappers: any KeyWrapperProviding) -> Bool {
        check(keychain: keychain, wrappers: wrappers) == .fresh(wiped: true)
    }

    /// Decides whether this is a fresh install and, only then, wipes what a
    /// previous install left in the Keychain, then records the marker.
    ///
    /// - Recorded already: nothing to do, except writing the file marker if
    ///   it is missing (installs from before it existed).
    /// - The file marker or `wallet.json` present: not fresh. Nothing wiped;
    ///   the file marker written if missing, then the defaults once protected
    ///   data is available.
    /// - Either file's presence unreadable: ``Check/pending``.
    /// - Both confirmed absent: fresh. Then the Keychain rules:
    ///   - A Keychain that cannot be read deletes nothing and records
    ///     nothing. Wallet creation and the legacy key migration wait
    ///     meanwhile (``WalletKeyStore`` `ensureInstallCleared`).
    ///   - Nothing is deleted unless there is something to delete.
    ///   - The wipe is the whole service (`deleteAll`: the legacy envelope and
    ///     every per-wallet and adopted one), then every owned Secure Enclave
    ///     key by exact tag, ignoring failures.
    ///   - The marker is written only once the envelope accounts read back
    ///     empty. A Secure Enclave key that would not delete is an orphan:
    ///     with no envelope it decrypts nothing, and storing a wallet deletes
    ///     any stray key at its own tag.
    @discardableResult
    func check(keychain: any KeyValueStoring, wrappers: any KeyWrapperProviding) -> Check {
        if isRecorded {
            if Self.presence(of: fileMarkerURL, fileManager: fileManager) == .absent {
                writeFileMarker()
            }
            return .recorded
        }

        let fileMarker = Self.presence(of: fileMarkerURL, fileManager: fileManager)
        let walletFile = Self.presence(of: walletFileURL, fileManager: fileManager)
        if fileMarker == .present || walletFile == .present {
            // Best effort and never a wipe: the defaults may be exactly the
            // stale-empty read this branch exists for, so they are written
            // only once it is safe (``record()``); a later check finishes.
            record()
            return .notFresh
        }
        guard fileMarker == .absent, walletFile == .absent else { return .pending }

        guard let accounts = try? keychain.accounts() else { return .pending }
        let namespace = wrappers.namespace
        let legacyPresence = wrappers.wrapper(forTag: namespace.legacyTag).keyPresence
        // A refused tag lookup with envelopes or the legacy key to wipe is
        // not recorded: the wipe would leave the previous install's
        // per-wallet keys behind for good. With nothing at all to wipe it
        // records anyway: a per-wallet key with no envelope decrypts
        // nothing, and storing a wallet sweeps any stray key at its own tag.
        // No keys at all reads as [], never as a refusal.
        guard let tags = try? wrappers.storedTags() else {
            guard accounts.isEmpty && legacyPresence == .absent else { return .pending }
            return record() ? .fresh(wiped: false) : unrecordedFresh()
        }
        let legacyKey = legacyPresence == .present

        guard !accounts.isEmpty || !tags.isEmpty || legacyKey else {
            return record() ? .fresh(wiped: false) : unrecordedFresh()
        }

        do {
            try keychain.deleteAll()
        } catch {
            // Leave the marker absent: the wipe has to be retried.
            return .pending
        }

        KeyMaterialSweep.deleteOwnedKeys(wrappers: wrappers, tags: tags)

        guard let remaining = try? keychain.accounts(), remaining.isEmpty else { return .pending }
        // With the file marker in place the next check reads "not fresh"
        // and never wipes again, so whatever is created next is safe.
        // Without it, nothing is cleared yet: the check runs again (with
        // nothing left to delete) until the marker lands.
        return record() ? .fresh(wiped: true) : unrecordedFresh()
    }

    /// Whether the install is cleared for creating and adopting keys,
    /// running ``check(keychain:wrappers:)`` first when the defaults marker
    /// is not recorded. What the key store asks before anything that needs
    /// the wipe done (`WalletKeyStore`'s `ensureInstallCleared`), so a check
    /// the launch had to defer (a Keychain or a file it could not read) is
    /// retried in the same process once it can. The same three signals
    /// decide, so a stale-empty defaults read never wipes a device whose
    /// container shows a wallet. An install proven not fresh is cleared even
    /// while the defaults marker waits for protected data.
    func ensureRecorded(keychain: any KeyValueStoring, wrappers: any KeyWrapperProviding) -> Bool {
        ensureCleared(keychain: keychain, wrappers: wrappers) == .cleared
    }

    /// ``ensureRecorded(keychain:wrappers:)`` with the reason it is not
    /// cleared, for the key store to tell the user the right thing.
    func ensureCleared(keychain: any KeyValueStoring, wrappers: any KeyWrapperProviding) -> InstallClearance {
        if isRecorded { return .cleared }
        switch check(keychain: keychain, wrappers: wrappers) {
        case .recorded, .notFresh, .fresh:
            return .cleared
        case .pending:
            return .pending
        case .setupFilesUnwritable:
            return .setupFilesUnwritable
        }
    }

    private static let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "InstallMarker")

    /// A fresh install whose file marker did not land: with protected data
    /// available that is not a locked container but a write the system
    /// refused (a full disk, say), worth telling the user; without it, just
    /// pending.
    private func unrecordedFresh() -> Check {
        guard protectedDataAvailable() else { return .pending }
        Self.logger.error("install marker file could not be written with protected data available")
        return .setupFilesUnwritable
    }

    /// Removes both forms of the marker. Debug reset only.
    func clearForTesting() {
        defaults.removeObject(forKey: Self.defaultsKey)
        try? fileManager.removeItem(at: fileMarkerURL)
    }

    /// Records the marker: the file marker first, then the defaults, and the
    /// defaults only once the file marker is in place and protected data is
    /// available (a defaults write while its plist cannot be read can
    /// replace it). Returns whether the file marker is in place, the form
    /// every later check reads first.
    @discardableResult
    private func record() -> Bool {
        let fileInPlace = Self.presence(of: fileMarkerURL, fileManager: fileManager) == .present
            || writeFileMarker()
        guard fileInPlace else { return false }
        if protectedDataAvailable() {
            defaults.set(Self.currentVersion, forKey: Self.defaultsKey)
        }
        return true
    }

    /// Best effort. Returns whether it landed.
    @discardableResult
    private func writeFileMarker() -> Bool {
        do {
            try fileManager.createDirectory(at: directory, withIntermediateDirectories: true)
            try Data("\(Self.currentVersion)".utf8).write(to: fileMarkerURL, options: [.atomic])
        } catch {
            return false
        }
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var url = fileMarkerURL
        try? url.setResourceValues(values)
        return true
    }

    /// Whether a file is there, keeping a lookup that failed apart from a
    /// confirmed absence. Only "no such file" is absent; a data-protection
    /// refusal or any other error is unknown.
    static func presence(of url: URL, fileManager: FileManager) -> KeyMaterialPresence {
        do {
            _ = try fileManager.attributesOfItem(atPath: url.path)
            return .present
        } catch let error as NSError {
            if error.domain == NSCocoaErrorDomain && error.code == NSFileReadNoSuchFileError {
                return .absent
            }
            if error.domain == NSPOSIXErrorDomain && error.code == Int(ENOENT) {
                return .absent
            }
            if let underlying = error.userInfo[NSUnderlyingErrorKey] as? NSError,
               underlying.domain == NSPOSIXErrorDomain, underlying.code == Int(ENOENT) {
                return .absent
            }
            return .unknown
        }
    }
}
