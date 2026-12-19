import Foundation
@preconcurrency import PocketNodeCore

@testable import PocketNode

extension AmountLocaleStore {
    /// A store fixed to `identifier`, for a view model under test.
    static func fixed(_ identifier: String) -> AmountLocaleStore {
        AmountLocaleStore(locale: Locale(identifier: identifier))
    }

    /// The locale the tests written before locale-aware input assume.
    static var enUS: AmountLocaleStore { fixed("en_US") }
}

extension AmountLocale {
    /// The en_US symbols as a plain value, usable off the main actor (inside
    /// an `XCTAssert` autoclosure, for one).
    static var enUS: AmountLocale { from(Locale(identifier: "en_US")) }
}
