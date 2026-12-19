import XCTest

/// The security checklist reached from Settings and from the Home banner, on
/// the seeded wallet: a phrase wallet that is not backed up and has no PIN
/// stored (the metadata-only record `POCKETNODE_SKIP_ONBOARDING` writes), which
/// is the state where more than the backup is missing. Offline.
@MainActor
final class SecurityChecklistUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    private func checklistIsUp(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertTrue(
            app.descendants(matching: .any)["securityChecklist.root"].waitForExistence(timeout: 15),
            "the checklist did not open", file: file, line: line
        )
        let progress = app.staticTexts["securityChecklist.progress"]
        XCTAssertTrue(progress.waitForExistence(timeout: 5), file: file, line: line)
        // No PIN and no backup: nothing is done.
        XCTAssertEqual(progress.label, "0 of 2 complete", file: file, line: line)
        XCTAssertTrue(app.descendants(matching: .any)["securityChecklist.pin"].exists, file: file, line: line)
        XCTAssertTrue(app.descendants(matching: .any)["securityChecklist.phrase"].exists, file: file, line: line)
    }

    func testTheChecklistOpensFromSettings() throws {
        let app = M3UITest.launch()
        XCTAssertTrue(app.buttons["home.backupBanner"].waitForExistence(timeout: 30), "Home never came up")
        app.buttons["root.settings"].tap()

        let row = app.buttons["settings.securityChecklist"]
        XCTAssertTrue(row.waitForExistence(timeout: 10), "Settings > Security has the row")
        // With no PIN stored there is nothing to change.
        XCTAssertFalse(app.buttons["settings.changePin"].exists)
        row.tap()

        checklistIsUp(app)
        capture(app, named: "pr5-checklist-from-settings")

        // Back up opens the same backup flow the Home banner used to.
        let backUp = app.buttons["securityChecklist.phrase.action"]
        XCTAssertTrue(backUp.exists)
        backUp.tap()
        XCTAssertTrue(app.buttons["backup.reveal"].waitForExistence(timeout: 10), "Back up opens the backup flow")
    }

    func testTheChecklistOpensFromTheHomeBannerWhenMoreThanTheBackupIsMissing() throws {
        let app = M3UITest.launch()
        let banner = app.buttons["home.backupBanner"]
        XCTAssertTrue(banner.waitForExistence(timeout: 30), "Home never came up")
        capture(app, named: "pr5-home-banner-secure")
        banner.tap()

        checklistIsUp(app)
        // The banner said what is missing: more than the phrase.
        XCTAssertFalse(app.buttons["backup.reveal"].exists, "not the backup flow: the PIN is missing too")
    }

    /// The same two entry points in Russian, for the screenshots and for a
    /// layout that has to fit the longer words.
    func testTheChecklistReadsInRussian() throws {
        let app = M3UITest.launch(arguments: ["-AppleLanguages", "(ru)", "-AppleLocale", "ru_RU"])
        XCTAssertTrue(app.buttons["home.backupBanner"].waitForExistence(timeout: 30), "Home never came up")
        capture(app, named: "pr5-ru-home-banner-secure")
        app.buttons["home.backupBanner"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["securityChecklist.root"].waitForExistence(timeout: 15))
        XCTAssertTrue(app.staticTexts["Настройка защиты"].exists || app.navigationBars["Настройка защиты"].exists)
        capture(app, named: "pr5-ru-checklist")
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
