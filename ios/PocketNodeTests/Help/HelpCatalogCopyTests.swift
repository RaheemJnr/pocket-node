@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The FAQ and the education sheets are driven by the shared `HelpCatalog`.
/// These tests hold iOS to it: every anchor and every topic the catalog lists
/// has a title and a body in `Localizable.xcstrings`, translated in all four
/// languages, and the code returns that text. Add an anchor to the shared
/// catalog and these fail until iOS words it.
@MainActor
final class HelpCatalogCopyTests: XCTestCase {

    private static let languages = ["en", "es", "ru", "zh-Hans"]

    private func catalog() throws -> [String: [String: Any]] {
        try StringCatalogTranslationTests.strings("Resources/Localizable.xcstrings")
    }

    private func unit(_ catalog: [String: [String: Any]], _ key: String, _ language: String) -> (state: String?, value: String?) {
        let localizations = catalog[key]?["localizations"] as? [String: Any]
        return StringCatalogTranslationTests.value(localizations?[language])
    }

    private func assertTranslated(_ catalog: [String: [String: Any]], _ key: String, file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertNotNil(catalog[key], "\(key) is not in the catalog", file: file, line: line)
        for language in Self.languages {
            let (state, value) = unit(catalog, key, language)
            XCTAssertEqual(state, "translated", "\(key) \(language) state", file: file, line: line)
            XCTAssertFalse((value ?? "").trimmingCharacters(in: .whitespaces).isEmpty, "\(key) \(language) is empty", file: file, line: line)
        }
    }

    // MARK: - Anchors

    func testTheSharedCatalogListsTheTwelveAnchorsInAndroidsOrder() {
        XCTAssertEqual(HelpCatalog.shared.faq.map(\.id), [
            "sync", "sync_mode", "block_height", "activity", "pending", "confirmations", "balance_delay",
            "safe_during_sync", "close_during_sync", "internet_required", "imported_funds", "notifications",
        ])
    }

    func testEveryAnchorHasATitleAndABodyInAllFourLanguages() throws {
        let catalog = try catalog()
        for anchor in HelpCatalog.shared.faq {
            assertTranslated(catalog, "faq.\(anchor.id)_title")
            assertTranslated(catalog, "faq.\(anchor.id)_body")
        }
    }

    func testTheCodeReturnsTheCatalogTextForEveryAnchor() throws {
        let catalog = try catalog()
        for anchor in HelpCatalog.shared.faq {
            XCTAssertEqual(FaqCopy.title(for: anchor), unit(catalog, "faq.\(anchor.id)_title", "en").value, anchor.id)
            XCTAssertEqual(FaqCopy.body(for: anchor), unit(catalog, "faq.\(anchor.id)_body", "en").value, anchor.id)
        }
    }

    // MARK: - Topics

    func testEveryTopicHasATitleAndABodyInAllFourLanguages() throws {
        let catalog = try catalog()
        for topic in HelpCatalog.shared.topics {
            assertTranslated(catalog, "edu.\(topic.key)_title")
            assertTranslated(catalog, "edu.\(topic.key)_body")
        }
        assertTranslated(catalog, "edu.open_faq")
        assertTranslated(catalog, "edu.got_it")
        assertTranslated(catalog, "faq.screen_title")
        assertTranslated(catalog, "settings.help_faq")
        assertTranslated(catalog, "common.help")
    }

    func testTheCodeReturnsTheCatalogTextForEveryTopic() throws {
        let catalog = try catalog()
        for topic in EducationTopic.all {
            XCTAssertEqual(topic.title, unit(catalog, "edu.\(topic.id)_title", "en").value, topic.id)
            XCTAssertEqual(topic.body, unit(catalog, "edu.\(topic.id)_body", "en").value, topic.id)
        }
    }

    func testTopicsFollowTheSharedOrderAndLinkToARealEntry() {
        XCTAssertEqual(EducationTopic.all.map(\.id), [
            "sync", "sync_mode_new", "sync_mode_recent", "sync_mode_custom", "sync_mode_full", "block_height", "activity",
        ])
        let anchors = Set(HelpCatalog.shared.faq.map(\.id))
        for topic in EducationTopic.all {
            XCTAssertTrue(anchors.contains(topic.faqAnchor), "\(topic.id) links to \(topic.faqAnchor), which the FAQ does not list")
        }
        XCTAssertEqual(EducationTopic.all.filter { $0.faqAnchor == "sync_mode" }.count, 4, "the four modes share one entry")
    }

    func testEachSyncModeOpensItsOwnTopic() {
        XCTAssertEqual(EducationTopic.syncMode(.theNewWallet).id, "sync_mode_new")
        XCTAssertEqual(EducationTopic.syncMode(.recent).id, "sync_mode_recent")
        XCTAssertEqual(EducationTopic.syncMode(.custom).id, "sync_mode_custom")
        XCTAssertEqual(EducationTopic.syncMode(.fullHistory).id, "sync_mode_full")
        XCTAssertEqual(EducationTopic.blockHeight.faqAnchor, "block_height")
        XCTAssertEqual(EducationTopic.sync.faqAnchor, "sync")
        XCTAssertEqual(EducationTopic.activity.faqAnchor, "activity")
    }

    /// Android's strings.xml lists the entries and topics in the same order
    /// as the shared catalog; a reorder on one side that the other did not
    /// follow fails here.
    func testTheOrderMatchesAndroidsStringResources() throws {
        let android = SourceFiles.appRoot
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("android/app/src/main/res/values/strings.xml")
        guard FileManager.default.fileExists(atPath: android.deletingLastPathComponent().path) else {
            throw XCTSkip("no android/ directory beside this checkout")
        }
        let xml = try XCTUnwrap(try? String(contentsOf: android, encoding: .utf8), "android/ exists but strings.xml was not found")
        func names(_ pattern: String) -> [String] {
            let regex = try! NSRegularExpression(pattern: pattern)
            let ns = xml as NSString
            return regex.matches(in: xml, range: NSRange(location: 0, length: ns.length)).map { ns.substring(with: $0.range(at: 1)) }
        }
        XCTAssertEqual(names(#"name="faq_(\w+)_title""#).filter { $0 != "screen" }, HelpCatalog.shared.faq.map(\.id))
        XCTAssertEqual(names(#"name="edu_(\w+)_title""#), EducationTopic.all.map(\.id))
    }

    // MARK: - iOS wording

    /// The three answers Android words for Android: no settings path, no
    /// "Scan other addresses" (not on iOS yet), no Play Store, no foreground
    /// service. Checked in every language, so a translation cannot bring one
    /// back.
    func testNoAnswerMentionsAnAndroidOnlyThing() throws {
        let catalog = try catalog()
        let banned = ["scan other addresses", "scan other", "android", "play store", "foreground service", "background sync"]
        for anchor in HelpCatalog.shared.faq {
            for language in Self.languages {
                for kind in ["title", "body"] {
                    let text = (unit(catalog, "faq.\(anchor.id)_\(kind)", language).value ?? "").lowercased()
                    for word in banned {
                        XCTAssertFalse(text.contains(word), "faq.\(anchor.id)_\(kind) \(language) mentions \"\(word)\"")
                    }
                }
            }
        }
    }

    /// Claims that were true on Android and are not on iOS, removed in review:
    /// nothing keeps syncing in the background, Home has no pull to refresh,
    /// and the sync sheet has no explorer helper. Per language, so a
    /// translation cannot bring one back.
    private static let removedClaims: [String: [String]] = [
        "en": ["pull down on the home", "pull down to refresh", "stays up to date in the background", "we will help you find"],
        "es": ["pantalla de inicio para actualizar", "desliza hacia abajo para actualizar", "segundo plano y responde", "te ayudaremos a encontrarlo"],
        "ru": ["на главном экране для обновления", "потяните вниз для обновления", "обновляется в фоне", "мы поможем найти"],
        "zh-Hans": ["请在首页下拉刷新", "请下拉刷新", "在后台保持最新", "我们会帮您从"],
    ]

    func testNoHelpTextRepeatsAClaimThatIsFalseOnIOS() throws {
        let catalog = try catalog()
        var keys = ["sync.custom_body"]
        keys += HelpCatalog.shared.faq.flatMap { ["faq.\($0.id)_title", "faq.\($0.id)_body"] }
        keys += HelpCatalog.shared.topics.flatMap { ["edu.\($0.key)_title", "edu.\($0.key)_body"] }
        for key in keys {
            for language in Self.languages {
                let text = (unit(catalog, key, language).value ?? "").lowercased()
                for claim in Self.removedClaims[language] ?? [] {
                    XCTAssertFalse(text.contains(claim), "\(key) \(language) says \"\(claim)\"")
                }
            }
        }
    }

    /// iOS does not sync in the background, so the entry the sync card opens
    /// must not say it does.
    func testTheSyncAnswerDoesNotPromiseBackgroundSyncInAnyLanguage() throws {
        let catalog = try catalog()
        let banned = ["in the background", "en segundo plano", "в фоне", "后台"]
        for language in Self.languages {
            let text = (unit(catalog, "faq.sync_body", language).value ?? "").lowercased()
            for word in banned {
                XCTAssertFalse(text.contains(word), "faq.sync_body \(language) mentions \"\(word)\"")
            }
        }
    }

    func testTheNotificationsAnswerSaysTheIPhoneDecides() throws {
        let body = FaqCopy.body(for: try XCTUnwrap(HelpCatalog.shared.faq.first { $0.id == "notifications" }))
        XCTAssertTrue(body.contains("Your iPhone decides"))
    }

    // MARK: - Opening an entry

    func testAnAnchorOpensExactlyThatEntry() {
        let expansion = FaqExpansion(initialAnchor: "pending")
        XCTAssertEqual(expansion.expanded, ["pending"])
        XCTAssertEqual(expansion.scrollTarget, "pending")
    }

    func testNoAnchorOrAnUnknownOneOpensNothing() {
        XCTAssertEqual(FaqExpansion(initialAnchor: nil).expanded, [])
        XCTAssertNil(FaqExpansion(initialAnchor: nil).scrollTarget)
        let unknown = FaqExpansion(initialAnchor: "no_such_entry")
        XCTAssertEqual(unknown.expanded, [])
        XCTAssertNil(unknown.scrollTarget)
    }

    func testEntriesToggleIndependently() {
        var expansion = FaqExpansion(initialAnchor: "sync")
        expansion.toggle("pending")
        XCTAssertEqual(expansion.expanded, ["sync", "pending"])
        expansion.toggle("sync")
        XCTAssertEqual(expansion.expanded, ["pending"])
        XCTAssertTrue(expansion.isExpanded("pending"))
        XCTAssertFalse(expansion.isExpanded("sync"))
    }

    func testEveryTopicsAnchorIsOneTheFaqCanOpen() {
        for topic in EducationTopic.all {
            XCTAssertEqual(FaqExpansion(initialAnchor: topic.faqAnchor).scrollTarget, topic.faqAnchor, topic.id)
        }
    }

    // MARK: - Settings

    func testSettingsOffersTheFaqFirstInHelpAndAbout() {
        let layout = SettingsLayout(SettingsLayout.Input(hasFaq: true))
        XCTAssertEqual(layout.rows(in: .helpAbout).first, .helpFaq)
        XCTAssertFalse(SettingsLayout(SettingsLayout.Input()).rows(in: .helpAbout).contains(.helpFaq), "no destination, no row")
    }
}
