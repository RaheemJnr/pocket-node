import Foundation

/// Reads the wallet's decrypted key material. `WalletKeyStore` (an actor)
/// conforms via the extension below — its actor isolation already makes every
/// cross-boundary call implicitly asynchronous, so the non-`async` actor
/// method satisfies this `async` requirement without a wrapper. Tests
/// substitute a stub that never touches the Keychain or Secure Enclave.
protocol WalletKeyReading: WalletKeyLoading {}

extension WalletKeyStore: WalletKeyReading {}

/// Drives the recovery-phrase backup and verification flow.
///
/// Mirrors Android's `MnemonicBackupViewModel` step machine (`gate -> display
/// -> verify -> success`, `docs` in `ui/screens/onboarding/MnemonicBackupScreen.kt`),
/// simplified to the one key-material shape iOS has today: there is no
/// KDF-version split, just the app's single re-auth gate (`AuthService`).
///
/// The revealed words live in memory only for the `.display` and `.verify`
/// steps: `reveal()` populates them, and `onBackgrounded()` (the scene going
/// to the background, wired by the view to `scenePhase`) wipes them and
/// returns to `.gate` — the same ON_STOP re-arm Android does. Nothing here
/// ever logs or persists the phrase; only `WalletStore.mnemonicBackedUp` is
/// written, and that is a boolean.
@MainActor
@Observable
final class BackupViewModel {
    enum Step: Equatable {
        case gate
        /// A raw-key wallet has no mnemonic to back up; there is nothing to
        /// verify, so this step is terminal like `.success`.
        case noPhrase
        case display
        case verify
        case success
    }

    private(set) var step: Step = .gate

    /// Why the ``Step/noPhrase`` step has nothing to back up.
    enum NoPhraseReason: Equatable {
        /// Imported from a private key.
        case rawKey
        /// An account derived from `parentName`'s recovery phrase, which is
        /// the one to keep.
        case account(parentId: String, parentName: String)
        /// An account whose parent wallet is no longer listed.
        case orphanAccount
    }

    private(set) var noPhraseReason: NoPhraseReason = .rawKey
    private(set) var words: [String] = []
    private(set) var quiz: [BackupQuiz.Prompt] = []
    private(set) var selections: [Int: String] = [:]
    private(set) var isRevealing = false
    private(set) var errorMessage: String?

    private let walletKeyStore: any WalletKeyReading
    /// The wallet whose phrase this reveals. Nil when its record has no id
    /// that names a key slot: the reveal then fails the way a key read does.
    private let walletID: WalletKeyID?
    /// The record of the wallet whose phrase this reveals, pinned when the
    /// screen was built: the backup flag is written to this record, never to
    /// whichever wallet is active when the quiz ends. Nil when there was no
    /// readable record (onboarding over keys with no metadata).
    private let recordId: String?
    private let walletStore: any WalletRecordStoring
    private let auth: any AuthGating
    private let isOnboarding: Bool
    private let hasPin: () -> Bool
    private var rng: any RandomNumberGenerator
    /// Told when a reveal's decrypt proves the keys unusable on this device
    /// (``WalletKeyStoreError/provesKeysUnusable``), so the root can route to
    /// the restore instead of leaving the user on an error.
    private let onKeysUnusable: @MainActor () -> Void

    /// Bumped on every ``onBackgrounded()``. With ``AuthGating/lockGeneration``
    /// it makes up the generation a reveal records before it prompts or reads
    /// (see ``reveal()``), the same guard as Android's `stopGeneration` in
    /// `MnemonicBackupScreen`.
    @ObservationIgnored private var stopGeneration = 0

    /// - Parameters:
    ///   - isOnboarding: true only on the single first-run hop straight out of
    ///     wallet creation, before `InitialPinSetup` runs.
    ///   - hasPin: re-checked on every `reveal()`, not cached, so the
    ///     exemption cannot outlive the PIN it was granted for — the same
    ///     safeguard as Android's `isOnboardingExempt`.
    ///   - rng: seed a deterministic generator in tests; defaults to the
    ///     system RNG in production.
    init(
        walletKeyStore: any WalletKeyReading,
        walletID: WalletKeyID?,
        recordId: String? = nil,
        walletStore: any WalletRecordStoring,
        auth: any AuthGating,
        isOnboarding: Bool,
        hasPin: @escaping () -> Bool,
        rng: any RandomNumberGenerator = SystemRandomNumberGenerator(),
        onKeysUnusable: @escaping @MainActor () -> Void = {}
    ) {
        self.onKeysUnusable = onKeysUnusable
        self.walletKeyStore = walletKeyStore
        self.walletID = walletID
        // A key slot is named by its record's id verbatim (`WalletKeyID`), so
        // with no record id given the slot's id names the same record.
        self.recordId = recordId ?? walletID?.rawValue
        self.walletStore = walletStore
        self.auth = auth
        self.isOnboarding = isOnboarding
        self.hasPin = hasPin
        self.rng = rng
    }

    /// True only when this is a verified onboarding run: the route claims it
    /// AND there is genuinely no PIN yet. A stale `isOnboarding` flag can
    /// never skip the gate on its own once a PIN exists.
    private var isOnboardingExempt: Bool { isOnboarding && !hasPin() }

    /// Runs the re-auth gate (unless exempt) and decrypts the wallet. Safe to
    /// call again after a cancelled or failed attempt — the gate step stays
    /// put until this succeeds.
    ///
    /// Both awaits here can outlast the screen: the app can go to the
    /// background, or the session can lock, while the prompt is up or the key
    /// is being read. ``onBackgrounded()`` is a no-op on ``Step/gate``, so
    /// without a check the read would land afterwards and put the phrase back
    /// on screen. The generation is recorded before the first await and
    /// re-checked after each one; a reveal that finds it moved is dropped
    /// without decrypting (after the prompt) or without showing anything
    /// (after the read). The dropped bundle's strings are released here and
    /// never copied into ``words``; Swift offers no supported way to zero a
    /// `String`, which is why nothing retains them.
    func reveal() async {
        guard !isRevealing else { return }
        isRevealing = true
        errorMessage = nil
        defer { isRevealing = false }

        // A wallet with no recovery phrase of its own (a raw key, or a
        // sub-account that derives from its parent's phrase) has nothing to
        // reveal: say so without a prompt.
        if let recordId, let record = walletStore.record(id: recordId), !record.hasOwnPhrase {
            if let parentId = record.parentWalletId {
                if let parent = walletStore.record(id: parentId) {
                    noPhraseReason = .account(parentId: parent.id, parentName: parent.name)
                } else {
                    noPhraseReason = .orphanAccount
                }
            } else {
                noPhraseReason = .rawKey
            }
            step = .noPhrase
            return
        }

        let generation = currentGeneration

        var authContext: EvaluatedAuthContext?
        if !isOnboardingExempt {
            let grant = await auth.requireKeyAuthGrant(reason: Self.revealReason, keyID: walletID)
            switch grant {
            case let .granted(evaluated):
                authContext = evaluated
            case .declined:
                return
            case .interrupted:
                // Not the user's refusal: say so, unless the app locked or
                // backgrounded meanwhile and nobody is watching this screen.
                if generation == currentGeneration { errorMessage = AuthCopy.interrupted }
                return
            case .failed:
                if generation == currentGeneration { errorMessage = AuthCopy.verificationFailed }
                return
            }
            guard generation == currentGeneration else {
                grant.discard()
                return
            }
        }
        defer { authContext?.invalidate() }

        do {
            guard let walletID else { throw WalletKeyStoreError.notFound }
            let bundle = try await walletKeyStore.load(for: walletID, reason: Self.revealReason, authContext: authContext)
            guard generation == currentGeneration else { return }
            // The read awaited: a wallet removed meanwhile is not one whose
            // words may be shown. Onboarding keeps its exemption (a record
            // that cannot be read there does not stop the flow).
            guard isOnboarding || recordStillListed else {
                step = .gate
                return
            }
            guard let mnemonic = bundle.mnemonic, !mnemonic.isEmpty else {
                step = .noPhrase
                return
            }
            words = mnemonic.split(separator: " ").map(String.init)
            quiz = BackupQuiz.generate(words: words, rng: &rng)
            selections = [:]
            step = .display
        } catch {
            // Reported even when the reveal itself has gone stale: the keys
            // are unusable either way, and the root decides where to go.
            if let keyError = error as? WalletKeyStoreError, keyError.provesKeysUnusable {
                onKeysUnusable()
            }
            // A failure that lands after a background or lock is as stale as
            // a success: say nothing about a reveal nobody is watching.
            guard generation == currentGeneration else { return }
            if let keyError = error as? WalletKeyStoreError, keyError == .authenticationCancelled {
                // The user tapped Cancel on the Secure Enclave's own sheet
                // (the PIN path): their own no, so quiet.
                return
            }
            if let keyError = error as? WalletKeyStoreError, keyError == .authenticationInterrupted {
                // The unwrap prompt was cancelled by the system or app, after
                // our own gate passed: not a refusal, so not silent.
                errorMessage = AuthCopy.interrupted
                return
            }
            errorMessage = Self.unreadableKeyMaterialMessage
        }
    }

    /// Moves from the word grid to the verify quiz. No-op off `.display` so a
    /// stray call (e.g. a duplicate button tap) cannot skip state.
    func advanceToVerify() {
        guard step == .display else { return }
        step = .verify
    }

    /// Records the user's choice for one quiz position.
    func select(position: Int, word: String) {
        guard step == .verify else { return }
        selections[position] = word
        errorMessage = nil
    }

    /// Whether every quiz prompt has an answer, so the view can enable the
    /// "Verify" button only once the quiz is fully answered.
    var canSubmitVerify: Bool {
        !quiz.isEmpty && quiz.allSatisfy { selections[$0.position] != nil }
    }

    /// Checks every selection against the quiz. A full match marks the wallet
    /// backed up and advances to `.success`; any miss clears the selections
    /// and regenerates the quiz with fresh positions and choices, so a lucky
    /// repeat guess on the same layout cannot pass.
    func submitVerify() {
        guard step == .verify else { return }
        guard !quiz.isEmpty else { return }
        let allCorrect = quiz.allSatisfy { selections[$0.position] == $0.correctWord }
        guard allCorrect else {
            quiz = BackupQuiz.generate(words: words, rng: &rng)
            selections = [:]
            errorMessage = String(localized: "backup.quiz_wrong", defaultValue: "Some words are incorrect. Try again.", comment: "Verify quiz: at least one answer is wrong")
            return
        }
        markBackedUpAndComplete()
    }

    /// Persists `mnemonicBackedUp = true` against the stored wallet record and
    /// advances to `.success`, wiping the phrase from memory. Only reachable
    /// from a passing `submitVerify()`. A missing wallet record or a failed
    /// save is a hard stop, not a silent success: `.verify` stays put with the
    /// words and selections intact so the user can retry, rather than being
    /// told the backup is done when it was never recorded.
    ///
    /// One exception: during onboarding, a record that cannot be loaded at
    /// all (`wallet.json` missing or undecodable while the keys are there)
    /// does not stop the flow. Onboarding resumes such a wallet at this step
    /// (`OnboardingViewModel.resumeStep(for:)`), and holding it here would
    /// keep the user from ever reaching PIN setup, with nothing a retry could
    /// change. The flag is skipped and logged instead; the only cost is that
    /// the backup reminder may show again later.
    private func markBackedUpAndComplete() {
        guard let recordId, walletStore.record(id: recordId) != nil else {
            if isOnboarding {
                NSLog("W/BackupViewModel: no readable wallet record, backup verified but not recorded")
                wipeWords()
                step = .success
                return
            }
            errorMessage = Self.saveFailedMessage
            return
        }
        do {
            try walletStore.update(id: recordId) { $0.with(mnemonicBackedUp: true) }
        } catch {
            errorMessage = Self.saveFailedMessage
            return
        }
        wipeWords()
        step = .success
    }

    /// Whether the pinned record is still listed.
    private var recordStillListed: Bool {
        guard let recordId else { return false }
        return walletStore.record(id: recordId) != nil
    }

    /// Called when the scene goes to the background. Wipes the phrase and
    /// returns to the gate on the two steps that show it, matching Android's
    /// `onBackgrounded` (called from `ON_STOP`). On every step it also ends
    /// any reveal still in flight (see ``reveal()``).
    func onBackgrounded() {
        stopGeneration += 1
        guard step == .display || step == .verify else { return }
        wipeWords()
        step = .gate
    }

    /// Called when the OS posts `UIApplication.userDidTakeScreenshotNotification`
    /// while the phrase is on screen. `PrivacyShield` cannot block a
    /// screenshot itself — iOS exposes no such API for ordinary views — so
    /// this is the mitigation: wipe the phrase, drop back to the gate, and
    /// tell the user why so the disappearance is not mistaken for a bug.
    func onScreenshotTaken() {
        guard step == .display || step == .verify else { return }
        wipeWords()
        step = .gate
        errorMessage = Self.screenshotTakenMessage
    }

    private struct Generation: Equatable {
        let stop: Int
        let lock: Int
    }

    private var currentGeneration: Generation {
        Generation(stop: stopGeneration, lock: auth.lockGeneration)
    }

    private func wipeWords() {
        words = []
        quiz = []
        selections = [:]
        errorMessage = nil
    }

    static var revealReason: String { String(localized: "backup.reveal", defaultValue: "Reveal recovery phrase", comment: "Backup screen button that shows the phrase after Face ID or the PIN") }

    static var unreadableKeyMaterialMessage: String {
        String(localized: "backup.keys_unreadable", defaultValue: "Could not read this wallet's keys. Restore from your recovery phrase if this persists.", comment: "Backup reveal failed: the keys could not be read")
    }

    static var saveFailedMessage: String { String(localized: "backup.save_failed", defaultValue: "Could not save your backup status. Try again.", comment: "Backup verified but the flag could not be saved") }

    static var screenshotTakenMessage: String {
        String(localized: "backup.screenshot_hidden", defaultValue: "A screenshot was taken. For your safety the phrase was hidden; reveal it again to continue.", comment: "Backup screen after a screenshot hid the phrase")
    }
}
