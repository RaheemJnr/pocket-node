import XCTest
@testable import PocketNode

/// The Language row's words: each language named in that language, and the
/// language the app is showing read from the bundle.
final class SettingsLanguageTests: XCTestCase {

    func testEachLanguageIsNamedInThatLanguage() {
        XCTAssertEqual(SettingsLanguage.ownName(for: "en"), "English")
        XCTAssertEqual(SettingsLanguage.ownName(for: "es"), "Español")
        XCTAssertEqual(SettingsLanguage.ownName(for: "ru"), "Русский")
        XCTAssertEqual(SettingsLanguage.ownName(for: "zh-Hans"), "简体中文")
    }

    func testTheCurrentNameIsOneOfTheAppsLanguages() {
        let names = ["en", "es", "ru", "zh-Hans"].map(SettingsLanguage.ownName(for:))
        XCTAssertTrue(names.contains(SettingsLanguage.currentName()), SettingsLanguage.currentName())
    }

    func testTheHintShowsOnlyWhenThePhoneHasFewerThanTwoLanguages() {
        XCTAssertTrue(SettingsLanguage.needsSecondLanguage(preferredLanguages: []))
        XCTAssertTrue(SettingsLanguage.needsSecondLanguage(preferredLanguages: ["en-NG"]))
        XCTAssertTrue(SettingsLanguage.needsSecondLanguage(preferredLanguages: ["en-NG", "en-NG"]))
        XCTAssertFalse(SettingsLanguage.needsSecondLanguage(preferredLanguages: ["en-NG", "es-ES"]))
        XCTAssertFalse(SettingsLanguage.needsSecondLanguage(preferredLanguages: ["en-GB", "en-US", "ru"]))
    }

    func testTheHintNamesWhereToAddALanguage() {
        XCTAssertFalse(SettingsLanguage.hint.isEmpty)
        XCTAssertFalse(SettingsLanguage.hint.contains("\u{2014}"), "no em dash in copy")
    }

    func testTheRowIsAlwaysInHelpAndAbout() {
        XCTAssertTrue(SettingsLayout(SettingsLayout.Input()).rows(in: .helpAbout).contains(.language))
        XCTAssertNil(SettingsLayout.url(for: .language), "it opens the Settings app, not a web page")
    }
}
