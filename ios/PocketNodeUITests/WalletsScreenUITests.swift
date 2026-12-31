import XCTest

/// The Wallets screen end to end on the simulator, offline: the Home chip and
/// its switcher, rename, adding a created and an imported wallet, and the
/// found-keys row. A first wallet is imported through onboarding from the
/// public "abandon ... about" test key; nothing here touches a funded key.
@MainActor
final class WalletsScreenUITests: XCTestCase {
    private static let firstKeyHex = "b217d9a18ff657c99872cc11a2fa2aa3e970cef8c6faa7d6e424bf057cb3707b"
    private static let secondKeyHex = String(repeating: "1", count: 64)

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

    func testTheChipSwitchesWalletsAndHomeShowsTheNewNameWithNoStaleBalance() throws {
        let app = launchWithFirstWallet()

        addWalletByPrivateKey(app, hex: Self.secondKeyHex, name: "Second")
        // An imported wallet is active now and asks for its sync choice.
        XCTAssertTrue(anyElement(app, "syncMode.root").waitForExistence(timeout: 30), "the sync sheet opens for an import")
        capture(app, named: "83-add-import-sync-sheet")
        app.buttons["syncMode.cancel"].firstMatch.tap()
        XCTAssertEqual(homeName(app), "Second")
        XCTAssertTrue(["Reading your balance", "0.00 CKB"].contains(app.staticTexts["home.balance"].label), "no balance carried over")
        capture(app, named: "83-home-chip")

        anyElement(app, "root.walletChip").firstMatch.tap()
        XCTAssertTrue(anyElement(app, "switcher.root").waitForExistence(timeout: 10))
        capture(app, named: "83-switcher-sheet")
        switcherRow(app, containing: "Imported Wallet").tap()

        XCTAssertTrue(anyElement(app, "root.walletChip").waitForExistence(timeout: 20))
        XCTAssertEqual(homeName(app), "Imported Wallet")
        XCTAssertTrue(["Reading your balance", "0.00 CKB"].contains(app.staticTexts["home.balance"].label), "the other wallet's balance is not shown")
    }

    func testRenameFromTheDetailChangesTheNameOnHome() throws {
        let app = launchWithFirstWallet()

        openWallets(app)
        capture(app, named: "83-wallets-list")
        let row = app.buttons.matching(
            NSPredicate(format: "identifier BEGINSWITH 'wallets.row.' AND label CONTAINS 'Imported Wallet'")
        ).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 10))
        row.tap()
        capture(app, named: "83-wallet-detail")

        let field = app.textFields["walletDetail.nameField"]
        XCTAssertTrue(field.waitForExistence(timeout: 10))
        field.tap()
        field.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: "Imported Wallet".count))
        field.typeText("Savings")
        capture(app, named: "83-wallet-rename")
        app.buttons["walletDetail.save"].firstMatch.tap()

        // Back to Home: the name and the chip carry the new name.
        XCTAssertTrue(app.navigationBars["Savings"].waitForExistence(timeout: 10))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertEqual(homeName(app), "Savings")
    }

    func testAddingACreatedWalletMakesItActiveAndOpensItsBackup() throws {
        let app = launchWithFirstWallet()

        openWallets(app)
        app.buttons["wallets.add"].firstMatch.tap()
        XCTAssertTrue(app.buttons["addWallet.new"].waitForExistence(timeout: 10))
        capture(app, named: "83-add-options")
        app.buttons["addWallet.new"].firstMatch.tap()
        let name = app.textFields["create.name"]
        XCTAssertTrue(name.waitForExistence(timeout: 10))
        name.tap()
        name.typeText("Fresh")
        app.buttons["create.submit"].firstMatch.tap()

        // Active, and on its recovery phrase backup behind the gate.
        XCTAssertTrue(anyElement(app, "backup.root").waitForExistence(timeout: 30))
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertEqual(homeName(app), "Fresh")
        XCTAssertTrue(app.buttons["home.backupBanner"].waitForExistence(timeout: 10), "leaving Backup early keeps the nag")
    }

    func testATypedNameIsRequiredAndTheDuplicateIsRefused() throws {
        let app = launchWithFirstWallet()

        openWallets(app)
        app.buttons["wallets.add"].firstMatch.tap()
        app.buttons["addWallet.key"].firstMatch.tap()
        let key = app.textFields["import.privateKey"]
        XCTAssertTrue(key.waitForExistence(timeout: 10))
        key.tap()
        key.typeText(Self.secondKeyHex)
        app.buttons["import.submit"].firstMatch.tap()
        XCTAssertEqual(errorText(app), "Enter a wallet name")

        let name = app.textFields["import.name"]
        name.tap()
        name.typeText("imported wallet")
        app.buttons["import.submit"].firstMatch.tap()
        XCTAssertEqual(errorText(app), "A wallet with this name already exists.")
    }

    func testAFoundKeysRowOffersBringBack() throws {
        let app = launchWithFirstWallet()

        app.buttons["root.settings"].firstMatch.tap()
        let store = app.buttons["settings.debugStoreUnlistedKeys"]
        M3UITest.scrollUp(to: store, in: app)
        XCTAssertTrue(store.waitForExistence(timeout: 10))
        store.tap()
        XCTAssertTrue(M3UITest.waitForRowBelow(app.staticTexts["settings.debugStoreUnlistedKeysResult"], in: app))

        // The list is taller than the screen since Settings gained Android's
        // sections: back up to the Wallets row, which the swipe scrolled away.
        let wallets = app.buttons["settings.wallets"].firstMatch
        for _ in 0..<6 where !(wallets.exists && wallets.isHittable) { app.swipeDown() }
        wallets.tap()
        let found = app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.found.'")).firstMatch
        XCTAssertTrue(found.waitForExistence(timeout: 20), "keys with no record are offered")
        XCTAssertTrue(app.staticTexts["Wallets found on this iPhone"].exists)
        capture(app, named: "83-wallets-found")

        let bring = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.bringBack.'")).firstMatch
        bring.tap()
        XCTAssertTrue(
            app.staticTexts.matching(NSPredicate(format: "label == 'My Wallet'")).firstMatch.waitForExistence(timeout: 30),
            "listed again under the default name"
        )
        XCTAssertFalse(found.waitForExistence(timeout: 3), "no longer offered")
    }

    // MARK: - Steps

    /// A fresh device with one wallet imported from a public test key and a
    /// PIN set, on Home.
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

    /// Home's chip, the switcher's "Manage".
    private func openWallets(_ app: XCUIApplication) {
        anyElement(app, "root.walletChip").firstMatch.tap()
        let manage = app.buttons["switcher.manage"]
        XCTAssertTrue(manage.waitForExistence(timeout: 10))
        manage.tap()
        XCTAssertTrue(anyElement(app, "wallets.root").waitForExistence(timeout: 10))
    }

    /// Wallets, add, import a private key under `name`.
    private func addWalletByPrivateKey(_ app: XCUIApplication, hex: String, name: String) {
        openWallets(app)
        app.buttons["wallets.add"].firstMatch.tap()
        let option = app.buttons["addWallet.key"]
        XCTAssertTrue(option.waitForExistence(timeout: 10))
        option.tap()
        let key = app.textFields["import.privateKey"]
        XCTAssertTrue(key.waitForExistence(timeout: 10))
        key.tap()
        key.typeText(hex)
        let nameField = app.textFields["import.name"]
        nameField.tap()
        nameField.typeText(name)
        app.buttons["import.submit"].firstMatch.tap()
    }

    private func switcherRow(_ app: XCUIApplication, containing name: String) -> XCUIElement {
        let row = app.buttons.matching(
            NSPredicate(format: "identifier BEGINSWITH 'switcher.row.' AND label CONTAINS %@", name)
        ).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 10), "no switcher row for \(name)")
        return row
    }

    private func anyElement(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func homeName(_ app: XCUIApplication) -> String {
        let name = app.staticTexts["home.walletName"]
        XCTAssertTrue(name.waitForExistence(timeout: 20))
        return name.label
    }

    private func errorText(_ app: XCUIApplication) -> String {
        let error = app.staticTexts["onboarding.error"].firstMatch
        XCTAssertTrue(error.waitForExistence(timeout: 20))
        return error.label
    }

    private func capture(_ app: XCUIApplication, named name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
