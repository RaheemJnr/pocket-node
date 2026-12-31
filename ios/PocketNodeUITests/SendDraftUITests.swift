import XCTest

/// The Send form survives the app lock, and is forgotten when the user leaves.
///
/// A wallet behind a PIN, offline: the form is typed into and never submitted,
/// so nothing here can reach a key.
@MainActor
final class SendDraftUITests: XCTestCase {
    private static let testPrivateKeyHex = "b217d9a18ff657c99872cc11a2fa2aa3e970cef8c6faa7d6e424bf057cb3707b"
    private static let pin = "123456"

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

    /// Backgrounding locks the session, which tears the whole shell down. After
    /// the PIN the form is back with what was typed.
    func testTheFormSurvivesTheAppLock() throws {
        let app = launch()
        importWalletWithPin(in: app)
        openSend(in: app)
        fillForm(in: app)

        // Review is tapped before the lock. Offline the wallet has no balance,
        // so no review sheet can open (the unit tests cover a real one); the
        // refusal dialog stands in for "something over the form" and must not
        // come back either.
        app.buttons["send.submit"].tap()
        let ok = app.buttons["sendFailure.ok"]
        XCTAssertTrue(ok.waitForExistence(timeout: 15), "Review was refused with a dialog")
        ok.tap()

        lockAndUnlock(app)

        let recipient = app.textFields["send.recipient"]
        XCTAssertTrue(recipient.waitForExistence(timeout: 30), "Send is back after the unlock")
        M3UITest.assertValue(of: recipient, equals: M3UITest.testnetAddress, "the recipient survived the lock")
        M3UITest.assertValue(of: app.textFields["send.amount"], equals: "12.5", "the amount survived the lock")
        XCTAssertFalse(app.buttons["review.confirm"].exists, "a review is never restored")
        XCTAssertFalse(app.descendants(matching: .any)["review.sheet"].exists, "the form, not the review, is what comes back")
        XCTAssertFalse(app.descendants(matching: .any)["sendFailure.root"].exists, "no dialog comes back with it")
    }

    /// A send started from the address book: the route's own prefill must not
    /// empty the amount when the screen is rebuilt after the lock.
    func testASendStartedFromAContactKeepsItsAmountAcrossTheLock() throws {
        let app = launch(extraEnvironment: ["POCKETNODE_RESET_CONTACTS": "1"])
        importWalletWithPin(in: app)

        let settings = app.buttons["root.settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 30))
        settings.tap()
        let book = app.buttons["settings.addressBook"]
        XCTAssertTrue(book.waitForExistence(timeout: 10))
        book.tap()
        app.buttons["contacts.add"].tap()
        let name = app.textFields["contacts.add.name"]
        XCTAssertTrue(name.waitForExistence(timeout: 10))
        M3UITest.type("Alice", into: name)
        M3UITest.type(M3UITest.testnetAddress, into: app.textFields["contacts.add.address"])
        app.buttons["contacts.add.save"].tap()
        // The launch reset emptied every wallet's contacts, so this is a fresh
        // add on every run.
        let sendTo = app.buttons["contacts.row.send"].firstMatch
        XCTAssertTrue(sendTo.waitForExistence(timeout: 15), "the new contact has a send button")
        sendTo.tap()

        let recipient = app.textFields["send.recipient"]
        XCTAssertTrue(recipient.waitForExistence(timeout: 15))
        M3UITest.assertValue(of: recipient, equals: M3UITest.testnetAddress, "the contact fills the recipient")
        let amount = app.textFields["send.amount"]
        amount.tap()
        amount.typeText("12.5")
        M3UITest.assertValue(of: amount, equals: "12.5")

        lockAndUnlock(app)

        XCTAssertTrue(app.textFields["send.recipient"].waitForExistence(timeout: 30), "Send is back after the unlock")
        M3UITest.assertValue(of: app.textFields["send.recipient"], equals: M3UITest.testnetAddress, "the recipient survived")
        M3UITest.assertValue(of: app.textFields["send.amount"], equals: "12.5", "the contact's prefill did not empty the amount")
    }

    /// Leaving Send with back is an exit: the next visit starts empty.
    func testLeavingSendWithBackForgetsTheForm() throws {
        let app = launch()
        importWalletWithPin(in: app)
        openSend(in: app)
        fillForm(in: app)

        let bar = app.navigationBars.firstMatch
        XCTAssertTrue(bar.waitForExistence(timeout: 10))
        // The system back button names the screen it returns to, and SwiftUI
        // gives it no identifier of ours; it is the one bar button on the
        // leading edge, found by position rather than by index.
        let back = bar.buttons.allElementsBoundByIndex.min { $0.frame.minX < $1.frame.minX } ?? bar.buttons.firstMatch
        XCTAssertTrue(back.exists && back.isHittable, "Send has a back button: \(bar.debugDescription)")
        back.tap()
        XCTAssertTrue(app.buttons["home.send"].waitForExistence(timeout: 15), "back returns to Home")
        openSend(in: app)

        // An empty field reports its placeholder as its value.
        for id in ["send.recipient", "send.amount"] {
            let field = app.textFields[id]
            let shown = field.value as? String
            XCTAssertTrue(
                shown == nil || shown == "" || shown == field.placeholderValue,
                "\(id) starts empty on a new visit, shows \(shown ?? "nil")"
            )
        }
    }

    // MARK: - Helpers

    /// Backgrounds the app, which locks it, and unlocks with the PIN.
    private func lockAndUnlock(_ app: XCUIApplication) {
        XCUIDevice.shared.press(.home)
        app.activate()
        XCTAssertTrue(app.otherElements["lock.root"].firstMatch.waitForExistence(timeout: 30), "backgrounding locks the app")
        XCTAssertFalse(app.textFields["send.recipient"].exists, "nothing of the form shows behind the lock")
        enter(Self.pin, in: app)
    }

    private func launch(extraEnvironment: [String: String] = [:]) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        for (key, value) in extraEnvironment { app.launchEnvironment[key] = value }
        app.launchEnvironment["POCKETNODE_RESET_STATE"] = "1"
        app.launchEnvironment["POCKETNODE_NETWORK"] = "testnet"
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        app.launch()
        return app
    }

    private func openSend(in app: XCUIApplication) {
        let send = app.buttons["home.send"]
        XCTAssertTrue(send.waitForExistence(timeout: 30), "Home never came up")
        send.tap()
        XCTAssertTrue(app.textFields["send.recipient"].waitForExistence(timeout: 15), "Home did not reach Send")
    }

    private func fillForm(in app: XCUIApplication) {
        let recipient = app.textFields["send.recipient"]
        recipient.tap()
        recipient.typeText(M3UITest.testnetAddress)
        let amount = app.textFields["send.amount"]
        amount.tap()
        amount.typeText("12.5")
        M3UITest.assertValue(of: amount, equals: "12.5")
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
        enter(Self.pin, in: app)
        waitForEmptyPad(in: app)
        enter(Self.pin, in: app)
        let skipBiometrics = app.buttons["pinSetup.skipBiometrics"]
        if skipBiometrics.waitForExistence(timeout: 5) {
            skipBiometrics.tap()
        }
        let notNow = app.buttons["onboarding.notifications.notNow"]
        XCTAssertTrue(notNow.waitForExistence(timeout: 10))
        notNow.tap()
        XCTAssertTrue(app.buttons["home.receive"].waitForExistence(timeout: 20))
    }

    private func waitForEmptyPad(in app: XCUIApplication) {
        let dots = app.descendants(matching: .any)["pin.dots"]
        let empty = NSPredicate(format: "label MATCHES %@", ".*(^|[^0-9])0([^0-9]|$).*")
        let result = XCTWaiter().wait(for: [XCTNSPredicateExpectation(predicate: empty, object: dots)], timeout: 20)
        XCTAssertEqual(result, .completed, "the pad never cleared")
    }

    private func enter(_ pin: String, in app: XCUIApplication) {
        for digit in pin {
            app.buttons["pin.key.\(digit)"].firstMatch.tap()
        }
    }
}
