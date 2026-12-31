import XCTest

/// What every M3 acceptance test launches with, in one place.
///
/// The four suites below it (`SyncModeUITests`, `ActivityUITests`,
/// `SendUITests`, `ScannerUITests`) are all offline: the light client starts
/// because the wallet shell starts it, `POCKETNODE_UITEST_OFFLINE` gives it no
/// peers and an empty data folder, and nothing here ever waits on a sync, a
/// balance or a chain read. Without that flag a simulator with a network does
/// find peers, and the seeded wallet's public testnet address has real
/// payments, so a balance and history would show up in a later test. What they
/// cover is the part the view-model tests cannot, that the screens are
/// reachable and that the words on them are the ones the shared core produced.
/// `@MainActor` because `XCUIApplication` and `XCUIElement` are main-actor
/// only on Xcode 16 (the CI runner); every caller is a main-actor test class.
@MainActor
enum M3UITest {

    /// The pinned testnet address of the seeded UI Test Wallet, and the same
    /// wallet on mainnet. Both come from `AppContainer.seedWalletForTestingIfRequested`,
    /// which takes them from `WalletCreatorTests`, so they are real addresses
    /// that decode on both platforms.
    static let testnetAddress =
        "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn"
    static let mainnetAddress =
        "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqhp5jft"

    /// Scrolls up until `element` can be tapped. One swipe is not enough on
    /// every phone: on a taller list the row stays below the screen edge, and a
    /// lazy list has not loaded a row that far down, so it does not exist yet.
    static func scrollUp(to element: XCUIElement, in app: XCUIApplication, maxSwipes: Int = 8) {
        var swipes = 0
        while !(element.exists && element.isHittable) && swipes < maxSwipes {
            app.swipeUp()
            swipes += 1
        }
    }

    /// Waits for a row that appears under the one just tapped. When that row
    /// lands below the screen edge the list never loads it, so nudge the list up.
    static func waitForRowBelow(_ element: XCUIElement, in app: XCUIApplication, timeout: TimeInterval = 30) -> Bool {
        if element.waitForExistence(timeout: 3) { return true }
        app.swipeUp()
        return element.waitForExistence(timeout: timeout)
    }

    /// Answers the notifications step that follows PIN setup with "Not now", so a
    /// flow that is about something else reaches Home without the system prompt.
    @MainActor
    static func skipNotificationsStep(in app: XCUIApplication) {
        let notNow = app.buttons["onboarding.notifications.notNow"]
        if notNow.waitForExistence(timeout: 10) { notNow.tap() }
    }

    /// Launches the app on testnet with the seeded wallet and no PIN.
    ///
    /// `POCKETNODE_RESET_STATE` wipes the Keychain envelope, the PIN items, the
    /// wallet record and the install marker before anything else in
    /// `AppContainer.init` runs, so each test starts from the same device;
    /// `POCKETNODE_SKIP_ONBOARDING` then writes the throwaway metadata record
    /// that opens the wallet gate. `POCKETNODE_UITEST_OFFLINE` keeps the node
    /// without peers, on a data folder the reset empties. The other two
    /// `POCKETNODE_UITEST_*` flags let the privacy shield through XCUITest's
    /// screen recording and expose the words SwiftUI would otherwise mark
    /// privacy-sensitive.
    ///
    /// - Parameter route: a `POCKETNODE_START_ROUTE` value for a test that does
    ///   not care how the screen was reached. Left nil by the tests whose point
    ///   is that Home reaches it.
    /// - Parameter extraEnvironment: more launch environment, for a suite that
    ///   needs one flag the rest do not (the address book's contacts reset).
    /// - Parameter arguments: launch arguments, for a suite that runs the app
    ///   in another locale (`-AppleLocale`, `-AppleLanguages`).
    @MainActor
    static func launch(
        route: String? = nil, extraEnvironment: [String: String] = [:], arguments: [String] = []
    ) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchArguments += arguments
        app.launchEnvironment["POCKETNODE_RESET_STATE"] = "1"
        app.launchEnvironment["POCKETNODE_SKIP_ONBOARDING"] = "1"
        app.launchEnvironment["POCKETNODE_NETWORK"] = "testnet"
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_EXPOSE_WORDS"] = "1"
        if let route {
            app.launchEnvironment["POCKETNODE_START_ROUTE"] = route
        }
        for (key, value) in extraEnvironment { app.launchEnvironment[key] = value }
        app.launch()
        return app
    }

    /// Launches and taps through to the Send screen from Home, which is also
    /// the assertion that Home reaches it.
    @MainActor
    static func launchToSend(_ test: XCTestCase, arguments: [String] = []) -> XCUIApplication {
        let app = launch(arguments: arguments)
        let send = app.buttons["home.send"]
        XCTAssertTrue(send.waitForExistence(timeout: 30), "Home never came up")
        send.tap()
        XCTAssertTrue(
            app.textFields["send.recipient"].waitForExistence(timeout: 15),
            "Home did not reach the Send screen"
        )
        return app
    }

    /// Types into a text field, tapping it first so the keyboard is up.
    @MainActor
    static func type(_ text: String, into field: XCUIElement) {
        field.tap()
        field.typeText(text)
    }

    /// The label of whichever static text carries `identifier`.
    ///
    /// `firstMatch` on purpose: SwiftUI pushes an identifier set on a plain
    /// container down onto every element inside it, so a query can match more
    /// than one element even where the code sets it once.
    @MainActor
    static func label(_ identifier: String, in app: XCUIApplication, timeout: TimeInterval = 10) -> String {
        let element = app.staticTexts[identifier].firstMatch
        guard element.waitForExistence(timeout: timeout) else { return "" }
        return element.label
    }

    /// Waits until a static text's label equals `expected`, then asserts it.
    ///
    /// Validation of typed text runs after `typeText` returns, so a label read
    /// straight after typing can still show the previous state (#571).
    @MainActor
    static func assertLabel(
        _ identifier: String, equals expected: String, in app: XCUIApplication,
        timeout: TimeInterval = 10, file: StaticString = #filePath, line: UInt = #line
    ) {
        let element = app.staticTexts[identifier].firstMatch
        let predicate = NSPredicate(format: "label == %@", expected)
        _ = XCTWaiter().wait(
            for: [XCTNSPredicateExpectation(predicate: predicate, object: element)],
            timeout: timeout
        )
        XCTAssertEqual(element.exists ? element.label : "", expected, file: file, line: line)
    }

    /// Waits until a text field's value equals `expected`, then asserts it.
    @MainActor
    static func assertValue(
        of field: XCUIElement, equals expected: String, _ message: String = "",
        timeout: TimeInterval = 10, file: StaticString = #filePath, line: UInt = #line
    ) {
        let predicate = NSPredicate(format: "value == %@", expected)
        _ = XCTWaiter().wait(
            for: [XCTNSPredicateExpectation(predicate: predicate, object: field)],
            timeout: timeout
        )
        XCTAssertEqual(field.value as? String, expected, message, file: file, line: line)
    }
}
