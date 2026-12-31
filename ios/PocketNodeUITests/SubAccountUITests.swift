import XCTest

/// Adding a sub-account from a wallet's recovery phrase end to end on the
/// simulator, offline. The first wallet is the public "abandon ... about"
/// test phrase; nothing here touches a funded key.
@MainActor
final class SubAccountUITests: XCTestCase {
    private static let phrase = Array(repeating: "abandon", count: 11) + ["about"]

    override func setUpWithError() throws {
        continueAfterFailure = false
        // A wallet import, an added account, its export and its removal take
        // more than the default two minutes on the CI runner while making
        // normal progress.
        executionTimeAllowance = 240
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

    /// Wallets, the parent's detail, "Add account": the account becomes the
    /// active wallet, the Home chip names the parent and the account, its
    /// detail says its parent backs it up, its restore hint export points at
    /// the parent, and removing it leaves the parent as it was.
    func testAddingRestoringPointingAndRemovingASubAccount() throws {
        let app = launchWithPhraseWallet()

        // The add options offer "Sub-account" because a phrase wallet exists.
        openWallets(app)
        app.buttons["wallets.add"].firstMatch.tap()
        XCTAssertTrue(app.buttons["addWallet.subAccount"].waitForExistence(timeout: 10))
        capture(app, named: "83-pr4-add-options")
        app.navigationBars.buttons.element(boundBy: 0).tap()

        // The parent's detail has an Accounts list with "Add account".
        openDetail(app, containing: "Imported Wallet")
        XCTAssertTrue(app.buttons["walletDetail.addAccount"].waitForExistence(timeout: 10))
        capture(app, named: "83-pr4-parent-detail-before")
        app.buttons["walletDetail.addAccount"].firstMatch.tap()

        XCTAssertTrue(anyElement(app, "addSubAccount.root").waitForExistence(timeout: 10))
        XCTAssertEqual(app.staticTexts["addSubAccount.parentName"].label, "From Imported Wallet")
        app.buttons["addSubAccount.submit"].firstMatch.tap()

        // It is the active wallet once the add finishes.
        let chip = anyElement(app, "root.walletChip")
        XCTAssertTrue(chip.waitForExistence(timeout: 60))
        XCTAssertEqual(chip.label, "Imported Wallet \u{203A} Sub-account 1")
        XCTAssertEqual(homeName(app), "Sub-account 1")
        capture(app, named: "83-pr4-home-chip-on-child")

        // Its detail: backed up by the parent, with a link.
        openWallets(app)
        openDetail(app, containing: "Sub-account 1")
        let line = app.staticTexts["walletDetail.backedUpByParent"]
        XCTAssertTrue(line.waitForExistence(timeout: 10))
        XCTAssertEqual(line.label, "Backed up by Imported Wallet's recovery phrase")
        XCTAssertTrue(app.buttons["walletDetail.parentLink"].exists)
        XCTAssertEqual(app.staticTexts["walletDetail.derivationPath"].label, "m/44'/309'/1'/0/0")
        capture(app, named: "83-pr4-child-detail")

        // The parent's detail lists the account.
        app.navigationBars.buttons.element(boundBy: 0).tap()
        openDetail(app, containing: "Imported Wallet")
        XCTAssertTrue(app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'walletDetail.account.'")).firstMatch
            .waitForExistence(timeout: 10))
        capture(app, named: "83-pr4-parent-detail-with-account")

        // The restore hint export on the account points at the parent.
        app.navigationBars.buttons.element(boundBy: 0).tap()
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertTrue(app.buttons["root.settings"].waitForExistence(timeout: 10))
        app.buttons["root.settings"].firstMatch.tap()
        let export = app.buttons["settings.restoreHint"]
        XCTAssertTrue(export.waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["settings.backup"].exists, "an account has no phrase row of its own")
        export.tap()
        let message = app.staticTexts["settings.restoreHintMessage"]
        XCTAssertTrue(message.waitForExistence(timeout: 20))
        XCTAssertEqual(
            message.label,
            "This account comes from Imported Wallet's recovery phrase. Export the restore hint from Imported Wallet instead."
        )
        capture(app, named: "83-pr4-restore-hint-on-child")
        app.navigationBars.buttons.element(boundBy: 0).tap()

        // Remove the account: the parent is listed on its own again.
        openWallets(app)
        openDetail(app, containing: "Sub-account 1")
        app.buttons["walletDetail.remove"].firstMatch.tap()
        XCTAssertTrue(anyElement(app, "removeWallet.root").waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts["removeWallet.notBackedUp"].exists, "an account needs no backup warning")
        app.buttons["removeWallet.confirm"].firstMatch.tap()
        enterPin(app)

        XCTAssertTrue(anyElement(app, "root.walletChip").waitForExistence(timeout: 30))
        XCTAssertEqual(homeName(app), "Imported Wallet")
        openWallets(app)
        XCTAssertEqual(
            app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.row.'")).count, 1,
            "one wallet left"
        )
    }

    // MARK: - Steps

    private func launchWithPhraseWallet() -> XCUIApplication {
        let app = XCUIApplication()
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        app.launchEnvironment["POCKETNODE_RESET_STATE"] = "1"
        app.launchEnvironment["POCKETNODE_NETWORK"] = "testnet"
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_EXPOSE_WORDS"] = "1"
        app.launch()

        XCTAssertTrue(app.buttons["onboarding.import"].waitForExistence(timeout: 20))
        app.buttons["onboarding.import"].firstMatch.tap()
        XCTAssertTrue(app.textFields["import.word.0"].waitForExistence(timeout: 10))
        for (index, word) in Self.phrase.enumerated() {
            let field = app.textFields["import.word.\(index)"]
            field.tap()
            field.typeText(word)
        }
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
