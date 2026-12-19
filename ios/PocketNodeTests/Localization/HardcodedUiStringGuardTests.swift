import XCTest

/// Source guard: user-visible text comes from the String Catalog, so it can
/// be translated. The iOS twin of Android's `NoHardcodedUiStringsTest`.
///
/// Every `.swift` file under `ios/PocketNode` is lexed (comments skipped,
/// interpolations and raw strings understood). A literal with a word in it is
/// reported when it is:
///  - inside the parentheses of a SwiftUI text API (``uiCallees``: `Text(`,
///    `Button(`, `Label(`, `.navigationTitle(`, `.navigationBarTitle(`,
///    `.accessibilityLabel(`, `.alert(`, `TextField(` ...), including both
///    branches of a ternary and through `String(...)`,
///    `LocalizedStringKey(...)` and bare parentheses;
///  - the value of a prose argument of any call (``proseLabels``: `title:`,
///    `message:`, `name:`, `reason:` ...);
///  - assigned to a notification-style property (``proseProperties``:
///    `content.title = "x"`);
///  - the text of `Text(verbatim:)` (verbatim exists for brands, tickers and
///    numbers, each of which says so with `i18n-allow`).
/// Not reported: non-prose labels (``ignoredLabels``), a literal inside a
/// nested `String(localized:)`, and code inside `#if DEBUG` (the debug-only
/// Settings rows, the background spike log and the UI-test seeds).
///
/// A literal that is genuinely not words for a reader is allowed with
/// `// i18n-allow: <reason>` on the same line, or as a comment line alone
/// directly above. The marker inside a string literal does not count.
/// Known limits: copy built in a `String` variable and passed in later is
/// not seen, nor is a computed property returning a literal
/// (`var title: String { "x" }`): telling that apart from identifiers and
/// keys needs a parser, which is why the copy enums exist.
final class HardcodedUiStringGuardTests: XCTestCase {

    static let uiCallees: Set<String> = [
        "Text", "Button", "Label", "TextField", "SecureField", "Toggle", "Section", "Picker", "Link",
        "Menu", "DisclosureGroup", "LabeledContent", "ContentUnavailableView", "ProgressView",
        "NavigationLink", "Stepper", "ShareLink", "PasteButton", "navigationTitle", "navigationBarTitle",
        "accessibilityLabel", "accessibilityHint", "accessibilityValue", "alert", "confirmationDialog",
        "help", "badge", "searchable",
    ]

    static let proseLabels: Set<String> = [
        "title", "subtitle", "footnote", "message", "placeholder", "prompt", "description", "titleKey",
        "name", "reason", "text", "label", "body", "detail", "hint", "caption", "header", "footer",
        "localizedReason", "error", "warning", "status", "headline", "titleText", "notice",
    ]

    /// Properties a view shows: notification content and the view models'
    /// error and status lines.
    static let proseProperties: Set<String> = [
        "title", "subtitle", "body", "localizedCancelTitle", "localizedFallbackTitle", "localizedReason",
        "lastError", "refreshError", "pageError", "error", "errorMessage", "statusMessage", "message",
        "warning", "notice", "switchErrorMessage", "preparingMessage", "configurationError", "headline",
    ]

    static let ignoredLabels: Set<String> = [
        "systemImage", "systemName", "image", "identifier", "id", "comment", "defaultValue",
        "localized", "named", "bundle", "table", "forKey", "key",
    ]

    /// The offending literals in `source`, as "line: text".
    static func violations(in source: String) -> [String] {
        SwiftSourceScanner(source).literals.compactMap { literal in
            guard !literal.inDebug, !literal.allowed, literal.hasWords else { return nil }
            let report = "\(literal.line): \(literal.text)"
            if let property = literal.assignedTo, proseProperties.contains(property) { return report }
            if let label = literal.label {
                if label == "verbatim" { return report }
                if ignoredLabels.contains(label) { return nil }
                if proseLabels.contains(label) { return report }
            }
            guard let callee = literal.callee, uiCallees.contains(callee) else { return nil }
            return report
        }
    }

    func testNoViewHardcodesUserVisibleText() throws {
        let files = try SourceFiles.allAppSources()
        XCTAssertGreaterThan(files.count, 100, "the sources are reachable")
        var found: [String] = []
        for (path, text) in files {
            let name = path.components(separatedBy: "/ios/PocketNode/").last ?? path
            found += Self.violations(in: text).map { "\(name):\($0)" }
        }
        XCTAssertTrue(found.isEmpty, "User-visible literals outside the String Catalog (use a copy enum, or mark i18n-allow):\n" + found.joined(separator: "\n"))
    }

    // MARK: - Negative controls

    func testALiteralInATextIsReported() {
        XCTAssertEqual(Self.violations(in: #"Text("Hello")"#), ["1: Hello"])
        XCTAssertEqual(Self.violations(in: #"Button("Retry") { go() }"#), ["1: Retry"])
        XCTAssertEqual(Self.violations(in: #"x.navigationTitle("Send CKB")"#), ["1: Send CKB"])
        XCTAssertEqual(Self.violations(in: #"x.navigationBarTitle("Send CKB")"#), ["1: Send CKB"])
        XCTAssertEqual(Self.violations(in: #"Label("Share", systemImage: "square.and.arrow.up")"#), ["1: Share"])
        XCTAssertEqual(Self.violations(in: #"Text(isOn ? "On" : copy)"#), ["1: On"])
        XCTAssertEqual(Self.violations(in: #"Text(cond ? copy : "Fallback")"#), ["1: Fallback"])
        XCTAssertEqual(Self.violations(in: #"Text((on ? "On" : "Off"))"#), ["1: On", "1: Off"])
        XCTAssertEqual(Self.violations(in: "view\n    .alert(\n        \"Protect your wallet\",\n        isPresented: $x\n    )"), ["3: Protect your wallet"])
        XCTAssertEqual(Self.violations(in: #"Text("Catching up from \(a) to \(b)")"#), ["1: Catching up from %@ to %@"])
        XCTAssertEqual(Self.violations(in: #"PinPad(title: "Enter PIN")"#), ["1: Enter PIN"])
    }

    func testTheWrappersAndTheOtherSinksAreReported() {
        XCTAssertEqual(Self.violations(in: #"Text(String("Hello there"))"#), ["1: Hello there"])
        XCTAssertEqual(Self.violations(in: #"Text(LocalizedStringKey("Hello there"))"#), ["1: Hello there"])
        XCTAssertEqual(Self.violations(in: ##"Text(#"Hello there"#)"##), ["1: Hello there"])
        XCTAssertEqual(Self.violations(in: "Text(\"\"\"\n    Hello there\n    \"\"\")"), ["1: \n    Hello there\n    "])
        XCTAssertEqual(Self.violations(in: #"Step(name: "Submitted", isDone: done)"#), ["1: Submitted"])
        XCTAssertEqual(Self.violations(in: #"auth.unlock(reason: "Unlock your wallet")"#), ["1: Unlock your wallet"])
        XCTAssertEqual(Self.violations(in: #"content.title = "CKB received""#), ["1: CKB received"])
        XCTAssertEqual(Self.violations(in: #"content.body = "Open the app""#), ["1: Open the app"])
        XCTAssertEqual(Self.violations(in: #"Text(verbatim: "Hello there")"#), ["1: Hello there"])
    }

    func testRoutedAndNonProseLiteralsAreNot() {
        XCTAssertEqual(Self.violations(in: #"Text(verbatim: "\(index + 1).")"#), [])
        XCTAssertEqual(Self.violations(in: #"Text(verbatim: "\u{2022} \(rule)")"#), [])
        XCTAssertEqual(Self.violations(in: #"Text(verbatim: "\(amount) CKB") // i18n-allow: ticker"#), [])
        XCTAssertEqual(Self.violations(in: #"Text(String(localized: "a.b", defaultValue: "Hello", comment: "c"))"#), [])
        XCTAssertEqual(Self.violations(in: #"Image(systemName: "lock").accessibilityIdentifier("home.root")"#), [])
        XCTAssertEqual(Self.violations(in: #"Text(" ")"#), [])
        XCTAssertEqual(Self.violations(in: "// i18n-allow: a brand\nText(\"Pocket Node\")"), [])
        XCTAssertEqual(Self.violations(in: "#if DEBUG\nText(\"Debug\")\n#endif"), [])
        XCTAssertEqual(Self.violations(in: "#if DEBUG\nlet a = 1\n#else\nText(\"Release\")\n#endif"), ["4: Release"])
        XCTAssertEqual(Self.violations(in: "// Text(\"in a comment\")"), [])
        XCTAssertEqual(Self.violations(in: #"Button { go() } label: { Text(Copy.retry) }"#), [])
        XCTAssertEqual(Self.violations(in: #"logger.i("Started \(x)")"#), [])
        XCTAssertEqual(Self.violations(in: #"Label(copy, systemImage: on ? "checkmark" : "doc.on.doc")"#), [])
        XCTAssertEqual(Self.violations(in: #"if title == "Hello" { }"#), [])
        XCTAssertEqual(Self.violations(in: ##"let raw = #"^[a-z]+$"#"##), [])
    }

    func testErrorAndStatusLinesAndOtherWrappersAreReported() {
        XCTAssertEqual(Self.violations(in: #"lastError = "The node broke.""#), ["1: The node broke."])
        XCTAssertEqual(Self.violations(in: #"self.refreshError = "Could not refresh""#), ["1: Could not refresh"])
        XCTAssertEqual(Self.violations(in: #"errorMessage = failed ? "Try again" : nil"#), ["1: Try again"])
        XCTAssertEqual(Self.violations(in: #"progress.statusMessage = "Sending""#), ["1: Sending"])
        XCTAssertEqual(Self.violations(in: #"Banner(error: "Oops there")"#), ["1: Oops there"])
        XCTAssertEqual(Self.violations(in: #"Banner(warning: "Careful now")"#), ["1: Careful now"])
        XCTAssertEqual(Self.violations(in: #"Row(status: "Pending send")"#), ["1: Pending send"])
        XCTAssertEqual(Self.violations(in: #"Card(headline: "Big news")"#), ["1: Big news"])
        XCTAssertEqual(Self.violations(in: #"Card(titleText: "Big news")"#), ["1: Big news"])
        XCTAssertEqual(Self.violations(in: #"Text(NSLocalizedString("Hello there", comment: "x"))"#), ["1: Hello there"])
        XCTAssertEqual(Self.violations(in: #"Text(AttributedString("Hello there"))"#), ["1: Hello there"])
        XCTAssertEqual(Self.violations(in: #"Text(LocalizedStringResource("Hello there"))"#), ["1: Hello there"])
        XCTAssertEqual(Self.violations(in: #"Text(.init("Hello there"))"#), ["1: Hello there"])
        // Not assignments to a shown property, and not the right-hand side.
        XCTAssertEqual(Self.violations(in: #"if lastError == "Hello there" { }"#), [])
        XCTAssertEqual(Self.violations(in: #"lastError = describe("Hello there")"#), [])
        XCTAssertEqual(Self.violations(in: #"let key = "Hello there""#), [])
    }

    /// The marker counts only in a comment: on the line, or alone above.
    func testTheAllowMarkerIsNarrow() {
        XCTAssertEqual(Self.violations(in: #"Text("0x") // i18n-allow"#), ["1: 0x"], "a marker with no reason")
        XCTAssertEqual(Self.violations(in: #"Text("0x") // i18n-allow:"#), ["1: 0x"], "a marker with an empty reason")
        XCTAssertEqual(Self.violations(in: "// i18n-allow\nText(\"Hello\")"), ["2: Hello"], "a line above with no reason")
        XCTAssertEqual(Self.violations(in: #"Text("0x") // i18n-allow: a hex prefix"#), [])
        XCTAssertEqual(Self.violations(in: #"Text("Hello i18n-allow")"#), ["1: Hello i18n-allow"])
        XCTAssertEqual(Self.violations(in: "let note = \"i18n-allow\"\nText(\"Hello\")"), ["2: Hello"])
        XCTAssertEqual(Self.violations(in: "foo() // i18n-allow: unrelated\nText(\"Hello\")"), ["2: Hello"])
        XCTAssertEqual(Self.violations(in: "// i18n-allow: one line only\n\nText(\"Hello\")"), ["3: Hello"])
    }
}
