import XCTest

/// The debug-only "Add test wallet" row (`POCKETNODE_ALLOW_ADD_WALLET=1`):
/// a second wallet is added beside the first, which stays active, and a
/// second tap is refused as a duplicate. Offline.
@MainActor
final class DebugAddWalletUITests: XCTestCase {
    private static let testPrivateKeyHex = "b217d9a18ff657c99872cc11a2fa2aa3e970cef8c6faa7d6e424bf057cb3707b"
    private static let testTestnetAddress = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn"

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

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

    func testTheDebugRowAddsANonActiveSecondWallet() throws {
        let app = XCUIApplication()
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        app.launchEnvironment["POCKETNODE_RESET_STATE"] = "1"
        app.launchEnvironment["POCKETNODE_NETWORK"] = "testnet"
        app.launchEnvironment["POCKETNODE_ALLOW_ADD_WALLET"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        app.launch()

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
        for title in ["Create PIN", "Confirm PIN"] {
            XCTAssertTrue(app.staticTexts[title].waitForExistence(timeout: 10))
            for digit in "123456" { app.buttons["pin.key.\(digit)"].firstMatch.tap() }
        }
        let skipBiometrics = app.buttons["pinSetup.skipBiometrics"]
        if skipBiometrics.waitForExistence(timeout: 5) { skipBiometrics.tap() }
        M3UITest.skipNotificationsStep(in: app)
        XCTAssertTrue(app.buttons["root.settings"].waitForExistence(timeout: 20))

        app.buttons["root.settings"].firstMatch.tap()
        let add = app.buttons["settings.debugAddWallet"]
        M3UITest.scrollUp(to: add, in: app)
        XCTAssertTrue(add.waitForExistence(timeout: 10))
        add.tap()
        let result = app.staticTexts["settings.debugAddWalletResult"]
        XCTAssertTrue(M3UITest.waitForRowBelow(result, in: app))
        XCTAssertEqual(result.label, "Added Test wallet 2 (not active)")
        capture(app, named: "82-debug-add-wallet-added")

        // The same phrase again is a duplicate, by address.
        add.tap()
        let refused = NSPredicate(format: "label BEGINSWITH %@", "Not added: walletAlreadyImported")
        expectation(for: refused, evaluatedWith: result)
        waitForExpectations(timeout: 30)
        capture(app, named: "82-debug-add-wallet-duplicate")

        // Home still shows the first wallet: it stayed active.
        app.navigationBars.buttons.element(boundBy: 0).tap()
        let address = app.staticTexts["home.address"]
        XCTAssertTrue(address.waitForExistence(timeout: 10))
        capture(app, named: "82-debug-add-wallet-home")
        XCTAssertTrue(
            address.label.hasSuffix(String(Self.testTestnetAddress.suffix(6))),
            "the first wallet is still the active one: \(address.label)"
        )
    }

    private func capture(_ app: XCUIApplication, named name: String) {
        let screenshot = app.screenshot()
        let attachment = XCTAttachment(screenshot: screenshot)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
