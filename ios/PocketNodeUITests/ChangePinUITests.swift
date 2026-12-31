import XCTest

/// Settings > Security > Change PIN end to end on a simulator, offline: a
/// wallet behind a PIN, the change, a relaunch that unlocks with the new PIN
/// and refuses the old one.
@MainActor
final class ChangePinUITests: XCTestCase {
    private static let testPrivateKeyHex = "b217d9a18ff657c99872cc11a2fa2aa3e970cef8c6faa7d6e424bf057cb3707b"
    private static let oldPin = "123456"
    private static let newPin = "654321"

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    /// Leaves the simulator as the suite found it (see `OnboardingUITests`).
    override func tearDownWithError() throws {
        MainActor.assumeIsolated {
            let cleanup = XCUIApplication()
            cleanup.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
            cleanup.launchEnvironment["POCKETNODE_RESET_STATE"] = "1"
            cleanup.launch()
            cleanup.terminate()
        }
        try super.tearDownWithError()
    }

    func testChangingThePinThenRelaunchingUnlocksWithTheNewOne() throws {
        let app = launch(reset: true)
        importWalletWithPin(in: app)

        app.buttons["root.settings"].tap()
        let change = app.buttons["settings.changePin"]
        XCTAssertTrue(change.waitForExistence(timeout: 10), "Settings > Security has Change PIN once a PIN is stored")
        XCTAssertFalse(app.staticTexts["Remove PIN"].exists, "the iOS PIN cannot be removed")
        capture(app, named: "pr5-settings-security")
        change.tap()

        XCTAssertTrue(app.descendants(matching: .any)["pinChange.root"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Enter current PIN"].waitForExistence(timeout: 5))
        capture(app, named: "pr5-change-pin-current")

        // A wrong current PIN is refused and counted.
        enter("000000", in: app)
        let error = app.staticTexts["pin.error"]
        XCTAssertTrue(error.waitForExistence(timeout: 15), "a wrong current PIN says so")
        XCTAssertTrue(error.label.contains("4 attempts remaining"), error.label)
        capture(app, named: "pr5-change-pin-wrong-current")

        enter(Self.oldPin, in: app)
        XCTAssertTrue(app.staticTexts["Choose new PIN"].waitForExistence(timeout: 15))
        waitForEmptyPad(in: app)
        enter(Self.newPin, in: app)
        XCTAssertTrue(app.staticTexts["Confirm new PIN"].waitForExistence(timeout: 10))
        waitForEmptyPad(in: app)
        capture(app, named: "pr5-change-pin-confirm")
        enter(Self.newPin, in: app)

        XCTAssertTrue(app.staticTexts["pinChange.doneTitle"].waitForExistence(timeout: 20), "the change finished")
        capture(app, named: "pr5-change-pin-done")
        app.buttons["pinChange.done"].tap()
        XCTAssertTrue(app.buttons["settings.changePin"].waitForExistence(timeout: 10), "Done returns to Settings")
        app.terminate()

        // A cold launch: the wallet is behind the lock, and only the new PIN opens it.
        let locked = launch(reset: false)
        XCTAssertTrue(locked.buttons["lock.forgotPin"].waitForExistence(timeout: 20), "locked on a cold start")
        enter(Self.oldPin, in: locked)
        XCTAssertTrue(locked.staticTexts["pin.error"].waitForExistence(timeout: 15), "the old PIN no longer opens the wallet")
        XCTAssertFalse(locked.buttons["home.receive"].exists)
        enter(Self.newPin, in: locked)
        XCTAssertTrue(locked.buttons["home.receive"].waitForExistence(timeout: 20), "the new PIN opens it")
    }

    /// Russian, for the screenshots and for the longer words in the pad's lines.
    func testChangePinReadsInRussian() throws {
        let app = launch(reset: true, arguments: ["-AppleLanguages", "(ru)", "-AppleLocale", "ru_RU"])
        importWalletWithPin(in: app)

        app.buttons["root.settings"].tap()
        let change = app.buttons["settings.changePin"]
        XCTAssertTrue(change.waitForExistence(timeout: 10))
        capture(app, named: "pr5-ru-settings-security")
        change.tap()

        XCTAssertTrue(app.staticTexts["Введите текущий PIN-код"].waitForExistence(timeout: 10))
        capture(app, named: "pr5-ru-change-pin-current")
        enter("000000", in: app)
        XCTAssertTrue(app.staticTexts["pin.error"].waitForExistence(timeout: 15))
        capture(app, named: "pr5-ru-change-pin-wrong-current")
    }

    // MARK: - Helpers

    private func launch(reset: Bool, arguments: [String] = []) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        app.launchArguments += arguments
        if reset { app.launchEnvironment["POCKETNODE_RESET_STATE"] = "1" }
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        app.launch()
        return app
    }

    /// Welcome -> Import -> a private key -> PIN twice -> no biometrics -> Home.
    private func importWalletWithPin(in app: XCUIApplication) {
        XCTAssertTrue(app.buttons["onboarding.import"].waitForExistence(timeout: 20))
        app.buttons["onboarding.import"].firstMatch.tap()
        let modes = app.segmentedControls["import.mode"]
        XCTAssertTrue(modes.waitForExistence(timeout: 10))
        modes.buttons.element(boundBy: 1).tap()
        let keyField = app.textFields["import.privateKey"]
        XCTAssertTrue(keyField.waitForExistence(timeout: 10))
        keyField.tap()
        keyField.typeText(Self.testPrivateKeyHex)
        app.buttons["import.submit"].firstMatch.tap()

        XCTAssertTrue(app.descendants(matching: .any)["pinSetup.root"].waitForExistence(timeout: 10))
        enter(Self.oldPin, in: app)
        waitForEmptyPad(in: app)
        enter(Self.oldPin, in: app)
        let skipBiometrics = app.buttons["pinSetup.skipBiometrics"]
        if skipBiometrics.waitForExistence(timeout: 5) {
            skipBiometrics.tap()
        }
        let notNow = app.buttons["onboarding.notifications.notNow"]
        XCTAssertTrue(notNow.waitForExistence(timeout: 10))
        notNow.tap()
        XCTAssertTrue(app.buttons["home.receive"].waitForExistence(timeout: 20))
    }

    /// The pad clears itself once an entry has been taken. Waiting for that
    /// stops the next entry's first digits landing on the old, full pad.
    private func waitForEmptyPad(in app: XCUIApplication) {
        let dots = app.descendants(matching: .any)["pin.dots"]
        // "0 of 6 digits entered" in English; the count's place differs by
        // language, so match a standalone 0 anywhere in the label.
        let empty = NSPredicate(format: "label MATCHES %@", ".*(^|[^0-9])0([^0-9]|$).*")
        let result = XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: empty, object: dots)], timeout: 20)
        XCTAssertEqual(result, .completed, "the pad never cleared")
    }

    private func enter(_ pin: String, in app: XCUIApplication) {
        for digit in pin {
            app.buttons["pin.key.\(digit)"].firstMatch.tap()
        }
    }

    private func capture(_ app: XCUIApplication, named name: String) {
        let screenshot = app.screenshot()
        let attachment = XCTAttachment(screenshot: screenshot)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        let url = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("\(name).png")
        try? screenshot.pngRepresentation.write(to: url)
        print("SCREENSHOT \(name): \(url.path)")
    }
}
