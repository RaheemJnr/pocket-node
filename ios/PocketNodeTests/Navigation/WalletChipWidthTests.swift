import XCTest

@testable import PocketNode

/// The Home toolbar chip must leave room for the Settings and node status
/// buttons. On iOS 26 a chip that is too wide folds both into a "More" menu.
final class WalletChipWidthTests: XCTestCase {

    func testTheNameShrinksOnANarrowerScreen() {
        // iPhone 17 is 402 points wide: an account name with its parent used to
        // take 200 and pushed the buttons into "More".
        XCTAssertEqual(RootView.chipNameMaxWidth(shellWidth: 402, upTo: 200), 152)
        XCTAssertEqual(RootView.chipNameMaxWidth(shellWidth: 375, upTo: 200), 125)
    }

    func testAWideScreenKeepsTheOldLimit() {
        XCTAssertEqual(RootView.chipNameMaxWidth(shellWidth: 440, upTo: 160), 160)
        XCTAssertEqual(RootView.chipNameMaxWidth(shellWidth: 834, upTo: 200), 200)
    }

    func testTheNameNeverCollapsesBelowAReadableWidth() {
        XCTAssertEqual(RootView.chipNameMaxWidth(shellWidth: 320, upTo: 200), 96)
    }
}
