import Foundation
import LocalAuthentication

/// What the device can offer right now, as one value the UI can switch on.
///
/// `notEnrolled` and `lockedOut` are kept apart from `unavailable` because they
/// are recoverable by the user: one by enrolling a face or finger in Settings,
/// the other by unlocking the device with its passcode. `unavailable` covers
/// hardware that is absent or a policy the system refuses for any other reason.
enum BiometricAvailability: Equatable, Sendable {
    case faceID
    case touchID
    case notEnrolled
    case lockedOut
    case unavailable

    /// Whether a prompt is worth raising. `notEnrolled` and `lockedOut` would
    /// only fail, so the caller should go straight to the PIN.
    var canPrompt: Bool {
        self == .faceID || self == .touchID
    }

    /// The system's own name for the sensor, for button and prompt copy.
    var displayName: String {
        switch self {
        case .faceID: return "Face ID"
        case .touchID: return "Touch ID"
        case .notEnrolled, .lockedOut, .unavailable: return String(localized: "auth.biometric.generic_name", defaultValue: "Biometrics", comment: "Name of the biometric sensor when it is neither Face ID nor Touch ID")
        }
    }

    /// SF Symbol matching the sensor, for the unlock button.
    var symbolName: String {
        switch self {
        case .faceID: return "faceid"
        case .touchID: return "touchid"
        case .notEnrolled, .lockedOut, .unavailable: return "lock"
        }
    }
}

/// Why a biometric prompt did not succeed.
///
/// `cancelled` and `fallbackRequested` are both "the user dismissed it", but
/// they mean opposite things to the caller: a cancel is a refusal and aborts
/// whatever asked for auth, a fallback is a request to be shown the PIN pad
/// instead. Mirrors the Android split between `BiometricPrompt`'s
/// `ERROR_USER_CANCELED` and its negative button.
enum BiometricError: Error, Equatable, Sendable {
    /// The user dismissed the prompt without asking for another route.
    case cancelled
    /// The system or the app cancelled the prompt (`appCancel`,
    /// `systemCancel`): the user did not choose this, so it must never be
    /// treated as a refusal.
    case interrupted
    /// The user tapped the fallback button; show the PIN.
    case fallbackRequested
    /// Too many failed attempts; biometry is locked until a device unlock.
    case lockedOut
    /// No face or finger is enrolled.
    case notEnrolled
    /// The sensor ran and did not recognise the user.
    case failed
    /// Biometry is not available on this device or is disabled by policy.
    case unavailable
    /// An `LAError` code this app does not name, carried for diagnostics.
    case other(Int)
    /// A failure from outside `LocalAuthentication` altogether: an error in
    /// another domain, or none at all. Kept apart from ``failed`` because it is
    /// not the sensor rejecting the user, it is the framework not answering, so
    /// it should never read as "not recognised".
    case systemError(Int)
}

/// The seam `AuthService` depends on, so its state machine can be tested
/// without a sensor. The only production conformer is ``BiometricService``.
protocol BiometricAuthenticating: Sendable {
    var availability: BiometricAvailability { get }
    func authenticate(reason: String) async -> Result<Void, BiometricError>
    /// ``authenticate(reason:)``, keeping the evaluated `LAContext` so the
    /// Secure Enclave unwrap can reuse it instead of prompting again. A
    /// conformer with no context to give returns nil.
    func authenticateKeepingContext(reason: String) async -> Result<EvaluatedAuthContext?, BiometricError>
    /// ``authenticateKeepingContext(reason:)`` under the device-owner policy:
    /// Face ID or Touch ID with the device passcode as the system's own
    /// fallback, the same two branches the wallet key's access control
    /// accepts. Used only when iOS is going to raise that prompt for the key
    /// anyway, so the user sees it once (see
    /// ``AuthGating/requireKeyAuthGrant(reason:)``). A conformer with no such
    /// policy falls back to the biometric-only evaluation.
    func authenticateForKeyKeepingContext(reason: String) async -> Result<EvaluatedAuthContext?, BiometricError>
}

extension BiometricAuthenticating {
    func authenticateKeepingContext(reason: String) async -> Result<EvaluatedAuthContext?, BiometricError> {
        await authenticate(reason: reason).map { _ in nil }
    }

    func authenticateForKeyKeepingContext(reason: String) async -> Result<EvaluatedAuthContext?, BiometricError> {
        await authenticateKeepingContext(reason: reason)
    }
}

/// `LocalAuthentication` wrapper for Face ID and Touch ID.
///
/// Deliberately `.deviceOwnerAuthenticationWithBiometrics` rather than
/// `.deviceOwnerAuthentication`: the device passcode is not an acceptable
/// fallback for a wallet, because anyone who has shoulder-surfed the phone's
/// passcode would then own the wallet too. Our own 6-digit app PIN is the
/// fallback, and it is a separate secret with its own lockout schedule.
///
/// A fresh `LAContext` per call. Reusing one caches the last successful
/// evaluation, which would let a second `authenticate` return without
/// prompting at all. The one deliberate reuse is
/// ``authenticateKeepingContext(reason:)``: its context goes to the Secure
/// Enclave unwrap exactly once and is invalidated there.
struct BiometricService: BiometricAuthenticating {
    /// Shown on the prompt's fallback button. Tapping it returns
    /// ``BiometricError/fallbackRequested`` rather than raising the device
    /// passcode sheet, because the policy above is biometrics-only.
    static var fallbackTitle: String { String(localized: "auth.biometric.fallback", defaultValue: "Use PIN", comment: "Face ID prompt: fallback button that switches to the PIN pad") }

    var availability: BiometricAvailability {
        let context = LAContext()
        var error: NSError?
        if context.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &error) {
            switch context.biometryType {
            case .faceID: return .faceID
            case .touchID: return .touchID
            default: return .unavailable
            }
        }
        // `biometryType` is populated by the `canEvaluatePolicy` call above even
        // when it returns false, so the lockout case could still name the
        // sensor; the caller only needs the reason, so it is not read here.
        switch LAError.Code(rawValue: error?.code ?? 0) {
        case .biometryNotEnrolled: return .notEnrolled
        case .biometryLockout: return .lockedOut
        default: return .unavailable
        }
    }

    func authenticate(reason: String) async -> Result<Void, BiometricError> {
        await authenticateKeepingContext(reason: reason).map { $0?.invalidate() }
    }

    func authenticateKeepingContext(reason: String) async -> Result<EvaluatedAuthContext?, BiometricError> {
        await evaluate(policy: .deviceOwnerAuthenticationWithBiometrics, reason: reason)
    }

    /// The device-owner policy: the system shows its own passcode fallback, so
    /// no custom fallback title is set (our PIN is not offered here).
    func authenticateForKeyKeepingContext(reason: String) async -> Result<EvaluatedAuthContext?, BiometricError> {
        await evaluate(policy: Self.keyEvaluationPolicy, reason: reason)
    }

    /// The policy the key path evaluates: device owner (Face ID or Touch ID
    /// with the passcode fallback), the same two branches the key accepts.
    /// Biometrics-only here would leave a passcode-only user with no way in.
    static let keyEvaluationPolicy: LAPolicy = .deviceOwnerAuthentication

    /// The context an evaluation runs on. The biometric-only policy shows our
    /// PIN as its fallback button; the device-owner policy shows the system's
    /// own passcode fallback and sets none.
    static func makeContext(policy: LAPolicy) -> LAContext {
        let context = LAContext()
        if policy == .deviceOwnerAuthenticationWithBiometrics {
            context.localizedFallbackTitle = fallbackTitle
        }
        return context
    }

    private func evaluate(policy: LAPolicy, reason: String) async -> Result<EvaluatedAuthContext?, BiometricError> {
        let context = Self.makeContext(policy: policy)
        context.localizedCancelTitle = String(localized: "common.cancel", defaultValue: "Cancel", comment: "Button that dismisses a sheet, alert or prompt without acting")

        // Wrapped before the reply closure, so the closure captures the
        // Sendable wrapper and not the bare `LAContext`.
        let evaluated = EvaluatedAuthContext(context)
        return await withCheckedContinuation { continuation in
            context.evaluatePolicy(policy, localizedReason: reason) { success, error in
                // Mapped inside the callback so only the `Sendable` result
                // crosses back; the `NSError` never leaves this closure.
                if success {
                    continuation.resume(returning: .success(evaluated))
                } else {
                    let mapped = Self.map(error)
                    SendAuthLog.logger.debug("biometric evaluate failed: \((error as NSError?)?.code ?? 0, privacy: .public) -> \(String(describing: mapped), privacy: .public)")
                    continuation.resume(returning: .failure(mapped))
                }
            }
        }
    }

    private static func map(_ error: Error?) -> BiometricError {
        guard let nsError = error as NSError? else { return .systemError(0) }
        guard nsError.domain == LAError.errorDomain else {
            return .systemError(nsError.code)
        }
        switch LAError.Code(rawValue: nsError.code) {
        case .userCancel: return .cancelled
        case .appCancel, .systemCancel: return .interrupted
        case .userFallback: return .fallbackRequested
        case .biometryLockout: return .lockedOut
        case .biometryNotEnrolled: return .notEnrolled
        case .authenticationFailed: return .failed
        case .biometryNotAvailable, .passcodeNotSet: return .unavailable
        case .none: return .systemError(nsError.code)
        case .some(let code): return .other(code.rawValue)
        }
    }
}
