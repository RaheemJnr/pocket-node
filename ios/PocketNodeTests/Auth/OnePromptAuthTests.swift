import LocalAuthentication
import XCTest

@testable import PocketNode

/// A sensor double that tells the biometric-only evaluation from the
/// device-owner one, so a test can prove which prompt a path raised.
private final class CountingBiometrics: BiometricAuthenticating, @unchecked Sendable {
    private let lock = NSLock()
    private var _biometricOnly = 0
    private var _deviceOwner = 0
    private var _hold = false
    private var _held: [CheckedContinuation<Void, Never>] = []
    var biometricResult: Result<EvaluatedAuthContext?, BiometricError> = .success(nil)
    private let fixedAvailability: BiometricAvailability

    init(availability: BiometricAvailability = .faceID) { fixedAvailability = availability }
    var deviceOwnerResult: Result<EvaluatedAuthContext?, BiometricError> = .success(nil)
    var availability: BiometricAvailability { fixedAvailability }

    var biometricOnlyCalls: Int { lock.withLock { _biometricOnly } }
    var deviceOwnerCalls: Int { lock.withLock { _deviceOwner } }

    func holdDeviceOwnerPrompt() { lock.withLock { _hold = true } }
    func releaseDeviceOwnerPrompt() {
        let held = lock.withLock { () -> [CheckedContinuation<Void, Never>] in
            _hold = false
            let held = _held
            _held = []
            return held
        }
        held.forEach { $0.resume() }
    }

    func authenticate(reason: String) async -> Result<Void, BiometricError> {
        await authenticateKeepingContext(reason: reason).map { $0?.invalidate() }
    }

    func authenticateKeepingContext(reason: String) async -> Result<EvaluatedAuthContext?, BiometricError> {
        lock.withLock { _biometricOnly += 1 }
        return biometricResult
    }

    func authenticateForKeyKeepingContext(reason: String) async -> Result<EvaluatedAuthContext?, BiometricError> {
        lock.withLock { _deviceOwner += 1 }
        await withCheckedContinuation { continuation in
            let parked = lock.withLock { () -> Bool in
                guard _hold else { return false }
                _held.append(continuation)
                return true
            }
            if !parked { continuation.resume() }
        }
        return deviceOwnerResult
    }
}

@MainActor
final class OnePromptAuthTests: XCTestCase {
    private let keychainService = "com.rjnr.pocketnode.tests.oneprompt.pin"
    private let suiteName = "com.rjnr.pocketnode.tests.oneprompt.prefs"
    private var keychain: KeychainStore!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!
    private var clock: TestClock!

    override func setUp() async throws {
        keychain = KeychainStore(service: keychainService)
        try? keychain.deleteAll()
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        clock = TestClock()
    }

    override func tearDown() async throws {
        try? keychain.deleteAll()
        defaults.removePersistentDomain(forName: suiteName)
    }

    private func makeAuth(
        _ biometrics: CountingBiometrics,
        faceIdOn: Bool,
        hardwareKey: Bool
    ) async throws -> AuthService {
        let auth = AuthService(
            pin: PinService(keychain: keychain, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        try await auth.setPin("123456")
        auth.isBiometricEnabled = faceIdOn
        auth.keyRaisesOwnPrompt = { _ in hardwareKey }
        return auth
    }

    // MARK: - Face ID off, hardware key: the one-prompt path

    func testFaceIdOffWithAHardwareKeyRaisesNoPinChallengeAndOneSystemEvaluation() async throws {
        let spy = InvalidationSpyContext()
        let evaluated = EvaluatedAuthContext(spy)
        let biometrics = CountingBiometrics()
        biometrics.deviceOwnerResult = .success(evaluated)
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)

        let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

        XCTAssertNil(auth.challenge, "no app PIN sheet")
        XCTAssertEqual(biometrics.deviceOwnerCalls, 1, "exactly one system evaluation")
        XCTAssertEqual(biometrics.biometricOnlyCalls, 0)
        guard case let .granted(context) = grant else { return XCTFail("a match grants, got \(grant)") }
        XCTAssertTrue(context === evaluated, "the evaluated context reaches the unwrap")
        XCTAssertFalse(auth.isEvaluatingBiometrics, "the shield flag is cleared after the prompt")
    }

    func testTheEvaluatedContextStaysLiveForTheUnwrapAndEndsWhenDiscarded() async throws {
        let spy = InvalidationSpyContext()
        let biometrics = CountingBiometrics()
        biometrics.deviceOwnerResult = .success(EvaluatedAuthContext(spy))
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)

        let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

        XCTAssertEqual(spy.invalidations, 0, "still live: the unwrap needs it")
        // The unwrap (or a caller that never reaches it) ends the evaluation.
        grant.discard()
        XCTAssertEqual(spy.invalidations, 1)
    }

    // MARK: - Software key and other fallbacks keep the PIN

    func testFaceIdOffWithASoftwareKeyRaisesTheAppPinChallenge() async throws {
        let biometrics = CountingBiometrics()
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: false)

        let pending = Task { @MainActor in await auth.requireKeyAuthGrant(reason: "send", keyID: nil) }
        for _ in 0..<200 where auth.challenge == nil && biometrics.deviceOwnerCalls == 0 {
            try await Task.sleep(for: .milliseconds(10))
        }

        XCTAssertNotNil(auth.challenge, "the app PIN sheet is raised")
        XCTAssertEqual(biometrics.deviceOwnerCalls, 0, "no system prompt without a hardware key")
        XCTAssertEqual(biometrics.biometricOnlyCalls, 0)
        auth.resolveChallenge(granted: true)
        let grant = await pending.value
        guard case let .granted(context) = grant else { return XCTFail("PIN grants, got \(grant)") }
        XCTAssertNil(context)
    }

    func testFaceIdOnIsUnchangedOneBiometricEvaluationReused() async throws {
        let evaluated = EvaluatedAuthContext(LAContext())
        let biometrics = CountingBiometrics()
        biometrics.biometricResult = .success(evaluated)
        let auth = try await makeAuth(biometrics, faceIdOn: true, hardwareKey: true)

        let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

        XCTAssertEqual(biometrics.biometricOnlyCalls, 1)
        XCTAssertEqual(biometrics.deviceOwnerCalls, 0)
        XCTAssertNil(auth.challenge)
        guard case let .granted(context) = grant else { return XCTFail("granted, got \(grant)") }
        XCTAssertTrue(context === evaluated, "the Face ID context is reused for the unwrap")
    }

    // MARK: - Refusals

    func testTheUsersCancelOnTheSystemPromptIsDeclined() async throws {
        let biometrics = CountingBiometrics()
        biometrics.deviceOwnerResult = .failure(.cancelled)
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)

        let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

        guard case .declined = grant else { return XCTFail("a user cancel is declined, got \(grant)") }
        XCTAssertNil(auth.challenge, "no PIN sheet after a cancel")
    }

    func testASystemCancelIsInterrupted() async throws {
        let biometrics = CountingBiometrics()
        biometrics.deviceOwnerResult = .failure(.interrupted)
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)

        let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

        guard case .interrupted = grant else { return XCTFail("a system cancel is interrupted, got \(grant)") }
        XCTAssertNil(auth.challenge)
        XCTAssertFalse(auth.isEvaluatingBiometrics)
    }

    func testAPermanentPinLockoutIsDeclinedWithoutAnyPrompt() async throws {
        let biometrics = CountingBiometrics()
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)
        for wait in [0, 30, 60, 300, 1800, 3600] as [Int64] {
            clock.advance(seconds: wait)
            await auth.pin.refresh()
            for _ in 0..<(wait == 0 ? 5 : 1) { _ = await auth.unlock(pin: "000000") }
        }
        await auth.pin.refresh()
        XCTAssertTrue(auth.pin.isPermanentlyLocked)

        let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

        guard case .declined = grant else { return XCTFail("permanent lock is declined, got \(grant)") }
        XCTAssertEqual(biometrics.deviceOwnerCalls, 0)
        XCTAssertNil(auth.challenge)
    }

    func testALockWhileTheSystemPromptIsUpIsInterrupted() async throws {
        let spy = InvalidationSpyContext()
        let biometrics = CountingBiometrics()
        biometrics.deviceOwnerResult = .success(EvaluatedAuthContext(spy))
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)
        biometrics.holdDeviceOwnerPrompt()

        let pending = Task { @MainActor in await auth.requireKeyAuthGrant(reason: "send", keyID: nil) }
        while biometrics.deviceOwnerCalls == 0 { await Task.yield() }
        XCTAssertTrue(auth.isEvaluatingBiometrics, "the shield stands down while the system prompt is up")
        auth.lock()
        biometrics.releaseDeviceOwnerPrompt()
        let grant = await pending.value

        guard case .interrupted = grant else { return XCTFail("a lock mid-prompt is interrupted, got \(grant)") }
        XCTAssertGreaterThanOrEqual(spy.invalidations, 1, "the evaluated context is dropped, not handed out")
        XCTAssertFalse(auth.isEvaluatingBiometrics)
    }

    // MARK: - Review round 1

    /// A lock that lands while the key is looked up is seen, and no system
    /// prompt is raised after it.
    func testALockDuringTheKeyLookupIsInterruptedWithNoPrompt() async throws {
        let biometrics = CountingBiometrics()
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)
        auth.keyRaisesOwnPrompt = { [unowned auth] _ in
            auth.lock()
            return true
        }

        let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

        guard case .interrupted = grant else { return XCTFail("a lock during the lookup is interrupted, got \(grant)") }
        XCTAssertEqual(biometrics.deviceOwnerCalls, 0, "no system prompt behind the lock")
    }

    /// Only an evaluation that showed no prompt falls to the app PIN.
    func testAnUnavailableEvaluationFallsBackToTheAppPin() async throws {
        for error in [BiometricError.unavailable, .notEnrolled] {
            try? keychain.deleteAll()
            let biometrics = CountingBiometrics()
            biometrics.deviceOwnerResult = .failure(error)
            let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)

            let pending = Task { @MainActor in await auth.requireKeyAuthGrant(reason: "send", keyID: nil) }
            for _ in 0..<200 where auth.challenge == nil { try await Task.sleep(for: .milliseconds(10)) }

            XCTAssertNotNil(auth.challenge, "no prompt was shown, so the PIN is the check (\(error))")
            auth.resolveChallenge(granted: true)
            _ = await pending.value
        }
    }

    func testAPromptThatFailedAfterItWasShownIsNeverChainedIntoThePin() async throws {
        // `.failed` is the only verdict; the rest ended without one and read as interrupted
        // (`.other(-1004)` is LAError.notInteractive: no UI was shown at all).
        for error in [BiometricError.failed, .lockedOut, .other(7), .other(-1004), .systemError(1), .fallbackRequested] {
            try? keychain.deleteAll()
            let biometrics = CountingBiometrics()
            biometrics.deviceOwnerResult = .failure(error)
            let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)

            let pending = Task { @MainActor in await auth.requireKeyAuthGrant(reason: "send", keyID: nil) }
            for _ in 0..<200 where auth.challenge == nil && biometrics.deviceOwnerCalls < 1 {
                try await Task.sleep(for: .milliseconds(10))
            }
            try await Task.sleep(for: .milliseconds(50))
            let chained = auth.challenge != nil
            if chained { auth.resolveChallenge(granted: false) }
            let grant = await pending.value

            XCTAssertFalse(chained, "no app PIN after a shown prompt (\(error))")
            if error == .failed {
                guard case .failed = grant else { return XCTFail("\(error) ends failed, got \(grant)") }
            } else {
                guard case .interrupted = grant else { return XCTFail("\(error) ends interrupted, got \(grant)") }
            }
            XCTAssertEqual(biometrics.deviceOwnerCalls, 1)
        }
    }

    /// A session that is already locked grants nothing and raises no prompt.
    func testALockedSessionRefusesTheKeyGrantWithNoPrompt() async throws {
        for faceIdOn in [false, true] {
            try? keychain.deleteAll()
            let biometrics = CountingBiometrics()
            let auth = try await makeAuth(biometrics, faceIdOn: faceIdOn, hardwareKey: true)
            auth.lock()
            XCTAssertEqual(auth.state, .locked)

            let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

            guard case .interrupted = grant else { return XCTFail("a locked session is interrupted, got \(grant)") }
            XCTAssertEqual(biometrics.deviceOwnerCalls, 0, "no system prompt behind the lock")
            XCTAssertEqual(biometrics.biometricOnlyCalls, 0)
            XCTAssertNil(auth.challenge)
        }
    }

    /// Switch on but biometrics locked out: the system passcode path, not the PIN.
    func testSwitchOnWithBiometricsLockedOutUsesTheSystemPrompt() async throws {
        let biometrics = CountingBiometrics(availability: .lockedOut)
        let auth = try await makeAuth(biometrics, faceIdOn: true, hardwareKey: true)

        let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

        XCTAssertTrue(grant.isGranted)
        XCTAssertEqual(biometrics.deviceOwnerCalls, 1)
        XCTAssertEqual(biometrics.biometricOnlyCalls, 0)
        XCTAssertNil(auth.challenge)
    }

    /// A temporary PIN lockout does not block the key path; only the permanent lock does.
    func testATemporaryPinLockoutDoesNotBlockTheKeyPath() async throws {
        let biometrics = CountingBiometrics()
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)
        for _ in 0..<5 { _ = await auth.unlock(pin: "000000") }
        await auth.pin.refresh()
        XCTAssertFalse(auth.pin.isPermanentlyLocked)

        let grant = await auth.requireKeyAuthGrant(reason: "send", keyID: nil)

        XCTAssertTrue(grant.isGranted)
        XCTAssertEqual(biometrics.deviceOwnerCalls, 1)
    }

    /// The probe is asked about the key the action targets.
    func testTheProbeIsAskedAboutTheTargetKey() async throws {
        let biometrics = CountingBiometrics()
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)
        var asked: [WalletKeyID?] = []
        auth.keyRaisesOwnPrompt = { id in
            asked.append(id)
            return id == TestWallet.other
        }

        _ = await auth.requireKeyAuthGrant(reason: "reveal", keyID: TestWallet.other)
        XCTAssertEqual(asked, [TestWallet.other])
        XCTAssertEqual(biometrics.deviceOwnerCalls, 1, "the target's key raises a prompt")

        let pending = Task { @MainActor in await auth.requireKeyAuthGrant(reason: "reveal", keyID: TestWallet.id) }
        for _ in 0..<200 where auth.challenge == nil { try await Task.sleep(for: .milliseconds(10)) }
        XCTAssertNotNil(auth.challenge, "the target's software key keeps the PIN")
        XCTAssertEqual(biometrics.deviceOwnerCalls, 1)
        auth.resolveChallenge(granted: true)
        _ = await pending.value
    }

    /// PIN state not loaded fails closed to the PIN path.
    func testAPinStateThatDidNotLoadKeepsThePin() async throws {
        // Unlocked with a readable store, then the store stops answering: the session is
        // open but the PIN state cannot be read.
        let unreadable = UnreadableKeyValueStore(service: keychainService, status: nil)
        let biometrics = CountingBiometrics()
        let blind = AuthService(
            pin: PinService(keychain: unreadable, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        try await blind.setPin("123456")
        blind.keyRaisesOwnPrompt = { _ in true }
        unreadable.failReads(errSecInteractionNotAllowed)

        let pending = Task { @MainActor in await blind.requireKeyAuthGrant(reason: "send", keyID: nil) }
        for _ in 0..<200 where blind.challenge == nil { try await Task.sleep(for: .milliseconds(10)) }

        XCTAssertNotNil(blind.challenge, "an unreadable PIN state proves nothing, so the PIN is asked")
        XCTAssertEqual(biometrics.deviceOwnerCalls, 0)
        blind.resolveChallenge(granted: false)
        _ = await pending.value
    }

    /// A permanent lock that lands while the system prompt is up.
    func testAPermanentLockLandingAfterThePromptIsDeclined() async throws {
        let spy = InvalidationSpyContext()
        let biometrics = CountingBiometrics()
        biometrics.deviceOwnerResult = .success(EvaluatedAuthContext(spy))
        let auth = try await makeAuth(biometrics, faceIdOn: false, hardwareKey: true)
        biometrics.holdDeviceOwnerPrompt()

        let pending = Task { @MainActor in await auth.requireKeyAuthGrant(reason: "send", keyID: nil) }
        while biometrics.deviceOwnerCalls == 0 { try await Task.sleep(for: .milliseconds(5)) }
        for wait in [0, 30, 60, 300, 1800, 3600] as [Int64] {
            clock.advance(seconds: wait)
            await auth.pin.refresh()
            for _ in 0..<(wait == 0 ? 5 : 1) { _ = await auth.unlock(pin: "000000") }
        }
        await auth.pin.refresh()
        XCTAssertTrue(auth.pin.isPermanentlyLocked)
        biometrics.releaseDeviceOwnerPrompt()
        let grant = await pending.value

        guard case .declined = grant else { return XCTFail("a permanent lock after the prompt is declined, got \(grant)") }
        XCTAssertGreaterThanOrEqual(spy.invalidations, 1)
    }

    /// The key path evaluates the device-owner policy, never biometrics only.
    func testTheKeyPathEvaluatesTheDeviceOwnerPolicyWithNoCustomFallback() throws {
        XCTAssertEqual(BiometricService.keyEvaluationPolicy, .deviceOwnerAuthentication)
        XCTAssertNil(BiometricService.makeContext(policy: BiometricService.keyEvaluationPolicy).localizedFallbackTitle)
        XCTAssertNotNil(BiometricService.makeContext(policy: .deviceOwnerAuthenticationWithBiometrics).localizedFallbackTitle)
        let source = try String(contentsOf: Self.sourceURL("PocketNode/Services/Auth/BiometricService.swift"), encoding: .utf8)
        XCTAssertTrue(source.contains("evaluate(policy: Self.keyEvaluationPolicy"), "the key entry point must use the key policy constant")
    }

    /// The default probe says no, and the real probe asks the real key store
    /// (a software key in the simulator, so no).
    func testTheDefaultProbeIsFalseAndTheWiredProbeUsesTheRealKeyStore() async throws {
        let fresh = AuthService(
            pin: PinService(keychain: keychain, cost: .testing, clock: clock.source),
            biometrics: CountingBiometrics(),
            preferences: preferences
        )
        let byDefault = await fresh.keyRaisesOwnPrompt(TestWallet.id)
        XCTAssertFalse(byDefault)

        let tag = "com.rjnr.pocketnode.tests.oneprompt.wrapper"
        let wrapper = SecureEnclaveKeyWrapper(tag: tag)
        try? wrapper.deleteKey()
        let keyKeychain = KeychainStore(service: "com.rjnr.pocketnode.tests.oneprompt.keys")
        try? keyKeychain.deleteAll()
        defer {
            try? wrapper.deleteKey()
            try? keyKeychain.deleteAll()
        }
        let store = WalletKeyStore(keychain: keyKeychain, wrapper: wrapper)
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        let probe = AuthService.keyPromptProbe(keyStore: store)

        let noID = await probe(nil)
        let unknown = await probe(TestWallet.other)
        let stored = await probe(TestWallet.id)
        XCTAssertFalse(noID)
        XCTAssertFalse(unknown)
        XCTAssertEqual(stored, wrapper.isHardwareBacked, "the answer is the real wrapper's")
        let source = try String(contentsOf: Self.sourceURL("PocketNode/AppContainer.swift"), encoding: .utf8)
        XCTAssertTrue(
            source.contains("keyRaisesOwnPrompt = AuthService.keyPromptProbe(keyStore: self.walletKeyStore)"),
            "AppContainer must install the real probe"
        )
    }

    /// The hardware lookup runs under a context that forbids UI.
    func testTheHardwareLookupForbidsInteraction() throws {
        XCTAssertTrue(SecureEnclaveKeyWrapper.noInteractionContext().interactionNotAllowed)
        let source = try String(contentsOf: Self.sourceURL("PocketNode/Services/Keys/SecureEnclaveKeyWrapper.swift"), encoding: .utf8)
        XCTAssertTrue(source.contains("guard let key = try? loadKey(context: Self.noInteractionContext()) else { return false }"))
    }

    private static func sourceURL(_ relative: String, file: String = #filePath) -> URL {
        URL(fileURLWithPath: file)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent(relative)
    }

    // MARK: - Copy

    func testTheSettingsCopyExistsInAllFourLanguages() throws {
        // Read from the source catalog: the built bundle compiles it away.
        let url = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
            .appendingPathComponent("PocketNode/Resources/Localizable.xcstrings")
        let catalog = try XCTUnwrap(try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        let strings = try XCTUnwrap(catalog["strings"] as? [String: Any])
        for key in ["settings.unlock_app_with", "settings.biometric_key_footer"] {
            let entry = try XCTUnwrap(strings[key] as? [String: Any], key)
            let localizations = try XCTUnwrap(entry["localizations"] as? [String: Any], key)
            for language in ["en", "es", "ru", "zh-Hans"] {
                let unit = (localizations[language] as? [String: Any])?["stringUnit"] as? [String: Any]
                let value = try XCTUnwrap(unit?["value"] as? String, "\(key) in \(language)")
                XCTAssertFalse(value.isEmpty)
                XCTAssertFalse(value.contains("\u{2014}"), "no em dashes in \(key) \(language)")
            }
        }
        XCTAssertEqual(SettingsCopy.unlockAppWith("Face ID"), "Unlock the app with Face ID")
        XCTAssertEqual(
            SettingsCopy.biometricKeyFooter("Touch ID"),
            "Sending, staking and revealing your recovery phrase always ask iOS for Touch ID or your passcode."
        )
    }
}
