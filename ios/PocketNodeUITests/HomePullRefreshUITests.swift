import XCTest

/// Home can be pulled down to refresh, like Activity. The debug build counts
/// the pulls the screen has taken on `home.pullRefreshCount`, since the balance
/// read it starts has nothing to show on a wallet with no peers.
@MainActor
final class HomePullRefreshUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    func testPullingHomeDownStartsARefresh() throws {
        let app = M3UITest.launch()
        let balance = app.staticTexts["home.walletName"].firstMatch
        XCTAssertTrue(balance.waitForExistence(timeout: 30), "Home never came up")

        let counter = app.staticTexts["home.pullRefreshCount"].firstMatch
        XCTAssertTrue(counter.waitForExistence(timeout: 10), "the debug pull counter is missing")
        XCTAssertEqual(counter.label, "0")

        let start = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.2))
        let end = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.8))
        start.press(forDuration: 0.1, thenDragTo: end)

        let pulled = NSPredicate(format: "label == %@", "1")
        _ = XCTWaiter().wait(
            for: [XCTNSPredicateExpectation(predicate: pulled, object: counter)], timeout: 15
        )
        XCTAssertEqual(counter.label, "1", "the pull never reached the refresh")
        XCTAssertTrue(app.buttons["home.send"].exists, "Home is still laid out as before")
    }
}
