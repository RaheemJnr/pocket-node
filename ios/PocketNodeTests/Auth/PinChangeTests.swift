import XCTest

@testable import PocketNode

/// Change PIN on the service and session layers: what a wrong current PIN
/// costs, what a lockout refuses, what every Keychain write failure leaves
/// behind (never "no PIN"), what locking mid-flow abandons, and that the
/// biometric switch asks first.
@MainActor
final class PinChangeTests: XCTestCase {
    private let service = "com.rjnr.pocketnode.tests.pin.change"
    private let suiteName = "com.rjnr.pocketnode.tests.pin.change.prefs"

    private var keychain: KeychainStore!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!
    private var biometrics: StubBiometrics!
    private var clock: TestClock!

    private let oldPin = "123456"
    private let newPin = "654321"

    override func setUp() async throws {
        keychain = KeychainStore(service: service)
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

    private func makePin(over store: any KeyValueStoring) -> PinService {
        PinService(keychain: store, cost: .testing, clock: clock.source)
    }

    private func makeAuth(over store: (any KeyValueStoring)? = nil) -> AuthService {
        AuthService(pin: makePin(over: store ?? keychain), biometrics: biometrics, preferences: preferences)
    }

    /// A fresh service over the real Keychain, as a relaunch would see it.
    private func relaunched() -> PinService {
        makePin(over: keychain)
    }

    // MARK: - Happy path

    func testChangeStoresTheNewPinAndRetiresTheOldOne() async throws {
        let pin = makePin(over: keychain)
        try await pin.setPin(oldPin)

        let outcome = await pin.changePin(current: oldPin, new: newPin)

        XCTAssertEqual(outcome, .changed)
        let reopened = relaunched()
        let oldStillWorks = try await reopened.verify(oldPin)
        XCTAssertFalse(oldStillWorks)
        let newWorks = try await reopened.verify(newPin)
        XCTAssertTrue(newWorks)
    }

    func testAChangeClearsTheFailureCounter() async throws {
        let pin = makePin(over: keychain)
        try await pin.setPin(oldPin)
        _ = try await pin.verify("000000")
        _ = try await pin.verify("000001")
        XCTAssertEqual(pin.remainingAttempts, PinService.maxAttempts - 2)

        let outcome = await pin.changePin(current: oldPin, new: newPin)

        XCTAssertEqual(outcome, .changed)
        XCTAssertEqual(pin.remainingAttempts, PinService.maxAttempts)
    }

    func testAMalformedEntryIsRefusedBeforeAnyHashing() async throws {
        let pin = makePin(over: keychain)
        try await pin.setPin(oldPin)
        let outcome = await pin.changePin(current: oldPin, new: "12345")
        XCTAssertEqual(outcome, .invalidFormat)
        XCTAssertEqual(pin.remainingAttempts, PinService.maxAttempts)
        let stillOld = try await pin.verify(oldPin)
        XCTAssertTrue(stillOld)
    }

    // MARK: - Wrong current PIN and lockout

    func testAWrongCurrentPinCountsAsAFailedAttempt() async throws {
        let pin = makePin(over: keychain)
        try await pin.setPin(oldPin)

        let outcome = await pin.changePin(current: "000000", new: newPin)

        XCTAssertEqual(outcome, .wrongCurrent)
        XCTAssertEqual(pin.remainingAttempts, PinService.maxAttempts - 1, "one attempt spent")
        let stillOld = try await pin.verify(oldPin)
        XCTAssertTrue(stillOld, "nothing was written")
    }

    func testWrongCurrentPinsReachTheLockoutAndTheLockoutRefusesAChange() async throws {
        let pin = makePin(over: keychain)
        try await pin.setPin(oldPin)

        for _ in 0..<PinService.maxAttempts {
            let outcome = await pin.changePin(current: "000000", new: newPin)
            XCTAssertEqual(outcome, .wrongCurrent)
        }
        XCTAssertTrue(pin.isLockedOut, "the fifth failure starts the 30 second lockout")

        // Even the right PIN is refused while the lockout runs, and nothing
        // is spent or written.
        let refused = await pin.changePin(current: oldPin, new: newPin)
        XCTAssertEqual(refused, .lockedOut)

        clock.advance(seconds: 31)
        let allowed = await pin.changePin(current: oldPin, new: newPin)
        XCTAssertEqual(allowed, .changed, "the lockout expired and the right PIN clears the counter")
        XCTAssertEqual(pin.remainingAttempts, PinService.maxAttempts)
    }

    func testAPermanentlyLockedPinRefusesAChange() async throws {
        let pin = makePin(over: keychain)
        try await pin.setPin(oldPin)
        for _ in 0..<PinService.maxAttempts * 2 {
            clock.advance(seconds: 4000)
            _ = try await pin.verify("000000")
        }
        await pin.refresh()
        XCTAssertTrue(pin.isPermanentlyLocked)

        let outcome = await pin.changePin(current: oldPin, new: newPin)
        XCTAssertEqual(outcome, .lockedOut)
    }

    func testAnUnrecordableAttemptChecksNothing() async throws {
        let pin = makePin(over: keychain)
        try await pin.setPin(oldPin)
        let broken = ScriptedKeyValueStore(service: service)
        broken.failWrites(to: [PinAccount.writeProbe])
        let unwritable = makePin(over: broken)

        let outcome = await unwritable.changePin(current: oldPin, new: newPin)

        XCTAssertEqual(outcome, .storeUnavailable)
        let stillOld = try await relaunched().verify(oldPin)
        XCTAssertTrue(stillOld)
    }

    // MARK: - Write order: every prefix leaves a PIN

    /// A change cut off after any number of its writes leaves the old PIN, the
    /// new one, or something it reports as uncertain. Never no PIN, and never
    /// a store that accepts neither.
    func testEveryWritePrefixLeavesAWorkingPin() async throws {
        let counting = PositionalFailureKeyValueStore(service: service)
        let healthy = makePin(over: counting)
        try await healthy.setPin(oldPin)
        counting.arm(.failFrom(10_000))
        let baseline = await healthy.changePin(current: oldPin, new: newPin)
        XCTAssertEqual(baseline, .changed)
        let totalWrites = counting.log.count
        XCTAssertGreaterThanOrEqual(totalWrites, 5, "the change writes the version, the failure fields and the hash")
        XCTAssertFalse(counting.log.contains("delete:\(PinAccount.hash)"), "a change never deletes the hash")
        XCTAssertFalse(counting.log.contains("delete:\(PinAccount.salt)"), "a change never deletes the salt")

        for cutoff in 0...totalWrites {
            try? keychain.deleteAll()
            let store = PositionalFailureKeyValueStore(service: service)
            let pin = makePin(over: store)
            try await pin.setPin(oldPin)
            store.arm(.failFrom(cutoff))

            let outcome = await pin.changePin(current: oldPin, new: newPin)

            let label = "cutoff \(cutoff) of \(totalWrites): \(outcome)"
            XCTAssertNotEqual(pin.pinPresence, .absent, "never no PIN, \(label)")
            XCTAssertEqual(KeychainPinStore.pinPresence(keychain: keychain), .present, label)
            XCTAssertFalse(store.log.contains("delete:\(PinAccount.hash)"), label)

            let reopened = relaunched()
            switch outcome {
            case .changed:
                let works = try await reopened.verify(newPin)
                XCTAssertTrue(works, "the new PIN works, \(label)")
            case .notChanged, .storeUnavailable:
                let works = try await reopened.verify(oldPin)
                XCTAssertTrue(works, "the old PIN still works, \(label)")
            case .uncertain:
                var eitherWorks = try await reopened.verify(oldPin)
                if !eitherWorks { eitherWorks = try await relaunched().verify(newPin) }
                XCTAssertTrue(eitherWorks, "one of the two works, \(label)")
            default:
                XCTFail("unexpected outcome, \(label)")
            }
            if cutoff == totalWrites {
                XCTAssertEqual(outcome, .changed, "no write refused is a plain success")
            }
        }
    }

    /// One refused write with every other landing, for each position.
    func testAnySingleRefusedWriteLeavesAWorkingPin() async throws {
        let counting = PositionalFailureKeyValueStore(service: service)
        let healthy = makePin(over: counting)
        try await healthy.setPin(oldPin)
        counting.arm(.failOnly(10_000))
        _ = await healthy.changePin(current: oldPin, new: newPin)
        let totalWrites = counting.log.count

        for position in 0..<totalWrites {
            try? keychain.deleteAll()
            let store = PositionalFailureKeyValueStore(service: service)
            let pin = makePin(over: store)
            try await pin.setPin(oldPin)
            store.arm(.failOnly(position))

            let outcome = await pin.changePin(current: oldPin, new: newPin)
            let label = "refused write \(position) of \(totalWrites): \(outcome)"

            XCTAssertNotEqual(pin.pinPresence, .absent, label)
            let reopened = relaunched()
            switch outcome {
            case .changed:
                let works = try await reopened.verify(newPin)
                XCTAssertTrue(works, label)
            case .notChanged, .storeUnavailable:
                let works = try await reopened.verify(oldPin)
                XCTAssertTrue(works, label)
            case .uncertain:
                var either = try await reopened.verify(oldPin)
                if !either { either = try await relaunched().verify(newPin) }
                XCTAssertTrue(either, label)
            default:
                XCTFail("unexpected outcome, \(label)")
            }
        }
    }

    /// The hash is the last write, so refusing exactly that one leaves the old
    /// PIN and says so.
    func testARefusedHashWriteLeavesTheOldPinAndSaysSo() async throws {
        let store = ScriptedKeyValueStore(service: service)
        let pin = makePin(over: store)
        try await pin.setPin(oldPin)
        store.failWrites(to: [PinAccount.hash])

        let outcome = await pin.changePin(current: oldPin, new: newPin)

        XCTAssertEqual(outcome, .notChanged)
        XCTAssertEqual(pin.pinPresence, .present)
        let oldWorks = try await relaunched().verify(oldPin)
        XCTAssertTrue(oldWorks)
    }

    /// A refused write of an earlier field does not stop the hash landing: the
    /// outcome is read from the hash, so the new PIN is reported as stored.
    func testARefusedEarlierFieldStillReportsTheHashThatLanded() async throws {
        let store = ScriptedKeyValueStore(service: service)
        let pin = makePin(over: store)
        try await pin.setPin(oldPin)
        store.failWrites(to: [PinAccount.kdfVersion])

        let outcome = await pin.changePin(current: oldPin, new: newPin)

        XCTAssertEqual(outcome, .changed)
        let newWorks = try await relaunched().verify(newPin)
        XCTAssertTrue(newWorks)
    }

    func testAHashThatCannotBeReadBackIsUncertainAndLocksTheApp() async throws {
        let store = UnreadableAfterRefusedHashKeyValueStore(service: service)
        let auth = makeAuth(over: store)
        try await auth.setPin(oldPin)
        XCTAssertEqual(auth.state, .unlocked)
        store.arm()

        let outcome = await auth.changePin(current: oldPin, new: newPin, generation: auth.lockGeneration)

        XCTAssertEqual(outcome, .uncertain)
        XCTAssertEqual(auth.state, .locked, "locked, not no PIN")
        XCTAssertNotEqual(auth.state, .noPin)
        XCTAssertEqual(auth.lockNotice, AuthCopy.pinChangeUncertain)
        XCTAssertEqual(KeychainPinStore.pinPresence(keychain: keychain), .present, "the PIN is still stored")
        let oldWorks = try await relaunched().verify(oldPin)
        XCTAssertTrue(oldWorks, "the refused write left the old PIN, which the relaunch reads fine")
    }

    // MARK: - Transient salt read failures

    /// One salt read fails, at every position in a change and with the hash or
    /// the salt write refused as well. The policy must never mint a salt over a
    /// stored hash, so the salt stays byte for byte and the old PIN (or, after a
    /// reported change, the new one) still verifies.
    func testASaltReadThatFailsAtAnyPointNeverStrandsThePin() async throws {
        let refusals: [Set<String>] = [[], [PinAccount.hash], [PinAccount.salt]]
        for read in 1...8 {
            for refusing in refusals {
              for doubleFault in [false, true] {
                try? keychain.deleteAll()
                let store = SaltReadFlakyKeyValueStore(service: service)
                let pin = makePin(over: store)
                try await pin.setPin(oldPin)
                let saltBefore = try keychain.get(account: PinAccount.salt)
                XCTAssertNotNil(saltBefore)
                store.failSaltRead(read, refusingWritesTo: refusing, thenFailingHashRead: doubleFault)

                let outcome = await pin.changePin(current: oldPin, new: newPin)
                let label = "salt read \(read), refusing \(refusing), double fault \(doubleFault): \(outcome)"

                XCTAssertEqual(try keychain.get(account: PinAccount.salt), saltBefore, "the salt is untouched, \(label)")
                XCTAssertNotEqual(pin.pinPresence, .absent, label)
                switch outcome {
                case .changed:
                    let works = try await relaunched().verify(newPin)
                    XCTAssertTrue(works, "the new PIN works, \(label)")
                case .uncertain:
                    var either = try await relaunched().verify(oldPin)
                    if !either { either = try await relaunched().verify(newPin) }
                    XCTAssertTrue(either, label)
                default:
                    let works = try await relaunched().verify(oldPin)
                    XCTAssertTrue(works, "the old PIN still works, \(label)")
                }
              }
            }
        }
    }

    /// A first-time set whose presence read fails once (unknown) and whose salt
    /// write is refused: the hash may land without a salt. The cleanup must
    /// still remove it, or every verify fails for good with "try again".
    func testAFirstSetWithAnUnknownPresenceAndARefusedSaltLeavesNoHashWithoutASalt() async throws {
        let store = PresenceFlakyKeyValueStore(service: service)
        let pin = makePin(over: store)
        store.arm(refusingWritesTo: [PinAccount.salt])

        do {
            try await pin.setPin(oldPin)
            XCTFail("the salt write was refused")
        } catch {
            XCTAssertNotNil(error as? PinServiceError)
        }

        let hash = try keychain.get(account: PinAccount.hash)
        let salt = try keychain.get(account: PinAccount.salt)
        XCTAssertFalse(hash != nil && salt == nil, "a hash must not be left without its salt")
        XCTAssertEqual(KeychainPinStore.pinPresence(keychain: keychain), .absent, "the half-set PIN was cleaned up")
    }

    /// A PIN that is definitely stored survives a refused set: nothing is
    /// removed, and the old PIN still verifies.
    func testASetRefusedForAStoredPinLeavesThatPinAlone() async throws {
        let pin = makePin(over: keychain)
        try await pin.setPin(oldPin)
        let store = SaltReadFlakyKeyValueStore(service: service)
        let flaky = makePin(over: store)
        await flaky.refresh()
        store.failSaltRead(1)

        do { try await flaky.setPin(newPin) } catch { XCTAssertNotNil(error as? PinServiceError) }

        let works = try await relaunched().verify(oldPin)
        XCTAssertTrue(works, "the stored PIN was not removed")
    }

    /// A verify whose salt read fails spends no attempt, writes nothing and
    /// leaves the old PIN working: the read that matters is the policy's own,
    /// after the probe saw a clean store.
    func testAVerifyWhoseSaltReadFailsSpendsNoAttemptAndMintsNoSalt() async throws {
        for read in 1...3 {
            try? keychain.deleteAll()
            let store = SaltReadFlakyKeyValueStore(service: service)
            let pin = makePin(over: store)
            try await pin.setPin(oldPin)
            let saltBefore = try keychain.get(account: PinAccount.salt)
            store.failSaltRead(read)

            let result = try? await pin.verify(oldPin)

            XCTAssertEqual(try keychain.get(account: PinAccount.salt), saltBefore, "no salt minted, read \(read)")
            XCTAssertEqual(pin.remainingAttempts, PinService.maxAttempts, "no attempt counted, read \(read)")
            XCTAssertNotEqual(result, false, "never a plain wrong PIN, read \(read)")
            let works = try await relaunched().verify(oldPin)
            XCTAssertTrue(works, "the old PIN still verifies, read \(read)")
        }
    }

    /// The app locks after the gate passed and before the new hash lands. The
    /// change still completes, so the lock screen is told, or the user types
    /// the old PIN into it and spends an attempt.
    func testAChangeThatFinishesAfterTheAppLockedLeavesANoticeForTheLockScreen() async throws {
        let store = ParkOnWriteKeyValueStore(service: service)
        let auth = AuthService(pin: makePin(over: store), biometrics: biometrics, preferences: preferences)
        try await auth.setPin(oldPin)
        let generation = auth.lockGeneration
        store.parkNextWrite(to: PinAccount.kdfVersion)

        let attempt = Task { await auth.changePin(current: oldPin, new: newPin, generation: generation) }
        for _ in 0..<500 where !store.isParked {
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTAssertTrue(store.isParked, "the change reached its first write, past the gate")
        auth.handleScenePhase(.background)
        store.release()
        let outcome = await attempt.value

        XCTAssertEqual(outcome, .changed)
        XCTAssertEqual(auth.state, .locked)
        XCTAssertEqual(auth.lockNotice, AuthCopy.pinChangedWhileLocked)
        let works = try await relaunched().verify(newPin)
        XCTAssertTrue(works)
    }

    // MARK: - Session layer

    func testLockingBeforeTheFlowChecksAnythingAbortsIt() async throws {
        let auth = makeAuth()
        try await auth.setPin(oldPin)
        let generation = auth.lockGeneration
        auth.lock()

        let check = await auth.checkCurrentPin(oldPin, generation: generation)
        let outcome = await auth.changePin(current: oldPin, new: newPin, generation: generation)

        XCTAssertEqual(check, .aborted)
        XCTAssertEqual(outcome, .aborted)
        XCTAssertEqual(auth.pin.remainingAttempts, PinService.maxAttempts, "nothing was checked or counted")
        let oldWorks = try await relaunched().verify(oldPin)
        XCTAssertTrue(oldWorks)
    }

    /// The app goes to the background while the current PIN is being checked.
    /// The check lands, finds the session locked, and writes nothing.
    func testLockingWhileTheCurrentPinIsBeingCheckedWritesNothing() async throws {
        let store = HoldingKeyValueStore(service: service)
        let auth = AuthService(
            pin: makePin(over: store),
            biometrics: biometrics,
            preferences: preferences
        )
        try await auth.setPin(oldPin)
        let generation = auth.lockGeneration
        store.holdNextVerify()

        let attempt = Task { await auth.changePin(current: oldPin, new: newPin, generation: generation) }
        for _ in 0..<500 where !store.isParked {
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTAssertTrue(store.isParked, "the change reached its verify")
        auth.handleScenePhase(.background)
        store.release()
        let outcome = await attempt.value

        XCTAssertEqual(outcome, .aborted)
        XCTAssertEqual(auth.state, .locked)
        let reopened = relaunched()
        let oldWorks = try await reopened.verify(oldPin)
        XCTAssertTrue(oldWorks, "the old PIN is still the PIN")
        let newWorks = try await reopened.verify(newPin)
        XCTAssertFalse(newWorks)
    }

    func testTheSessionStaysUnlockedAndBiometricsStayOnAfterAChange() async throws {
        let auth = makeAuth()
        try await auth.setPin(oldPin)
        auth.isBiometricEnabled = true

        let outcome = await auth.changePin(current: oldPin, new: newPin, generation: auth.lockGeneration)

        XCTAssertEqual(outcome, .changed)
        XCTAssertEqual(auth.state, .unlocked)
        XCTAssertTrue(auth.isBiometricEnabled, "a change keeps Face ID on")
    }

    func testAChangeNeverMakesTheStateNoPin() async throws {
        let auth = makeAuth()
        try await auth.setPin(oldPin)
        let outcome = await auth.changePin(current: "000000", new: newPin, generation: auth.lockGeneration)
        XCTAssertEqual(outcome, .wrongCurrent)
        XCTAssertNotEqual(auth.state, .noPin)
    }

    // MARK: - The flow's model

    func testTheModelWalksCurrentNewConfirmAndDone() async throws {
        let auth = makeAuth()
        try await auth.setPin(oldPin)
        let model = PinChangeModel(auth: auth)
        XCTAssertEqual(model.step, .current)

        await model.submit("000000")
        XCTAssertEqual(model.step, .current, "a wrong current PIN stays on the step")
        XCTAssertNotNil(model.errorMessage)
        XCTAssertEqual(auth.pin.remainingAttempts, PinService.maxAttempts - 1)

        await model.submit(oldPin)
        XCTAssertEqual(model.step, .new)
        XCTAssertNil(model.errorMessage)

        await model.submit(oldPin)
        XCTAssertEqual(model.step, .new, "the same PIN is refused")
        XCTAssertEqual(model.errorMessage, AuthCopy.pinChangeSameAsCurrent)

        await model.submit(newPin)
        XCTAssertEqual(model.step, .confirm)

        await model.submit("111111")
        XCTAssertEqual(model.step, .new, "a mismatch restarts the new PIN")
        XCTAssertEqual(model.errorMessage, AuthCopy.pinsDoNotMatch)

        await model.submit(newPin)
        await model.submit(newPin)
        XCTAssertEqual(model.step, .done)
        let newWorks = try await relaunched().verify(newPin)
        XCTAssertTrue(newWorks)
    }

    func testAModelWhoseAppLockedIsInterruptedAndWritesNothing() async throws {
        let auth = makeAuth()
        try await auth.setPin(oldPin)
        let model = PinChangeModel(auth: auth)
        await model.submit(oldPin)
        await model.submit(newPin)
        XCTAssertEqual(model.step, .confirm)

        auth.lock()
        await model.submit(newPin)

        XCTAssertTrue(model.wasInterrupted)
        XCTAssertEqual(model.errorMessage, AuthCopy.pinChangeInterrupted)
        let oldWorks = try await relaunched().verify(oldPin)
        XCTAssertTrue(oldWorks)
    }

    // MARK: - Biometric switch

    func testTurningBiometricsOnAsksForThePinFirst() async throws {
        let auth = makeAuth()
        try await auth.setPin(oldPin)
        XCTAssertFalse(auth.isBiometricEnabled)

        let task = Task { await auth.setBiometricsEnabled(true) }
        try await waitForChallenge(on: auth)
        XCTAssertFalse(auth.isBiometricEnabled, "not changed before the challenge is answered")
        XCTAssertEqual(auth.challenge?.reason, AuthService.turnOnBiometricsReason(auth.biometricAvailability.displayName))

        let granted = await auth.answerChallenge(pin: oldPin)
        XCTAssertTrue(granted)
        let changed = await task.value

        XCTAssertTrue(changed)
        XCTAssertTrue(auth.isBiometricEnabled)
    }

    func testAWrongPinOrACancelLeavesBiometricsAsTheyWere() async throws {
        let auth = makeAuth()
        try await auth.setPin(oldPin)

        let wrong = Task { await auth.setBiometricsEnabled(true) }
        try await waitForChallenge(on: auth)
        let accepted = await auth.answerChallenge(pin: "000000")
        XCTAssertFalse(accepted)
        auth.resolveChallenge(granted: false)
        let wrongResult = await wrong.value
        XCTAssertFalse(wrongResult)
        XCTAssertFalse(auth.isBiometricEnabled)

        let cancelled = Task { await auth.setBiometricsEnabled(true) }
        try await waitForChallenge(on: auth)
        auth.resolveChallenge(granted: false)
        let cancelResult = await cancelled.value
        XCTAssertFalse(cancelResult)
        XCTAssertFalse(auth.isBiometricEnabled)
    }

    func testTurningBiometricsOffAsksFirstToo() async throws {
        let auth = makeAuth()
        try await auth.setPin(oldPin)
        auth.isBiometricEnabled = true
        await auth.pin.refresh()

        // On and usable: the face is the challenge, so the sensor is asked.
        let before = biometrics.prompts
        let changed = await auth.setBiometricsEnabled(false)

        XCTAssertTrue(changed)
        XCTAssertFalse(auth.isBiometricEnabled)
        XCTAssertEqual(biometrics.prompts, before + 1, "a challenge ran before the switch moved")
    }

    func testTurningBiometricsOffIsRefusedWhenTheFaceIsRefused() async throws {
        let auth = makeAuth()
        try await auth.setPin(oldPin)
        auth.isBiometricEnabled = true
        await auth.pin.refresh()
        biometrics.set(result: .failure(.cancelled))

        let changed = await auth.setBiometricsEnabled(false)

        XCTAssertFalse(changed)
        XCTAssertTrue(auth.isBiometricEnabled, "still on: nobody proved who they are")
    }

    private func waitForChallenge(on auth: AuthService, file: StaticString = #filePath, line: UInt = #line) async throws {
        for _ in 0..<200 {
            if auth.challenge != nil { return }
            try await Task.sleep(for: .milliseconds(10))
        }
        XCTFail("no challenge was raised", file: file, line: line)
    }
}
