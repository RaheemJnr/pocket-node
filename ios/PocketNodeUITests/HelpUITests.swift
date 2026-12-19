import XCTest

/// The FAQ and the education sheets, offline: Settings reaches the FAQ, the
/// `?` buttons open the sheet for their topic, "Open FAQ" lands on the entry,
/// and closing a mode's help returns to the sync sheet with the choice intact.
@MainActor
final class HelpUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    private static let anchors = [
        "sync", "sync_mode", "block_height", "activity", "pending", "confirmations", "balance_delay",
        "safe_during_sync", "close_during_sync", "internet_required", "imported_funds", "notifications",
    ]

    private func element(_ id: String, in app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any)[id].firstMatch
    }

    private func waitForHome(_ app: XCUIApplication) {
        XCTAssertTrue(app.buttons["home.syncChooseButton"].waitForExistence(timeout: 30), "Home never came up")
    }

    private func reveal(_ element: XCUIElement, in app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        var swipes = 0
        while !(element.exists && element.isHittable) && swipes < 8 {
            app.swipeUp()
            swipes += 1
        }
        XCTAssertTrue(element.exists, "\(element) never came on screen", file: file, line: line)
    }

    private func attach(_ app: XCUIApplication, _ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    // MARK: - Settings > FAQ

    func testSettingsOpensTheFaqWithEveryEntryCollapsed() throws {
        let app = M3UITest.launch()
        waitForHome(app)
        app.buttons["root.settings"].tap()

        let row = app.buttons["settings.faq"]
        reveal(row, in: app)
        row.tap()

        XCTAssertTrue(element("faq.root", in: app).waitForExistence(timeout: 10), "the FAQ never opened")
        for anchor in Self.anchors {
            XCTAssertTrue(element("faq.entry.\(anchor)", in: app).exists, "no entry for \(anchor)")
            XCTAssertFalse(element("faq.body.\(anchor)", in: app).exists, "\(anchor) should start collapsed")
        }

        // Opens and closes one entry.
        let pending = app.buttons["faq.entry.pending"]
        reveal(pending, in: app)
        pending.tap()
        XCTAssertTrue(element("faq.body.pending", in: app).waitForExistence(timeout: 5))
        pending.tap()
        XCTAssertTrue(element("faq.body.pending", in: app).waitForNonExistence(timeout: 5))
    }

    // MARK: - Home sync card

    func testTheSyncCardHelpOpensItsTopicAndOpenFaqLandsOnTheEntry() throws {
        let app = M3UITest.launch()
        waitForHome(app)

        app.buttons["home.syncHelp"].tap()
        XCTAssertTrue(element("education.root", in: app).waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Why is the app syncing?"].firstMatch.exists)

        app.buttons["education.openFaq"].tap()
        XCTAssertTrue(element("faq.root", in: app).waitForExistence(timeout: 10), "Open FAQ did not reach the FAQ")
        XCTAssertTrue(element("faq.body.sync", in: app).waitForExistence(timeout: 5), "the sync entry should be open")
        XCTAssertFalse(element("faq.body.pending", in: app).exists, "only the linked entry opens")
    }

    func testGotItClosesTheSheetAndStaysOnHome() throws {
        let app = M3UITest.launch()
        waitForHome(app)

        app.buttons["home.syncHelp"].tap()
        XCTAssertTrue(element("education.root", in: app).waitForExistence(timeout: 10))
        app.buttons["education.gotIt"].tap()
        XCTAssertTrue(element("education.root", in: app).waitForNonExistence(timeout: 10))
        XCTAssertTrue(app.buttons["home.syncChooseButton"].exists)
    }

    // MARK: - Sync mode sheet

    /// The user picks All history, asks what Recent activity means, and comes
    /// back to the sheet with All history still chosen.
    func testClosingAModesHelpReturnsToTheSyncSheetWithTheChoiceIntact() throws {
        let app = M3UITest.launch()
        waitForHome(app)
        app.buttons["home.syncChooseButton"].tap()

        let full = app.buttons["syncMode.option.fullHistory"].firstMatch
        XCTAssertTrue(full.waitForExistence(timeout: 10))
        full.tap()
        XCTAssertTrue(full.isSelected, "All history should be chosen before opening help")

        app.buttons["syncMode.help.recent"].firstMatch.tap()
        XCTAssertTrue(element("education.root", in: app).waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Recent activity"].firstMatch.exists, "the sheet should explain the mode whose ? was tapped")
        app.buttons["education.gotIt"].tap()

        XCTAssertTrue(element("syncMode.root", in: app).waitForExistence(timeout: 10), "closing the help should return to the sync sheet")
        XCTAssertTrue(app.buttons["syncMode.option.fullHistory"].firstMatch.isSelected, "the chosen mode was lost")
        XCTAssertFalse(app.buttons["syncMode.option.recent"].firstMatch.isSelected)
    }

    func testTheBlockHeightFieldHasItsOwnHelp() throws {
        let app = M3UITest.launch()
        waitForHome(app)
        app.buttons["home.syncChooseButton"].tap()
        let custom = app.buttons["syncMode.option.custom"].firstMatch
        XCTAssertTrue(custom.waitForExistence(timeout: 10))
        custom.tap()

        let height = app.textFields["syncMode.customHeight"].firstMatch
        XCTAssertTrue(height.waitForExistence(timeout: 10))
        M3UITest.type("12000000", into: height)

        let help = app.buttons["syncMode.help.blockHeight"].firstMatch
        XCTAssertTrue(help.waitForExistence(timeout: 10))
        help.tap()
        XCTAssertTrue(app.staticTexts["What is a block height?"].firstMatch.waitForExistence(timeout: 10))
        app.buttons["education.gotIt"].tap()

        XCTAssertTrue(app.textFields["syncMode.customHeight"].firstMatch.waitForExistence(timeout: 10))
        XCTAssertEqual(app.textFields["syncMode.customHeight"].firstMatch.value as? String, "12000000", "the typed height was lost")
    }

    func testOpenFaqFromAModesHelpClosesTheSheetAndOpensTheSharedEntry() throws {
        let app = M3UITest.launch()
        waitForHome(app)
        app.buttons["home.syncChooseButton"].tap()
        app.buttons["syncMode.help.custom"].firstMatch.tap()
        XCTAssertTrue(element("education.root", in: app).waitForExistence(timeout: 10))
        app.buttons["education.openFaq"].tap()

        XCTAssertTrue(element("faq.root", in: app).waitForExistence(timeout: 10))
        XCTAssertTrue(element("faq.body.sync_mode", in: app).waitForExistence(timeout: 5), "the four modes share the sync_mode entry")
        XCTAssertFalse(element("syncMode.root", in: app).exists, "the sync sheet should be closed")
    }

    // MARK: - Activity

    func testActivityHelpOpensTheTransactionsTopic() throws {
        let app = M3UITest.launch(route: "activity")
        let help = app.buttons["activity.help"]
        XCTAssertTrue(help.waitForExistence(timeout: 30))
        help.tap()
        XCTAssertTrue(element("education.root", in: app).waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["About transactions"].firstMatch.exists)
        app.buttons["education.openFaq"].tap()
        XCTAssertTrue(element("faq.body.activity", in: app).waitForExistence(timeout: 10), "the activity entry should be open")
    }

    // MARK: - Screenshots: English and Russian

    func testScreenshotsEnglish() throws {
        try shootFlow(language: nil, prefix: "en")
    }

    func testScreenshotsRussian() throws {
        try shootFlow(language: "ru", prefix: "ru")
    }

    func testScreenshotsSpanish() throws {
        try shootFlow(language: "es", prefix: "es")
    }

    func testScreenshotsChinese() throws {
        try shootFlow(language: "zh-Hans", prefix: "zh-Hans")
    }

    /// The sync sheet with its `?` buttons, the block height help, and the
    /// Activity toolbar with the help and export items side by side.
    func testScreenshotsSyncSheetAndActivityToolbar() throws {
        let app = M3UITest.launch()
        waitForHome(app)
        app.buttons["home.syncChooseButton"].tap()
        XCTAssertTrue(app.buttons["syncMode.help.recent"].firstMatch.waitForExistence(timeout: 10))
        attach(app, "en-sync-sheet-help-buttons")
        let custom = app.buttons["syncMode.option.custom"].firstMatch
        custom.tap()
        let help = app.buttons["syncMode.help.blockHeight"].firstMatch
        XCTAssertTrue(help.waitForExistence(timeout: 10))
        help.tap()
        XCTAssertTrue(element("education.root", in: app).waitForExistence(timeout: 10))
        attach(app, "en-education-block-height")

        let activity = M3UITest.launch(route: "activity")
        XCTAssertTrue(activity.buttons["activity.help"].waitForExistence(timeout: 30))
        XCTAssertTrue(activity.buttons["activity.export"].exists, "the export item should still be beside the help item")
        attach(activity, "en-activity-toolbar")
    }

    /// An entry below the fold still scrolls into view at the largest text
    /// size (the Activity help links to the fourth entry, which that size
    /// pushes off screen).
    func testALowerAnchorIsScrolledIntoViewAtTheLargestTextSize() throws {
        let app = M3UITest.launch(route: "activity", arguments: [
            "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL",
        ])
        let help = app.buttons["activity.help"]
        XCTAssertTrue(help.waitForExistence(timeout: 30))
        help.tap()
        let openFaq = app.buttons["education.openFaq"]
        XCTAssertTrue(openFaq.waitForExistence(timeout: 10))
        reveal(openFaq, in: app)
        openFaq.tap()
        XCTAssertTrue(element("faq.body.activity", in: app).waitForExistence(timeout: 10))
        let entry = app.buttons["faq.entry.activity"]
        XCTAssertTrue(entry.waitForExistence(timeout: 5))
        XCTAssertTrue(entry.isHittable, "the linked entry should be scrolled into view")
        attach(app, "dynamic-type-faq-activity")
    }

    private func shootFlow(language: String?, prefix: String) throws {
        let locales = ["es": "es_ES", "ru": "ru_RU", "zh-Hans": "zh_CN"]
        let arguments = language.map { ["-AppleLanguages", "(\($0))", "-AppleLocale", locales[$0] ?? $0] } ?? []
        let app = M3UITest.launch(arguments: arguments)
        waitForHome(app)

        app.buttons["home.syncHelp"].tap()
        XCTAssertTrue(element("education.root", in: app).waitForExistence(timeout: 10))
        attach(app, "\(prefix)-education-sync")
        app.buttons["education.openFaq"].tap()
        XCTAssertTrue(element("faq.body.sync", in: app).waitForExistence(timeout: 10))
        // Let the scroll to the entry settle.
        _ = element("faq.body.sync", in: app).waitForExistence(timeout: 2)
        attach(app, "\(prefix)-faq-sync-open")
    }

    // MARK: - Dynamic Type

    /// Accessibility text size: the education sheet's text and buttons and a
    /// long FAQ answer must stay reachable, not clipped.
    func testLargestTextSizeKeepsTheSheetAndTheFaqReadable() throws {
        let app = M3UITest.launch(arguments: [
            "-UIPreferredContentSizeCategoryName", "UICTContentSizeCategoryAccessibilityXXXL",
        ])
        waitForHome(app)

        let help = app.buttons["home.syncHelp"]
        reveal(help, in: app)
        help.tap()
        XCTAssertTrue(element("education.root", in: app).waitForExistence(timeout: 10))
        // Before any scrolling, so the shot shows the title is not clipped.
        XCTAssertTrue(app.staticTexts["education.title"].firstMatch.waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["education.title"].firstMatch.isHittable, "the title should be on screen at the largest text size")
        attach(app, "dynamic-type-education")
        let gotIt = app.buttons["education.gotIt"]
        XCTAssertTrue(gotIt.waitForExistence(timeout: 10))
        reveal(gotIt, in: app)
        XCTAssertTrue(gotIt.isHittable, "Got it should be reachable at the largest text size")

        let openFaq = app.buttons["education.openFaq"]
        reveal(openFaq, in: app)
        openFaq.tap()
        XCTAssertTrue(element("faq.body.sync", in: app).waitForExistence(timeout: 10))
        _ = element("faq.body.sync", in: app).waitForExistence(timeout: 2)
        attach(app, "dynamic-type-faq")
    }
}
