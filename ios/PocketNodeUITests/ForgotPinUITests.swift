import XCTest

/// Forgot PIN end to end on a simulator, offline: a wallet behind a PIN,
/// the lock screen's "Forgot PIN?", the iPhone's owner check (answered
/// "passed" by the Debug-only `POCKETNODE_UITEST_OWNER_CHECK` switch: the
/// iOS 27 simulator fails it at once; `ForgotPinViewModelTests` covers each
/// answer), the confirmation, and Welcome without a relaunch. Then a relaunch stays on
/// Welcome, and a new wallet made afterwards survives three launches: the
/// install marker was kept, so no launch wipes it as a fresh install.
@MainActor
final class ForgotPinUITests: XCTestCase {
    private static let testPrivateKeyHex = "b217d9a18ff657c99872cc11a2fa2aa3e970cef8c6faa7d6e424bf057cb3707b"
    private static let pin = "123456"

    override func setUpWithError() throws {
        continueAfterFailure = false
        // Seven app launches and two wallet imports take more than the default
        // two minutes on the CI runner while making normal progress.
        executionTimeAllowance = 240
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

    func testForgotPinErasesTheWalletAndLandsOnWelcome() throws {
        let app = XCUIApplication()
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        app.launchEnvironment["POCKETNODE_RESET_STATE"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        app.launch()
        importWalletWithPin(in: app)
        app.terminate()

        // A cold launch: the wallet is behind the lock.
        let locked = launch(ownerCheckPasses: true)
        let forgot = locked.buttons["lock.forgotPin"]
        XCTAssertTrue(forgot.waitForExistence(timeout: 20))
        capture(locked, named: "82-lock-forgot-pin")
        forgot.tap()

        let erase = locked.buttons["forgotPin.erase"]
        XCTAssertTrue(erase.waitForExistence(timeout: 10))
        capture(locked, named: "82-forgot-pin-sheet")
        erase.tap()

        // The owner check passes through the test switch, so the
        // confirmation follows.
        let confirm = locked.alerts.buttons["forgotPin.confirm"].firstMatch
        if !confirm.waitForExistence(timeout: 10) {
            captureScreen(named: "82-forgot-pin-no-confirm")
            print("HIERARCHY \(locked.debugDescription)")
        }
        XCTAssertTrue(confirm.exists, "the confirmation follows the owner check")
        XCTAssertTrue(locked.alerts["Erase this wallet?"].exists)
        capture(locked, named: "82-forgot-pin-confirm")
        confirm.tap()

        XCTAssertTrue(locked.buttons["onboarding.import"].waitForExistence(timeout: 20), "Welcome, without a relaunch")
        capture(locked, named: "82-forgot-pin-welcome")
        locked.terminate()

        // A relaunch stays on Welcome.
        let again = launch()
        XCTAssertTrue(again.buttons["onboarding.import"].waitForExistence(timeout: 20))
        XCTAssertFalse(again.otherElements["lock.root"].exists)

        // A new wallet made now survives three launches.
        importWalletWithPin(in: again)
        again.terminate()
        for _ in 0..<3 {
            let relaunched = launch()
            XCTAssertTrue(relaunched.buttons["lock.forgotPin"].waitForExistence(timeout: 20), "the new wallet is still there, behind its PIN")
            XCTAssertFalse(relaunched.buttons["onboarding.import"].exists)
            relaunched.terminate()
        }
    }

    // MARK: - Helpers

    private func launch(ownerCheckPasses: Bool = false) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        if ownerCheckPasses {
            app.launchEnvironment["POCKETNODE_UITEST_OWNER_CHECK"] = "pass"
        }
        app.launch()
        return app
    }

    /// Welcome -> Import -> a private key -> PIN twice -> no biometrics -> Home.
    private func importWalletWithPin(in app: XCUIApplication) {
        XCTAssertTrue(app.buttons["onboarding.import"].waitForExistence(timeout: 20))
        app.buttons["onboarding.import"].firstMatch.tap()
        let keyMode = app.segmentedControls["import.mode"].buttons["Private key"]
        XCTAssertTrue(keyMode.waitForExistence(timeout: 10))
        keyMode.tap()
        let keyField = app.textFields["import.privateKey"]
        XCTAssertTrue(keyField.waitForExistence(timeout: 10))
        keyField.tap()
        keyField.typeText(Self.testPrivateKeyHex)
        app.buttons["import.submit"].firstMatch.tap()

        XCTAssertTrue(app.staticTexts["Create PIN"].waitForExistence(timeout: 10))
        enterPin(in: app)
        XCTAssertTrue(app.staticTexts["Confirm PIN"].waitForExistence(timeout: 10))
        enterPin(in: app)
        let skipBiometrics = app.buttons["pinSetup.skipBiometrics"]
        if skipBiometrics.waitForExistence(timeout: 5) {
            skipBiometrics.tap()
        }
        // The erase put the notifications question back, so it is asked again.
        XCTAssertTrue(
            app.buttons["onboarding.notifications.notNow"].waitForExistence(timeout: 10),
            "Forgot PIN must bring the notifications step back"
        )
        app.buttons["onboarding.notifications.notNow"].tap()
        XCTAssertTrue(app.buttons["home.receive"].waitForExistence(timeout: 20))
    }

    private func enterPin(in app: XCUIApplication) {
        for digit in Self.pin {
            app.buttons["pin.key.\(digit)"].firstMatch.tap()
        }
    }

    /// The whole screen, system sheets included.
    private func captureScreen(named name: String) {
        let screenshot = XCUIScreen.main.screenshot()
        let attachment = XCTAttachment(screenshot: screenshot)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        let url = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("\(name).png")
        try? screenshot.pngRepresentation.write(to: url)
        print("SCREENSHOT \(name): \(url.path)")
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
