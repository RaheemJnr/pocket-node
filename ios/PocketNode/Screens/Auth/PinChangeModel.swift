import Foundation

/// The Change PIN flow's state: current PIN, new PIN, confirm, done.
///
/// Mirrors Android's `PinChangeViewModel` (current, new, confirm, then an
/// atomic change with a result that says which PIN is left), with the iOS
/// rules the design fixes: a wrong current PIN is a counted attempt and
/// honours the lockout; the PIN is never deleted on any failure; and the app
/// locking part way through abandons the flow.
///
/// The model remembers ``AuthService/lockGeneration`` as it was when the flow
/// began and hands it to every call. A lock bumps it, so a flow that outlives
/// the unlocked session it started in cannot check or write anything.
@MainActor
@Observable
final class PinChangeModel {
    enum Step: Equatable {
        case current
        case new
        case confirm
        case done
    }

    private(set) var step: Step = .current
    /// The line under the pad, if any. A fresh value bumps ``errorToken`` so the
    /// pad shakes even when the text is the same as last time.
    private(set) var errorMessage: String?
    private(set) var errorToken = 0
    private(set) var isBusy = false
    /// True once the flow ended without a change because the app locked.
    private(set) var wasInterrupted = false

    /// The digits on the pad. Bound to ``PinEntryView``.
    var digits = ""

    private let auth: AuthService
    private let generation: Int
    private var current = ""
    private var first = ""

    init(auth: AuthService) {
        self.auth = auth
        self.generation = auth.lockGeneration
    }

    var title: String {
        switch step {
        case .current: return AuthCopy.enterCurrentPin
        case .new: return AuthCopy.chooseNewPin
        case .confirm, .done: return AuthCopy.confirmNewPin
        }
    }

    var subtitle: String? {
        switch step {
        case .current: return nil
        case .new: return AuthCopy.choosePin
        case .confirm: return AuthCopy.reenterPin
        case .done: return nil
        }
    }

    /// The pad is inert while a lockout runs.
    var padIsEnabled: Bool {
        !auth.pin.isLockedOut && !auth.pin.isPermanentlyLocked && !wasInterrupted
    }

    /// The lockout line, shown instead of a stale error while it runs.
    var lockoutLine: String? {
        if auth.pin.isPermanentlyLocked { return AuthCopy.permanentLockShort }
        if auth.pin.isLockedOut { return AuthCopy.countdown(auth.pin.lockoutRemainingSeconds) }
        return nil
    }

    /// Called by the pad when the last digit lands.
    func submit(_ entered: String) async {
        guard !isBusy else { return }
        isBusy = true
        defer { isBusy = false }
        switch step {
        case .current:
            await checkCurrent(entered)
        case .new:
            chooseNew(entered)
        case .confirm:
            await confirm(entered)
        case .done:
            break
        }
    }

    /// Re-reads the PIN's failure state so a lockout counts down. Called once a
    /// second by the view while one runs.
    func tick() async {
        await auth.pin.refresh()
        if !auth.pin.isLockedOut, errorMessage != nil, step == .current { errorMessage = nil }
    }

    // MARK: - Steps

    private func checkCurrent(_ entered: String) async {
        switch await auth.checkCurrentPin(entered, generation: generation) {
        case .matched:
            current = entered
            clearError()
            digits = ""
            step = .new
        case .wrong:
            digits = ""
            fail(wrongCurrentMessage)
        case .lockedOut:
            digits = ""
            fail(lockoutLine ?? AuthCopy.permanentLockShort)
        case .storeUnavailable:
            digits = ""
            fail(auth.storeMessage ?? AuthService.storeUnavailableMessage)
        case .aborted:
            interrupted()
        }
    }

    private func chooseNew(_ entered: String) {
        guard entered != current else {
            digits = ""
            fail(AuthCopy.pinChangeSameAsCurrent)
            return
        }
        first = entered
        digits = ""
        clearError()
        step = .confirm
    }

    private func confirm(_ entered: String) async {
        guard entered == first else {
            // Both entries are discarded, as at setup: keeping the first one
            // would let a typo in it become the stored PIN on the next try.
            first = ""
            digits = ""
            step = .new
            fail(AuthCopy.pinsDoNotMatch)
            return
        }
        let outcome = await auth.changePin(current: current, new: entered, generation: generation)
        digits = ""
        switch outcome {
        case .changed:
            wipe()
            clearError()
            step = .done
        case .notChanged:
            first = ""
            step = .new
            fail(AuthCopy.pinChangeNotSaved)
        case .uncertain:
            // The auth layer has locked the app and put its notice on the lock
            // screen; this screen goes away with the wallet stack.
            wipe()
            wasInterrupted = true
            fail(AuthCopy.pinChangeUncertain)
        case .aborted:
            interrupted()
        case .wrongCurrent, .lockedOut:
            // The current PIN stopped matching between the steps (another
            // session, or a lockout that began). Start again from it.
            wipe()
            step = .current
            fail(lockoutLine ?? wrongCurrentMessage)
        case .storeUnavailable:
            first = ""
            step = .new
            fail(auth.storeMessage ?? AuthService.storeUnavailableMessage)
        case .invalidFormat:
            first = ""
            step = .new
            fail(AuthCopy.pinSaveFailed)
        }
    }

    // MARK: - Helpers

    private var wrongCurrentMessage: String {
        if let lockout = lockoutLine { return lockout }
        let remaining = auth.pin.remainingAttempts
        return remaining == 0 ? AuthCopy.outOfAttempts : AuthCopy.currentPinWrong(remaining)
    }

    private func interrupted() {
        wipe()
        digits = ""
        wasInterrupted = true
        fail(AuthCopy.pinChangeInterrupted)
    }

    private func wipe() {
        current = ""
        first = ""
    }

    private func fail(_ message: String) {
        errorToken += 1
        errorMessage = message
    }

    private func clearError() {
        errorMessage = nil
    }
}
