import Foundation
import LocalAuthentication
import Observation

/// The answer to the iPhone's own owner check (Face ID, Touch ID or the
/// device passcode) in front of Forgot PIN.
enum OwnerAuthResult: Equatable, Sendable {
    case passed
    /// The user dismissed the prompt.
    case cancelled
    /// The check ran and did not pass, or could not run.
    case failed
    /// The iPhone has no passcode. Every wallet key is stored "when passcode
    /// set", so none survives on such a device: there is nothing left for
    /// the check to protect, and the erase goes ahead.
    case passcodeNotSet
}

/// `LocalAuthentication`'s device-owner check (`.deviceOwnerAuthentication`:
/// biometrics with the passcode as fallback). A fresh context per call.
enum DeviceOwnerAuthentication {
    static func authenticate(reason: String) async -> OwnerAuthResult {
        let context = LAContext()
        var error: NSError?
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: &error) else {
            return map(error)
        }
        return await withCheckedContinuation { continuation in
            context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason) { success, error in
                // Mapped inside the callback so only the `Sendable` result
                // crosses back.
                continuation.resume(returning: success ? .passed : map(error))
            }
        }
    }

    static func map(_ error: Error?) -> OwnerAuthResult {
        guard let nsError = error as NSError?, nsError.domain == LAError.errorDomain else { return .failed }
        switch LAError.Code(rawValue: nsError.code) {
        case .userCancel, .appCancel, .systemCancel: return .cancelled
        case .passcodeNotSet: return .passcodeNotSet
        default: return .failed
        }
    }
}

/// Drives the Forgot PIN sheet: explain, ask the iPhone's owner check, show
/// what will go (only after that check), erase.
///
/// Holds no secret and nothing that names a wallet: the summary is two
/// counts, and it is read only once the owner check has passed.
@MainActor
@Observable
final class ForgotPinViewModel: Identifiable {
    enum Step: Equatable {
        /// The explanation and the erase button.
        case explain
        /// The owner check passed: the confirmation, with what will go.
        case confirming(LocalWalletReset.Summary)
        case erasing
        /// The erase stopped; the message says so. Nothing runs again until
        /// the user confirms again.
        case failed(String)
    }

    let id = UUID()
    private(set) var step: Step = .explain
    /// A refusal from the owner check, shown on the explanation.
    private(set) var authMessage: String?

    var isErasing: Bool { step == .erasing }

    private let reset: LocalWalletReset
    private let authenticateOwner: @MainActor (String) async -> OwnerAuthResult
    private let onFinished: @MainActor (Bool) async -> Void
    @ObservationIgnored private var isAuthenticating = false
    @ObservationIgnored private var eraseTask: Task<Void, Never>?

    /// - Parameter onFinished: called once per erase run, true when it
    ///   completed and false when it stopped.
    init(
        reset: LocalWalletReset,
        authenticateOwner: @escaping @MainActor (String) async -> OwnerAuthResult = {
            await DeviceOwnerAuthentication.authenticate(reason: $0)
        },
        onFinished: @escaping @MainActor (Bool) async -> Void
    ) {
        self.reset = reset
        self.authenticateOwner = authenticateOwner
        self.onFinished = onFinished
    }

    /// "Erase all wallets and start over": the owner check first, then the
    /// confirmation with the counts. A dismissed check stays where it was,
    /// silently, and reads nothing.
    func requestErase() async {
        guard !isAuthenticating, !isErasing else { return }
        switch step {
        case .explain, .failed: break
        case .confirming, .erasing: return
        }
        isAuthenticating = true
        defer { isAuthenticating = false }
        authMessage = nil
        switch await authenticateOwner(AuthCopy.forgotPinOwnerReason) {
        case .passed, .passcodeNotSet:
            step = .confirming(await reset.summary())
        case .cancelled:
            step = .explain
        case .failed:
            step = .explain
            authMessage = AuthCopy.forgotPinOwnerFailed
        }
    }

    /// "Erase" on the confirmation. Runs once; a second tap while it runs
    /// does nothing.
    func confirmErase() {
        guard case .confirming = step, eraseTask == nil else { return }
        step = .erasing
        eraseTask = Task { [weak self] in
            await self?.runErase()
        }
    }

    /// The erase itself, awaited by ``confirmErase()``'s task. Internal so
    /// a test can await it.
    func waitForErase() async {
        await eraseTask?.value
    }

    private func runErase() async {
        var completed = false
        do {
            try await reset.eraseEverything()
            completed = true
        } catch let failure as LocalWalletReset.Failure {
            step = .failed(AuthCopy.forgotPinFailure(failure))
        } catch {
            step = .failed(AuthCopy.forgotPinUnfinished)
        }
        eraseTask = nil
        await onFinished(completed)
    }

    /// "Cancel" on the confirmation: back to the explanation. Nothing runs
    /// while erasing.
    func cancel() {
        guard !isErasing else { return }
        step = .explain
    }
}
