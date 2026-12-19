import LocalAuthentication
import SwiftUI
import XCTest

@testable import PocketNode

// No key unlock, wallet removal or send ends silently unless the user said no.
// These pin the wrapper's split of a user cancel from a system or app cancel,
// the neutral wording, the shield and its prompt counter, and the single-use
// life of the evaluated context.

/// An `LAContext` that records `invalidate()`.
private final class SpyContext: LAContext, @unchecked Sendable {
    private(set) var invalidations = 0
    override func invalidate() {
        invalidations += 1
        super.invalidate()
    }
}

final class WrapperCancelClassificationTests: XCTestCase {
    private func laError(_ code: LAError.Code) -> CFError {
        CFErrorCreate(nil, LAError.errorDomain as CFString, code.rawValue, nil)
    }

    func testTheUsersOwnCancelStaysACancel() {
        XCTAssertEqual(SecureEnclaveKeyWrapper.classify(laError(.userCancel)), .authenticationCancelled)
    }

    func testASystemCancelIsAnInterruptionNotACancel() {
        XCTAssertEqual(SecureEnclaveKeyWrapper.classify(laError(.systemCancel)), .authenticationInterrupted)
    }

    func testAnAppCancelIsAnInterruptionNotACancel() {
        XCTAssertEqual(SecureEnclaveKeyWrapper.classify(laError(.appCancel)), .authenticationInterrupted)
    }

    func testTheKeychainsUserCanceledStaysACancel() {
        let error: CFError = CFErrorCreate(nil, NSOSStatusErrorDomain as CFString, Int(errSecUserCanceled), nil)
        XCTAssertEqual(SecureEnclaveKeyWrapper.classify(error), .authenticationCancelled)
    }

    func testTheStoreKeepsTheTwoApart() {
        XCTAssertNotEqual(WalletKeyStoreError.authenticationCancelled, .authenticationInterrupted)
        XCTAssertFalse(WalletKeyStoreError.authenticationInterrupted.provesKeysUnusable)
    }
}

/// What every unwrap caller says for each of the two.
@MainActor
final class InterruptedUnlockMessageTests: XCTestCase {
    func testOnboardingSaysSoForAnInterruptedKeyRead() {
        XCTAssertEqual(OnboardingViewModel.message(for: WalletCreationError.keyReadFailed(.authenticationInterrupted)), AuthCopy.interrupted)
        XCTAssertEqual(OnboardingViewModel.message(for: WalletCreationError.keyStorageFailed(.authenticationInterrupted)), AuthCopy.interrupted)
    }

    func testOnboardingStaysQuietForTheUsersCancel() {
        XCTAssertNil(OnboardingViewModel.message(for: WalletCreationError.keyReadFailed(.authenticationCancelled)))
        XCTAssertNil(OnboardingViewModel.message(for: WalletCreationError.keyStorageFailed(.authenticationCancelled)))
    }

    func testAnInterruptedDiscoveryOrBringBackIsAFailureWithTheMessageNotACancel() {
        let creation = WalletCreationError.keyReadFailed(.authenticationInterrupted)
        XCTAssertNotEqual(creation, .keyReadFailed(.authenticationCancelled))
        XCTAssertEqual(
            WalletsCopy.discoveryMessage(for: .failed(creation), scanning: false),
            AuthCopy.interrupted
        )
        XCTAssertEqual(
            WalletsCopy.discoveryMessage(for: .failed(creation), scanning: true),
            AuthCopy.interrupted
        )
        XCTAssertNil(WalletsCopy.discoveryMessage(for: .cancelled, scanning: false))
    }

    func testARemovalThatWasInterruptedSaysSo() {
        XCTAssertEqual(WalletsCopy.removalMessage(for: .interrupted), AuthCopy.interrupted)
        XCTAssertNil(WalletsCopy.removalMessage(for: .cancelled))
    }

    /// The copy must not claim Face ID: the same line covers Touch ID, the
    /// PIN prompt and a PIN-only wallet's Secure Enclave prompt.
    func testTheInterruptedLineNamesNoSensor() {
        XCTAssertFalse(AuthCopy.interrupted.contains("Face ID"))
        XCTAssertFalse(AuthCopy.interrupted.contains("Touch ID"))
        XCTAssertEqual(AuthCopy.interrupted, "Authentication was interrupted. Try again.")
        for dash in ["\u{2014}", "\u{2013}"] {
            XCTAssertFalse(AuthCopy.interrupted.contains(dash))
        }
    }
}

/// The shield covers `.background` and capture always; only `.inactive` stands
/// down for the app's own prompt.
@MainActor
final class PrivacyShieldCoverageTests: XCTestCase {
    func testBackgroundIsCoveredEvenWhileAPromptIsUp() {
        XCTAssertTrue(PrivacyShield.isCovering(captured: false, phase: .background, standsDown: true))
    }

    func testInactiveStandsDownOnlyForTheAppsOwnPrompt() {
        XCTAssertFalse(PrivacyShield.isCovering(captured: false, phase: .inactive, standsDown: true))
        XCTAssertTrue(PrivacyShield.isCovering(captured: false, phase: .inactive, standsDown: false))
    }

    func testCaptureIsCoveredInEveryPhaseEvenWhileAPromptIsUp() {
        for phase in [ScenePhase.active, .inactive, .background] {
            XCTAssertTrue(PrivacyShield.isCovering(captured: true, phase: phase, standsDown: true), "\(phase)")
        }
    }

    func testActiveIsNeverCovered() {
        XCTAssertFalse(PrivacyShield.isCovering(captured: false, phase: .active, standsDown: false))
    }
}

/// Overlapping prompts: the first to finish must not bring the shield back.
@MainActor
final class PromptCounterTests: XCTestCase {
    private let keychainService = "com.rjnr.pocketnode.tests.silentexit.pin"
    private let suiteName = "com.rjnr.pocketnode.tests.silentexit.prefs"
    private var keychain: KeychainStore!
    private var defaults: UserDefaults!

    override func setUp() async throws {
        keychain = KeychainStore(service: keychainService)
        try? keychain.deleteAll()
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
    }

    override func tearDown() async throws {
        try? keychain.deleteAll()
        defaults.removePersistentDomain(forName: suiteName)
    }

    private func makeAuth() -> AuthService {
        AuthService(
            pin: PinService(keychain: keychain, cost: .testing, clock: TestClock().source),
            preferences: UserDefaultsPreferences(defaults: defaults)
        )
    }

    func testTheFirstPromptToFinishLeavesTheShieldDownForTheSecond() {
        let auth = makeAuth()
        XCTAssertFalse(auth.isEvaluatingBiometrics)

        auth.beginOwnPrompt()
        auth.beginOwnPrompt()
        auth.endOwnPrompt()
        XCTAssertTrue(auth.isEvaluatingBiometrics, "one prompt is still up")

        auth.endOwnPrompt()
        XCTAssertFalse(auth.isEvaluatingBiometrics)
    }

    func testAnExtraEndNeverGoesNegative() {
        let auth = makeAuth()
        auth.endOwnPrompt()
        auth.beginOwnPrompt()
        XCTAssertTrue(auth.isEvaluatingBiometrics)
    }

    func testTheSecureEnclavesOwnPromptStandsTheShieldDownToo() {
        let auth = makeAuth()
        auth.setSystemPromptDepth(1)
        XCTAssertTrue(auth.isEvaluatingBiometrics)
        auth.beginOwnPrompt()
        auth.setSystemPromptDepth(0)
        XCTAssertTrue(auth.isEvaluatingBiometrics, "the biometric prompt is still up")
        auth.endOwnPrompt()
        XCTAssertFalse(auth.isEvaluatingBiometrics)
    }
}

final class SystemPromptScopeTests: XCTestCase {
    private struct Boom: Error {}

    private final class Depths: @unchecked Sendable {
        private let lock = NSLock()
        private var seen: [Int] = []
        func add(_ depth: Int) { lock.lock(); seen.append(depth); lock.unlock() }
        var all: [Int] { lock.lock(); defer { lock.unlock() }; return seen }
    }

    func testTheDepthRisesForTheBodyAndFallsOnEveryExit() {
        let scope = SystemPromptScope()
        let depths = Depths()
        scope.observe { depths.add($0) }

        scope.run { depths.add(-1) }
        XCTAssertThrowsError(try scope.run { throw Boom() })

        XCTAssertEqual(depths.all, [1, -1, 0, 1, 0])
    }

    func testNestedScopesOnlyReachZeroWhenBothEnd() {
        let scope = SystemPromptScope()
        let depths = Depths()
        scope.observe { depths.add($0) }

        scope.run { scope.run {} }

        XCTAssertEqual(depths.all, [1, 2, 1, 0])
    }

    /// The real unwrap raises the scope for the prompt it may show.
    func testTheRealUnwrapRunsInsideTheScope() throws {
        let depths = Depths()
        SystemPromptScope.shared.observe { depths.add($0) }
        defer { SystemPromptScope.shared.observe { _ in } }
        let wrapper = SecureEnclaveKeyWrapper(tag: "com.rjnr.pocketnode.tests.silentexit.\(UUID().uuidString)")
        defer { try? wrapper.deleteKey() }
        let key = Data(repeating: 3, count: 32)
        let wrapped = try wrapper.wrap(key)

        _ = try wrapper.unwrap(wrapped, reason: "test")

        XCTAssertEqual(depths.all.first, 1)
        XCTAssertEqual(depths.all.last, 0)
    }
}

/// The evaluated context lives for one unwrap.
final class EvaluatedContextLifetimeTests: XCTestCase {
    func testTheContextIsInvalidatedAfterAnUnwrapThatSucceeds() throws {
        let wrapper = SecureEnclaveKeyWrapper(tag: "com.rjnr.pocketnode.tests.silentexit.\(UUID().uuidString)")
        defer { try? wrapper.deleteKey() }
        let key = Data(repeating: 5, count: 32)
        let wrapped = try wrapper.wrap(key)
        let spy = SpyContext()

        let opened = try wrapper.unwrap(wrapped, reason: "send", context: EvaluatedAuthContext(spy))

        XCTAssertEqual(opened, key)
        XCTAssertGreaterThanOrEqual(spy.invalidations, 1)
    }

    func testTheContextIsInvalidatedAfterAnUnwrapThatFails() throws {
        let wrapper = SecureEnclaveKeyWrapper(tag: "com.rjnr.pocketnode.tests.silentexit.missing.\(UUID().uuidString)")
        let spy = SpyContext()

        XCTAssertThrowsError(try wrapper.unwrap(Data(repeating: 1, count: 80), reason: "send", context: EvaluatedAuthContext(spy)))

        XCTAssertGreaterThanOrEqual(spy.invalidations, 1)
    }

    func testAReusedContextCarriesThePromptReason() {
        let context = LAContext()
        _ = SecureEnclaveKeyWrapper.authenticationContext(reusing: EvaluatedAuthContext(context), reason: "Confirm to send")
        XCTAssertEqual(context.localizedReason, "Confirm to send")
    }
}

/// Removal asks for the grant, so a system cancel is not the user's no.
@MainActor
final class RemovalInterruptionTests: XCTestCase {
    func testTheGateAnswersAreMappedNotFoldedToABool() async {
        let auth = FakeRemovalAuth()
        auth.grantOverride = .interrupted
        let interrupted = await auth.requireAuthGrant(reason: "x")
        guard case .interrupted = interrupted else { return XCTFail("got \(interrupted)") }
        auth.grantOverride = nil
        auth.grant = false
        let declined = await auth.requireAuthGrant(reason: "x")
        guard case .declined = declined else { return XCTFail("got \(declined)") }
    }
}
