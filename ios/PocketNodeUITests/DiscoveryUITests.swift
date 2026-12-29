import XCTest

/// Account discovery end to end on the simulator, offline: import the public
/// "abandon ... about" phrase (which records its ten account slots), mark two
/// of them found as the light client would after scanning real history, then
/// the Wallets screen's banner, "Restore", and the accounts listed afterwards
/// as non-active wallets. Nothing here touches a funded key.
@MainActor
final class DiscoveryUITests: XCTestCase {
    private static let phrase = Array(repeating: "abandon", count: 11) + ["about"]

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

    func testFoundAccountsShowABannerAndRestoreListsThemNonActive() throws {
        let app = launchWithPhraseWallet()

        openWallets(app)
        let title = app.staticTexts.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.discovery.title.'")).firstMatch
        XCTAssertTrue(title.waitForExistence(timeout: 20), "the banner for the found accounts")
        XCTAssertEqual(title.label, "Found 2 accounts with past activity in Imported Wallet")
        let restore = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.discovery.restore.'")).firstMatch
        XCTAssertTrue(restore.exists)
        XCTAssertEqual(restore.label, "Restore")
        XCTAssertEqual(rowCount(app), 1, "only the imported wallet is listed before the restore")
        capture(app, named: "83-pr5-banner")

        restore.tap()
        // Held by POCKETNODE_UITEST_RESTORE_DELAY_MS so the state can be seen.
        XCTAssertTrue(
            app.buttons.matching(NSPredicate(format: "label == 'Restoring...'")).firstMatch.waitForExistence(timeout: 5),
            "the button reads Restoring... while it runs"
        )
        capture(app, named: "83-pr5-restoring")

        // The two accounts are listed, the banner is gone, and nothing opened.
        let deadline = Date().addingTimeInterval(30)
        while rowCount(app) < 3, Date() < deadline { _ = app.buttons["wallets.add"].waitForExistence(timeout: 0.5) }
        XCTAssertEqual(rowCount(app), 3, "the wallet and its two accounts")
        XCTAssertFalse(
            app.staticTexts.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.discovery.title.'")).firstMatch.exists,
            "the banner subtracts the accounts that are listed now"
        )
        let names = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.row.'"))
            .allElementsBoundByIndex.map(\.label)
        XCTAssertTrue(names.contains { $0.contains("Sub-account 1") }, "\(names)")
        XCTAssertTrue(names.contains { $0.contains("Sub-account 2") }, "\(names)")
        XCTAssertFalse(names.contains { $0.contains("\u{203A}") }, "an account row shows only its own name: \(names)")
        XCTAssertEqual(
            app.staticTexts.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.active.'")).count, 1,
            "only the first wallet is still the active one"
        )
        XCTAssertEqual(
            app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.open.'")).count, 2,
            "both restored accounts offer Open, so neither is active"
        )
        capture(app, named: "83-pr5-accounts-listed")
    }

    // MARK: - Steps

    private func launchWithPhraseWallet() -> XCUIApplication {
        let app = XCUIApplication()
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        app.launchEnvironment["POCKETNODE_RESET_STATE"] = "1"
        app.launchEnvironment["POCKETNODE_NETWORK"] = "testnet"
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_EXPOSE_WORDS"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_FOUND_CANDIDATES"] = "1,2"
        app.launchEnvironment["POCKETNODE_UITEST_RESTORE_DELAY_MS"] = "2500"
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

    private func rowCount(_ app: XCUIApplication) -> Int {
        app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH 'wallets.row.'")).count
    }

    private func anyElement(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: identifier).firstMatch
    }

    private func capture(_ app: XCUIApplication, named name: String) {
        let attachment = XCTAttachment(screenshot: app.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}
