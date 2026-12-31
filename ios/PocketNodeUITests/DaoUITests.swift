import XCTest

/// The Nervos DAO screen against the DEBUG fixture feed (`POCKETNODE_DAO_FIXTURE`):
/// one position in each state, beside the seeded wallet, which has no keys. So
/// nothing here can sign; what it covers is that Home reaches the screen, that
/// each row offers exactly the action the guards allow, and that the sheets
/// open and cancel without sending anything.
@MainActor
final class DaoUITests: XCTestCase {

    override func setUp() async throws {
        continueAfterFailure = false
    }

    private func launch(route: String? = nil, checking: Bool = false) -> XCUIApplication {
        let app = XCUIApplication()
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        app.launchEnvironment["POCKETNODE_RESET_STATE"] = "1"
        app.launchEnvironment["POCKETNODE_SKIP_ONBOARDING"] = "1"
        app.launchEnvironment["POCKETNODE_NETWORK"] = "testnet"
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_EXPOSE_WORDS"] = "1"
        app.launchEnvironment["POCKETNODE_DAO_FIXTURE"] = "1"
        if checking { app.launchEnvironment["POCKETNODE_DAO_FIXTURE_CHECKING"] = "1" }
        if let route { app.launchEnvironment["POCKETNODE_START_ROUTE"] = route }
        app.launch()
        return app
    }

    /// The fixture's outpoint keys, as `normalizedOutPointKey` writes them.
    private func key(_ byte: String) -> String { "0x" + String(repeating: byte, count: 32) + ":0" }

    private func elements(_ app: XCUIApplication, prefix: String) -> XCUIElementQuery {
        app.descendants(matching: .any).matching(NSPredicate(format: "identifier BEGINSWITH %@", prefix))
    }

    /// Waits a few seconds for the fixture's call count to move and fails if
    /// it does. In fixture mode a confirm does reach the feed (see
    /// ``testConfirmingAWithdrawReachesTheFixtureFeed``), so this can fail.
    private func assertNothingReachesTheFeed(_ app: XCUIApplication, file: StaticString = #filePath, line: UInt = #line) {
        let calls = app.staticTexts["dao.fixtureCalls"]
        XCTAssertTrue(calls.waitForExistence(timeout: 10), file: file, line: line)
        let moved = XCTWaiter().wait(
            for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "label != '0'"), object: calls)],
            timeout: 4
        )
        XCTAssertEqual(moved, .timedOut, "an operation reached the fixture feed", file: file, line: line)
    }

    private func attach(_ app: XCUIApplication, _ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    func testHomeStakeReachesTheDaoScreen() {
        let app = launch()
        let stake = app.buttons["home.stake"]
        XCTAssertTrue(stake.waitForExistence(timeout: 30), "Home never came up")
        attach(app, "home-with-stake")
        stake.tap()
        XCTAssertTrue(app.descendants(matching: .any)["dao.root"].waitForExistence(timeout: 15))
        XCTAssertTrue(app.navigationBars["Nervos DAO"].exists)
    }

    func testEachRowOffersOnlyTheActionItsStateAllows() {
        let app = launch(route: "dao")
        XCTAssertTrue(app.descendants(matching: .any)[ "dao.row.\(key("a1"))"].waitForExistence(timeout: 30))
        attach(app, "dao-fixture-list")

        XCTAssertTrue(app.buttons["dao.withdraw.\(key("a1"))"].exists, "a DEPOSITED row offers Withdraw")
        XCTAssertFalse(app.buttons["dao.withdraw.\(key("a4"))"].exists, "a WITHDRAWING row offers nothing")

        // Scroll the rest into the tree.
        app.swipeUp()
        app.swipeUp()
        XCTAssertTrue(app.buttons["dao.unlock.\(key("a3"))"].exists, "the UNLOCKABLE row offers Unlock")
        XCTAssertEqual(elements(app, prefix: "dao.unlock.").count, 1, "only the UNLOCKABLE row offers Unlock")
        XCTAssertFalse(app.buttons["dao.withdraw.\(key("a5"))"].exists, "outside the window: no action")
        XCTAssertFalse(app.buttons["dao.withdraw.\(key("a6"))"].exists, "awaiting the index: no action")
        XCTAssertEqual(elements(app, prefix: "dao.withdraw.").count, 1)
        XCTAssertTrue(app.descendants(matching: .any)["dao.row.\(key("a6"))"].exists)
    }

    func testSavedPositionsListGreyedUnderCheckingWithNoAction() {
        let app = launch(route: "dao", checking: true)
        XCTAssertTrue(app.descendants(matching: .any)["dao.banner.checking"].waitForExistence(timeout: 30))
        XCTAssertTrue(app.staticTexts["Checking with the network"].exists)
        XCTAssertTrue(app.descendants(matching: .any)["dao.row.\(key("a1"))"].waitForExistence(timeout: 10))
        attach(app, "dao-checking-saved-positions")

        XCTAssertEqual(elements(app, prefix: "dao.withdraw.").count, 0, "no Withdraw on a saved row")
        XCTAssertEqual(elements(app, prefix: "dao.unlock.").count, 0, "no Unlock on a saved row")
        XCTAssertFalse(app.buttons["dao.deposit"].isEnabled, "no new deposit before the check ends")
    }

    func testWithdrawOpensItsReviewAndCancelSendsNothing() {
        let app = launch(route: "dao")
        let withdraw = app.buttons["dao.withdraw.\(key("a1"))"]
        XCTAssertTrue(withdraw.waitForExistence(timeout: 30))
        withdraw.tap()

        XCTAssertTrue(app.descendants(matching: .any)["dao.review.sheet"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Withdraw from DAO"].exists)
        XCTAssertTrue(app.staticTexts["dao.review.fee"].exists)
        attach(app, "dao-review-withdraw")
        app.buttons["dao.review.cancel"].tap()

        assertNothingReachesTheFeed(app)
        XCTAssertTrue(withdraw.exists, "back on the list, the row still offers Withdraw")
        XCTAssertFalse(app.alerts.firstMatch.exists, "nothing was attempted")
    }

    func testADepositBelowTheMinimumIsRefusedInline() {
        let app = launch(route: "dao")
        let deposit = app.buttons["dao.deposit"]
        XCTAssertTrue(deposit.waitForExistence(timeout: 30))
        deposit.tap()

        let amount = app.textFields["dao.amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 10))
        amount.tap()
        amount.typeText("50")

        let error = app.staticTexts["dao.amountError"]
        XCTAssertTrue(error.waitForExistence(timeout: 10))
        XCTAssertEqual(error.label, "Minimum deposit is 102 CKB")
        XCTAssertFalse(app.buttons["dao.continue"].isEnabled)
        attach(app, "dao-deposit-sheet-minimum")

        amount.typeText("0")
        XCTAssertTrue(app.buttons["dao.continue"].waitForEnabled(timeout: 10))
        app.buttons["dao.continue"].tap()
        XCTAssertTrue(app.descendants(matching: .any)["dao.review.sheet"].waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["Review deposit"].exists)
        XCTAssertTrue(app.staticTexts["dao.review.total"].waitForExistence(timeout: 5))
        attach(app, "dao-review-deposit")
        app.buttons["dao.review.cancel"].tap()
        assertNothingReachesTheFeed(app)
    }

    /// The control for the two "Cancel sent nothing" checks above: in fixture
    /// mode a confirm does reach the feed, so a Cancel wired to confirm would
    /// move the counter and fail them.
    func testConfirmingAWithdrawReachesTheFixtureFeed() {
        let app = launch(route: "dao")
        let withdraw = app.buttons["dao.withdraw.\(key("a1"))"]
        XCTAssertTrue(withdraw.waitForExistence(timeout: 30))
        withdraw.tap()
        XCTAssertTrue(app.descendants(matching: .any)["dao.review.sheet"].waitForExistence(timeout: 10))
        app.buttons["dao.review.confirm"].tap()

        let calls = app.staticTexts["dao.fixtureCalls"]
        let moved = XCTWaiter().wait(
            for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "label == '1'"), object: calls)],
            timeout: 15
        )
        XCTAssertEqual(moved, .completed, "a confirmed withdraw never reached the fixture feed")
    }
}

private extension XCUIElement {
    func waitForEnabled(timeout: TimeInterval) -> Bool {
        let predicate = NSPredicate(format: "isEnabled == true")
        return XCTWaiter().wait(
            for: [XCTNSPredicateExpectation(predicate: predicate, object: self)],
            timeout: timeout
        ) == .completed
    }
}
