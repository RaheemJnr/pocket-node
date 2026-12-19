import LocalAuthentication
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

// A Face ID send or reveal must never end silently, and must evaluate
// biometrics once: these pin each exit of the auth step and the hand-off of
// the evaluated context to the Secure Enclave unwrap.

/// A biometric sensor that answers with a scripted result and context, and
/// runs a hook while the "prompt" is up.
private final class ScriptedBiometrics: BiometricAuthenticating, @unchecked Sendable {
    var availability: BiometricAvailability { .faceID }
    var result: Result<EvaluatedAuthContext?, BiometricError>

    init(_ result: Result<EvaluatedAuthContext?, BiometricError>) {
        self.result = result
    }

    func authenticate(reason: String) async -> Result<Void, BiometricError> {
        await authenticateKeepingContext(reason: reason).map { _ in () }
    }

    func authenticateKeepingContext(reason: String) async -> Result<EvaluatedAuthContext?, BiometricError> {
        return result
    }
}

@MainActor
final class FaceIdInterruptionAuthTests: XCTestCase {
    private let keychainService = "com.rjnr.pocketnode.tests.faceidinterrupt.pin"
    private let suiteName = "com.rjnr.pocketnode.tests.faceidinterrupt.prefs"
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

    private func makeAuth(_ biometrics: any BiometricAuthenticating) async throws -> AuthService {
        let auth = AuthService(
            pin: PinService(keychain: keychain, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        return auth
    }

    /// Turning biometrics off: an interrupted prompt is said, a user cancel is not.
    func testAnInterruptedPromptOnTheBiometricSwitchSaysSo() async throws {
        let auth = try await makeAuth(ScriptedBiometrics(.failure(.interrupted)))

        let changed = await auth.setBiometricsEnabled(false)

        XCTAssertFalse(changed)
        XCTAssertTrue(auth.isBiometricEnabled, "unchanged")
        XCTAssertEqual(auth.biometricSwitchMessage, AuthCopy.interrupted)
    }

    func testTheUsersCancelOnTheBiometricSwitchStaysQuiet() async throws {
        let auth = try await makeAuth(ScriptedBiometrics(.failure(.cancelled)))

        let changed = await auth.setBiometricsEnabled(false)

        XCTAssertFalse(changed)
        XCTAssertTrue(auth.isBiometricEnabled)
        XCTAssertNil(auth.biometricSwitchMessage)
    }

    func testAMatchHandsBackTheEvaluatedContext() async throws {
        let evaluated = EvaluatedAuthContext(LAContext())
        let auth = try await makeAuth(ScriptedBiometrics(.success(evaluated)))

        let grant = await auth.requireAuthGrant(reason: "send")

        guard case let .granted(context) = grant else { return XCTFail("a match grants, got \(grant)") }
        XCTAssertTrue(context === evaluated, "the unwrap must reuse the very context Face ID evaluated")
    }

    /// The system or app cancelling the prompt is not the user saying no.
    func testASystemCancelIsInterruptedNotDeclined() async throws {
        let auth = try await makeAuth(ScriptedBiometrics(.failure(.interrupted)))

        let grant = await auth.requireAuthGrant(reason: "send")

        guard case .interrupted = grant else { return XCTFail("a system cancel is an interruption, got \(grant)") }
        let plain = await auth.requireAuth(reason: "send")
        XCTAssertFalse(plain)
    }

    func testTheUsersOwnCancelIsDeclined() async throws {
        let auth = try await makeAuth(ScriptedBiometrics(.failure(.cancelled)))

        let grant = await auth.requireAuthGrant(reason: "send")

        guard case .declined = grant else { return XCTFail("a user cancel is declined, got \(grant)") }
    }

    /// A lock that lands while Face ID is up (the lock generation moves)
    /// must say so, not vanish.
    func testALockWhileTheFacePromptIsUpIsInterrupted() async throws {
        let biometrics = StubBiometrics()
        let auth = try await makeAuth(biometrics)
        biometrics.holdPrompt()

        let pending = Task { @MainActor in await auth.requireAuthGrant(reason: "send") }
        while biometrics.prompts == 0 { await Task.yield() }
        auth.lock()
        biometrics.releasePrompt()
        let grant = await pending.value

        guard case .interrupted = grant else { return XCTFail("a lock during the prompt is an interruption, got \(grant)") }
    }

    func testAnInterruptedUnlockPromptExplainsItself() async throws {
        let auth = try await makeAuth(ScriptedBiometrics(.failure(.interrupted)))
        auth.handleScenePhase(.background)

        _ = await auth.unlockWithBiometrics()

        XCTAssertEqual(auth.biometricMessage, AuthCopy.interrupted)
    }

    func testTheShieldFlagIsClearedAfterThePrompt() async throws {
        let auth = try await makeAuth(ScriptedBiometrics(.failure(.interrupted)))

        _ = await auth.requireAuthGrant(reason: "send")

        XCTAssertFalse(auth.isEvaluatingBiometrics)
    }
}

// MARK: - Key store and wrapper

final class FaceIdKeyUnwrapContextTests: XCTestCase {
    private let service = "com.rjnr.pocketnode.tests.faceidctx"
    private let tag = "com.rjnr.pocketnode.tests.faceidctx.wrapper"

    func testTheStorePassesTheEvaluatedContextToTheWrapper() async throws {
        let keychain = KeychainStore(service: service)
        let wrapper = StubKeyWrapper(tag: tag)
        let store = WalletKeyStore(keychain: keychain, wrapper: wrapper)
        defer {
            try? keychain.deleteAll()
            try? wrapper.deleteKey()
        }
        let bundle = PocketNode.WalletKeyBundle(privateKeyHex: "00112233445566778899aabbccddeeff")
        try await store.store(bundle, for: TestWallet.id)
        let evaluated = EvaluatedAuthContext(LAContext())

        // Through the protocol the send, reveal and DAO paths use.
        let loading: any WalletKeyLoading = store
        let loaded = try await loading.load(for: TestWallet.id, reason: "send", authContext: evaluated)

        XCTAssertEqual(loaded, bundle)
        XCTAssertEqual(wrapper.receivedContexts.count, 1)
        XCTAssertTrue(wrapper.receivedContexts.first.flatMap { $0 } === evaluated, "the store must hand the context on, not drop it")
    }

    /// The probe for "a fresh LAContext in unwrap": the lookup context is the
    /// supplied one, and a fresh one only when none was supplied.
    func testTheUnwrapLooksTheKeyUpUnderTheSuppliedContext() {
        let evaluated = EvaluatedAuthContext(LAContext())

        let used = SecureEnclaveKeyWrapper.authenticationContext(reusing: evaluated, reason: "send")
        let fresh = SecureEnclaveKeyWrapper.authenticationContext(reusing: nil, reason: "send")

        XCTAssertTrue(used === evaluated.context)
        XCTAssertFalse(fresh === evaluated.context)
        XCTAssertEqual(fresh.localizedReason, "send")
    }

    func testTheRealWrapperUnwrapsWithASuppliedContext() throws {
        let wrapper = SecureEnclaveKeyWrapper(tag: tag + ".real")
        defer { try? wrapper.deleteKey() }
        let key = Data(repeating: 7, count: 32)
        let wrapped = try wrapper.wrap(key)

        let opened = try wrapper.unwrap(wrapped, reason: "send", context: EvaluatedAuthContext(LAContext()))

        XCTAssertEqual(opened, key)
    }
}

// MARK: - Send

@MainActor
final class FaceIdSendTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.faceidSend.prefs"
    private var directory: URL!
    private var defaults: UserDefaults!
    private var sync: SyncService!
    private var store: WalletStore!
    private var keys: FakeKeyLoader!
    private var auth: StubAuthGate!
    private var send: SendService!

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.faceidSend-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        let preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
        sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
        await sync.markCacheVerifiedForTesting()
        store = WalletStore(directory: directory)
        try store.save(WalletRecord(
            id: "w1", name: "Wallet", type: WalletCreator.typeMnemonic,
            derivationPath: WalletCreator.derivationPath, mainnetAddress: "",
            testnetAddress: SendFixtures.testnetAddress, createdAt: 0
        ))
        keys = FakeKeyLoader()
        auth = StubAuthGate()
        send = SendService(
            sync: sync, walletStore: store, walletKeyStore: keys, auth: auth,
            preferences: preferences, activityGuard: WalletActivityGuard()
        )
    }

    override func tearDown() async throws {
        send.shutdown()
        await sync.shutdown()
        send = nil
        sync = nil
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func review() throws -> ReviewedTransfer {
        try ReviewedTransfer(
            walletId: "w1", fromAddress: SendFixtures.testnetAddress, network: .testnet,
            recipients: [RecipientOutput(address: SendFixtures.testnetAddress, amountShannons: 10_000_000_000)],
            feeShannons: 1000, generation: 1, isBulk: false
        )
    }

    private struct Stop: Error {}

    /// One Face ID evaluation per send: the context the gate evaluated is the
    /// one the key load receives.
    func testTheEvaluatedContextReachesTheKeyLoad() async throws {
        let evaluated = EvaluatedAuthContext(LAContext())
        auth.grantOverride = .granted(evaluated)
        send.broadcastOverride = { _, _, _, _ in throw Stop() }

        _ = await send.sendReviewed(try review(), isCurrent: { true })

        XCTAssertEqual(keys.receivedContexts.count, 1)
        XCTAssertTrue(keys.receivedContexts.first.flatMap { $0 } === evaluated)
    }

    func testAnInterruptedGateIsAMessageNotSilence() async throws {
        auth.grantOverride = .interrupted

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation, "an interruption must reach the user")
        XCTAssertEqual(error.message, AuthCopy.interrupted)
        XCTAssertTrue(keys.loads.isEmpty)
    }

    /// A prompt that was shown and then failed says it could not verify the
    /// user, not that it was interrupted.
    func testAFailedPromptIsAMessageThatIsNotInterrupted() async throws {
        auth.grantOverride = .failed

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation, "a failed prompt must reach the user")
        XCTAssertEqual(error.message, AuthCopy.verificationFailed)
        XCTAssertNotEqual(error.message, AuthCopy.interrupted)
        XCTAssertTrue(keys.loads.isEmpty)
    }

    func testTheUsersOwnCancelStaysQuiet() async throws {
        auth.grantOverride = .declined

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertTrue(error.isCancellation)
    }

    /// The key prompt cancelled after the gate passed (the system or app did
    /// it, not the user): a message, never the silent cancel.
    func testAnInterruptedKeyUnwrapAfterAGrantedGateIsAMessage() async throws {
        keys.result = .failure(.authenticationInterrupted)

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation)
        XCTAssertEqual(error.message, AuthCopy.interrupted)
    }

    // MARK: Nothing before or after the gate is silent

    func testAWalletOrDraftThatMovedBeforeAuthIsAMessage() async throws {
        let result = await send.sendReviewed(try review(), isCurrent: { false })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation, "a changed draft is not the user's cancel")
        XCTAssertEqual(error.message, SendCopy.changedWhileSending)
        XCTAssertEqual(error.message, "Something changed while sending. Review and try again.")
        XCTAssertTrue(keys.loads.isEmpty)
    }

    func testAnUnreadableWalletFileIsAnErrorMessage() async throws {
        try Data("not a wallet list".utf8).write(to: store.fileURL)

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation)
        XCTAssertEqual(error.message, SendCopy.walletUnreadable)
        XCTAssertTrue(keys.loads.isEmpty)
    }

    /// Face ID matched, then the draft moved while the prompt was up.
    func testADraftThatMovedWhileTheGatePromptedIsAMessage() async throws {
        let current = LockedFlag(true)
        auth.whilePrompting = { current.set(false) }

        let result = await send.sendReviewed(try review(), isCurrent: { current.get() })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation)
        XCTAssertEqual(error.message, SendCopy.changedWhileSending)
        XCTAssertTrue(keys.loads.isEmpty)
    }

    /// PIN path: the user's own Cancel on the Secure Enclave sheet is quiet.
    func testTheUsersCancelOfTheKeySheetStaysQuiet() async throws {
        keys.result = .failure(.authenticationCancelled)

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertTrue(error.isCancellation)
    }

    /// The check after the unwrap and before the broadcast: the draft moved
    /// while the key sheet was up.
    func testADraftThatMovedDuringTheUnwrapIsAMessage() async throws {
        let current = LockedFlag(true)
        keys.whileLoading = { current.set(false) }

        let result = await send.sendReviewed(try review(), isCurrent: { current.get() })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation, "a change after the unwrap is a message too")
        XCTAssertEqual(error.message, SendCopy.changedWhileSending)
    }

    func testAWalletFileThatTurnedUnreadableDuringTheUnwrapIsAnErrorMessage() async throws {
        let url = store.fileURL
        keys.whileLoading = { _ = try? Data("garbage".utf8).write(to: url) }

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation)
        XCTAssertEqual(error.message, SendCopy.walletUnreadable)
    }

    func testAWalletFileThatTurnedUnreadableWhileTheGatePromptedIsAnErrorMessage() async throws {
        let url = store.fileURL
        auth.whilePrompting = { _ = try? Data("garbage".utf8).write(to: url) }

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertEqual(error.message, SendCopy.walletUnreadable)
    }

    func testAnInterruptedUnwrapShowsTheMessageToo() async throws {
        keys.result = .failure(.authenticationInterrupted)

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation)
        XCTAssertEqual(error.message, AuthCopy.interrupted)
    }
}

// MARK: - Send view model and reveal

@MainActor
final class FaceIdRevealTests: XCTestCase {
    private var directory: URL!
    private var walletStore: WalletStore!

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.faceidReveal-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        try walletStore.save(WalletRecord(
            id: "w1", name: "Main Wallet", type: "mnemonic", derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqjmpk4",
            testnetAddress: "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqjmpk4",
            createdAt: 1_700_000_000_000
        ))
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: directory)
    }

    private func makeViewModel(auth: StubAuthGate, reader: StubWalletKeyReader) -> BackupViewModel {
        BackupViewModel(
            walletKeyStore: reader, walletID: TestWallet.id, walletStore: walletStore, auth: auth,
            isOnboarding: false, hasPin: { true }, rng: SeededRandomNumberGenerator(seed: 1)
        )
    }

    private let bundle = PocketNode.WalletKeyBundle(
        privateKeyHex: "00",
        mnemonic: "abandon ability able about above absent absorb abstract absurd abuse access accident"
    )

    func testAnInterruptedGateOnRevealShowsAMessage() async {
        let auth = StubAuthGate()
        auth.grantOverride = .interrupted
        let reader = StubWalletKeyReader(result: .success(bundle))
        let vm = makeViewModel(auth: auth, reader: reader)

        await vm.reveal()

        XCTAssertEqual(vm.errorMessage, AuthCopy.interrupted)
        XCTAssertEqual(vm.step, .gate)
        XCTAssertEqual(reader.loadCount, 0)
    }

    func testAFailedGateOnRevealSaysItCouldNotVerify() async {
        let auth = StubAuthGate()
        auth.grantOverride = .failed
        let reader = StubWalletKeyReader(result: .success(bundle))
        let vm = makeViewModel(auth: auth, reader: reader)

        await vm.reveal()

        XCTAssertEqual(vm.errorMessage, AuthCopy.verificationFailed)
        XCTAssertEqual(vm.step, .gate)
        XCTAssertEqual(reader.loadCount, 0)
    }

    func testTheUsersCancelOnRevealStaysQuiet() async {
        let auth = StubAuthGate()
        auth.grantOverride = .declined
        let vm = makeViewModel(auth: auth, reader: StubWalletKeyReader(result: .success(bundle)))

        await vm.reveal()

        XCTAssertNil(vm.errorMessage)
        XCTAssertEqual(vm.step, .gate)
    }

    func testTheEvaluatedContextReachesTheRevealRead() async {
        let evaluated = EvaluatedAuthContext(LAContext())
        let auth = StubAuthGate()
        auth.grantOverride = .granted(evaluated)
        let reader = StubWalletKeyReader(result: .success(bundle))
        let vm = makeViewModel(auth: auth, reader: reader)

        await vm.reveal()

        XCTAssertEqual(vm.step, .display)
        XCTAssertTrue(reader.receivedContexts.first.flatMap { $0 } === evaluated)
    }

    func testAnInterruptedUnwrapOnRevealShowsAMessage() async {
        let reader = StubWalletKeyReader(result: .failure(WalletKeyStoreError.authenticationInterrupted))
        let vm = makeViewModel(auth: StubAuthGate(), reader: reader)

        await vm.reveal()

        XCTAssertEqual(vm.errorMessage, AuthCopy.interrupted)
        XCTAssertEqual(vm.step, .gate)
    }

    func testTheUsersCancelOfTheKeySheetOnRevealStaysQuiet() async {
        let reader = StubWalletKeyReader(result: .failure(WalletKeyStoreError.authenticationCancelled))
        let vm = makeViewModel(auth: StubAuthGate(), reader: reader)

        await vm.reveal()

        XCTAssertNil(vm.errorMessage)
        XCTAssertEqual(vm.step, .gate)
    }
}


/// A flag two threads can read and write, for a `@Sendable` closure.
private final class LockedFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var value: Bool
    init(_ value: Bool) { self.value = value }
    func get() -> Bool { lock.lock(); defer { lock.unlock() }; return value }
    func set(_ new: Bool) { lock.lock(); value = new; lock.unlock() }
}
