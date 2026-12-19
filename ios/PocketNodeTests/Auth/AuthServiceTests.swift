import SwiftUI
import XCTest

@testable import PocketNode

/// The session state machine: what locks it, what unlocks it, and what
/// `requireAuth` does when biometrics are off, refused or broken.
@MainActor
final class AuthServiceTests: XCTestCase {
    private let keychainService = "com.rjnr.pocketnode.tests.auth.pin"
    private let suiteName = "com.rjnr.pocketnode.tests.auth.prefs"

    private var keychain: KeychainStore!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!
    private var biometrics: StubBiometrics!
    private var clock: TestClock!

    // `async` on purpose: the non-async `setUp()` override of a `nonisolated`
    // superclass method runs task-isolated, so touching this class's
    // `@MainActor` properties from it is a concurrency warning. The async form
    // inherits the class's isolation. No `super.setUp()` call: XCTestCase's is
    // empty, and awaiting it from a main-actor override sends the non-Sendable
    // test case across isolation, which Xcode 16 (the CI runner) rejects.
    override func setUp() async throws {
        keychain = KeychainStore(service: keychainService)
        try? keychain.deleteAll()
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        biometrics = StubBiometrics()
        clock = TestClock()
    }

    override func tearDown() async throws {
        try? keychain.deleteAll()
        defaults.removePersistentDomain(forName: suiteName)
        keychain = nil
        defaults = nil
        preferences = nil
        biometrics = nil
        clock = nil
    }

    private func makeAuth() -> AuthService {
        AuthService(
            pin: PinService(keychain: keychain, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
    }

    // MARK: - State

    func testStartsWithNoPinWhenNoneIsStored() {
        XCTAssertEqual(makeAuth().state, .noPin)
    }

    func testStartsLockedWhenAPinIsStored() async throws {
        let first = makeAuth()
        try await first.setPin("123456")

        // A relaunch: a new service over the same Keychain.
        XCTAssertEqual(makeAuth().state, .locked, "a cold start is always locked")
    }

    func testSettingAPinLeavesTheSessionUnlocked() async throws {
        let auth = makeAuth()

        try await auth.setPin("123456")

        XCTAssertEqual(auth.state, .unlocked, "the user just chose the secret")
    }

    /// Onboarding's PIN step trusts a launch-time read. If that read was
    /// stale and a PIN is really stored, setting one must be refused rather
    /// than replace a PIN the user never proved they know.
    func testSetPinRefusesToReplaceAPinTheSessionHasNotProvedItKnows() async throws {
        let stale = makeAuth()
        XCTAssertEqual(stale.state, .noPin, "read at launch, before the PIN below existed")

        // A PIN appears in the store behind this session's back.
        try await makeAuth().setPin("123456")

        do {
            try await stale.setPin("999999")
            XCTFail("expected a refusal")
        } catch let error as AuthServiceError {
            XCTAssertEqual(error, .pinAlreadySet)
        }

        XCTAssertEqual(stale.state, .locked, "the gate tightens to what is stored")
        let oldStillWorks = await stale.unlock(pin: "123456")
        XCTAssertTrue(oldStillWorks, "the stored PIN was not replaced")
    }

    func testSetPinIsRefusedOnALockedColdStart() async throws {
        try await makeAuth().setPin("123456")
        let cold = makeAuth()
        XCTAssertEqual(cold.state, .locked)

        do {
            try await cold.setPin("999999")
            XCTFail("expected a refusal")
        } catch let error as AuthServiceError {
            XCTAssertEqual(error, .pinAlreadySet)
        }
        let oldStillWorks = await cold.unlock(pin: "123456")
        XCTAssertTrue(oldStillWorks)
    }

    /// An unlocked session proved the old PIN, so it may choose a new one.
    func testAnUnlockedSessionCanChangeItsPin() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")

        try await auth.setPin("654321")

        XCTAssertEqual(auth.state, .unlocked)
        let cold = makeAuth()
        let newWorks = await cold.unlock(pin: "654321")
        XCTAssertTrue(newWorks)
    }

    func testRemovingAPinReturnsToNoPinAndDropsTheBiometricOptIn() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true

        try await auth.removePin()

        XCTAssertEqual(auth.state, .noPin)
        XCTAssertFalse(auth.isBiometricEnabled)
    }

    /// B1: a store that cannot be read is not a store with no PIN. Collapsing
    /// the two would open the wallet on a launch before the first device
    /// unlock.
    func testAnUnreadableStoreStartsLockedNotOpen() async throws {
        let first = makeAuth()
        try await first.setPin("123456")

        let unreadable = UnreadableKeyValueStore(service: keychainService)
        let blind = AuthService(
            pin: PinService(keychain: unreadable, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )

        XCTAssertEqual(blind.pin.pinPresence, .unknown)
        XCTAssertEqual(blind.state, .locked)
        XCTAssertTrue(blind.isGated)
    }

    /// And it stays locked across a refresh, rather than falling open once the
    /// read is retried and still fails.
    func testAnUnreadableStoreStaysLockedAcrossARefresh() async throws {
        let first = makeAuth()
        try await first.setPin("123456")

        let unreadable = UnreadableKeyValueStore(service: keychainService)
        let blind = AuthService(
            pin: PinService(keychain: unreadable, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )

        await blind.refresh()
        XCTAssertEqual(blind.state, .locked)

        // Once the device is unlocked the read works, and it is still locked,
        // because reading a hash is not authentication.
        unreadable.failReads(nil)
        await blind.refresh()
        XCTAssertEqual(blind.state, .locked)
        XCTAssertEqual(blind.pin.pinPresence, .present)
    }

    /// B2: nothing a refresh can read is proof of who is holding the phone, so
    /// it must never be the thing that unlocks.
    func testRefreshNeverUnlocks() async throws {
        let auth = makeAuth()
        XCTAssertEqual(auth.state, .noPin)

        // A PIN appears from outside this session (another `PinService` over
        // the same Keychain, as onboarding on a second screen would be).
        let other = PinService(keychain: keychain, cost: .testing, clock: clock.source)
        try await other.setPin("123456")

        await auth.refresh()

        XCTAssertEqual(auth.state, .locked, "a PIN appearing locks, it does not authenticate")
    }

    func testRefreshLeavesAnUnlockedSessionAlone() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        XCTAssertEqual(auth.state, .unlocked)

        await auth.refresh()

        XCTAssertEqual(auth.state, .unlocked, "a refresh only ever tightens the gate")
    }

    func testIsGatedOnlyOpensForAConfirmedAbsenceOrAnUnlockedSession() async throws {
        let auth = makeAuth()
        XCTAssertFalse(auth.isGated, "no PIN, nothing to gate")

        try await auth.setPin("123456")
        XCTAssertFalse(auth.isGated, "unlocked")

        auth.handleScenePhase(.background)
        XCTAssertTrue(auth.isGated)
    }

    // MARK: - Lock on background

    func testBackgroundLocks() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        XCTAssertEqual(auth.state, .unlocked)

        auth.handleScenePhase(.background)

        XCTAssertEqual(auth.state, .locked)
    }

    /// `.inactive` fires for a notification banner, a control centre pull and
    /// the app switcher preview. Locking on it would eject the user several
    /// times a session.
    func testInactiveDoesNotLock() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")

        auth.handleScenePhase(.inactive)

        XCTAssertEqual(auth.state, .unlocked)
    }

    func testBackgroundDoesNothingWithoutAPin() {
        let auth = makeAuth()

        auth.handleScenePhase(.background)

        XCTAssertEqual(auth.state, .noPin, "there is nothing to unlock with")
    }

    // MARK: - Unlocking

    func testUnlockWithTheCorrectPin() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.handleScenePhase(.background)

        let unlocked = await auth.unlock(pin: "123456")

        XCTAssertTrue(unlocked)
        XCTAssertEqual(auth.state, .unlocked)
    }

    func testAWrongPinLeavesTheSessionLocked() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.handleScenePhase(.background)

        let unlocked = await auth.unlock(pin: "000000")

        XCTAssertFalse(unlocked)
        XCTAssertEqual(auth.state, .locked)
        XCTAssertEqual(auth.pin.remainingAttempts, 4)
    }

    func testBiometricUnlockSucceeds() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        auth.handleScenePhase(.background)

        let unlocked = await auth.unlockWithBiometrics()

        XCTAssertTrue(unlocked)
        XCTAssertEqual(auth.state, .unlocked)
    }

    func testBiometricUnlockDoesNotPromptWhenTheOptInIsOff() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.handleScenePhase(.background)

        let unlocked = await auth.unlockWithBiometrics()

        XCTAssertFalse(unlocked)
        XCTAssertEqual(biometrics.prompts, 0)
        XCTAssertEqual(auth.state, .locked, "the PIN pad is the only way in")
    }

    func testBiometricUnlockDoesNotPromptWhenNothingIsEnrolled() async throws {
        biometrics.set(availability: .notEnrolled)
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        auth.handleScenePhase(.background)

        let unlocked = await auth.unlockWithBiometrics()

        XCTAssertFalse(unlocked)
        XCTAssertEqual(biometrics.prompts, 0, "a prompt that can only fail is not raised")
    }

    func testAFailedBiometricAttemptExplainsItselfAndStaysLocked() async throws {
        biometrics.set(result: .failure(.lockedOut))
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        auth.handleScenePhase(.background)

        let unlocked = await auth.unlockWithBiometrics()

        XCTAssertFalse(unlocked)
        XCTAssertEqual(auth.state, .locked)
        XCTAssertNotNil(auth.biometricMessage)
    }

    /// A deliberate dismissal is not an error to report; the pad is right there.
    func testACancelledBiometricAttemptShowsNoMessage() async throws {
        biometrics.set(result: .failure(.cancelled))
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        auth.handleScenePhase(.background)

        _ = await auth.unlockWithBiometrics()

        XCTAssertNil(auth.biometricMessage)
    }

    // MARK: - The permanent lock is not biometric-bypassable (S2)

    /// At 10 failures the wallet is recoverable only from the recovery phrase.
    /// A face that still opened it would hand the entire escalation schedule
    /// back to whoever is holding the phone.
    func testBiometricsCannotUnlockAPermanentlyLockedPin() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        await exhaustAllAttempts(on: auth)
        XCTAssertTrue(auth.pin.isPermanentlyLocked)
        auth.handleScenePhase(.background)

        let unlocked = await auth.unlockWithBiometrics()

        XCTAssertFalse(unlocked)
        XCTAssertEqual(auth.state, .locked)
        XCTAssertEqual(biometrics.prompts, 0, "no prompt is even raised")
        XCTAssertFalse(auth.canUseBiometrics, "and the button is hidden")
    }

    func testRequireAuthDoesNotPromptBiometricsWhilePermanentlyLocked() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        await exhaustAllAttempts(on: auth)

        let request = Task { await auth.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForChallenge(on: auth)
        auth.resolveChallenge(granted: false)
        _ = await request.value

        XCTAssertEqual(biometrics.prompts, 0, "it went straight to the PIN, which cannot pass either")
    }

    /// Cold start after a permanent lock: the PIN service seeds its lockout
    /// fields as "not locked" until the first refresh, so reading biometric
    /// availability on the first frame must fail closed rather than trust
    /// that placeholder.
    func testAColdStartAfterAPermanentLockOffersNoBiometricsOnTheFirstFrame() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        await exhaustAllAttempts(on: first)
        XCTAssertTrue(first.pin.isPermanentlyLocked)

        // A relaunch: a new service over the same Keychain and clock.
        let cold = makeAuth()
        XCTAssertEqual(cold.state, .locked)
        XCTAssertFalse(cold.pin.hasLoadedState)
        XCTAssertFalse(cold.canUseBiometrics, "no biometric button before the lockout state is read")

        let unlocked = await cold.unlockWithBiometrics()

        XCTAssertFalse(unlocked)
        XCTAssertEqual(cold.state, .locked)
        XCTAssertEqual(biometrics.prompts, 0, "no prompt is raised on the first frame either")
        XCTAssertTrue(cold.pin.isPermanentlyLocked)
        XCTAssertFalse(cold.canUseBiometrics, "and still none once it is read")
    }

    func testAColdStartAfterAPermanentLockOffersNoBiometricsAfterTheRefresh() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        await exhaustAllAttempts(on: first)

        let cold = makeAuth()
        await cold.refresh()

        XCTAssertTrue(cold.pin.hasLoadedState)
        XCTAssertTrue(cold.pin.isPermanentlyLocked)
        XCTAssertFalse(cold.canUseBiometrics)
        let challenge = Task { await cold.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForChallenge(on: cold)
        cold.resolveChallenge(granted: false)
        _ = await challenge.value
        XCTAssertEqual(biometrics.prompts, 0)
    }

    /// Failing closed must not cost an ordinary cold start its biometrics:
    /// they come back as soon as the state has been read.
    func testAColdStartWithoutALockOffersBiometricsOnceTheStateIsRead() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true

        let cold = makeAuth()
        XCTAssertFalse(cold.canUseBiometrics)

        await cold.refresh()
        XCTAssertTrue(cold.canUseBiometrics)

        let unlocked = await cold.unlockWithBiometrics()
        XCTAssertTrue(unlocked)
        XCTAssertEqual(cold.state, .unlocked)
    }

    /// The first-frame tap itself: the lock screen's button calls straight
    /// into `unlockWithBiometrics` without waiting for its own refresh.
    func testAFirstFrameBiometricUnlockReadsTheStoreBeforePrompting() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true

        let cold = makeAuth()
        let unlocked = await cold.unlockWithBiometrics()

        XCTAssertTrue(cold.pin.hasLoadedState)
        XCTAssertTrue(unlocked, "an unlocked PIN still lets a face in")
        XCTAssertEqual(biometrics.prompts, 1)
    }

    /// A refresh whose lockout reads fail is not a loaded state: the store's
    /// getters report an unreadable failure counter as zero, so the snapshot
    /// would claim "not locked" about a permanently locked wallet.
    func testALockoutStateReadFailureKeepsBiometricsUnavailable() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        await exhaustAllAttempts(on: first)
        XCTAssertTrue(first.pin.isPermanentlyLocked)

        let selective = SelectiveReadKeyValueStore(service: keychainService)
        selective.failReads(to: [PinAccount.failedAttempts, PinAccount.lockoutUntil, PinAccount.lastFailedAt])
        let cold = AuthService(
            pin: PinService(keychain: selective, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )

        await cold.refresh()

        XCTAssertEqual(cold.pin.pinPresence, .present)
        XCTAssertFalse(cold.pin.isPermanentlyLocked, "the dirty read really does say not locked")
        XCTAssertFalse(cold.pin.hasLoadedState)
        XCTAssertFalse(cold.canUseBiometrics)
        let unlocked = await cold.unlockWithBiometrics()
        XCTAssertFalse(unlocked)
        XCTAssertEqual(biometrics.prompts, 0)
        XCTAssertEqual(cold.state, .locked)

        // Once the reads recover the real state shows, and it is locked.
        selective.failReads(to: [])
        await cold.refresh()
        XCTAssertTrue(cold.pin.hasLoadedState)
        XCTAssertTrue(cold.pin.isPermanentlyLocked)
        XCTAssertFalse(cold.canUseBiometrics)
    }

    /// Biometrics stand in for a PIN, so they need one that is known to exist.
    func testBiometricsNeedAPinThatIsConfirmedPresent() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true

        let unreadable = UnreadableKeyValueStore(service: keychainService)
        let cold = AuthService(
            pin: PinService(keychain: unreadable, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        await cold.refresh()

        XCTAssertEqual(cold.pin.pinPresence, .unknown)
        XCTAssertFalse(cold.canUseBiometrics)
    }

    /// The lock screen prompts on appear, and its button can be tapped while
    /// that prompt's refresh is still in flight: only one prompt may result.
    func testTwoOverlappingBiometricUnlocksRaiseOnePrompt() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        let cold = makeAuth()

        async let a = cold.unlockWithBiometrics()
        async let b = cold.unlockWithBiometrics()
        let results = await [a, b]

        XCTAssertEqual(biometrics.prompts, 1)
        XCTAssertEqual(results.filter { $0 }.count, 1)
        XCTAssertEqual(cold.state, .unlocked)
    }

    /// The PIN reaches the permanent lock while the biometric prompt is still
    /// up (another session guessing). The face that answers it must not open
    /// a wallet that is now recoverable only from the recovery phrase.
    func testAPermanentLockReachedDuringThePromptIsNotUnlockedByIt() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        let cold = makeAuth()
        await cold.refresh()
        XCTAssertTrue(cold.canUseBiometrics)
        biometrics.holdPrompt()

        let attempt = Task { await cold.unlockWithBiometrics() }
        try await waitForPrompt()
        await exhaustAllAttempts(on: first)
        XCTAssertTrue(first.pin.isPermanentlyLocked)
        biometrics.releasePrompt()
        let unlocked = await attempt.value

        XCTAssertFalse(unlocked)
        XCTAssertEqual(cold.state, .locked)
        XCTAssertTrue(cold.pin.isPermanentlyLocked)
    }

    /// The step-up prompt has the same race: a face that answers after the
    /// permanent lock was reached elsewhere does not grant the request.
    func testRequireAuthIsNotGrantedByAPromptThatOutlivedThePermanentLock() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        let cold = makeAuth()
        await cold.refresh()
        XCTAssertTrue(cold.canUseBiometrics)
        biometrics.holdPrompt()

        let request = Task { await cold.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForPrompt()
        await exhaustAllAttempts(on: first)
        XCTAssertTrue(first.pin.isPermanentlyLocked)
        biometrics.releasePrompt()
        let granted = await request.value

        XCTAssertFalse(granted)
        XCTAssertTrue(cold.pin.isPermanentlyLocked)
    }

    /// The face matched but the PIN state could not be read back cleanly:
    /// no unlock, and the user is told it was the store, not them.
    func testABiometricMatchOverADirtyReadSaysTheStoreFailed() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        let selective = SelectiveReadKeyValueStore(service: keychainService)
        let cold = AuthService(
            pin: PinService(keychain: selective, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        await cold.refresh()
        XCTAssertTrue(cold.canUseBiometrics)
        biometrics.holdPrompt()

        let attempt = Task { await cold.unlockWithBiometrics() }
        try await waitForPrompt()
        selective.failReads(to: [PinAccount.failedAttempts])
        biometrics.releasePrompt()
        let unlocked = await attempt.value

        XCTAssertFalse(unlocked)
        XCTAssertEqual(cold.state, .locked)
        XCTAssertEqual(cold.biometricMessage, AuthService.storeUnavailableMessage, "the line the lock screen shows")
    }

    // MARK: - What the PIN gates show

    func testThePinGateWaitsOnlyForTheFirstRefreshAttempt() {
        XCTAssertEqual(PinGateContent.resolve(hasLoadedState: false, didAttemptLoad: false, isPermanentlyLocked: false), .loading)
        XCTAssertEqual(PinGateContent.resolve(hasLoadedState: false, didAttemptLoad: true, isPermanentlyLocked: false), .pad)
        XCTAssertEqual(PinGateContent.resolve(hasLoadedState: true, didAttemptLoad: false, isPermanentlyLocked: false), .pad)
        XCTAssertEqual(PinGateContent.resolve(hasLoadedState: true, didAttemptLoad: true, isPermanentlyLocked: true), .permanentLock)
    }

    /// A failure counter that keeps reading dirty (here, the wrong size)
    /// must not hold a spinner up for good: the pad shows once a refresh has
    /// been tried. It fails closed, though: even the right PIN is refused
    /// before hashing, with the store message, and nothing in the store is
    /// touched (a matching PIN must not reset the counter it cannot read).
    func testADirtyFailureCounterShowsThePadButRefusesEvenTheRightPin() async throws {
        try await assertADamagedFieldRefusesEveryPin(PinAccount.failedAttempts)
    }

    /// The same for a damaged lockout stamp, which reads as "not locked out".
    func testADirtyLockoutRefusesEveryPinAndChangesNothing() async throws {
        try await assertADamagedFieldRefusesEveryPin(PinAccount.lockoutUntil)
    }

    private func assertADamagedFieldRefusesEveryPin(
        _ account: String,
        file: StaticString = #filePath,
        line: UInt = #line
    ) async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        _ = await first.unlock(pin: "000000")
        try keychain.set(Data([0x01, 0x02, 0x03]), account: account)
        let before = try storedPinFields()

        let cold = makeAuth()
        await cold.refresh()
        await cold.refresh()
        XCTAssertFalse(cold.pin.hasLoadedState, "the read stays dirty", file: file, line: line)
        XCTAssertEqual(
            PinGateContent.resolve(
                hasLoadedState: cold.pin.hasLoadedState,
                didAttemptLoad: true,
                isPermanentlyLocked: cold.pin.isPermanentlyLocked
            ),
            .pad,
            file: file, line: line
        )

        let right = await cold.unlock(pin: "123456")
        XCTAssertFalse(right, "no match oracle", file: file, line: line)
        XCTAssertEqual(cold.storeMessage, AuthService.storeUnavailableMessage, file: file, line: line)
        let wrong = await cold.unlock(pin: "999999")
        XCTAssertFalse(wrong, file: file, line: line)
        XCTAssertEqual(cold.storeMessage, AuthService.storeUnavailableMessage, file: file, line: line)

        XCTAssertEqual(cold.state, .locked, file: file, line: line)
        XCTAssertEqual(try storedPinFields(), before, "nothing in the store changed", file: file, line: line)
    }

    /// Every PIN field as stored, to prove an attempt wrote nothing.
    private func storedPinFields() throws -> [String: Data] {
        var fields: [String: Data] = [:]
        for account in [PinAccount.hash, PinAccount.salt, PinAccount.kdfVersion,
                        PinAccount.failedAttempts, PinAccount.lastFailedAt, PinAccount.lockoutUntil] {
            fields[account] = try keychain.get(account: account)
        }
        return fields
    }

    /// A permanently locked wallet whose counter cannot be read still has
    /// its permanent lockout stamp. It shows as permanently locked, not as a
    /// countdown of billions of seconds.
    func testAPermanentLockWithAnUnreadableCounterStillShowsAsPermanent() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        await exhaustAllAttempts(on: first)
        XCTAssertTrue(first.pin.isPermanentlyLocked)

        let selective = SelectiveReadKeyValueStore(service: keychainService)
        selective.failReads(to: [PinAccount.failedAttempts])
        let cold = AuthService(
            pin: PinService(keychain: selective, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        await cold.refresh()

        XCTAssertFalse(cold.pin.hasLoadedState)
        XCTAssertTrue(cold.pin.isPermanentlyLocked)
        XCTAssertEqual(
            PinGateContent.resolve(
                hasLoadedState: cold.pin.hasLoadedState,
                didAttemptLoad: true,
                isPermanentlyLocked: cold.pin.isPermanentlyLocked
            ),
            .permanentLock
        )
    }

    /// The step-up prompt matched but the PIN state could not be read back
    /// cleanly: that proves nothing either way, so the request goes on to
    /// the PIN challenge instead of failing silently.
    func testRequireAuthFallsThroughToThePinAfterADirtyRead() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        let selective = SelectiveReadKeyValueStore(service: keychainService)
        let cold = AuthService(
            pin: PinService(keychain: selective, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        await cold.refresh()
        XCTAssertTrue(cold.canUseBiometrics)
        biometrics.holdPrompt()

        let request = Task { await cold.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForPrompt()
        selective.failReads(to: [PinAccount.failedAttempts])
        biometrics.releasePrompt()
        try await waitForChallenge(on: cold)
        cold.resolveChallenge(granted: false)
        let granted = await request.value

        XCTAssertFalse(granted)
    }

    /// A temporary lockout still allows biometrics, matching Android: that one
    /// is about slowing PIN guessing, not about revoking the wallet.
    func testBiometricsStillWorkDuringATemporaryLockout() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        for _ in 0..<5 { _ = await auth.unlock(pin: "000000") }
        XCTAssertTrue(auth.pin.isLockedOut)
        XCTAssertFalse(auth.pin.isPermanentlyLocked)
        auth.handleScenePhase(.background)

        let unlocked = await auth.unlockWithBiometrics()

        XCTAssertTrue(unlocked)
        XCTAssertEqual(auth.state, .unlocked)
    }

    // MARK: - A store that cannot record an attempt (S3)

    func testAnUnrecordableAttemptIsReportedAndLeavesTheSessionLocked() async throws {
        let scripted = ScriptedKeyValueStore(service: keychainService)
        let auth = AuthService(
            pin: PinService(keychain: scripted, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        try await auth.setPin("123456")
        auth.handleScenePhase(.background)
        let before = auth.pin.remainingAttempts
        scripted.failWrites(to: [PinAccount.writeProbe])

        let unlocked = await auth.unlock(pin: "123456")

        XCTAssertFalse(unlocked)
        XCTAssertEqual(auth.state, .locked)
        XCTAssertEqual(auth.storeMessage, AuthService.storeUnavailableMessage)
        XCTAssertEqual(auth.pin.remainingAttempts, before, "the user lost no attempt")
    }

    // MARK: - setPin failure (S5)

    func testAFailedSetPinLeavesTheStateMatchingWhatIsStored() async throws {
        let scripted = ScriptedKeyValueStore(service: keychainService)
        let auth = AuthService(
            pin: PinService(keychain: scripted, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        // The salt is lost, so the hash that lands is unverifiable, and the
        // cleanup that would remove it is refused too.
        scripted.failWrites(to: [PinAccount.salt])
        scripted.failDeletes(true)

        do {
            try await auth.setPin("123456")
            XCTFail("a partial write must not report success")
        } catch {
            XCTAssertNotNil(error as? PinServiceError)
        }

        XCTAssertEqual(auth.state, .locked, "a stored hash means the app locks, not that it opens")
    }

    // MARK: - requireAuth

    func testRequireAuthPassesStraightThroughWithNoPin() async {
        let auth = makeAuth()

        let granted = await auth.requireAuth(reason: "Reveal your recovery phrase")

        XCTAssertTrue(granted)
        XCTAssertEqual(biometrics.prompts, 0)
    }

    func testRequireAuthSucceedsOnBiometrics() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true

        let granted = await auth.requireAuth(reason: "Reveal your recovery phrase")

        XCTAssertTrue(granted)
        XCTAssertEqual(biometrics.prompts, 1)
        XCTAssertNil(auth.challenge, "no PIN sheet is needed")
    }

    func testRequireAuthReturnsFalseOnCancelWithoutAskingForThePin() async throws {
        biometrics.set(result: .failure(.cancelled))
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true

        let granted = await auth.requireAuth(reason: "Reveal your recovery phrase")

        XCTAssertFalse(granted)
        XCTAssertNil(auth.challenge, "a cancel is a refusal, not a request for the PIN")
    }

    /// Biometrics off: the request goes straight to the PIN sheet and waits.
    func testRequireAuthFallsBackToThePinSheetAndIsAnsweredByAVerifiedPin() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")

        let request = Task { await auth.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForChallenge(on: auth)

        let answered = await auth.answerChallenge(pin: "123456")
        let granted = await request.value

        XCTAssertTrue(answered)
        XCTAssertTrue(granted)
        XCTAssertNil(auth.challenge)
        XCTAssertEqual(auth.state, .unlocked, "step-up auth does not change the session state")
    }

    func testAWrongPinDoesNotAnswerTheChallenge() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")

        let request = Task { await auth.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForChallenge(on: auth)

        let answered = await auth.answerChallenge(pin: "000000")
        XCTAssertFalse(answered)
        XCTAssertNotNil(auth.challenge, "the sheet stays up")

        auth.resolveChallenge(granted: false)
        let granted = await request.value
        XCTAssertFalse(granted)
    }

    /// Dismissing the sheet is what `RootView` turns into this call.
    func testDismissingTheChallengeSheetRefusesTheRequest() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")

        let request = Task { await auth.requireAuth(reason: "Confirm this send") }
        try await waitForChallenge(on: auth)

        auth.resolveChallenge(granted: false)

        let granted = await request.value
        XCTAssertFalse(granted)
        XCTAssertNil(auth.challenge)
    }

    /// A broken sensor is a reason to ask for the PIN, not to give up.
    func testABiometricFailureFallsThroughToThePin() async throws {
        biometrics.set(result: .failure(.failed))
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true

        let request = Task { await auth.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForChallenge(on: auth)

        _ = await auth.answerChallenge(pin: "123456")
        let granted = await request.value

        XCTAssertTrue(granted)
        XCTAssertEqual(biometrics.prompts, 1)
    }

    /// F1: an unreadable store is not "no PIN is configured". Granting a
    /// recovery phrase reveal on it would be the same hole as opening the
    /// wallet on it.
    func testRequireAuthDoesNotGrantOnAnUnreadableStore() async throws {
        let first = makeAuth()
        try await first.setPin("123456")

        let unreadable = UnreadableKeyValueStore(service: keychainService)
        let blind = AuthService(
            pin: PinService(keychain: unreadable, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        XCTAssertEqual(blind.pin.pinPresence, .unknown)

        let request = Task { await blind.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForChallenge(on: blind)

        // It fell through to the PIN challenge rather than returning true. The
        // challenge itself cannot pass either, because `verify` refuses an
        // unreadable store.
        let answered = await blind.answerChallenge(pin: "123456")
        XCTAssertFalse(answered)
        XCTAssertEqual(blind.storeMessage, AuthService.storeUnavailableMessage)

        blind.resolveChallenge(granted: false)
        let granted = await request.value
        XCTAssertFalse(granted)
    }

    /// F2: a delete the Keychain refused leaves the PIN in place, so the app
    /// must keep gating on it.
    func testAFailedRemovePinLeavesTheAppLocked() async throws {
        let scripted = ScriptedKeyValueStore(service: keychainService)
        let auth = AuthService(
            pin: PinService(keychain: scripted, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        scripted.failDeletes(true)

        do {
            try await auth.removePin()
            XCTFail("a refused delete must not report the PIN as removed")
        } catch {
            XCTAssertNotNil(error as? PinServiceError)
        }

        XCTAssertEqual(auth.pin.pinPresence, .present)
        XCTAssertEqual(auth.state, .locked)
        XCTAssertTrue(auth.isGated)
        XCTAssertTrue(auth.isBiometricEnabled, "the opt-in still has a PIN to stand in for")
    }

    /// F9: the sheet is torn down with the rest of the UI when the app locks,
    /// so a suspended request would hang with nothing left to answer it.
    func testLockingResolvesAnOutstandingChallenge() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")

        let request = Task { await auth.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForChallenge(on: auth)

        auth.handleScenePhase(.background)

        let granted = await request.value
        XCTAssertFalse(granted)
        XCTAssertNil(auth.challenge, "the sheet is cleared with it")
        XCTAssertEqual(auth.state, .locked)
    }

    /// Every background moves the lock generation, including one with no PIN
    /// to lock (onboarding), so a reveal in flight can tell it is stale.
    func testEveryBackgroundMovesTheLockGeneration() async throws {
        let auth = makeAuth()
        XCTAssertEqual(auth.state, .noPin)
        let start = auth.lockGeneration

        auth.handleScenePhase(.background)
        XCTAssertEqual(auth.lockGeneration, start + 1)

        try await auth.setPin("123456")
        auth.handleScenePhase(.background)
        XCTAssertEqual(auth.lockGeneration, start + 2)

        auth.handleScenePhase(.inactive)
        auth.handleScenePhase(.active)
        XCTAssertEqual(auth.lockGeneration, start + 2, "only the background locks")
    }

    /// The whole race over the real service: biometrics approve the reveal,
    /// the app goes to the background while the key is being read, and the
    /// phrase that comes back must not be shown.
    func testARecoveryPhraseReadThatLandsAfterTheLockIsDropped() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        let reader = StubWalletKeyReader(
            result: .success(WalletKeyBundle(
                privateKeyHex: "00",
                mnemonic: "abandon ability able about above absent absorb abstract absurd abuse access accident"
            ))
        )
        let backup = BackupViewModel(
            walletKeyStore: reader,
            walletID: TestWallet.id,
            walletStore: StubWalletRecordStore(),
            auth: auth,
            isOnboarding: false,
            hasPin: { true }
        )
        reader.whileLoading = { @MainActor in auth.handleScenePhase(.background) }

        await backup.reveal()

        XCTAssertEqual(biometrics.prompts, 1)
        XCTAssertEqual(reader.loadCount, 1)
        XCTAssertEqual(auth.state, .locked)
        XCTAssertEqual(backup.step, .gate)
        XCTAssertTrue(backup.words.isEmpty)
    }

    // MARK: - An unlock that finishes after the background (M2 re-review P1-2)

    /// A service over a store that can park the next verify, with a PIN set
    /// and the session locked again, as on a cold start.
    private func makeHoldableAuth() async throws -> (AuthService, HoldingKeyValueStore) {
        let store = HoldingKeyValueStore(service: keychainService)
        let auth = AuthService(
            pin: PinService(keychain: store, cost: .testing, clock: clock.source),
            biometrics: biometrics,
            preferences: preferences
        )
        try await auth.setPin("123456")
        auth.lock()
        XCTAssertEqual(auth.state, .locked)
        return (auth, store)
    }

    /// The right PIN is entered, the app goes to the background while the KDF
    /// is still running, and the verify lands afterwards. Whoever opens the
    /// app next must meet the lock screen, not the wallet.
    func testAPinUnlockThatFinishesAfterTheBackgroundDoesNotUnlock() async throws {
        let (auth, store) = try await makeHoldableAuth()
        store.holdNextVerify()

        let attempt = Task { await auth.unlock(pin: "123456") }
        try await waitForParkedVerify(on: store)
        auth.handleScenePhase(.background)
        store.release()
        let unlocked = await attempt.value

        XCTAssertFalse(unlocked)
        XCTAssertEqual(auth.state, .locked)
        XCTAssertTrue(auth.isGated)
        XCTAssertNil(auth.storeMessage, "nothing went wrong with the store")
        XCTAssertEqual(auth.pin.remainingAttempts, PinService.maxAttempts, "the right PIN is not counted as a failure")
    }

    /// Control: the same parked verify, released with no background in
    /// between, unlocks.
    func testAPinUnlockThatIsOnlySlowStillUnlocks() async throws {
        let (auth, store) = try await makeHoldableAuth()
        store.holdNextVerify()

        let attempt = Task { await auth.unlock(pin: "123456") }
        try await waitForParkedVerify(on: store)
        auth.handleScenePhase(.inactive)
        store.release()
        let unlocked = await attempt.value

        XCTAssertTrue(unlocked)
        XCTAssertEqual(auth.state, .unlocked)
    }

    /// The same race for the face: the prompt is answered after the app went
    /// to the background.
    func testABiometricUnlockThatFinishesAfterTheBackgroundDoesNotUnlock() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        let cold = makeAuth()
        await cold.refresh()
        XCTAssertTrue(cold.canUseBiometrics)
        biometrics.holdPrompt()

        let attempt = Task { await cold.unlockWithBiometrics() }
        try await waitForPrompt()
        cold.handleScenePhase(.background)
        biometrics.releasePrompt()
        let unlocked = await attempt.value

        XCTAssertFalse(unlocked)
        XCTAssertEqual(cold.state, .locked)
    }

    /// Control: a held prompt answered with no background in between unlocks.
    func testABiometricUnlockThatIsOnlySlowStillUnlocks() async throws {
        let first = makeAuth()
        try await first.setPin("123456")
        first.isBiometricEnabled = true
        let cold = makeAuth()
        await cold.refresh()
        biometrics.holdPrompt()

        let attempt = Task { await cold.unlockWithBiometrics() }
        try await waitForPrompt()
        biometrics.releasePrompt()
        let unlocked = await attempt.value

        XCTAssertTrue(unlocked)
        XCTAssertEqual(cold.state, .unlocked)
    }

    /// Step-up auth: a face that answers after the app locked does not grant
    /// the request it was raised for.
    func testRequireAuthIsNotGrantedByAPromptAnsweredAfterTheBackground() async throws {
        let auth = makeAuth()
        try await auth.setPin("123456")
        auth.isBiometricEnabled = true
        await auth.refresh()
        XCTAssertTrue(auth.canUseBiometrics)
        biometrics.holdPrompt()

        let request = Task { await auth.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForPrompt()
        auth.handleScenePhase(.background)
        biometrics.releasePrompt()
        let granted = await request.value

        XCTAssertFalse(granted)
        XCTAssertEqual(auth.state, .locked)
        XCTAssertNil(auth.challenge, "no PIN sheet is raised behind the lock screen")
    }

    /// A PIN typed into a challenge sheet whose verify lands after a lock
    /// must not answer whatever challenge is open by then. The lock refuses
    /// the first request; after an unlock a second one is raised, and the
    /// stale verify must leave it open.
    func testAChallengePinThatFinishesAfterTheBackgroundGrantsNothing() async throws {
        let (auth, store) = try await makeHoldableAuth()
        _ = await auth.unlock(pin: "123456")
        XCTAssertEqual(auth.state, .unlocked)

        let first = Task { await auth.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForChallenge(on: auth)
        store.holdNextVerify()
        let answer = Task { await auth.answerChallenge(pin: "123456") }
        try await waitForParkedVerify(on: store)

        auth.handleScenePhase(.background)
        let firstGranted = await first.value
        XCTAssertFalse(firstGranted, "the lock refuses the open request")

        // The user comes back and unlocks, and something asks again. Unlocked
        // directly: a real PIN unlock would queue behind the parked verify.
        auth.markUnlocked()
        let second = Task { await auth.requireAuth(reason: "Confirm this send") }
        try await waitForChallenge(on: auth)

        store.release()
        let answered = await answer.value
        XCTAssertFalse(answered)
        XCTAssertNotNil(auth.challenge, "the new request is still waiting for its own answer")

        auth.resolveChallenge(granted: false)
        let secondGranted = await second.value
        XCTAssertFalse(secondGranted)
    }

    /// Control: a challenge answered by a slow verify with no lock in between
    /// is granted.
    func testAChallengePinThatIsOnlySlowStillGrants() async throws {
        let (auth, store) = try await makeHoldableAuth()
        _ = await auth.unlock(pin: "123456")

        let request = Task { await auth.requireAuth(reason: "Reveal your recovery phrase") }
        try await waitForChallenge(on: auth)
        store.holdNextVerify()
        let answer = Task { await auth.answerChallenge(pin: "123456") }
        try await waitForParkedVerify(on: store)
        store.release()

        let answered = await answer.value
        let granted = await request.value
        XCTAssertTrue(answered)
        XCTAssertTrue(granted)
    }

    // MARK: - Preferences

    func testTheBiometricOptInPersistsUnderTheAndroidKeyName() {
        let auth = makeAuth()

        auth.isBiometricEnabled = true

        XCTAssertTrue(defaults.bool(forKey: "biometric_enabled"))
        XCTAssertTrue(preferences.isBiometricEnabled)
    }

    func testAuthBeforeSendDefaultsOffAndPersists() {
        let auth = makeAuth()
        XCTAssertFalse(auth.isAuthBeforeSendEnabled)

        auth.isAuthBeforeSendEnabled = true

        XCTAssertTrue(defaults.bool(forKey: "auth_before_send"))
    }

    /// Drives the PIN to the permanent lock (10 cumulative failures), waiting
    /// out each escalating lockout on the injected clock.
    private func exhaustAllAttempts(on auth: AuthService) async {
        let waits: [Int64] = [0, 30, 60, 300, 1800, 3600]
        for wait in waits {
            clock.advance(seconds: wait)
            await auth.pin.refresh()
            for _ in 0..<(wait == 0 ? 5 : 1) {
                _ = await auth.unlock(pin: "000000")
            }
        }
        await auth.pin.refresh()
    }

    /// Waits for the stub's first prompt to be raised.
    private func waitForPrompt(file: StaticString = #filePath, line: UInt = #line) async throws {
        for _ in 0..<200 {
            if biometrics.prompts > 0 { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTFail("no prompt was raised", file: file, line: line)
    }

    /// Waits for a verify to reach the store's write probe and park there.
    private func waitForParkedVerify(on store: HoldingKeyValueStore, file: StaticString = #filePath, line: UInt = #line) async throws {
        for _ in 0..<500 {
            if store.isParked { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTFail("no verify reached the store", file: file, line: line)
    }

    /// `requireAuth` publishes the challenge from inside a suspended task, so
    /// the test has to let that task run before answering it.
    private func waitForChallenge(on auth: AuthService, file: StaticString = #filePath, line: UInt = #line) async throws {
        for _ in 0..<200 {
            if auth.challenge != nil { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTFail("no challenge was raised", file: file, line: line)
    }
}
