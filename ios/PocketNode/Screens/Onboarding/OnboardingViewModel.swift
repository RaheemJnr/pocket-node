import Foundation
import Observation
@preconcurrency import PocketNodeCore

/// Drives the first-run flow: welcome, then create or import, then the backup
/// step, then the PIN.
///
/// Screen order mirrors Android (`OnboardingScreen` to `MnemonicBackupScreen`
/// to `InitialPinSetupScreen` to Home), with one deliberate difference: a
/// wallet imported from a phrase or a raw key skips the backup step, because
/// the user already holds the phrase or has no phrase at all. That is the same
/// distinction Android draws with `mnemonicBackedUp`.
///
/// This view model never holds the generated phrase. `WalletCreator` has
/// already stored the wallet by the time ``Step/backup`` is reached, so the
/// backup screen reads the words back out of the key store through
/// `BackupViewModel.reveal()`, the same path it uses outside onboarding. That
/// leaves exactly one copy of the phrase in memory, owned by the screen that
/// shows it and wiped when the app is backgrounded.
@MainActor
@Observable
final class OnboardingViewModel {
    enum Step: Equatable {
        /// Create or import.
        case welcome
        /// Choosing word count and name for a new wallet.
        case create
        /// Entering a phrase or a private key.
        case importWallet
        /// Showing and verifying the freshly generated phrase, through
        /// ``BackupView`` in onboarding mode.
        case backup
        /// Choosing the app PIN and opting into biometrics.
        case pinSetup
        /// Asking whether to turn on wallet notifications. Never resumed into:
        /// a process killed here comes back at ``done``, so the question never
        /// blocks the wallet (the Home card covers anyone who skipped it).
        case notifications
        /// Onboarding is over; the root view moves on to the wallet.
        case done
    }

    private(set) var step: Step = .welcome

    /// What this flow is for.
    enum Purpose: Equatable {
        /// The device's first wallet, or a recovery of one (the default).
        case firstRun
        /// Another wallet, added from the Wallets screen beside the ones
        /// already here. No PIN step, no restore hint, no welcome: the
        /// screen that hosts it shows the choices and the create and import
        /// forms, and ``onAdded`` hears when a wallet landed.
        case add
    }

    private(set) var purpose: Purpose = .firstRun

    /// A wallet an add flow stored, handed to the host screen.
    struct AddedWallet: Equatable {
        let record: WalletRecord
        /// True for a generated wallet, whose phrase still has to be backed
        /// up; false for an import.
        let wasCreated: Bool
        /// True for an account derived from another wallet's recovery
        /// phrase. It copies its parent's sync choice, so it neither needs a
        /// backup nor asks for a sync choice of its own.
        let isSubAccount: Bool

        init(record: WalletRecord, wasCreated: Bool, isSubAccount: Bool = false) {
            self.record = record
            self.wasCreated = wasCreated
            self.isSubAccount = isSubAccount
        }
    }

    /// Told once a wallet was added (``Purpose/add``), while the flow still
    /// reads as busy, so the host can switch to it before the form comes
    /// back to life.
    private var onAdded: (@MainActor (AddedWallet) async -> Void)?

    /// True while a create or import is in flight. Every button that starts one
    /// is disabled on it, so a double tap cannot produce two wallets.
    private(set) var isBusy = false

    /// The last failure, already turned into something a user can read.
    private(set) var errorMessage: String?

    private let creator: WalletCreator

    /// Runs before a new wallet is created or imported. `LaunchGate` clears a
    /// PIN left behind with no wallet there and answers whether the wallet
    /// may be started; false means a PIN is still stored that the PIN step
    /// would refuse to replace, so nothing is created.
    private let prepareNewWallet: @MainActor () async -> Bool

    /// Which key recovery this flow is, when it is not a first run.
    enum KeyRecovery: Equatable {
        /// Put keys back under `record`: missing keys (a backup restored onto
        /// a new phone) or, with `keysInvalidated`, an envelope this device
        /// can no longer decrypt. Only the phrase or key for `record` is
        /// accepted.
        case restore(WalletRecord, keysInvalidated: Bool)
        /// Unusable keys with no metadata to check against: any phrase or
        /// key replaces them.
        case replaceUnusableKeys
        /// Keys with no metadata that no single wallet provably owns: any
        /// phrase or key is restored under a new id, beside them.
        case unmatchedKeys
    }

    /// The recovery this flow runs, or nil for a first run.
    let keyRecovery: KeyRecovery?

    /// The wallet whose keys are being restored, when this flow is a restore
    /// for a known wallet (see ``init(creator:restoring:keysInvalidated:hasPin:)``).
    var restoringRecord: WalletRecord? {
        guard case .restore(let record, _) = keyRecovery else { return nil }
        return record
    }

    /// True for a restore whose old envelope is still here but unusable.
    var restoresInvalidatedKeys: Bool {
        guard case .restore(_, let invalidated) = keyRecovery else { return false }
        return invalidated
    }

    /// True for the import over unusable keys with no metadata.
    var replacesUnusableKeys: Bool { keyRecovery == .replaceUnusableKeys }

    /// True for the restore beside keys no record matches.
    var restoresUnmatchedKeys: Bool { keyRecovery == .unmatchedKeys }

    /// The explanation the import screen opens with for a recovery that has
    /// no wallet to name: the import over unusable keys, or the restore
    /// beside unmatched keys. Nil otherwise.
    var recoveryHeaderMessage: String? {
        switch keyRecovery {
        case .replaceUnusableKeys: return Self.replaceUnusableKeysMessage
        case .unmatchedKeys: return Self.unmatchedKeysMessage
        case .restore, nil: return nil
        }
    }

    /// Re-read after a restore: a PIN that survived is left alone, rather than
    /// letting the restore replace it without knowing it.
    private let hasPin: () -> Bool

    /// Decrypts the keys once more, for a restore whose envelope was only
    /// suspended (``KeyHealth/suspended``). Nil when there is nothing to
    /// retry, which hides the action.
    private let retryUnlockAction: (@MainActor () async throws -> Void)?

    /// True when the restore screen offers "Try unlocking again".
    var canRetryUnlock: Bool { retryUnlockAction != nil }

    /// The action's title.
    static var retryUnlockTitle: String {
        String(localized: "onboarding.retry_unlock_title", defaultValue: "Try unlocking again", comment: "Onboarding and restore: retry unlock title. The action's title.")
    }

    /// How many "Try unlocking again" attempts have failed in this session.
    /// A dismissed prompt is not a failed attempt.
    private(set) var failedRetryUnlocks = 0

    /// True once enough attempts have failed that the way out is worth
    /// saying (``reinstallHint``).
    var showsReinstallHint: Bool { Self.showsReinstallHint(failedAttempts: failedRetryUnlocks) }

    /// After three failed attempts.
    static func showsReinstallHint(failedAttempts: Int) -> Bool {
        failedAttempts >= 3
    }

    /// The extra line shown after repeated failures, with a PIN set and no
    /// other wallet: Forgot PIN on the lock screen (reached by closing and
    /// opening the app) erases this iPhone's wallets, so each can be restored
    /// from its phrase.
    static var reinstallHint: String {
        String(localized: "onboarding.reinstall_hint", defaultValue: "If this keeps failing, close Pocket Node, open it again and use Forgot PIN on the lock screen to erase this iPhone's wallets, then restore each one from its recovery phrase.", comment: "Onboarding and restore: reinstall hint. The extra line shown after repeated failures, with a PIN set and no other wallet: Forgot PIN on the lock screen (reached by closing and opening the app) erases this iPhone's wallets, so each can be restored from its phrase.")
    }

    /// The same with other wallets on this iPhone: switching to one comes
    /// first, so a healthy wallet is not erased for this one's sake.
    static var reinstallHintWithOtherWallets: String {
        String(localized: "onboarding.reinstall_hint_with_other_wallets", defaultValue: "If this keeps failing, use a different wallet for now, or close Pocket Node, open it again and use Forgot PIN on the lock screen to erase this iPhone's wallets, then restore each one from its recovery phrase.", comment: "Onboarding and restore: reinstall hint with other wallets. The same with other wallets on this iPhone: switching to one comes first, so a healthy wallet is not erased for this one's sake.")
    }

    /// The same line with no PIN set, where there is no lock screen and so no
    /// Forgot PIN: a fresh install wipes the Keychain items (`InstallMarker`).
    static var reinstallHintWithoutPin: String {
        String(localized: "onboarding.reinstall_hint_without_pin", defaultValue: "If this keeps failing, delete Pocket Node, install it again and restore with your recovery phrase.", comment: "Onboarding and restore: reinstall hint without pin. The same line with no PIN set, where there is no lock screen and so no Forgot PIN: a fresh install wipes the Keychain items (`InstallMarker`).")
    }

    /// The hint for whether a PIN is set and whether other wallets are here.
    static func reinstallHint(hasPin: Bool, otherWallets: Bool = false) -> String {
        guard hasPin else { return reinstallHintWithoutPin }
        return otherWallets ? reinstallHintWithOtherWallets : reinstallHint
    }

    /// This flow's hint, by whether a PIN is set right now and whether the
    /// restore offers another wallet.
    var reinstallHintText: String { Self.reinstallHint(hasPin: hasPin(), otherWallets: !otherWallets.isEmpty) }

    // MARK: - Another wallet instead

    /// A listed wallet the restore screen can open instead of the broken
    /// one. A name only: no address is shown for a wallet not being restored.
    struct SwitchTarget: Equatable, Identifiable {
        let id: String
        let name: String
    }

    /// The other listed wallets this restore can switch to ("Use a different
    /// wallet"). Empty hides the action.
    private(set) var otherWallets: [SwitchTarget] = []

    /// Makes the given wallet active instead of the one being restored;
    /// refused when the re-check failed, busy while a payment or DAO
    /// operation runs. Set with ``otherWallets``.
    private var onSwitch: (@MainActor (String) async -> SwitchAwayResult)?

    /// Shown when a switch was refused.
    private(set) var switchErrorMessage: String?

    /// How many wallets the list holds, for the "Restoring" line.
    private(set) var listedWalletCount = 1

    static var switchWalletTitle: String {
        String(localized: "onboarding.switch_wallet_title", defaultValue: "Use a different wallet", comment: "Onboarding and restore: switch wallet title")
    }
    static var switchWalletDialogTitle: String {
        String(localized: "onboarding.switch_wallet_dialog_title", defaultValue: "Open another wallet", comment: "Onboarding and restore: switch wallet dialog title")
    }
    static var switchFailedMessage: String {
        String(localized: "onboarding.switch_failed_message", defaultValue: "That wallet could not be opened. Try again.", comment: "Onboarding and restore: switch failed message")
    }

    /// The line naming the wallet being restored, shown when there are
    /// several. Nil with one wallet.
    var restoringLine: String? {
        guard listedWalletCount > 1, let record = restoringRecord else { return nil }
        let name = WalletDisplayName.name(record.name)
        return String(localized: "onboarding.restoring_line", defaultValue: "Restoring \"\(name)\"", comment: "Restore screen, with several wallets listed. The argument is the name of the wallet being restored")
    }

    /// Offers "Use a different wallet" on this restore.
    func offerSwitch(to targets: [SwitchTarget], listedWalletCount: Int, onSwitch: @escaping @MainActor (String) async -> SwitchAwayResult) {
        otherWallets = targets
        self.listedWalletCount = listedWalletCount
        self.onSwitch = targets.isEmpty ? nil : onSwitch
    }

    /// "Open another wallet" > a name. On success the root routes again; on
    /// a refusal the screen says so and stays.
    func switchWallet(to id: String) async {
        guard let onSwitch, !isBusy else { return }
        isBusy = true
        switchErrorMessage = nil
        let result = await onSwitch(id)
        isBusy = false
        switch result {
        case .switched: break
        case .refused: switchErrorMessage = Self.switchFailedMessage
        case .busy(let reason): switchErrorMessage = reason.message
        }
    }

    /// The explanation the restore screen opens with, for this flow's
    /// record: suspended keys (a retry is offered), invalidated keys, or
    /// missing keys. Nil when this is not a restore for a known wallet.
    var restoreExplanation: String? {
        guard let record = restoringRecord else { return nil }
        let rawKey = record.type == WalletCreator.typeRawKey
        // An account restores from its parent's phrase, not a key of its own.
        if record.parentWalletId != nil {
            let line = Self.accountRestoreMessage(parent: creator.parentName(of: record))
            return canRetryUnlock ? Self.suspendedAccountRestoreMessage(line) : line
        }
        if canRetryUnlock {
            return rawKey ? Self.suspendedKeyRestoreMessage : Self.suspendedPhraseRestoreMessage
        }
        if restoresInvalidatedKeys {
            return rawKey ? Self.invalidatedKeyRestoreMessage : Self.invalidatedPhraseRestoreMessage
        }
        return rawKey ? Self.missingKeyRestoreMessage : Self.missingPhraseRestoreMessage
    }

    /// What the restore for an account says: the phrase is its parent's.
    static func accountRestoreMessage(parent: String?) -> String {
        guard let parent else { return String(localized: "onboarding.account_restore_unknown_parent", defaultValue: "Enter the recovery phrase this account came from.", comment: "Restore screen for a sub-account whose parent wallet is not listed") }
        return String(localized: "onboarding.account_restore", defaultValue: "Enter the recovery phrase of \(parent). This account comes from it.", comment: "Restore screen for a sub-account. The argument is the parent wallet's name")
    }

    /// An account's restore line after its keys could not be unlocked.
    static func suspendedAccountRestoreMessage(_ line: String) -> String {
        String(localized: "onboarding.suspended_account_restore", defaultValue: "Your wallet keys could not be unlocked. Try unlocking again, or: \(line)", comment: "Restore screen for a sub-account whose keys did not unlock. The argument is a full sentence saying which recovery phrase to enter")
    }

    /// For keys that are suspended: they may still unlock, so the screen
    /// does not say the device "can no longer" unlock them.
    static var suspendedPhraseRestoreMessage: String {
        String(localized: "onboarding.suspended_phrase_restore_message", defaultValue: "Your wallet keys could not be unlocked. Try unlocking again, or enter the recovery phrase to restore it.", comment: "Onboarding and restore: suspended phrase restore message. For keys that are suspended: they may still unlock, so the screen does not say the device \"can no longer\" unlock them.")
    }

    /// ``suspendedPhraseRestoreMessage`` for a raw-key wallet.
    static var suspendedKeyRestoreMessage: String {
        String(localized: "onboarding.suspended_key_restore_message", defaultValue: "Your wallet keys could not be unlocked. Try unlocking again, or enter the private key to restore it.", comment: "Onboarding and restore: suspended key restore message. ``suspendedPhraseRestoreMessage`` for a raw-key wallet.")
    }

    /// - Parameter step: where the flow starts. ``Step/welcome`` for a device
    ///   with no wallet; ``resumeStep(for:)`` for one whose onboarding was cut
    ///   short after the wallet was stored (see ``launchDestination(hasWallet:pinPresence:record:)``).
    ///   - restoreHint: what the import needs to use a restore hint file
    ///     (#559). Nil hides the "Use a restore hint file" row.
    init(
        creator: WalletCreator,
        resumingAt step: Step = .welcome,
        prepareNewWallet: @escaping @MainActor () async -> Bool = { true },
        restoreHint: RestoreHintSupport? = nil
    ) {
        self.creator = creator
        self.prepareNewWallet = prepareNewWallet
        self.keyRecovery = nil
        self.hasPin = { false }
        self.retryUnlockAction = nil
        self.restoreHint = restoreHint
        self.step = step
    }

    /// A flow that adds another wallet beside the ones listed (the Wallets
    /// screen's "Add wallet"). It runs the creator's add entries, which refuse
    /// while the session is locked or a wallet change is running, and tells
    /// `onAdded` what landed. The generated phrase is never kept here.
    convenience init(
        creator: WalletCreator,
        adding onAdded: @escaping @MainActor (AddedWallet) async -> Void
    ) {
        self.init(creator: creator)
        self.purpose = .add
        self.onAdded = onAdded
    }

    /// A restore for a wallet whose metadata is on this device but whose keys
    /// are not, the state a backup restored onto a new phone leaves (the
    /// Keychain envelope is `ThisDeviceOnly` and does not travel). The flow
    /// opens on the import step, and a phrase or key is accepted only if it
    /// is the one for `record`; it then replaces the key-less entry under the
    /// same id and address. There is no way back to the welcome step: the
    /// device already has this wallet, so creating another would be refused.
    ///
    /// `keysInvalidated` is the same restore for an envelope that is still
    /// here but that this device can no longer decrypt (a change to Face ID
    /// or the passcode, say); only the screen's explanation differs.
    ///
    /// `retryUnlock`, for keys that are only suspended, adds "Try unlocking
    /// again": it decrypts once more, and if that works the wallet opens as
    /// it was (``retryUnlock()``).
    convenience init(
        creator: WalletCreator,
        restoring record: WalletRecord,
        keysInvalidated: Bool = false,
        hasPin: @escaping () -> Bool,
        retryUnlock: (@MainActor () async throws -> Void)? = nil
    ) {
        self.init(
            creator: creator,
            keyRecovery: .restore(record, keysInvalidated: keysInvalidated),
            hasPin: hasPin,
            retryUnlock: retryUnlock
        )
    }

    /// An import over key material this device can no longer decrypt, with
    /// no metadata left to say which wallet it was. Any phrase or key is
    /// accepted and replaces the unusable keys; a PIN that is there stays.
    static func replacingUnusableKeys(
        creator: WalletCreator,
        hasPin: @escaping () -> Bool,
        restoreHint: RestoreHintSupport? = nil
    ) -> OnboardingViewModel {
        OnboardingViewModel(
            creator: creator,
            keyRecovery: .replaceUnusableKeys,
            hasPin: hasPin,
            restoreHint: restoreHint
        )
    }

    /// A restore on a device whose keys have no record and no single
    /// provable owner. Any phrase or key is restored as a new wallet under
    /// an id of its own; the keys already here stay as they are.
    static func restoringUnmatchedKeys(
        creator: WalletCreator,
        hasPin: @escaping () -> Bool,
        restoreHint: RestoreHintSupport? = nil
    ) -> OnboardingViewModel {
        OnboardingViewModel(
            creator: creator,
            keyRecovery: .unmatchedKeys,
            hasPin: hasPin,
            restoreHint: restoreHint
        )
    }

    private init(
        creator: WalletCreator,
        keyRecovery: KeyRecovery,
        hasPin: @escaping () -> Bool,
        retryUnlock: (@MainActor () async throws -> Void)? = nil,
        restoreHint: RestoreHintSupport? = nil
    ) {
        self.retryUnlockAction = retryUnlock
        self.restoreHint = restoreHint
        self.creator = creator
        // A recovery puts keys back on a device that already has a wallet's
        // key material; it never starts a new one from nothing, so there is
        // no orphaned PIN to clear first.
        self.prepareNewWallet = { true }
        self.keyRecovery = keyRecovery
        self.hasPin = hasPin
        self.step = .importWallet
    }

    /// True for every recovery flow: a restore for a known wallet, or the
    /// import over unusable keys. Neither has a welcome or create step.
    var isRestoring: Bool { keyRecovery != nil }

    /// The explanation the restore screen opens with for a wallet whose keys
    /// are not on this device. Neutral about the cause: a backup restored
    /// onto a new phone is the usual one, not the only one.
    static var missingPhraseRestoreMessage: String {
        String(localized: "onboarding.missing_phrase_restore_message", defaultValue: "This wallet's keys are no longer on this device. Enter the recovery phrase to restore it.", comment: "Onboarding and restore: missing phrase restore message. The explanation the restore screen opens with for a wallet whose keys are not on this device. Neutral about the cause: a backup restored onto a new phone is the usual one, not the only one.")
    }

    /// ``missingPhraseRestoreMessage`` for a raw-key wallet.
    static var missingKeyRestoreMessage: String {
        String(localized: "onboarding.missing_key_restore_message", defaultValue: "This wallet's keys are no longer on this device. Enter the private key to restore it.", comment: "Onboarding and restore: missing key restore message. ``missingPhraseRestoreMessage`` for a raw-key wallet.")
    }

    /// The explanation for a wallet whose envelope this device can no longer
    /// decrypt. No cause is claimed: the app cannot tell which one it was.
    static var invalidatedPhraseRestoreMessage: String {
        String(localized: "onboarding.invalidated_phrase_restore_message", defaultValue: "This device can no longer unlock this wallet's keys. Enter the recovery phrase to restore it.", comment: "Onboarding and restore: invalidated phrase restore message. The explanation for a wallet whose envelope this device can no longer decrypt. No cause is claimed: the app cannot tell which one it was.")
    }

    /// ``invalidatedPhraseRestoreMessage`` for a raw-key wallet.
    static var invalidatedKeyRestoreMessage: String {
        String(localized: "onboarding.invalidated_key_restore_message", defaultValue: "This device can no longer unlock this wallet's keys. Enter the private key to restore it.", comment: "Onboarding and restore: invalidated key restore message. ``invalidatedPhraseRestoreMessage`` for a raw-key wallet.")
    }

    /// The explanation for the import over unusable keys with no metadata.
    static var replaceUnusableKeysMessage: String {
        String(localized: "onboarding.replace_unusable_keys_message", defaultValue: "This device can no longer unlock the wallet that was here. Enter a recovery phrase or private key to restore a wallet.", comment: "Onboarding and restore: replace unusable keys message. The explanation for the import over unusable keys with no metadata.")
    }

    /// The explanation for the restore beside keys no record matches.
    static var unmatchedKeysMessage: String {
        String(localized: "onboarding.unmatched_keys_message", defaultValue: "Pocket Node found wallet keys on this iPhone that it cannot match to a wallet. Enter your recovery phrase or private key to restore your wallet. The keys already here are left as they are.", comment: "Onboarding and restore: unmatched keys message. The explanation for the restore beside keys no record matches.")
    }

    /// The secure storage is not ready: the reinstall cleanup has not run.
    static var storageSetupPendingMessage: String {
        String(localized: "onboarding.storage_setup_pending_message", defaultValue: "Pocket Node is still finishing setting up this iPhone's secure storage. Unlock your iPhone and try again. If this keeps happening, close Pocket Node and open it again.", comment: "Onboarding and restore: storage setup pending message. The secure storage is not ready: the reinstall cleanup has not run.")
    }

    /// The install's setup file could not be written although the iPhone is
    /// unlocked: most likely a full disk, which an unlock would not fix.
    static var setupFilesUnwritableMessage: String {
        String(localized: "onboarding.setup_files_unwritable_message", defaultValue: "Pocket Node could not save its setup files on this iPhone. Free up some storage, then close Pocket Node and open it again.", comment: "Onboarding and restore: setup files unwritable message. The install's setup file could not be written although the iPhone is unlocked: most likely a full disk, which an unlock would not fix.")
    }

    /// The secure storage is not ready: the legacy keys are still being moved.
    static var keyMovePendingMessage: String {
        String(localized: "onboarding.key_move_pending_message", defaultValue: "Pocket Node is still moving this iPhone's wallet keys to their new secure storage. Unlock your iPhone and try again. If this keeps happening, close Pocket Node and open it again.", comment: "Onboarding and restore: key move pending message. The secure storage is not ready: the legacy keys are still being moved.")
    }

    /// True for a restore of a wallet type this version cannot restore,
    /// neither a recovery phrase nor a raw private key (a record written by a
    /// later version, say). No phrase or key typed here could match it, so
    /// the screen says so instead of offering fields that refuse everything.
    var isUnsupportedRestore: Bool {
        guard let type = restoringRecord?.type else { return false }
        return type != WalletCreator.typeMnemonic && type != WalletCreator.typeRawKey
    }

    // MARK: - Launch and resume

    /// Where a launch lands: onboarding at a given step, or the wallet shell.
    enum LaunchDestination: Equatable {
        case onboarding(Step)
        case wallet
        /// Keys no record matches: the recovery-phrase restore under a new
        /// id (``restoringUnmatchedKeys(creator:hasPin:restoreHint:)``),
        /// never a backup step with no wallet to read the phrase from.
        case recoverUnmatchedKeys
    }

    /// Decides the launch from what is stored, not from anything remembered
    /// about the last run, so a process killed between storing the wallet and
    /// setting the PIN cannot skip the security steps.
    ///
    /// The wallet is stored before the backup and PIN steps run, so a wallet
    /// on disk says nothing about whether onboarding finished. What does is
    /// the PIN: onboarding is not over until one exists, and nothing else in
    /// the app can reach the wallet shell without one. So a wallet with a
    /// confirmed absent PIN resumes onboarding at its first unfinished step
    /// (``resumeStep(for:)``) instead of opening. A PIN that is present, or
    /// that cannot be read yet, goes to the wallet, which stays behind the
    /// lock screen until it is answered; if the unreadable store later turns
    /// out to hold no PIN, `RootView` re-runs this decision.
    ///
    /// Resuming at the PIN step when a PIN already exists would let whoever
    /// holds the phone replace it without knowing it, which is why only
    /// ``PinPresence/absent`` resumes.
    static func launchDestination(
        hasWallet: Bool,
        pinPresence: PinPresence,
        record: WalletRecord?
    ) -> LaunchDestination {
        guard hasWallet else { return .onboarding(.welcome) }
        guard pinPresence == .absent else { return .wallet }
        return .onboarding(resumeStep(for: record))
    }

    /// The first unfinished security step for a wallet that is already
    /// stored: the backup, for a generated phrase the user has not verified
    /// yet, otherwise the PIN. The same rule the live flow follows (a created
    /// wallet goes to backup, an imported one straight to the PIN), read back
    /// from the record's `type` and `mnemonicBackedUp` since those are what
    /// survive the process.
    ///
    /// No readable record (a `wallet.json` that failed to decode, or keys with
    /// no metadata) resumes at the backup too: the backup step reads the
    /// phrase from the key store, so it works without the record, and
    /// skipping it would risk a generated phrase never being written down.
    static func resumeStep(for record: WalletRecord?) -> Step {
        guard let record else { return .backup }
        guard record.hasOwnPhrase, !record.mnemonicBackedUp else {
            return .pinSetup
        }
        return .backup
    }

    // MARK: - Navigation

    func beginCreate() {
        // Never from a restore: the device already has this wallet.
        guard !isRestoring else { return }
        errorMessage = nil
        step = .create
    }

    func beginImport() {
        errorMessage = nil
        step = .importWallet
    }

    /// Back out of a create or import screen. Only reachable before a wallet
    /// has been stored, so there is nothing to undo.
    func backToWelcome() {
        // A restore has no welcome step: create and import would both be
        // refused, since the device already has this wallet.
        guard !isRestoring else { return }
        errorMessage = nil
        step = .welcome
    }

    func dismissError() {
        errorMessage = nil
    }

    /// Leaves the backup step, called from ``BackupView``'s "Done".
    ///
    /// `mnemonicBackedUp` is not written here: passing the verify quiz is what
    /// sets it, and `BackupViewModel` has already done so by the time the
    /// backup step calls this.
    func finishBackup() {
        errorMessage = nil
        step = .pinSetup
    }

    /// Called by ``PinSetupView`` once the PIN is stored and the biometric
    /// question has been answered.
    func finishPinSetup() {
        // The question comes after the PIN, for the device's first wallet and
        // for a restore, and only when it has not been decided already.
        if purpose == .firstRun, let notificationOptIn, !notificationOptIn.isDecided {
            step = .notifications
        } else {
            step = .done
        }
    }

    // MARK: - Notifications step

    /// The wallet notifications opt-in. Nil in tests and flows that have none,
    /// which skips the step.
    var notificationOptIn: NotificationOptIn?

    /// True after the system answered "no" to the permission request: the step
    /// then shows the denied copy with "Open Settings" and "Continue".
    private(set) var notificationsDenied = false

    /// "Turn on notifications": the only place onboarding asks for permission.
    func turnOnNotifications() async {
        guard step == .notifications, !isBusy, let notificationOptIn else { return }
        isBusy = true
        defer { isBusy = false }
        switch await notificationOptIn.requestAndEnable() {
        case .enabled:
            step = .done
        case .denied, .blockedBySystem:
            notificationsDenied = true
        case .undetermined, .busy:
            // The system did not answer: stay on the question, as it was.
            break
        }
    }

    /// "Not now": the question counts as asked, nothing is turned on.
    func skipNotifications() {
        guard step == .notifications else { return }
        notificationOptIn?.notNow()
        step = .done
    }

    /// "Continue" after a denial.
    func continueAfterDeniedNotifications() {
        guard step == .notifications else { return }
        step = .done
    }

    func openNotificationSettings() {
        notificationOptIn?.openNotificationSettings()
    }

    // MARK: - Wallet creation

    func createWallet(wordCount: Int, name: String) async {
        if purpose == .add {
            await run {
                // The returned phrase is dropped unread: Backup reads the
                // words back from the keys, behind a prompt.
                let record = try await self.creator.addCreatedWallet(wordCount: wordCount, name: name).record
                await self.onAdded?(AddedWallet(record: record, wasCreated: true))
            }
            return
        }
        await run {
            try await self.requireCleanStart()
            // The returned phrase is deliberately dropped: the wallet is
            // stored by now, and the backup step reads the words back from
            // the key store rather than from a second copy kept here.
            _ = try await self.creator.createWallet(wordCount: wordCount, name: name)
            self.step = .backup
        }
    }

    func importMnemonic(words: [String], name: String) async {
        if purpose == .add {
            await run {
                let record = try await self.creator.addImportedWallet(words: words, name: name).record
                await self.onAdded?(AddedWallet(record: record, wasCreated: false))
            }
            return
        }
        if let record = restoringRecord {
            await run {
                try await self.creator.restoreMnemonic(words: words, replacing: record)
                self.step = self.hasPin() ? .done : .pinSetup
            }
            return
        }
        if replacesUnusableKeys {
            await run {
                let created = try await self.creator.replaceUnusableKeys(words: words, name: name)
                await self.useRestoreHint(walletId: created.record.id, words: words)
                self.step = self.hasPin() ? .done : .pinSetup
            }
            return
        }
        if restoresUnmatchedKeys {
            await run {
                let created: CreatedWallet
                do {
                    created = try await self.creator.restoreUnmatchedKeys(words: words, name: name)
                } catch WalletCreationError.unmatchedKeysResolved {
                    // Nothing to restore here any more: hand back to the
                    // launch routing, which decides again.
                    self.step = .done
                    return
                }
                await self.useRestoreHint(walletId: created.record.id, words: words)
                self.step = self.hasPin() ? .done : .pinSetup
            }
            return
        }
        await run {
            try await self.requireCleanStart()
            let created = try await self.creator.importMnemonic(words: words, name: name)
            await self.useRestoreHint(walletId: created.record.id, words: words)
            // Nothing to back up: the user supplied the phrase.
            self.step = .pinSetup
        }
    }

    /// Adds the next account under `parentId` (``Purpose/add`` only). A blank
    /// `name` takes the default, "Sub-account N".
    func addSubAccount(parentId: String, name: String) async {
        guard purpose == .add else { return }
        await run {
            let record = try await self.creator.addSubAccount(parentId: parentId, name: name)
            await self.onAdded?(AddedWallet(record: record, wasCreated: false, isSubAccount: true))
        }
    }

    func importPrivateKey(hex: String, name: String) async {
        if purpose == .add {
            await run {
                let record = try await self.creator.addImportedWallet(privateKeyHex: hex, name: name).record
                await self.onAdded?(AddedWallet(record: record, wasCreated: false))
            }
            return
        }
        if let record = restoringRecord {
            await run {
                try await self.creator.restorePrivateKey(hex: hex, replacing: record)
                self.step = self.hasPin() ? .done : .pinSetup
            }
            return
        }
        if replacesUnusableKeys {
            await run {
                let created = try await self.creator.replaceUnusableKeys(privateKeyHex: hex, name: name)
                await self.useRestoreHint(walletId: created.record.id, privateKeyHex: hex)
                self.step = self.hasPin() ? .done : .pinSetup
            }
            return
        }
        if restoresUnmatchedKeys {
            await run {
                let created: CreatedWallet
                do {
                    created = try await self.creator.restoreUnmatchedKeys(privateKeyHex: hex, name: name)
                } catch WalletCreationError.unmatchedKeysResolved {
                    // Nothing to restore here any more: hand back to the
                    // launch routing, which decides again.
                    self.step = .done
                    return
                }
                await self.useRestoreHint(walletId: created.record.id, privateKeyHex: hex)
                self.step = self.hasPin() ? .done : .pinSetup
            }
            return
        }
        await run {
            try await self.requireCleanStart()
            let created = try await self.creator.importPrivateKey(hex: hex, name: name)
            await self.useRestoreHint(walletId: created.record.id, privateKeyHex: hex)
            self.step = .pinSetup
        }
    }

    /// The unmatched-keys restore's check when the app comes back to the
    /// front: once the keys are confirmed matched again (a migration that
    /// finished, a record that reappeared), the flow hands back to the launch
    /// routing instead of offering a restore that would be refused. Nothing
    /// changes while the Keychain cannot answer.
    func recheckUnmatchedKeys() async {
        guard restoresUnmatchedKeys, !isBusy, step == .importWallet else { return }
        let remain = await creator.unmatchedKeysRemain()
        guard remain == false, restoresUnmatchedKeys, !isBusy, step == .importWallet else { return }
        errorMessage = nil
        step = .done
    }

    /// "Try unlocking again": decrypts the keys once more. If it works the
    /// envelope is bound back to its key and the restore is over, as after a
    /// phrase (the PIN step only when there is no PIN). If it fails the
    /// screen stays, with the failure's message.
    func retryUnlock() async {
        guard let retryUnlockAction else { return }
        await run {
            do {
                try await retryUnlockAction()
            } catch {
                if Self.countsAsFailedAttempt(error) { self.failedRetryUnlocks += 1 }
                throw error
            }
            self.step = self.hasPin() ? .done : .pinSetup
        }
    }

    /// Why onboarding refused to start a wallet.
    enum StartError: Error, Equatable {
        /// A PIN from earlier app data could not be cleared.
        case staleAppData
    }

    private func requireCleanStart() async throws {
        guard await prepareNewWallet() else { throw StartError.staleAppData }
    }

    private func run(_ body: () async throws -> Void) async {
        guard !isBusy else { return }
        isBusy = true
        errorMessage = nil
        do {
            try await body()
        } catch {
            errorMessage = Self.message(for: error)
        }
        isBusy = false
    }

    // MARK: - Restore hint (#559)

    /// What the import needs to use a restore hint file.
    struct RestoreHintSupport {
        /// The network the restored wallet will sync on.
        let network: @MainActor () -> NetworkType
        /// `AuthGating.lockGeneration`: a lock while the hint is checked
        /// discards the result.
        let lockGeneration: @MainActor () -> Int
        /// Hands the outcome to Home's sync choice (`RestoreHintHandoff`).
        let deliver: @MainActor (PendingRestoreHint) -> Void
        /// The check itself. The shared codec and planner in production.
        var verify: @Sendable (String, RestoreHintMaterial, NetworkType) async -> RestoreHintVerification = {
            await RestoreHintVerifier.verify(fileText: $0, material: $1, network: $2)
        }
    }

    private let restoreHint: RestoreHintSupport?

    /// The picked file's text, held until the import uses it. Only the text:
    /// the file is picked before any phrase or key is entered, so no secret
    /// exists while the system picker is open.
    private(set) var restoreHintText: String?

    /// Why the last pick could not be used, shown under the row.
    private(set) var restoreHintPickError: String?

    /// The row is offered on a first-run import and on the import over
    /// unusable keys. A restore for a known wallet keeps that wallet's own
    /// sync choice, so it has none.
    var offersRestoreHint: Bool { restoreHint != nil && restoringRecord == nil }

    /// The file picker's answer.
    func pickRestoreHint(_ result: Result<URL, Error>) {
        guard case .success(let url) = result else { return }
        guard let text = RestoreHintFile.read(url: url) else {
            restoreHintText = nil
            restoreHintPickError = RestoreHintCopy.unreadable
            return
        }
        setRestoreHint(text: text)
    }

    /// Holds `text` as the hint to use. Split out of ``pickRestoreHint(_:)``
    /// so a test can hand over a file without a picker.
    func setRestoreHint(text: String) {
        restoreHintText = text
        restoreHintPickError = nil
    }

    func removeRestoreHint() {
        restoreHintText = nil
        restoreHintPickError = nil
    }

    /// Only builds the secret's material when a file is attached: an import
    /// without one never derives a second copy of anything.
    private func useRestoreHint(walletId: String, words: [String]) async {
        guard restoreHintText != nil else { return }
        await useRestoreHint(walletId: walletId, material: .mnemonic(WalletCreator.normalise(words)))
    }

    private func useRestoreHint(walletId: String, privateKeyHex hex: String) async {
        guard restoreHintText != nil else { return }
        guard let key = WalletCreator.decodePrivateKey(hex).map(RestoreHintKeyBytes.init) else {
            restoreHintText = nil
            return
        }
        // The box is shared with the check, so this wipe reaches the bytes it
        // read (the check also wipes them as soon as it has built the secret).
        defer { key.wipe() }
        await useRestoreHint(walletId: walletId, material: .privateKey(key))
    }

    /// Checks the held file against the secret just entered, off the main
    /// actor, and hands the outcome to Home. The secret is built and wiped
    /// inside the check (`RestoreHintVerifier`); the file text is dropped
    /// whatever happens. A lock while it runs discards the outcome: nothing
    /// from it is applied and the user picks a sync mode as usual.
    private func useRestoreHint(walletId: String, material: RestoreHintMaterial) async {
        guard let restoreHint, let text = restoreHintText else { return }
        restoreHintText = nil
        let generation = restoreHint.lockGeneration()
        let verification = await restoreHint.verify(text, material, restoreHint.network())
        guard restoreHint.lockGeneration() == generation else { return }
        restoreHint.deliver(PendingRestoreHint(walletId: walletId, verification: verification))
    }

    // MARK: - Error copy

    /// The phrase or key belongs to a wallet whose add has not finished.
    static var walletBeingAddedMessage: String {
        String(localized: "onboarding.wallet_being_added_message", defaultValue: "This wallet is still being added. Try again in a moment.", comment: "Onboarding and restore: wallet being added message. The phrase or key belongs to a wallet whose add has not finished.")
    }

    /// An added wallet was not given a name.
    static var nameRequiredMessage: String {
        String(localized: "onboarding.name_required_message", defaultValue: "Enter a wallet name", comment: "Onboarding and restore: name required message. An added wallet was not given a name.")
    }

    /// An added wallet's name is longer than a name may be.
    static var nameTooLongMessage: String {
        String(localized: "onboarding.name_too_long_message", defaultValue: "Use a name of 40 characters or fewer.", comment: "Onboarding and restore: name too long message. An added wallet's name is longer than a name may be.")
    }

    /// Another wallet already has the name. Shared with the rename, which
    /// says the same thing.
    static var duplicateNameMessage: String {
        String(localized: "onboarding.duplicate_name_message", defaultValue: "A wallet with this name already exists.", comment: "Onboarding and restore: duplicate name message. Another wallet already has the name. Shared with the rename, which says the same thing.")
    }
    static var parentChangedMessage: String {
        String(localized: "onboarding.parent_changed_message", defaultValue: "The wallet list changed. Check it and try again.", comment: "Onboarding and restore: parent changed message")
    }
    static var invalidAccountIndexMessage: String {
        String(localized: "onboarding.invalid_account_index_message", defaultValue: "This account cannot be restored here. Restore its wallet from the recovery phrase instead.", comment: "Onboarding and restore: invalid account index message")
    }
    static var parentIneligibleMessage: String {
        String(localized: "onboarding.parent_ineligible_message", defaultValue: "Accounts can only be added to a wallet with its own recovery phrase and working keys.", comment: "Onboarding and restore: parent ineligible message")
    }

    /// A wallet cannot be added right now (locked, no PIN, or a list this
    /// build cannot write).
    static var cannotAddWalletMessage: String {
        String(localized: "onboarding.cannot_add_wallet_message", defaultValue: "A wallet cannot be added right now. Unlock Pocket Node and try again.", comment: "Onboarding and restore: cannot add wallet message. A wallet cannot be added right now (locked, no PIN, or a list this build cannot write).")
    }

    /// The wallet is already listed, and its keys need restoring.
    static var walletNeedsRestoreMessage: String {
        String(localized: "onboarding.wallet_needs_restore_message", defaultValue: "This wallet is already on this iPhone and needs its keys restored. Open it and restore it from its recovery phrase.", comment: "Onboarding and restore: wallet needs restore message. The wallet is already listed, and its keys need restoring.")
    }

    /// An added wallet whose keys are saved but whose list write failed. It
    /// is listed at the next return to the app; nothing was lost.
    static var addedPendingSaveMessage: String {
        String(localized: "onboarding.added_pending_save_message", defaultValue: "The wallet's keys are saved, but the wallet list could not be updated. It will appear the next time you return to Pocket Node.", comment: "Onboarding and restore: added pending save message. An added wallet whose keys are saved but whose list write failed. It is listed at the next return to the app; nothing was lost.")
    }

    /// Shown when a PIN from earlier app data could not be cleared. Closing
    /// and reopening the app retries the cleanup at launch.
    static var staleAppDataMessage: String {
        String(localized: "onboarding.stale_app_data_message", defaultValue: "Could not clear old app data. Close the app and open it again, then try again.", comment: "Onboarding and restore: stale app data message. Shown when a PIN from earlier app data could not be cleared. Closing and reopening the app retries the cleanup at launch.")
    }

    /// Whether a failed unlock counts toward the reinstall / Forgot PIN hint.
    /// A user cancel (silent) and a system or app interruption (said out
    /// loud) are not key failures, so neither leads to advice that erases
    /// wallets.
    static func countsAsFailedAttempt(_ error: Error) -> Bool {
        if (error as? WalletCreationError)?.isInterruption == true { return false }
        return message(for: error) != nil
    }

    /// What the rebuild screen does with a failed rebuild that may be retried:
    /// whether it counts as a failed attempt, and the line to show instead of
    /// the generic key-failure copy (the interruption line, or none).
    static func rebuildRetryResult(failure: Error?) -> (counts: Bool, message: String?) {
        let error = failure ?? WalletCreationError.metadataStorageFailed
        let interrupted = (error as? WalletCreationError)?.isInterruption == true
        return (countsAsFailedAttempt(error), interrupted ? AuthCopy.interrupted : nil)
    }

    /// Maps a failure to what the user is told.
    ///
    /// `nil` for a cancelled authentication: the user dismissed the Face ID
    /// sheet themselves and knows why nothing happened, so an error banner
    /// would only be noise. Android's `OnboardingViewModel.persistErrorMessage`
    /// stays silent on its equivalent `Result.Cancelled` for the same reason.
    static func message(for error: Error) -> String? {
        if error as? StartError == .staleAppData {
            return staleAppDataMessage
        }
        guard let error = error as? WalletCreationError else {
            return String(localized: "onboarding.error.generic", defaultValue: "Something went wrong. Try again.", comment: "Wallet creation or import failed for an unexpected reason")
        }
        switch error {
        case .walletAlreadyExists:
            return String(localized: "onboarding.error.wallet_already_exists", defaultValue: "This device already has a wallet.", comment: "Wallet creation refused")
        case .invalidWordCount:
            return String(localized: "onboarding.error.invalid_word_count", defaultValue: "Choose 12 or 24 words.", comment: "Recovery phrase import refused: wrong number of words")
        case .invalidMnemonic:
            return String(localized: "onboarding.error.invalid_mnemonic", defaultValue: "Invalid recovery phrase. Check your words and try again.", comment: "Recovery phrase import refused")
        case .invalidPrivateKey:
            return String(localized: "onboarding.error.invalid_private_key", defaultValue: "That is not a valid private key. It should be 64 hexadecimal characters.", comment: "Private key import refused")
        case .keyStorageFailed(let reason):
            switch reason {
            case .authenticationCancelled:
                return nil
            case .authenticationInterrupted:
                return AuthCopy.interrupted
            case .authenticationFailed:
                return String(localized: "onboarding.error.authentication_failed", defaultValue: "Could not confirm it was you. Try again.", comment: "Face ID or the passcode failed while saving keys")
            case .keyInvalidated:
                return String(localized: "onboarding.error.key_invalidated", defaultValue: "This device's wallet keys are unusable. Import your wallet again.", comment: "Saving keys failed: the device key is gone")
            case .installCleanupPending:
                return storageSetupPendingMessage
            case .migrationPending:
                return keyMovePendingMessage
            case .installSetupUnwritable:
                return setupFilesUnwritableMessage
            default:
                return String(localized: "onboarding.error.save_failed", defaultValue: "Could not save your wallet. Try again.", comment: "Saving the wallet failed")
            }
        case .metadataStorageFailed:
            return String(localized: "onboarding.error.save_failed", defaultValue: "Could not save your wallet. Try again.", comment: "Saving the wallet failed")
        case .doesNotMatchWallet:
            return String(localized: "onboarding.error.does_not_match", defaultValue: "That does not match this wallet. Enter the recovery phrase or private key for the address shown.", comment: "Restore refused: the secret is for another wallet")
        case .unmatchedKeysResolved:
            // Never shown: the flow hands back to the launch routing.
            return nil
        case .keyReadFailed(let reason):
            // Dismissing the prompt is silent here as on every other path.
            if reason == .authenticationInterrupted { return AuthCopy.interrupted }
            return reason == .authenticationCancelled ? nil : String(localized: "onboarding.error.key_read_failed", defaultValue: "Could not read your wallet keys. Try again.", comment: "Reading the wallet keys failed")
        case .cannotAddWallet:
            return cannotAddWalletMessage
        case .walletAlreadyImported(let name):
            return String(localized: "onboarding.error.already_imported", defaultValue: "This wallet is already on this iPhone as \"\(name)\".", comment: "Import refused. The argument is the existing wallet's name")
        case .walletNeedsRestore:
            return walletNeedsRestoreMessage
        case .addedPendingSave:
            return addedPendingSaveMessage
        case .walletBeingAdded:
            return walletBeingAddedMessage
        case .nameRequired:
            return nameRequiredMessage
        case .nameTooLong:
            return nameTooLongMessage
        case .duplicateName:
            return duplicateNameMessage
        case .walletChangeBusy:
            return BusyReason.walletChange.message
        case .parentChanged:
            return parentChangedMessage
        case .parentIneligible:
            return parentIneligibleMessage
        case .invalidAccountIndex:
            return invalidAccountIndexMessage
        }
    }
}
