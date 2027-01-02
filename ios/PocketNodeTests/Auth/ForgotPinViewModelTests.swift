import XCTest

@testable import PocketNode

/// The Forgot PIN sheet's steps, over a real erase on throwaway stores.
@MainActor
final class ForgotPinViewModelTests: XCTestCase {
    private var keyService: String!
    private var pinService: String!
    private var keyKeychain: KeychainStore!
    private var pinKeychain: KeychainStore!
    private var wrappers: TestKeyWrappers!
    private var directory: URL!
    private var walletStore: WalletStore!
    private var suiteName: String!
    private var defaults: UserDefaults!
    private var keyStore: WalletKeyStore!
    private var gate: LaunchGate!
    private var lock: WalletWriteLock!
    private var finished: [Bool] = []
    private var ownerPrompts = 0

    override func setUp() async throws {
        let token = UUID().uuidString.prefix(8)
        keyService = "com.rjnr.pocketnode.tests.forgot.keys.\(token)"
        pinService = "com.rjnr.pocketnode.tests.forgot.pin.\(token)"
        keyKeychain = KeychainStore(service: keyService)
        pinKeychain = KeychainStore(service: pinService)
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.forgot-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        suiteName = "com.rjnr.pocketnode.tests.forgot.prefs.\(token)"
        defaults = UserDefaults(suiteName: suiteName)
        lock = WalletWriteLock()
        keyStore = WalletKeyStore(keychain: keyKeychain, wrappers: wrappers)
        gate = LaunchGate(
            walletStore: walletStore, walletKeyStore: keyStore, keyKeychain: keyKeychain, pinKeychain: pinKeychain,
            preferences: UserDefaultsPreferences(defaults: defaults), biometrics: StubBiometrics(availability: .unavailable),
            pinCost: .testing, writeLock: lock
        )
        let creator = WalletCreator(keyStore: keyStore, walletStore: walletStore, newWalletID: { WalletKeyID("A1")! }, writeLock: lock)
        _ = try await creator.createWallet(wordCount: 12, name: "Savings")
        try await gate.auth.setPin("123456")
        finished = []
        ownerPrompts = 0
    }

    override func tearDown() async throws {
        try? keyKeychain.deleteAll()
        try? pinKeychain.deleteAll()
        wrappers.deleteAllKeys(ids: [WalletKeyID("A1")!])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
    }

    private func makeModel(owner: OwnerAuthResult, protectedData: Bool = true) -> ForgotPinViewModel {
        let reset = LocalWalletReset(
            walletStore: walletStore, walletKeyStore: keyStore, keyKeychain: keyKeychain, pinKeychain: pinKeychain,
            preferences: UserDefaultsPreferences(defaults: defaults), auth: gate.auth,
            data: FakeWalletDataEraser(keychain: keyKeychain), writeLock: lock,
            protectedDataAvailable: { protectedData }, clearMemory: {}, clearJournal: {}
        )
        return ForgotPinViewModel(
            reset: reset,
            authenticateOwner: { [weak self] reason in
                self?.ownerPrompts += 1
                XCTAssertEqual(reason, AuthCopy.forgotPinOwnerReason)
                return owner
            },
            onFinished: { [weak self] completed in self?.finished.append(completed) }
        )
    }

    func testACancelledOwnerCheckStaysOnTheExplanationSilently() async {
        let model = makeModel(owner: .cancelled)
        await model.requestErase()
        XCTAssertEqual(model.step, .explain)
        XCTAssertNil(model.authMessage)
        XCTAssertTrue(walletStore.hasWallet)
    }

    func testAFailedOwnerCheckSaysSoAndErasesNothing() async {
        let model = makeModel(owner: .failed)
        await model.requestErase()
        XCTAssertEqual(model.step, .explain)
        XCTAssertEqual(model.authMessage, "Could not confirm it is you. Nothing was removed.")
        XCTAssertTrue(walletStore.hasWallet)
    }

    /// The counts are read only once the owner check passed.
    func testTheSummaryAppearsOnlyAfterTheOwnerCheck() async {
        let model = makeModel(owner: .passed)
        XCTAssertEqual(model.step, .explain)
        await model.requestErase()
        XCTAssertEqual(model.step, .confirming(LocalWalletReset.Summary(walletCount: 1, notBackedUp: 1)))
        XCTAssertEqual(ownerPrompts, 1)
    }

    /// No passcode on the iPhone: nothing is left for the check to protect.
    func testNoPasscodeGoesStraightToTheConfirmation() async {
        let model = makeModel(owner: .passcodeNotSet)
        await model.requestErase()
        guard case .confirming = model.step else { return XCTFail("\(model.step)") }
    }

    func testConfirmingErasesOnceAndReportsCompletion() async {
        let model = makeModel(owner: .passed)
        await model.requestErase()

        model.confirmErase()
        XCTAssertTrue(model.isErasing)
        model.confirmErase()
        await model.waitForErase()

        XCTAssertEqual(finished, [true], "one run, reported once")
        XCTAssertFalse(walletStore.hasWallet)
        XCTAssertEqual(KeychainPinStore.pinPresence(keychain: pinKeychain), .absent)
    }

    func testAFailedEraseShowsWhyAndReportsIt() async {
        let model = makeModel(owner: .passed, protectedData: false)
        await model.requestErase()

        model.confirmErase()
        await model.waitForErase()

        XCTAssertEqual(model.step, .failed("Unlock your iPhone and try again."))
        XCTAssertFalse(model.isErasing)
        XCTAssertEqual(finished, [false])
        XCTAssertTrue(walletStore.hasWallet)
    }

    func testCancelLeavesTheConfirmationButNotAnEraseInFlight() async {
        let model = makeModel(owner: .passed)
        await model.requestErase()
        model.cancel()
        XCTAssertEqual(model.step, .explain)
        model.confirmErase()
        XCTAssertEqual(model.step, .explain, "nothing to confirm any more")
        XCTAssertTrue(walletStore.hasWallet)
    }

    func testTheStateNamesNoWallet() async throws {
        let model = makeModel(owner: .passed)
        await model.requestErase()
        let record = try XCTUnwrap(walletStore.load())
        let described = String(describing: model.step) + String(describing: model)
        for secret in [record.name, record.id, record.mainnetAddress, record.testnetAddress] {
            XCTAssertFalse(described.contains(secret), "the sheet's state carries \(secret)")
        }
    }

    // MARK: - Copy

    func testTheConfirmationCopy() {
        XCTAssertEqual(AuthCopy.forgotPinConfirmTitle(walletCount: 1), "Erase this wallet?")
        XCTAssertEqual(AuthCopy.forgotPinConfirmTitle(walletCount: 3), "Erase 3 wallets?")
        XCTAssertEqual(AuthCopy.forgotPinConfirmMessage(walletCount: 1, notBackedUp: 0), "This cannot be undone.")
        XCTAssertEqual(AuthCopy.forgotPinConfirmMessage(walletCount: 1, notBackedUp: 1), "This cannot be undone. This wallet has not been backed up.")
        XCTAssertEqual(AuthCopy.forgotPinConfirmMessage(walletCount: 3, notBackedUp: 1), "This cannot be undone. 1 of them has not been backed up.")
        XCTAssertEqual(AuthCopy.forgotPinConfirmMessage(walletCount: 3, notBackedUp: 2), "This cannot be undone. 2 of them have not been backed up.")
        XCTAssertEqual(AuthCopy.forgotPinFailure(.busy), "Erasing could not start. Nothing was removed. Try again.")
        XCTAssertEqual(AuthCopy.forgotPinFailure(.keysRemain), "Erasing did not finish. Try again.")
        XCTAssertEqual(AuthCopy.forgotPinFailure(.walletFileRemains), "Erasing did not finish. Try again.")
        XCTAssertEqual(AuthCopy.forgotPinFailure(.pinRemains), "Erasing did not finish. Try again.")
    }

    func testTheNewCopyHasNoEmDashes() {
        let copy = [
            AuthCopy.forgotPinTitle, AuthCopy.forgotPinBody, AuthCopy.forgotPinWarning, AuthCopy.forgotPinReassurance,
            AuthCopy.forgotPinEraseButton, AuthCopy.forgotPinOwnerReason, AuthCopy.forgotPinOwnerFailed,
            AuthCopy.forgotPinLink, AuthCopy.forgotPinProminent, AuthCopy.permanentLockBody, AuthCopy.permanentLockShort,
            AuthCopy.outOfAttempts, OnboardingViewModel.reinstallHint, OnboardingViewModel.addedPendingSaveMessage,
            OnboardingViewModel.switchFailedMessage, OnboardingViewModel.cannotAddWalletMessage,
            OnboardingViewModel.walletNeedsRestoreMessage,
        ]
        for line in copy {
            XCTAssertFalse(line.contains("\u{2014}"), line)
            XCTAssertFalse(line.contains("\u{2013}"), line)
        }
    }
}
