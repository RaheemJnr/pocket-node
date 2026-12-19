import Foundation
import LocalAuthentication
import os

/// An `LAContext` that has already evaluated a biometric policy, handed from
/// the app's own auth step to the Secure Enclave unwrap.
///
/// Passed as `kSecUseAuthenticationContext`, it satisfies the biometric branch
/// of the wrapping key's access control without a second prompt. It is a
/// reference type so the unwrap can ``invalidate()`` the very context the
/// auth step evaluated, which makes the grant single use.
///
/// `@unchecked Sendable`, and why: `LAContext` is a non-Sendable class and
/// Apple does not document it as thread safe, so that is not the claim. The
/// claim is about how this wrapper is used. The context is created and
/// evaluated inside `BiometricService`, handed over once through a checked
/// continuation (a happens-before edge), and from then on touched by one send
/// or reveal at a time, on one task: the key lookup, then `invalidate()`.
/// `invalidate()` is the only call made on it from anywhere else, and
/// `LAContext.invalidate()` is the documented way to end an evaluation from
/// any thread. A lock around it would add nothing the single owner does not
/// already give.
final class EvaluatedAuthContext: @unchecked Sendable {
    let context: LAContext

    init(_ context: LAContext) {
        self.context = context
    }

    /// Ends the evaluation, so the credential cannot open anything else.
    func invalidate() {
        context.invalidate()
    }
}

/// Counts the system prompts the Secure Enclave raises for itself (a PIN-only
/// wallet's key use, or a reused context that no longer satisfies the key),
/// so the privacy shield can stand down for them as it does for the app's
/// own Face ID prompt. Thread safe: the unwrap runs off the main actor.
///
/// A counter, not a flag, so overlapping prompts cannot bring the shield back
/// early.
final class SystemPromptScope: @unchecked Sendable {
    static let shared = SystemPromptScope()

    private let lock = NSLock()
    private var depth = 0
    private var observer: (@Sendable (Int) -> Void)?

    /// Told the new depth after every change. One observer: the auth service.
    func observe(_ observer: @escaping @Sendable (Int) -> Void) {
        lock.lock()
        self.observer = observer
        lock.unlock()
    }

    /// Runs `body` with the count raised, and lowered again on every exit.
    func run<T>(_ body: () throws -> T) rethrows -> T {
        change(by: 1)
        defer { change(by: -1) }
        return try body()
    }

    private func change(by delta: Int) {
        lock.lock()
        depth = max(0, depth + delta)
        let now = depth
        let notify = observer
        lock.unlock()
        notify?(now)
    }
}

/// The outcome of ``AuthGating/requireAuthGrant(reason:)``.
enum AuthGrant: Sendable {
    /// Proven. Carries the evaluated biometric context when a face or finger
    /// proved it, nil when the PIN did (the unwrap then prompts for itself).
    case granted(EvaluatedAuthContext?)
    /// The user said no: tapped Cancel on the Face ID prompt or dismissed our
    /// PIN sheet. The only outcome a caller may end quietly on.
    case declined
    /// The proof did not complete for a reason the user did not choose: the
    /// system or app cancelled the prompt, or the app locked meanwhile.
    case interrupted
    /// A system prompt was shown and then failed (not recognised, locked out,
    /// an error after the UI). Not the user's refusal and not an interruption:
    /// the caller says it could not verify the user, never "interrupted".
    case failed

    var isGranted: Bool {
        if case .granted = self { return true }
        return false
    }

    /// Ends the evaluation of a grant that is not going to be used.
    func discard() {
        if case let .granted(context) = self { context?.invalidate() }
    }
}

/// Diagnostics for the Face ID send path. Never logs secrets: only which exit
/// was taken and the error codes.
enum SendAuthLog {
    static let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "sendauth")
}
