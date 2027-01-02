import XCTest

/// Settings laid out like Android's: the sections, the two web pages opened
/// in the in-app Safari view, Sync options reaching the Home sync sheet, and
/// Node Status naming the network the node runs on. Offline.
@MainActor
final class SettingsUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    /// Home first, so the sync layer exists and the Sync options row is shown.
    private func openSettings(_ app: XCUIApplication) {
        XCTAssertTrue(app.buttons["home.syncChooseButton"].waitForExistence(timeout: 30), "Home never came up")
        app.buttons["root.settings"].tap()
        XCTAssertTrue(app.otherElements["settings.root"].waitForExistence(timeout: 10) || app.collectionViews["settings.root"].exists)
    }

    /// Scrolls the list until `element` is on screen.
    private func reveal(_ element: XCUIElement, in app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        var swipes = 0
        while !(element.exists && element.isHittable) && swipes < 8 {
            app.swipeUp()
            swipes += 1
        }
        // The list unloads rows that scrolled away, so a row above the
        // current position is found by scrolling back up.
        swipes = 0
        while !(element.exists && element.isHittable) && swipes < 12 {
            app.swipeDown()
            swipes += 1
        }
        XCTAssertTrue(element.exists, "\(element) is not in Settings", file: file, line: line)
    }

    func testEverySectionAndRowIsThere() throws {
        let app = M3UITest.launch()
        openSettings(app)

        for header in ["Security", "Wallet", "Sync & network", "Privacy & services", "Help & about"] {
            let text = app.staticTexts.matching(NSPredicate(format: "label ==[c] %@", header)).firstMatch
            reveal(text, in: app)
        }
        reveal(app.staticTexts["settings.passcodeWarning"].firstMatch, in: app)
        for id in [
            "settings.securityChecklist", "settings.backup", "settings.wallets", "settings.addressBook", "settings.restoreHint",
            "settings.syncOptions", "settings.network", "settings.nodeStatus", "settings.fiatPrice", "settings.faq", "settings.language",
            "settings.version", "settings.openSource", "settings.privacyPolicy",
        ] {
            reveal(app.descendants(matching: .any)[id].firstMatch, in: app)
        }

        // `LabeledContent` folds its value into the row, which reads back as
        // "Version, 0.1.0 (1)".
        let version = app.descendants(matching: .any)["settings.version"].firstMatch
        XCTAssertNotNil(version.label.range(of: #"\d+(\.\d+)* \(\d+\)$"#, options: .regularExpression), version.label)

        // The Language row names the language in use, in that language.
        let language = app.descendants(matching: .any)["settings.language"].firstMatch
        XCTAssertTrue(language.label.contains("English"), language.label)

        // iOS offers a language per app only when the phone has two or more
        // preferred languages; with fewer, the row says what to do first.
        let phoneLanguages = Locale.preferredLanguages
        let hint = app.descendants(matching: .any)["settings.language.hint"].firstMatch
        XCTAssertEqual(hint.exists, Set(phoneLanguages).count < 2, "phone languages: \(phoneLanguages)")

        for absent in ["Theme", "Appearance", "Sync strategy", "Remove PIN"] {
            XCTAssertFalse(app.staticTexts[absent].exists, "\(absent) is not an iOS row")
        }
    }

    func testOpenSourceOpensTheInAppSafariView() throws {
        try opensSafari(row: "settings.openSource", host: "github.com")
    }

    func testPrivacyPolicyOpensTheInAppSafariView() throws {
        try opensSafari(row: "settings.privacyPolicy", host: "pocket-node.com")
    }

    private func opensSafari(row: String, host: String) throws {
        let app = M3UITest.launch()
        openSettings(app)
        let button = app.buttons[row]
        reveal(button, in: app)

        // Twice: Done has to close the view for good, and the row has to
        // open it again afterwards.
        for pass in 1...2 {
            button.tap()

            // SFSafariViewController's own chrome: its Done button and the
            // address bar naming the site. The page cannot load offline.
            let safari = app.descendants(matching: .any)["settings.safari"]
            XCTAssertTrue(safari.waitForExistence(timeout: 15), "no Safari view came up for \(row) (pass \(pass))")
            let done = app.buttons["Done"]
            XCTAssertTrue(done.waitForExistence(timeout: 15), "the Safari view has no Done (pass \(pass))")
            let address = app.descendants(matching: .any)
                .matching(NSPredicate(format: "label CONTAINS[c] %@ OR value CONTAINS[c] %@", host, host)).firstMatch
            XCTAssertTrue(address.waitForExistence(timeout: 10), "the Safari view is not showing \(host) (pass \(pass))")
            XCTAssertEqual(app.state, .runningForeground, "the page opened inside the app, not in Safari")

            // By coordinate: the Safari chrome lives in a remote view, and
            // an element tap on its Done can report success without
            // reaching it. The sheet going away is the proof.
            tapCenter(of: done, in: app)
            XCTAssertTrue(safari.waitForNonExistence(timeout: 10), "Done did not close the Safari view (pass \(pass))")
            XCTAssertTrue(button.waitForExistence(timeout: 10) && button.isHittable, "Settings is back (pass \(pass))")
        }
    }

    private func tapCenter(of element: XCUIElement, in app: XCUIApplication) {
        let frame = element.frame
        app.coordinate(withNormalizedOffset: .zero)
            .withOffset(CGVector(dx: frame.midX, dy: frame.midY))
            .tap()
    }

    func testSyncOptionsOpensTheHomeSyncSheet() throws {
        let app = M3UITest.launch()
        openSettings(app)
        let row = app.buttons["settings.syncOptions"]
        reveal(row, in: app)
        row.tap()

        for mode in ["newWallet", "recent", "custom", "fullHistory"] {
            XCTAssertTrue(
                app.buttons["syncMode.option.\(mode)"].firstMatch.waitForExistence(timeout: 10),
                "the sync sheet is missing \(mode)"
            )
        }
    }

    /// The switch only saves a choice: the restart screen names the other
    /// network, and "Stay on" comes back to Settings.
    func testSwitchingNetworkShowsTheRestartScreenAndStayComesBack() throws {
        let app = M3UITest.launch()
        openSettings(app)
        let row = app.buttons["settings.network"]
        reveal(row, in: app)
        row.tap()

        let alert = app.alerts["Switch to CKB Mainnet?"]
        XCTAssertTrue(alert.waitForExistence(timeout: 10))
        capture(app, named: "network-switch-confirm")
        // `firstMatch`: an alert button can show up twice in the tree.
        let confirm = alert.buttons["networkSwitch.confirm"].firstMatch
        XCTAssertTrue(confirm.waitForExistence(timeout: 10), app.debugDescription)
        confirm.tap()

        XCTAssertTrue(app.staticTexts["Restart to finish"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.buttons["root.settings"].exists, "nothing behind the restart screen is reachable")
        capture(app, named: "network-switch-restart")
        app.buttons["Stay on Testnet"].tap()

        XCTAssertTrue(row.waitForExistence(timeout: 10))
    }

    /// Taps the Network row and confirms the switch to `network`.
    private func confirmSwitch(to network: String, in app: XCUIApplication) {
        let row = app.buttons["settings.network"]
        reveal(row, in: app)
        row.tap()
        let alert = app.alerts["Switch to CKB \(network)?"]
        XCTAssertTrue(alert.waitForExistence(timeout: 10))
        // `firstMatch`: an alert button can show up twice in the tree.
        let confirm = alert.buttons["networkSwitch.confirm"].firstMatch
        XCTAssertTrue(confirm.waitForExistence(timeout: 10), app.debugDescription)
        confirm.tap()
    }

    /// A refusal that comes after the confirmation is put up once the
    /// confirmation has gone, and nothing is switched.
    func testARefusalAfterTheConfirmationIsShown() throws {
        let app = M3UITest.launch(extraEnvironment: ["POCKETNODE_NETWORK_SWITCH_REFUSE_ON_CONFIRM": "1"])
        openSettings(app)

        confirmSwitch(to: "Mainnet", in: app)

        let refused = app.alerts["Can't switch network yet"]
        XCTAssertTrue(refused.waitForExistence(timeout: 10), app.debugDescription)
        capture(app, named: "network-switch-refused")
        refused.buttons["OK"].firstMatch.tap()
        XCTAssertTrue(app.buttons["settings.network"].waitForExistence(timeout: 10))
        XCTAssertFalse(app.staticTexts["Restart to finish"].exists)
    }

    private func assertNodeStatusNames(_ network: String, in app: XCUIApplication) {
        let row = app.buttons["settings.nodeStatus"]
        reveal(row, in: app)
        row.tap()
        let label = app.staticTexts["nodeStatus.network"]
        XCTAssertTrue(label.waitForExistence(timeout: 10))
        XCTAssertTrue(label.label.contains(network), label.label)
        app.navigationBars.buttons.element(boundBy: 0).tap()
        XCTAssertTrue(app.buttons["settings.network"].waitForExistence(timeout: 10) || app.buttons["settings.nodeStatus"].exists)
    }

    /// Switch, close, open, and back again. The reopen keeps the saved state:
    /// no reset, and no network override to stand in for the saved choice.
    func testTheChosenNetworkIsTheOneTheNextLaunchRuns() throws {
        let app = M3UITest.launch()
        openSettings(app)
        confirmSwitch(to: "Mainnet", in: app)
        XCTAssertTrue(app.staticTexts["Restart to finish"].waitForExistence(timeout: 10))
        app.terminate()
        app.launchEnvironment["POCKETNODE_RESET_STATE"] = nil
        app.launchEnvironment["POCKETNODE_NETWORK"] = nil
        app.launch()

        openSettings(app)
        assertNodeStatusNames("Mainnet", in: app)
        confirmSwitch(to: "Testnet", in: app)
        XCTAssertTrue(app.staticTexts["Restart to finish"].waitForExistence(timeout: 10))
        app.terminate()
        app.launch()

        openSettings(app)
        assertNodeStatusNames("Testnet", in: app)
    }

    /// The row used to read "CKB Testnet" whatever the network.
    func testNodeStatusNamesMainnetOnAMainnetLaunch() throws {
        let app = M3UITest.launch(extraEnvironment: ["POCKETNODE_NETWORK": "mainnet"])
        openSettings(app)
        let row = app.buttons["settings.nodeStatus"]
        reveal(row, in: app)
        row.tap()

        let network = app.staticTexts["nodeStatus.network"]
        XCTAssertTrue(network.waitForExistence(timeout: 10))
        XCTAssertTrue(network.label.contains("Mainnet"), network.label)
        XCTAssertFalse(network.label.contains("Testnet"), network.label)
    }

    func testNodeStatusNamesTestnetOnATestnetLaunch() throws {
        let app = M3UITest.launch()
        openSettings(app)
        let row = app.buttons["settings.nodeStatus"]
        reveal(row, in: app)
        row.tap()

        let network = app.staticTexts["nodeStatus.network"]
        XCTAssertTrue(network.waitForExistence(timeout: 10))
        XCTAssertTrue(network.label.contains("Testnet"), network.label)
    }

    // MARK: - Screenshots (English and Russian)

    func testScreenshotEnglish() throws {
        try screenshots(language: "en", arguments: ["-AppleLanguages", "(en)", "-AppleLocale", "en_US"])
    }

    func testScreenshotRussian() throws {
        try screenshots(language: "ru", arguments: ["-AppleLanguages", "(ru)", "-AppleLocale", "ru_RU"])
    }

    private func screenshots(language: String, arguments: [String]) throws {
        let app = M3UITest.launch(arguments: arguments)
        openSettings(app)
        capture(app, named: "settings-\(language)-top")
        reveal(app.buttons["settings.privacyPolicy"], in: app)
        capture(app, named: "settings-\(language)-bottom")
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
