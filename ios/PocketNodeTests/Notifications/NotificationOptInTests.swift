@preconcurrency import PocketNodeCore
import UserNotifications
import XCTest

@testable import PocketNode

/// A system that answers from fields and counts what it is asked.
@MainActor
final class FakeNotificationSystem: NotificationSystem {
    var status: UNAuthorizationStatus = .notDetermined
    var grantsOnRequest = true
    var refreshAvailable = true
    var lowPower = false
    private(set) var requestCalls = 0
    private(set) var openSettingsCalls = 0
    /// Runs inside the request, before it answers, so a test can look at what
    /// was saved while the system prompt is still up.
    var duringRequest: (@MainActor () -> Void)?
    /// How long `requestAuthorization` takes, so a test can tap again meanwhile.
    var requestDelay: Duration = .zero
    /// A request that fails: no answer, the status stays as it was.
    var requestFails = false

    func authorizationStatus() async -> UNAuthorizationStatus { status }

    func requestAuthorization() async -> Bool {
        requestCalls += 1
        duringRequest?()
        if requestDelay != .zero { try? await Task.sleep(for: requestDelay) }
        if requestFails { return false }
        if grantsOnRequest { status = .authorized } else { status = .denied }
        return grantsOnRequest
    }

    var backgroundRefreshAvailable: Bool { refreshAvailable }
    var isLowPowerMode: Bool { lowPower }
    func openNotificationSettings() { openSettingsCalls += 1 }
}

@MainActor
final class FakeNotificationLifecycle: NotificationLifecycle {
    private(set) var turnedOnCalls = 0
    private(set) var turnedOffCalls = 0
    func turnedOn() async { turnedOnCalls += 1 }
    func turnedOff() { turnedOffCalls += 1 }
}

/// Real preferences over a throwaway suite, plus the fakes, wired into one
/// ``NotificationOptIn``.
@MainActor
final class OptInKit {
    let suiteName = "com.rjnr.pocketnode.tests.optin.\(UUID().uuidString)"
    nonisolated(unsafe) let defaults: UserDefaults
    let preferences: UserDefaultsPreferences
    let system = FakeNotificationSystem()
    let lifecycle = FakeNotificationLifecycle()
    let optIn: NotificationOptIn

    init() {
        defaults = UserDefaults(suiteName: suiteName)!
        preferences = UserDefaultsPreferences(defaults: defaults)
        optIn = NotificationOptIn(preferences: preferences, system: system, lifecycle: lifecycle)
    }

    deinit {
        defaults.removePersistentDomain(forName: suiteName)
    }
}

/// Holds a value a main-actor closure records.
@MainActor
final class SeenBox {
    var value: Bool?
}

/// The Settings section's status lines and toggle behaviour.
@MainActor
final class SettingsNotificationStatusTests: XCTestCase {
    func testStatusLineMapping() {
        typealias Line = NotificationStatusLine
        func lines(_ enabled: Bool, _ auth: UNAuthorizationStatus, refresh: Bool = true, low: Bool = false) -> [Line] {
            Line.lines(enabled: enabled, authorization: auth, refreshAvailable: refresh, lowPower: low)
        }
        XCTAssertEqual(lines(true, .authorized), [])
        XCTAssertEqual(lines(false, .notDetermined), [])
        XCTAssertEqual(lines(false, .denied), [.systemOff], "denied shows even while the toggle is off")
        XCTAssertEqual(lines(true, .denied), [.systemOff])
        XCTAssertEqual(lines(true, .authorized, refresh: false), [.refreshOff])
        XCTAssertEqual(lines(true, .authorized, low: true), [.lowPower])
        XCTAssertEqual(lines(true, .denied, refresh: false, low: true), [.systemOff, .refreshOff, .lowPower])
        XCTAssertEqual(lines(false, .authorized, refresh: false, low: true), [], "off: nothing to warn about")
    }

    func testTheLinesCarryTheSpecCopy() {
        XCTAssertEqual(NotificationStatusLine.systemOff.text, "Notifications are off in iPhone Settings.")
        XCTAssertEqual(
            NotificationStatusLine.refreshOff.text,
            "Background App Refresh is off for Pocket Node, so notifications only come after you open the app."
        )
        XCTAssertEqual(NotificationStatusLine.lowPower.text, "Low Power Mode is on. Background checks are paused.")
    }

    func testTheSavedChoiceIsKeptWhileTheSystemBlocks() async {
        let kit = OptInKit()
        kit.preferences.setEventNotificationsEnabled(enabled: true)
        kit.system.status = .denied
        kit.system.refreshAvailable = false
        kit.system.lowPower = true
        let model = SettingsNotificationsModel(optIn: kit.optIn)

        await model.refresh()

        XCTAssertTrue(model.isOn, "the toggle shows what the user saved")
        XCTAssertEqual(model.lines, [.systemOff, .refreshOff, .lowPower])
        XCTAssertTrue(kit.preferences.isEventNotificationsEnabled(), "refreshing never rewrites the choice")
        XCTAssertEqual(kit.lifecycle.turnedOffCalls, 0)
    }

    func testTurningOffWritesOffAndCancels() async {
        let kit = OptInKit()
        kit.preferences.setEventNotificationsEnabled(enabled: true)
        kit.system.status = .denied
        let model = SettingsNotificationsModel(optIn: kit.optIn)
        await model.refresh()

        await model.setOn(false)

        XCTAssertFalse(kit.preferences.isEventNotificationsEnabled())
        XCTAssertEqual(kit.lifecycle.turnedOffCalls, 1)
        XCTAssertFalse(model.isOn)
    }

    func testOnWhenDeniedOpensSettingsAndWritesNothing() async {
        let kit = OptInKit()
        kit.system.status = .denied
        let model = SettingsNotificationsModel(optIn: kit.optIn)

        await model.setOn(true)

        XCTAssertEqual(kit.system.openSettingsCalls, 1)
        XCTAssertEqual(kit.system.requestCalls, 0)
        XCTAssertFalse(kit.preferences.isEventNotificationsEnabled())
        XCTAssertEqual(kit.lifecycle.turnedOnCalls, 0)
    }

    func testOnWhenNotDeterminedPromptsAndEnablesAfterTheAnswer() async {
        let kit = OptInKit()
        kit.system.status = .notDetermined
        let seen = SeenBox()
        kit.system.duringRequest = { seen.value = kit.preferences.isEventNotificationsEnabled() }
        let model = SettingsNotificationsModel(optIn: kit.optIn)

        await model.setOn(true)

        XCTAssertEqual(seen.value, false, "nothing is saved before the system answers")
        XCTAssertTrue(kit.preferences.isEventNotificationsEnabled())
        XCTAssertEqual(kit.lifecycle.turnedOnCalls, 1)
        XCTAssertTrue(model.isOn)
    }

    func testADoubleToggleAsksOnce() async throws {
        let kit = OptInKit()
        kit.system.status = .notDetermined
        kit.system.requestDelay = .milliseconds(200)
        let model = SettingsNotificationsModel(optIn: kit.optIn)

        let first = Task { await model.setOn(true) }
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertTrue(model.isWorking)
        await model.setOn(true)
        await first.value

        XCTAssertEqual(kit.system.requestCalls, 1)
        XCTAssertEqual(kit.lifecycle.turnedOnCalls, 1)
        XCTAssertFalse(model.isWorking)
    }

    func testADeniedPromptLeavesItOffAndMarksAsked() async {
        let kit = OptInKit()
        kit.system.status = .notDetermined
        kit.system.grantsOnRequest = false
        let model = SettingsNotificationsModel(optIn: kit.optIn)

        await model.setOn(true)

        XCTAssertFalse(kit.preferences.isEventNotificationsEnabled())
        XCTAssertTrue(kit.preferences.hasAskedEventNotifications())
        XCTAssertFalse(model.isOn)
        XCTAssertEqual(model.lines, [.systemOff])
    }
}

/// A request that fails is not an answer.
@MainActor
final class NotificationOptInRequestTests: XCTestCase {
    func testAFailedRequestIsNotADenialAndIsNotMarkedAsked() async {
        let kit = OptInKit()
        kit.system.status = .notDetermined
        kit.system.requestFails = true

        let outcome = await kit.optIn.requestAndEnable()

        XCTAssertEqual(outcome, .undetermined)
        XCTAssertFalse(kit.preferences.hasAskedEventNotifications())
        XCTAssertFalse(kit.preferences.isEventNotificationsEnabled())
        XCTAssertEqual(kit.lifecycle.turnedOnCalls, 0)
    }

    func testAnAlreadyDeniedSystemIsReportedAsBlocked() async {
        let kit = OptInKit()
        kit.system.status = .denied

        let outcome = await kit.optIn.requestAndEnable()

        XCTAssertEqual(outcome, .blockedBySystem)
        XCTAssertEqual(kit.system.requestCalls, 0)
        XCTAssertTrue(kit.preferences.hasAskedEventNotifications())
    }
}

/// The one-time Home card.
@MainActor
final class NotificationsHomeCardTests: XCTestCase {
    private var directory: URL!
    private var walletStore: WalletStore!

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.homeCard-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: directory)
        directory = nil
        walletStore = nil
    }

    private func save(backedUp: Bool) throws {
        try walletStore.save(WalletRecord(
            id: "w1",
            name: "Main Wallet",
            type: WalletCreator.typeMnemonic,
            derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqhp5jft",
            testnetAddress: "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn",
            mnemonicBackedUp: backedUp,
            createdAt: 1_700_000_000_000
        ))
    }

    private func model(_ kit: OptInKit) -> HomeViewModel {
        HomeViewModel(walletStore: walletStore, preferences: kit.preferences, amountLocale: .enUS, notifications: kit.optIn)
    }

    func testShownOnceForExistingUsers() throws {
        try save(backedUp: true)
        let kit = OptInKit()
        let home = model(kit)
        XCTAssertTrue(home.showsNotificationsCard)

        home.declineNotificationsCard()
        XCTAssertFalse(home.showsNotificationsCard)
        // A new view model, as after a relaunch.
        XCTAssertFalse(model(kit).showsNotificationsCard, "answered for good")
    }

    func testHiddenWhenEnabledOrAskedAnywhere() throws {
        try save(backedUp: true)
        let enabled = OptInKit()
        enabled.preferences.setEventNotificationsEnabled(enabled: true)
        XCTAssertFalse(model(enabled).showsNotificationsCard)

        let asked = OptInKit()
        asked.preferences.markEventNotificationsAsked()
        XCTAssertFalse(model(asked).showsNotificationsCard)
    }

    func testYieldsToTheSecurityBanner() throws {
        try save(backedUp: false)
        let kit = OptInKit()
        let home = model(kit)
        XCTAssertTrue(home.needsBackup)
        XCTAssertFalse(home.showsNotificationsCard)

        try save(backedUp: true)
        home.refresh()
        XCTAssertTrue(home.showsNotificationsCard, "back once the banner is gone")
    }

    func testNoOptInMeansNoCard() throws {
        try save(backedUp: true)
        let kit = OptInKit()
        let home = HomeViewModel(walletStore: walletStore, preferences: kit.preferences, amountLocale: .enUS)
        XCTAssertFalse(home.showsNotificationsCard)
    }

    func testTurnOnEnablesAndDismissesForGood() async throws {
        try save(backedUp: true)
        let kit = OptInKit()
        kit.system.status = .notDetermined
        let home = model(kit)

        await home.acceptNotificationsCard()

        XCTAssertTrue(kit.preferences.isEventNotificationsEnabled())
        XCTAssertEqual(kit.lifecycle.turnedOnCalls, 1)
        XCTAssertFalse(home.showsNotificationsCard)
        XCTAssertTrue(kit.preferences.isEventNotificationsCardDismissed())
    }

    func testTurnOnWhenTheSystemAlreadyDeniesOpensSettingsOnce() async throws {
        try save(backedUp: true)
        let kit = OptInKit()
        kit.system.status = .denied
        let home = model(kit)

        await home.acceptNotificationsCard()

        XCTAssertEqual(kit.system.openSettingsCalls, 1)
        XCTAssertEqual(kit.system.requestCalls, 0)
        XCTAssertFalse(kit.preferences.isEventNotificationsEnabled())
        XCTAssertEqual(kit.lifecycle.turnedOnCalls, 0)
        XCTAssertFalse(home.showsNotificationsCard)
    }

    func testADoubleTapOnTurnOnAsksOnce() async throws {
        try save(backedUp: true)
        let kit = OptInKit()
        kit.system.status = .notDetermined
        kit.system.requestDelay = .milliseconds(200)
        let home = model(kit)

        let first = Task { await home.acceptNotificationsCard() }
        try await Task.sleep(for: .milliseconds(50))
        XCTAssertTrue(home.isRequestingNotifications)
        await home.acceptNotificationsCard()
        await first.value

        XCTAssertEqual(kit.system.requestCalls, 1)
        XCTAssertEqual(kit.lifecycle.turnedOnCalls, 1)
        XCTAssertFalse(home.isRequestingNotifications)
    }

    func testNoThanksDuringThePromptIsIgnored() async throws {
        try save(backedUp: true)
        let kit = OptInKit()
        kit.system.status = .notDetermined
        kit.system.requestDelay = .milliseconds(200)
        let home = model(kit)

        let first = Task { await home.acceptNotificationsCard() }
        try await Task.sleep(for: .milliseconds(50))
        home.declineNotificationsCard()
        XCTAssertFalse(kit.preferences.isEventNotificationsCardDismissed(), "the dismissal waits for the answer")
        XCTAssertTrue(home.showsNotificationsCard)
        await first.value

        // One answer, consistent: the last decision was "Turn on".
        XCTAssertTrue(kit.preferences.isEventNotificationsEnabled())
        XCTAssertTrue(kit.preferences.isEventNotificationsCardDismissed())
        XCTAssertFalse(home.showsNotificationsCard)
    }

    func testAFailedRequestKeepsTheCardForAnotherTry() async throws {
        try save(backedUp: true)
        let kit = OptInKit()
        kit.system.status = .notDetermined
        kit.system.requestFails = true
        let home = model(kit)

        await home.acceptNotificationsCard()

        XCTAssertTrue(home.showsNotificationsCard)
        XCTAssertFalse(kit.preferences.hasAskedEventNotifications())
    }

    func testTurnOnDeniedDismissesWithoutEnabling() async throws {
        try save(backedUp: true)
        let kit = OptInKit()
        kit.system.status = .notDetermined
        kit.system.grantsOnRequest = false
        let home = model(kit)

        await home.acceptNotificationsCard()

        XCTAssertFalse(kit.preferences.isEventNotificationsEnabled())
        XCTAssertFalse(home.showsNotificationsCard)
        XCTAssertTrue(kit.preferences.isEventNotificationsCardDismissed())
    }
}

/// The words, pinned.
final class NotificationsCopyTests: XCTestCase {
    func testNoStringHasAnEmDash() {
        for string in NotificationsCopy.all {
            XCTAssertFalse(string.contains("\u{2014}"), string)
        }
    }

    func testStringsMatchTheSpec() {
        XCTAssertEqual(NotificationsCopy.stepTitle, "Get notified about your wallet?")
        XCTAssertEqual(
            NotificationsCopy.stepBody,
            "Pocket Node can check the chain now and then while the app is closed, and tell you when CKB arrives or a Nervos DAO withdrawal is ready to unlock."
        )
        XCTAssertEqual(
            NotificationsCopy.stepBody2,
            "Your iPhone decides when these checks run, so a notification can arrive late. Notifications never show amounts or wallet names."
        )
        XCTAssertEqual(NotificationsCopy.turnOn, "Turn on notifications")
        XCTAssertEqual(NotificationsCopy.notNow, "Not now")
        XCTAssertEqual(
            NotificationsCopy.denied,
            "Notifications are off for Pocket Node. You can turn them on in iPhone Settings."
        )
        XCTAssertEqual(NotificationsCopy.sectionTitle, "Notifications")
        XCTAssertEqual(NotificationsCopy.toggleTitle, "Wallet notifications")
        XCTAssertEqual(
            NotificationsCopy.footer,
            "Tells you when CKB arrives or a Nervos DAO withdrawal is ready to unlock. Checks run when your iPhone allows, so they can be late."
        )
        XCTAssertEqual(
            NotificationsCopy.coverage,
            "Covers up to 3 wallets that are syncing. Other wallets are checked when you open them."
        )
        XCTAssertEqual(NotificationsCopy.cardTitle, "Get notified when CKB arrives?")
        XCTAssertEqual(
            NotificationsCopy.cardBody,
            "Pocket Node can tell you about received CKB and Nervos DAO unlocks while the app is closed."
        )
        XCTAssertEqual(NotificationsCopy.cardTurnOn, "Turn on")
        XCTAssertEqual(NotificationsCopy.cardNoThanks, "No thanks")
    }

    func testNoClaimAboutNetworkTraffic() {
        for string in NotificationsCopy.all {
            let lowered = string.lowercased()
            XCTAssertFalse(lowered.contains("never sends"), string)
            XCTAssertFalse(lowered.contains("sends nothing"), string)
            XCTAssertFalse(lowered.contains("no network"), string)
        }
    }

    func testTheHelpNoteExplainsTheOlderCoinCase() {
        XCTAssertTrue(NotificationsCopy.helpOlderCoin.contains("a payment you send from an older coin can sometimes show as CKB received"))
    }
}
