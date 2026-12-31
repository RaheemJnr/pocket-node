import XCTest

/// Home's sync estimate is worded on iOS from the seconds the shared core
/// measured, never shown as the core's English `etaDisplay`.
///
/// The debug sync fixture (`POCKETNODE_SYNC_FIXTURE`, honoured beside the
/// seeded keyless wallet only) reports 600 seconds left with an `etaDisplay`
/// of "KOTLIN ETA ENGLISH". The card must read the catalog's "~10 min
/// remaining"; reading `etaDisplay` would put the marker on screen.
@MainActor
final class HomeSyncEtaUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    func testTheEstimateIsWordedFromTheSecondsNotTheKotlinEnglish() throws {
        let app = XCUIApplication()
        app.launchEnvironment["POCKETNODE_UITEST_OFFLINE"] = "1"
        app.launchEnvironment["POCKETNODE_SKIP_ONBOARDING"] = "1"
        app.launchEnvironment["POCKETNODE_UITEST_ALLOW_CAPTURE"] = "1"
        app.launchEnvironment["POCKETNODE_SYNC_FIXTURE"] = "1"
        app.launch()

        let eta = app.staticTexts["home.syncEta"]
        XCTAssertTrue(eta.waitForExistence(timeout: 20), "the syncing card shows an estimate")
        XCTAssertEqual(eta.label, "~10 min remaining")
        XCTAssertFalse(app.staticTexts["KOTLIN ETA ENGLISH"].exists)
        XCTAssertEqual(app.staticTexts["home.syncPercentage"].label, "42%")
    }
}
