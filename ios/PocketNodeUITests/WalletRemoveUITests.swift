import XCTest

/// Removing a wallet end to end on the simulator, offline. A first wallet is
/// imported from the public test key and a second one is created; nothing
/// here touches a funded key.
@MainActor
final class WalletRemoveUITests: XCTestCase {
    private static let firstKeyHex = "b217d9a18ff657c99872cc11a2fa2aa3e970cef8c6faa7d6e424bf057cb3707b"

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

    // MARK: - Tests

    /// A wallet that is not active and was never backed up: the warning and
    /// "Back up first" show; removing it goes through the PIN, and the list
    /// has one wallet left.
    func testRemovingANonActiveWalletWithTheBackupWarning() throws {
        let app = launchWithFirstWallet()
        createWallet(app, name: "Fresh")
        // Back to the first wallet, so "Fresh" is not active.
        switchTo(app, containing: "Imported Wallet")

        openWallets(app)
        openDetail(app, containing: "Fresh")
        let remove = app.buttons["walletDetail.remove"]
        XCTAssertTrue(remove.waitForExistence(timeout: 10))
        remove.tap()

        XCTAssertTrue(anyElement(app, "removeWallet.root").waitForExistence(timeout: 10))
        XCTAssertEqual(app.staticTexts["removeWallet.title"].label, "Remove \u{201C}Fresh\u{201D} from this iPhone?")
        XCTAssertTrue(app.staticTexts["removeWallet.notBackedUp"].exists)
        XCTAssertTrue(app.buttons["removeWallet.backUpFirst"].exists)
        XCTAssertFalse(app.staticTexts["removeWallet.active"].exists, "it is not the active wallet")
        capture(app, named: "83-remove-not-backed-up")

        app.buttons["removeWallet.confirm"].firstMatch.tap()
        enterPin(app)

        XCTAssertTrue(anyElement(app, "wallets.root").waitForExistence(timeout: 30), "back on the Wallets list")
        XCTAssertTrue(
            app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.row.' AND label CONTAINS 'Fresh'")).firstMatch
                .waitForNonExistence(timeout: 20),
            "the wallet is gone from the list"
        )
        XCTAssertEqual(
            app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.row.'")).count, 1,
            "one wallet left"
        )
        capture(app, named: "83-remove-non-active-done")
    }

    /// The active wallet: the sheet names the wallet Pocket Node switches to,
    /// and Home lands on it.
    func testRemovingTheActiveWalletLandsOnTheNext() throws {
        let app = launchWithFirstWallet()
        createWallet(app, name: "Fresh")
        XCTAssertEqual(homeName(app), "Fresh")

        openWallets(app)
        openDetail(app, containing: "Fresh")
        app.buttons["walletDetail.remove"].firstMatch.tap()

        XCTAssertTrue(anyElement(app, "removeWallet.root").waitForExistence(timeout: 10))
        let active = app.staticTexts["removeWallet.active"]
        XCTAssertTrue(active.waitForExistence(timeout: 10))
        XCTAssertEqual(active.label, "Pocket Node will switch to \u{201C}Imported Wallet\u{201D}.")
        capture(app, named: "83-remove-active-dialog")

        app.buttons["removeWallet.confirm"].firstMatch.tap()
        enterPin(app)

        XCTAssertTrue(anyElement(app, "root.walletChip").waitForExistence(timeout: 30))
        XCTAssertEqual(homeName(app), "Imported Wallet")
        capture(app, named: "83-remove-active-done")
    }

    /// The only wallet cannot be removed here; the words point to Forgot PIN.
    func testRemovingTheLastWalletShowsTheForgotPinCopy() throws {
        let app = launchWithFirstWallet()

        openWallets(app)
        openDetail(app, containing: "Imported Wallet")
        app.buttons["walletDetail.remove"].firstMatch.tap()

        let blocked = app.staticTexts["removeWallet.blocked"]
        XCTAssertTrue(blocked.waitForExistence(timeout: 10))
        XCTAssertEqual(
            blocked.label,
            "This is the only wallet on this iPhone. To remove it, lock Pocket Node and use Forgot PIN to erase this iPhone's wallets."
        )
        XCTAssertFalse(app.buttons["removeWallet.confirm"].exists, "no remove button for the last wallet")
        capture(app, named: "83-remove-last-wallet")
        app.buttons["removeWallet.close"].firstMatch.tap()
        XCTAssertTrue(anyElement(app, "walletDetail.root").waitForExistence(timeout: 10))
    }

    // MARK: - Steps

    private func launchWithFirstWallet() -> XCUIApplication {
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
        keyField.typeText(Self.firstKeyHex)
        app.buttons["import.submit"].firstMatch.tap()
        for title in ["Create PIN", "Confirm PIN"] {
            XCTAssertTrue(app.staticTexts[title].waitForExistence(timeout: 10))
            for digit in "123456" { app.buttons["pin.key.\(digit)"].firstMatch.tap() }
        }
        let skipBiometrics = app.buttons["pinSetup.skipBiometrics"]
        if skipBiometrics.waitForExistence(timeout: 5) { skipBiometrics.tap() }
        M3UITest.skipNotificationsStep(in: app)
        XCTAssertTrue(anyElement(app, "root.walletChip").waitForExistence(timeout: 30))
        return app
    }

    /// Wallets, add, create a new phrase wallet under `name`. It becomes
    /// active and opens its backup; leaving the backup keeps it unbacked up.
    private func createWallet(_ app: XCUIApplication, name: String) {
        openWallets(app)
        app.buttons["wallets.add"].firstMatch.tap()
        XCTAssertTrue(app.buttons["addWallet.new"].waitForExistence(timeout: 10))
        app.buttons["addWallet.new"].firstMatch.tap()
        let field = app.textFields["create.name"]
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        field.typeText(name)
        app.buttons["create.submit"].firstMatch.tap()
        XCTAssertTrue(anyElement(app, "backup.root").waitForExistence(timeout: 30))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertEqual(homeName(app), name)
    }

    private func switchTo(_ app: XCUIApplication, containing name: String) {
        anyElement(app, "root.walletChip").firstMatch.tap()
        XCTAssertTrue(anyElement(app, "switcher.root").waitForExistence(timeout: 10))
        let row = app.buttons.matching(
            NSPredicate(format: "identifier BEGINSWITH 'switcher.row.' AND label CONTAINS %@", name)
        ).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        row.tap()
        XCTAssertEqual(homeName(app), name)
    }

    private func openWallets(_ app: XCUIApplication) {
        anyElement(app, "root.walletChip").firstMatch.tap()
        let manage = app.buttons["switcher.manage"]
        XCTAssertTrue(manage.waitForExistence(timeout: 10))
        manage.tap()
        XCTAssertTrue(anyElement(app, "wallets.root").waitForExistence(timeout: 10))
    }

    private func openDetail(_ app: XCUIApplication, containing name: String) {
        let row = app.buttons.matching(
            NSPredicate(format: "identifier BEGINSWITH 'wallets.row.' AND label CONTAINS %@", name)
        ).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 10), "no row for \(name)")
        row.tap()
        XCTAssertTrue(anyElement(app, "walletDetail.root").waitForExistence(timeout: 10))
    }

    /// The PIN prompt the removal asks for after the confirm tap.
    private func enterPin(_ app: XCUIApplication) {
        let one = app.buttons["pin.key.1"].firstMatch
        XCTAssertTrue(one.waitForExistence(timeout: 15), "the removal asks for the PIN")
        for digit in "123456" { app.buttons["pin.key.\(digit)"].firstMatch.tap() }
    }

    private func anyElement(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func homeName(_ app: XCUIApplication) -> String {
        let name = app.staticTexts["home.walletName"]
        XCTAssertTrue(name.waitForExistence(timeout: 20))
        return name.label
    }

    private func capture(_ app: XCUIApplication, named name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
