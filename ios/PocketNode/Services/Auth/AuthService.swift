import Foundation
import SwiftUI

/// Why ``AuthService`` refused a PIN operation outright.
enum AuthServiceError: Error, Equatable {
    /// ``AuthService/setPin(_:)`` was asked to set a PIN while one is stored
    /// (or may be) and the session has not proved it knows it.
    case pinAlreadySet
}

/// How the first step of Change PIN, checking the current PIN, ended.
enum PinChangeCheck: Equatable {
    /// The current PIN matched.
    case matched
    /// It did not. The attempt was counted.
    case wrong
    /// A lockout is running or the PIN is permanently locked. Nothing was checked.
    case lockedOut
    /// The store could not record the attempt, so nothing was checked.
    case storeUnavailable
    /// The app locked (or was not unlocked) since the flow began.
    case aborted
}

/// A request for the user to prove who they are before something sensitive
/// happens, raised by ``AuthService/requireAuth(reason:)``. The root view
/// presents it as a sheet; answering it resumes the caller.
struct AuthChallenge: Identifiable, Equatable {
    let id = UUID()
    /// Shown above the PIN pad, and used as the biometric prompt's reason.
    let reason: String
}

/// Session state and the lock gate.
///
/// Mirrors the Android rules:
///
/// - A cold start is always locked when a PIN exists (`AuthScreen`).
/// - Going to the background locks immediately, so whoever opens the app next
///   meets the lock screen rather than the wallet. It does not scrub the app
///   switcher thumbnail: iOS snapshots the window as the app is backgrounded,
///   and this lock races that snapshot rather than beating it. Blurring the
///   snapshot is a separate job (a cover window on `.inactive`) and is not
///   done yet.
/// - `.inactive` does not lock: it fires for a notification banner, a control
///   centre pull and a half-swiped app switcher, and locking on it would throw
///   the user out several times a session for nothing.
/// - Biometrics are opt-in and fall back to the app PIN, never to the device
///   passcode (see ``BiometricService``).
///
/// The service never presents UI itself. ``requireAuth(reason:)`` publishes a
/// ``challenge`` and suspends; whatever is showing the sheet resolves it with
/// ``resolveChallenge(granted:)``.
@MainActor
@Observable
final class AuthService {
    enum State: Equatable {
        /// No PIN is configured, so there is nothing to gate. Onboarding
        /// (#515) is what leaves this state.
        case noPin
        /// A PIN exists and the session is not authenticated.
        case locked
        /// Authenticated for this session.
        case unlocked
    }

    private(set) var state: State

    /// Bumped on every ``lock()`` call, including one that finds nothing to
    /// lock. Anything that reveals a secret after an await (the recovery
    /// phrase reveal) records it first and drops its result if it moved, so a
    /// secret never comes back behind the lock screen. The iOS side of
    /// Android's `ReauthLockEvents`.
    /// Not observed: no view reads it, and a bump on every background would
    /// otherwise invalidate whatever happened to read it.
    @ObservationIgnored private(set) var lockGeneration = 0

    /// True if no ``lock()`` has happened since `generation` was read. Every
    /// path that grants access after an await (a KDF, a biometric prompt)
    /// checks it before granting: the app may have gone to the background
    /// while it was suspended, and a proof that lands behind the lock must not
    /// open the wallet for whoever picks the phone up next.
    private func isCurrent(_ generation: Int) -> Bool {
        generation == lockGeneration
    }

    /// Outstanding ``requireAuth(reason:)`` request, if any.
    private(set) var challenge: AuthChallenge?

    /// Set when a biometric attempt failed for a reason worth telling the user
    /// about. Cleared on the next attempt and on a successful unlock.
    private(set) var biometricMessage: String?
    /// Why the last biometric switch change did not happen, when the prompt was
    /// interrupted rather than refused. Cleared by the next attempt.
    private(set) var biometricSwitchMessage: String?

    /// Set when the PIN store refused to record an attempt, so nothing was
    /// checked. Distinct from a wrong PIN: the user did nothing wrong and has
    /// lost no attempt. Cleared on the next try.
    private(set) var storeMessage: String?

    /// A line for the lock screen to show on its own, set when something the
    /// user was doing left the PIN in a state worth explaining (a PIN change
    /// that could not be confirmed). Cleared by ``markUnlocked()``.
    private(set) var lockNotice: String?

    let pin: PinService
    let biometrics: any BiometricAuthenticating

    /// Whether the key of the wallet an action targets will raise iOS's own
    /// Face ID / passcode prompt when it is used (a Secure Enclave key; false for a software key such
    /// as the simulator's). Asked by ``requireKeyAuthGrant(reason:)``: only
    /// then is the app PIN skipped, so there is never an action with no
    /// prompt at all. Set by `AppContainer`, which can reach the key store;
    /// the default says no, which keeps the PIN.
    @ObservationIgnored var keyRaisesOwnPrompt: @MainActor (WalletKeyID?) async -> Bool = { _ in false }

    private let preferences: UserDefaultsPreferences
    /// Set while ``unlockWithBiometrics()`` is running, so the lock screen's
    /// automatic prompt and a tap on its button cannot both raise one.
    private var isPromptingBiometrics = false

    /// True while a biometric prompt this service raised is on screen. The
    /// privacy shield stands down for it: the Face ID sheet makes the scene
    /// inactive, and covering the app over its own prompt is what made a send
    /// look abandoned.
    ///
    /// A count, not a flag: two prompts can overlap (the unlock prompt and a
    /// step-up, or two step-ups), and the first to finish must not bring the
    /// shield back over the second. Also counts the Secure Enclave's own
    /// prompts (``SystemPromptScope``), which a PIN-only wallet's key use
    /// raises.
    var isEvaluatingBiometrics: Bool { biometricPromptDepth + systemPromptDepth > 0 }
    private(set) var biometricPromptDepth = 0
    private(set) var systemPromptDepth = 0

    /// Marks a prompt as up. Pair with ``endOwnPrompt()``.
    func beginOwnPrompt() { biometricPromptDepth += 1 }
    func endOwnPrompt() { biometricPromptDepth = max(0, biometricPromptDepth - 1) }
    func setSystemPromptDepth(_ depth: Int) { systemPromptDepth = depth }
    private var challengeContinuation: CheckedContinuation<Bool, Never>?

    /// Whether the user has opted into unlocking with Face ID or Touch ID.
    /// Stored under the same key Android uses (`biometric_enabled`).
    var isBiometricEnabled: Bool {
        get { preferences.isBiometricEnabled }
        set { preferences.isBiometricEnabled = newValue }
    }

    /// Whether a send has to be re-authenticated. Not consumed yet; the send
    /// flow lands in a later M2 issue, and the flag is here so the setting and
    /// its key name match Android from the start.
    var isAuthBeforeSendEnabled: Bool {
        get { preferences.isAuthBeforeSendEnabled }
        set { preferences.isAuthBeforeSendEnabled = newValue }
    }

    var biometricAvailability: BiometricAvailability { biometrics.availability }

    /// True when the unlock screen should offer the biometric button: the user
    /// opted in, the sensor can actually run right now, and the PIN is not
    /// permanently locked.
    ///
    /// The permanent lock is the point: at 10 cumulative failures the wallet is
    /// recoverable only from the recovery phrase, and a face that still unlocks
    /// it would hand the whole escalation schedule back to anyone holding the
    /// phone. A *temporary* lockout still allows biometrics, matching Android,
    /// because that one is about slowing PIN guessing.
    ///
    /// False until the PIN's failure state has actually been read
    /// (``PinService/hasLoadedState``). On a cold start the permanent-lock
    /// flag starts as a placeholder `false`, and reading it before the first
    /// refresh would offer a face to a wallet that is permanently locked. The
    /// same goes for a refresh whose Keychain reads failed, and for a PIN that
    /// is not confirmed present.
    var canUseBiometrics: Bool {
        isBiometricEnabled
            && pin.pinPresence == .present
            && pin.hasLoadedState
            && biometrics.availability.canPrompt
            && !pin.isPermanentlyLocked
    }

    init(
        pin: PinService,
        biometrics: any BiometricAuthenticating = BiometricService(),
        preferences: UserDefaultsPreferences
    ) {
        self.pin = pin
        self.biometrics = biometrics
        self.preferences = preferences
        // Synchronous so the very first frame is already gated; `PinService`
        // seeds its presence from a non-prompting Keychain lookup in its own
        // init. Anything but a confirmed absence starts locked, so a store that
        // cannot be read yet (a prewarm launch before the first device unlock)
        // does not open the wallet.
        self.state = pin.pinPresence == .absent ? .noPin : .locked
        // The Secure Enclave's own prompts report here. The hop to the main
        // actor is queued from the unwrap's thread before the sheet can show.
        SystemPromptScope.shared.observe { [weak self] depth in
            DispatchQueue.main.async {
                MainActor.assumeIsolated { self?.setSystemPromptDepth(depth) }
            }
        }
    }

    // MARK: - Lock gate

    /// Re-reads the PIN state and re-derives ``state``.
    ///
    /// This can only ever tighten the gate. Nothing it reads is proof of who is
    /// holding the phone, so it never reaches ``State/unlocked``: only a
    /// verified PIN, a successful biometric result, or setting the PIN in this
    /// session does that. A PIN that appears from elsewhere (an unreadable
    /// store becoming readable, or another session's write) locks.
    func refresh() async {
        await pin.refresh()
        switch pin.pinPresence {
        case .absent:
            state = .noPin
        case .present, .unknown:
            if state == .noPin { state = .locked }
        }
    }

    /// True while the wallet must stay behind ``LockView``. Anything that is
    /// not a confirmed "no PIN" or an authenticated session gates.
    var isGated: Bool {
        state != .noPin && state != .unlocked
    }

    /// Locks the session. A no-op when there is no PIN to unlock with.
    func lock() {
        lockGeneration += 1
        guard state == .unlocked else { return }
        state = .locked
        biometricMessage = nil
        storeMessage = nil
        lockNotice = nil
        // An outstanding step-up request cannot survive the lock. Its sheet is
        // torn down with the rest of the UI, so leaving the continuation
        // suspended would hang whatever asked (a recovery phrase reveal, later
        // a send) with no way left to answer it. Refuse it explicitly.
        resolveChallenge(granted: false)
    }

    /// Marks the session authenticated. Only for callers that have already
    /// proved it: ``unlock(pin:)``, ``unlockWithBiometrics()`` and onboarding.
    func markUnlocked() {
        guard state != .noPin else { return }
        state = .unlocked
        biometricMessage = nil
        storeMessage = nil
        lockNotice = nil
    }

    /// The background rule. Only `.background` locks.
    func handleScenePhase(_ phase: ScenePhase) {
        switch phase {
        case .background:
            lock()
        case .inactive, .active:
            break
        @unknown default:
            break
        }
    }

    // MARK: - Unlocking

    /// Raises the biometric prompt and unlocks on success.
    ///
    /// Returns false for every other outcome, including a cancel: the PIN pad
    /// is already on screen behind the prompt, so there is nothing to fall back
    /// to and nothing to report for a deliberate dismissal.
    @discardableResult
    func unlockWithBiometrics() async -> Bool {
        guard state == .locked, !isPromptingBiometrics else { return false }
        let generation = lockGeneration
        isPromptingBiometrics = true
        defer { isPromptingBiometrics = false }
        // Re-read first so the decision is made on what is stored, not on
        // whatever the lock screen last saw: a tap on its first frame, or one
        // after the permanent lock was reached elsewhere, must not prompt.
        await pin.refresh()
        guard canUseBiometrics, state == .locked else { return false }
        biometricMessage = nil
        beginOwnPrompt()
        let unlockOutcome = await biometrics.authenticate(reason: Self.unlockReason)
        endOwnPrompt()
        switch unlockOutcome {
        case .success:
            // The prompt can stay up for a while, and the PIN can reach the
            // permanent lock elsewhere in that time. A face does not open a
            // permanently locked wallet, so the state is read again, and a
            // read that does not come back clean is not proof it is unlocked.
            await pin.refresh()
            guard pin.hasLoadedState else {
                // Not the user's doing: the face matched, the store did not
                // answer. Said the same way as a PIN attempt it could not
                // record, in the line the lock screen shows for biometrics.
                biometricMessage = Self.storeUnavailableMessage
                return false
            }
            guard !pin.isPermanentlyLocked, state == .locked, isCurrent(generation) else { return false }
            markUnlocked()
            return true
        case .failure(let error):
            biometricMessage = Self.message(for: error)
            return false
        }
    }

    /// Verifies `pin` and unlocks on a match. The lockout schedule is applied
    /// by the shared policy, so a wrong PIN here escalates exactly as it does
    /// on Android.
    ///
    /// A store that cannot record the attempt leaves the session locked and
    /// sets ``storeMessage`` rather than reporting a wrong PIN. A store that
    /// cannot be read or written cleanly (the PIN, its salt, the failure
    /// counter or the lockout) is refused before anything is hashed, so the
    /// user has not used up a try. A write that fails after the comparison is
    /// reported the same way; that attempt may already have been counted.
    ///
    /// A match that lands after the app went to the background returns false
    /// and leaves the session locked. The attempt still counts as verified
    /// (the failure counter is cleared); the user just meets the lock screen
    /// again when they come back.
    @discardableResult
    func unlock(pin entered: String) async -> Bool {
        storeMessage = nil
        let generation = lockGeneration
        do {
            guard try await pin.verify(entered) else { return false }
        } catch {
            storeMessage = Self.storeUnavailableMessage
            return false
        }
        guard isCurrent(generation) else { return false }
        markUnlocked()
        return true
    }

    // MARK: - PIN management

    /// Sets the PIN and treats the session as authenticated, since the user
    /// just chose the secret.
    ///
    /// On failure the state is re-derived from what is actually stored rather
    /// than left optimistic: if `PinService`'s cleanup could not remove a
    /// partially written PIN, the app locks behind it instead of believing
    /// there is none.
    ///
    /// - Throws: ``AuthServiceError/pinAlreadySet`` before writing anything
    ///   unless the session is unlocked or the store, read again here,
    ///   confirms there is no PIN. Onboarding reaches this on the strength of
    ///   a launch-time read; if that read was stale, setting a PIN would
    ///   replace one the user never proved they know.
    func setPin(_ value: String) async throws {
        await pin.refresh()
        guard state == .unlocked || pin.pinPresence == .absent else {
            if state == .noPin { state = .locked }
            throw AuthServiceError.pinAlreadySet
        }
        do {
            try await pin.setPin(value)
        } catch {
            state = pin.pinPresence == .absent ? .noPin : .locked
            throw error
        }
        state = .unlocked
    }

    // MARK: - Change PIN

    /// Step one of Change PIN: checks the current PIN. A wrong one is a failed
    /// attempt like any other and honours the lockout schedule.
    ///
    /// `generation` is ``lockGeneration`` as the flow read it when it began.
    /// If the app has locked since, the answer is ``PinChangeCheck/aborted``
    /// and nothing is checked, so a flow left open behind a lock cannot keep
    /// guessing.
    func checkCurrentPin(_ entered: String, generation: Int) async -> PinChangeCheck {
        guard state == .unlocked, isCurrent(generation) else { return .aborted }
        storeMessage = nil
        await pin.refresh()
        guard pin.hasLoadedState else {
            storeMessage = Self.storeUnavailableMessage
            return .storeUnavailable
        }
        if pin.isPermanentlyLocked || pin.isLockedOut { return .lockedOut }
        let matched: Bool
        do {
            matched = try await pin.verify(entered)
        } catch {
            storeMessage = Self.storeUnavailableMessage
            return .storeUnavailable
        }
        guard isCurrent(generation) else { return .aborted }
        return matched ? .matched : .wrong
    }

    /// Changes the PIN. The session stays unlocked and Face ID stays as it
    /// was: the user has just proved the old PIN, and a change is not a
    /// removal.
    ///
    /// The current PIN is checked again here, not trusted from
    /// ``checkCurrentPin(_:generation:)``, and the app locking while it was
    /// being checked abandons the change before anything is written
    /// (``PinChangeOutcome/aborted``). `generation` is as for the check.
    ///
    /// An ``PinChangeOutcome/uncertain`` ending locks the app and leaves
    /// ``lockNotice`` saying that either PIN may be needed: the Keychain
    /// refused a write and could not be read back, so no screen should keep
    /// acting as though it knows which PIN is stored.
    func changePin(current: String, new: String, generation: Int) async -> PinChangeOutcome {
        guard state == .unlocked, isCurrent(generation) else { return .aborted }
        storeMessage = nil
        let outcome = await pin.changePin(current: current, new: new) { [self] in
            state == .unlocked && isCurrent(generation)
        }
        switch outcome {
        case .storeUnavailable:
            storeMessage = Self.storeUnavailableMessage
        case .uncertain:
            lock()
            // Always `.locked`, never `.noPin`: a change does not delete the
            // hash, and `.noPin` would send an unlocked-phone holder to
            // onboarding's PIN step. The lock screen fails closed and Forgot
            // PIN still works.
            state = .locked
            lockNotice = AuthCopy.pinChangeUncertain
        case .changed:
            // The hash was written after the app locked (the KDF outlived the
            // session): the user meets the lock screen not knowing it landed.
            if !isCurrent(generation) || state != .unlocked {
                lockNotice = AuthCopy.pinChangedWhileLocked
            }
        case .wrongCurrent, .lockedOut, .aborted, .notChanged, .invalidFormat:
            break
        }
        return outcome
    }

    // MARK: - Biometric switch

    /// Turns the biometric unlock on or off, after the user proves who they
    /// are with their PIN or, when it is already on, their face.
    ///
    /// Returns whether the setting now has the requested value. A refusal (a
    /// wrong PIN, a cancel, the app locking meanwhile) leaves it as it was.
    /// Android asks for the PIN in both directions too, so a borrowed unlocked
    /// phone cannot quietly add its holder's face or drop the second factor.
    @discardableResult
    func setBiometricsEnabled(_ enabled: Bool) async -> Bool {
        guard enabled != isBiometricEnabled else { return true }
        let sensor = biometricAvailability.displayName
        let reason = enabled ? Self.turnOnBiometricsReason(sensor) : Self.turnOffBiometricsReason(sensor)
        let generation = lockGeneration
        biometricSwitchMessage = nil
        let grant = await requireAuthGrant(reason: reason)
        grant.discard()
        if case .interrupted = grant {
            // A prompt the system or app cancelled is not the user's no.
            biometricSwitchMessage = AuthCopy.interrupted
            return false
        }
        guard grant.isGranted, isCurrent(generation) else { return false }
        isBiometricEnabled = enabled
        return true
    }

    /// Removes the PIN and the biometric opt-in with it: unlocking with a face
    /// and no second factor to fall back to is not a state worth having.
    ///
    /// - Throws: ``PinServiceError/storeUnavailable(_:)`` if the Keychain
    ///   refused a delete. The state is re-derived from what is actually
    ///   stored in both outcomes, so a PIN that survived the attempt still
    ///   gates the app, and the biometric opt-in is only dropped once there is
    ///   really no PIN left for it to stand in for.
    ///
    /// Leaving a stored wallet with no PIN is not a state the wallet shell
    /// accepts: `RootView` sees ``State/noPin`` and sends the user back to
    /// onboarding's PIN step (`OnboardingViewModel.launchDestination`).
    func removePin() async throws {
        defer { state = pin.pinPresence == .absent ? .noPin : .locked }
        try await pin.removePin()
        isBiometricEnabled = false
    }

    // MARK: - Step-up auth for a single action

    /// Asks the user to prove who they are before something sensitive, such as
    /// revealing the recovery phrase (#516) or confirming a send.
    ///
    /// Biometrics first when enabled. A cancel is a refusal and returns false
    /// straight away; every other biometric outcome falls through to the PIN,
    /// because those are failures of the sensor rather than of the user's
    /// intent. With no PIN configured there is nothing to check and it returns
    /// true.
    func requireAuth(reason: String) async -> Bool {
        let grant = await requireAuthGrant(reason: reason)
        grant.discard()
        return grant.isGranted
    }

    /// ``requireAuth(reason:)`` telling a refusal from an interruption, and
    /// handing back the evaluated biometric context so the key unwrap that
    /// follows does not prompt a second time.
    ///
    /// ``AuthGrant/declined`` is the user's own no. A prompt the system or app
    /// cancelled, a lock that landed while it was up, and a second caller
    /// refused are ``AuthGrant/interrupted``: the caller must say so, not go
    /// quiet.
    func requireAuthGrant(reason: String) async -> AuthGrant {
        let log = SendAuthLog.logger
        // Only a confirmed absence waves the request through. An unreadable
        // store is not "no PIN is configured", and granting a recovery phrase
        // reveal because the Keychain happened to be unreadable would be the
        // same hole as opening the wallet on it. `.unknown` falls through to
        // the PIN challenge, which fails closed on its own via the probes in
        // `PinService.verify`.
        guard pin.pinPresence != .absent else {
            log.debug("requireAuth: no PIN, granted")
            return .granted(nil)
        }

        let generation = lockGeneration
        if canUseBiometrics {
            beginOwnPrompt()
            let outcome = await biometrics.authenticateKeepingContext(reason: reason)
            endOwnPrompt()
            switch outcome {
            case .success(let evaluated):
                // As for the unlock: the permanent lock can be reached while
                // the prompt is up, and a face does not get past it. A read
                // that does not come back clean proves nothing either way, so
                // the request falls through to the PIN challenge below, which
                // fails closed on its own.
                // A face that answers after the app locked grants nothing,
                // and no PIN sheet is raised behind the lock screen either.
                await pin.refresh()
                guard isCurrent(generation) else {
                    evaluated?.invalidate()
                    log.debug("requireAuth: lock generation moved after a match, interrupted")
                    return .interrupted
                }
                if pin.hasLoadedState {
                    if pin.isPermanentlyLocked {
                        evaluated?.invalidate()
                        log.debug("requireAuth: permanently locked, declined")
                        return .declined
                    }
                    log.debug("requireAuth: biometric granted")
                    return .granted(evaluated)
                }
                evaluated?.invalidate()
                log.debug("requireAuth: PIN state did not load, falling to the PIN challenge")
            case .failure(.cancelled):
                log.debug("requireAuth: user cancelled the biometric prompt")
                return .declined
            case .failure(.interrupted):
                log.debug("requireAuth: biometric prompt interrupted by the system or app")
                return .interrupted
            case .failure:
                break
            }
        }

        // Only one challenge can be outstanding; a second caller is refused
        // rather than silently stealing the first one's continuation.
        guard challengeContinuation == nil else {
            log.debug("requireAuth: a challenge is already outstanding, interrupted")
            return .interrupted
        }
        let granted = await withCheckedContinuation { continuation in
            challengeContinuation = continuation
            challenge = AuthChallenge(reason: reason)
        }
        if granted {
            log.debug("requireAuth: PIN granted")
            return .granted(nil)
        }
        // A lock tears the sheet down and answers it false: that is the app
        // locking, not the user declining.
        guard isCurrent(generation) else {
            log.debug("requireAuth: PIN challenge ended by a lock, interrupted")
            return .interrupted
        }
        log.debug("requireAuth: PIN challenge dismissed, declined")
        return .declined
    }

    /// ``requireAuthGrant(reason:)`` for an action that unwraps the wallet key
    /// straight after: one prompt per action, never two.
    ///
    /// - In-app Face ID on: unchanged. The one Face ID evaluation is reused
    ///   for the unwrap.
    /// - In-app Face ID off and the key raises iOS's own prompt: the app PIN
    ///   is skipped. One `.deviceOwnerAuthentication` evaluation (Face ID with
    ///   the device passcode fallback, the key's own two branches) is handed
    ///   to the unwrap, so iOS asks once. The key's access control is not
    ///   touched, and nothing here is PIN-only.
    /// - Anything else (a software key, no PIN, an unreadable PIN state):
    ///   today's path, so the action is never left with zero prompts.
    ///
    /// Accepted consequences of this path: with the switch off, the device
    /// passcode or an enrolled face alone authorises the action; with the
    /// switch on but biometrics locked out or unavailable, the passcode alone
    /// does; and a temporary PIN lockout does not block it (only the permanent
    /// lock does), as on the Face ID path.
    ///
    /// The permanent PIN lockout and the lock generation still win: the app's
    /// lock state is not bypassed by the system prompt.
    func requireKeyAuthGrant(reason: String, keyID: WalletKeyID?) async -> AuthGrant {
        // Read before any await: a lock landing during the key lookup below
        // must be seen.
        let generation = lockGeneration
        let log = SendAuthLog.logger
        // A session that is already locked grants nothing: a send or DAO task
        // that reached this step after the lock must not raise a prompt behind
        // the lock screen.
        guard state != .locked else {
            log.debug("requireKeyAuth: session is locked, interrupted")
            return .interrupted
        }
        if canUseBiometrics {
            log.debug("requireKeyAuth: biometric reuse path")
            return await requireAuthGrant(reason: reason)
        }
        guard pin.pinPresence != .absent else {
            return await requireAuthGrant(reason: reason)
        }
        guard await keyRaisesOwnPrompt(keyID) else {
            log.debug("requireKeyAuth: key raises no prompt of its own, PIN fallback path")
            return await requireAuthGrant(reason: reason)
        }
        guard isCurrent(generation) else {
            log.debug("requireKeyAuth: lock generation moved during the key lookup, interrupted")
            return .interrupted
        }
        // The permanent lock is read before any prompt: the system prompt does
        // not get to open a wallet the app has locked for good. A state that
        // did not load proves nothing, so it takes the PIN path, which fails
        // closed on its own.
        await pin.refresh()
        guard isCurrent(generation) else {
            log.debug("requireKeyAuth: lock generation moved before the prompt, interrupted")
            return .interrupted
        }
        guard pin.hasLoadedState else {
            log.debug("requireKeyAuth: PIN state did not load, PIN fallback path")
            return await requireAuthGrant(reason: reason)
        }
        guard !pin.isPermanentlyLocked else {
            log.debug("requireKeyAuth: permanently locked, declined")
            return .declined
        }

        log.debug("requireKeyAuth: one-prompt system path")
        beginOwnPrompt()
        let outcome = await biometrics.authenticateForKeyKeepingContext(reason: reason)
        endOwnPrompt()
        switch outcome {
        case .success(let evaluated):
            await pin.refresh()
            guard isCurrent(generation) else {
                evaluated?.invalidate()
                log.debug("requireKeyAuth: lock generation moved after the prompt, interrupted")
                return .interrupted
            }
            if pin.hasLoadedState, pin.isPermanentlyLocked {
                evaluated?.invalidate()
                log.debug("requireKeyAuth: permanently locked after the prompt, declined")
                return .declined
            }
            return .granted(evaluated)
        case .failure(.cancelled):
            log.debug("requireKeyAuth: user cancelled the system prompt")
            return .declined
        case .failure(.interrupted):
            log.debug("requireKeyAuth: system prompt interrupted")
            return .interrupted
        case .failure(.unavailable), .failure(.notEnrolled):
            // The evaluation could not run and no prompt was shown (no
            // passcode, nothing to evaluate). Ask for the app PIN rather than
            // leave no check.
            log.debug("requireKeyAuth: system evaluation unavailable, PIN fallback path")
            return await requireAuthGrant(reason: reason)
        case .failure(.failed):
            // The prompt was shown and did not recognise the user. It is never
            // chained into the app PIN and a further prompt: the action ends
            // with the message.
            log.debug("requireKeyAuth: system prompt did not recognise the user, failed")
            return .failed
        case .failure:
            // Locked out, a fallback request, a system error or an "other"
            // code (LAError.notInteractive shows no UI at all): nothing was
            // rejected, so it is not worded as a failed check. Never chained
            // into the app PIN either.
            log.debug("requireKeyAuth: system prompt ended without a verdict, interrupted")
            return .interrupted
        }
    }

    /// Answers the outstanding ``challenge``. Called by the sheet presenting it,
    /// with false on dismissal.
    func resolveChallenge(granted: Bool) {
        challenge = nil
        let continuation = challengeContinuation
        challengeContinuation = nil
        continuation?.resume(returning: granted)
    }

    /// Verifies `entered` as the answer to the outstanding challenge.
    ///
    /// A store failure leaves the challenge open with ``storeMessage`` set, the
    /// same as ``unlock(pin:)``: the user may retry, and the caller is not told
    /// anything was approved.
    ///
    /// A match that lands after a ``lock()`` grants nothing. The lock already
    /// refused the challenge this PIN was typed for, and the open one, if any,
    /// was raised later and must get its own answer.
    @discardableResult
    func answerChallenge(pin entered: String) async -> Bool {
        storeMessage = nil
        let generation = lockGeneration
        let matched: Bool
        do {
            matched = try await pin.verify(entered)
        } catch {
            storeMessage = Self.storeUnavailableMessage
            return false
        }
        guard matched, isCurrent(generation) else { return false }
        resolveChallenge(granted: true)
        return true
    }

    // MARK: - Copy

    static var unlockReason: String { String(localized: "auth.unlock_reason", defaultValue: "Unlock your Pocket Node wallet", comment: "Face ID prompt reason when unlocking the app") }

    static var storeUnavailableMessage: String { String(localized: "auth.store_unavailable", defaultValue: "Could not record this attempt. Try again.", comment: "PIN entry: the attempt counter could not be saved, so the PIN was not checked") }

    static func turnOnBiometricsReason(_ sensor: String) -> String {
        String(localized: "settings.biometric_turn_on_reason", defaultValue: "Confirm it is you to turn on \(sensor)", comment: "PIN prompt reason when turning on biometric unlock. The argument is Face ID, Touch ID or Biometrics")
    }

    static func turnOffBiometricsReason(_ sensor: String) -> String {
        String(localized: "settings.biometric_turn_off_reason", defaultValue: "Confirm it is you to turn off \(sensor)", comment: "PIN prompt reason when turning off biometric unlock. The argument is Face ID, Touch ID or Biometrics")
    }

    private static func message(for error: BiometricError) -> String? {
        switch error {
        case .cancelled, .fallbackRequested:
            return nil
        case .interrupted:
            return AuthCopy.interrupted
        case .lockedOut:
            return String(localized: "auth.biometric.locked_out", defaultValue: "Biometrics are locked. Enter your PIN to unlock.", comment: "Face ID failed: too many tries")
        case .notEnrolled:
            return String(localized: "auth.biometric.not_enrolled", defaultValue: "No face or fingerprint is enrolled on this device. Enter your PIN.", comment: "Face ID failed: nothing enrolled")
        case .failed:
            return String(localized: "auth.biometric.failed", defaultValue: "Not recognised. Try again or enter your PIN.", comment: "Face ID did not recognise the user")
        case .unavailable, .other:
            return String(localized: "auth.biometric.unavailable", defaultValue: "Biometrics are unavailable. Enter your PIN.", comment: "Face ID is not available")
        case .systemError:
            return String(localized: "auth.biometric.system_error", defaultValue: "Biometrics could not run. Enter your PIN.", comment: "Face ID failed with a system error")
        }
    }
}

extension AuthService {
    /// The probe `AppContainer` installs: asks the real key store whether the
    /// key of `id` raises iOS's own prompt. No id, or a key the store cannot
    /// resolve, says no, which keeps the app PIN.
    static func keyPromptProbe(
        keyStore: WalletKeyStore
    ) -> @MainActor (WalletKeyID?) async -> Bool {
        { id in
            guard let id else { return false }
            return await keyStore.keyRaisesOwnPrompt(for: id)
        }
    }
}
