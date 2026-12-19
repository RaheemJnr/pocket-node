import XCTest
@testable import PocketNode

/// `Localizable.xcstrings` and the code agree: every key the code looks up
/// has an English value, every key in the catalog is used (or marked stale),
/// every English value still reads as the code's `defaultValue`, and every
/// lookup uses a semantic dotted key.
///
/// The catalog is read as JSON from the checkout, next to the sources
/// (`SourceFiles`), not from the built app: the build compiles it to
/// `.strings`, which no longer says which entries are stale.
final class StringCatalogTests: XCTestCase {

    struct Lookup {
        let key: String
        /// The Swift literal as written, escapes and interpolations included.
        let defaultValue: String?
        let file: String
        /// Up to 4000 characters of source before the lookup, to find the
        /// declared types of what it interpolates.
        var before: String = ""
    }

    static let catalogURL = SourceFiles.app("Resources/Localizable.xcstrings")

    static let semanticKey = try! NSRegularExpression(pattern: #"^[a-z][a-z0-9_]*(\.[a-z0-9_]+)+$"#)

    /// Every `String(localized: "key", defaultValue: "...")` in `source`.
    static func lookups(in source: String, file: String = "") -> [Lookup] {
        let pattern = try! NSRegularExpression(
            pattern: #"String\(\s*localized:\s*"((?:[^"\\]|\\.)*)"(\s*,\s*defaultValue:\s*")?"#
        )
        let ns = source as NSString
        return pattern.matches(in: source, range: NSRange(location: 0, length: ns.length)).map { match in
            let key = ns.substring(with: match.range(at: 1))
            var value: String?
            if match.range(at: 2).location != NSNotFound {
                value = readLiteral(ns, from: match.range(at: 2).location + match.range(at: 2).length)
            }
            let start = max(0, match.range.location - 4000)
            let before = ns.substring(with: NSRange(location: start, length: match.range.location - start))
            return Lookup(key: key, defaultValue: value, file: file, before: before)
        }
    }

    /// The body of the literal starting at `from` (just after its quote),
    /// with nested quotes inside interpolations skipped.
    static func readLiteral(_ s: NSString, from: Int) -> String {
        let chars = Array((s.substring(from: from)))
        var out = ""
        var i = 0
        while i < chars.count, chars[i] != "\"" {
            if chars[i] == "\\", i + 1 < chars.count, chars[i + 1] == "(" {
                var depth = 1
                out += "\\("
                i += 2
                while i < chars.count, depth > 0 {
                    if chars[i] == "(" { depth += 1 }
                    if chars[i] == ")" { depth -= 1 }
                    if chars[i] == "\"" {
                        out.append(chars[i]); i += 1
                        while i < chars.count, chars[i] != "\"" { out.append(chars[i]); i += 1 }
                    }
                    if i < chars.count { out.append(chars[i]) }
                    i += 1
                }
                continue
            }
            if chars[i] == "\\", i + 1 < chars.count {
                out.append(chars[i]); out.append(chars[i + 1])
                i += 2
                continue
            }
            out.append(chars[i])
            i += 1
        }
        return out
    }

    /// The literal as the user reads it, with each interpolation as `\u{1}`.
    static func shape(ofSwiftLiteral literal: String) -> String {
        let chars = Array(literal)
        var out = ""
        var i = 0
        while i < chars.count {
            if chars[i] == "\\", i + 1 < chars.count {
                let next = chars[i + 1]
                if next == "(" {
                    var depth = 1
                    i += 2
                    while i < chars.count, depth > 0 {
                        if chars[i] == "(" { depth += 1 }
                        if chars[i] == ")" { depth -= 1 }
                        i += 1
                    }
                    out += "\u{1}"
                    continue
                }
                if next == "u", i + 2 < chars.count, chars[i + 2] == "{" {
                    var j = i + 3
                    var hex = ""
                    while j < chars.count, chars[j] != "}" { hex.append(chars[j]); j += 1 }
                    if let scalar = UInt32(hex, radix: 16).flatMap(Unicode.Scalar.init) { out.unicodeScalars.append(scalar) }
                    i = j + 1
                    continue
                }
                switch next {
                case "n": out += "\n"
                case "t": out += "\t"
                default: out.append(next)
                }
                i += 2
                continue
            }
            out.append(chars[i])
            i += 1
        }
        return out
    }

    /// A catalog value with each format specifier as `\u{1}` and `%%` as `%`.
    static func shape(ofCatalogValue value: String) -> String {
        let specifier = try! NSRegularExpression(pattern: #"%(\d+\$)?(@|lld|ld|d|lu|u|f|\.\d+f)|%#@\w+@"#)
        let ns = value.replacingOccurrences(of: "%%", with: "\u{2}") as NSString
        let replaced = specifier.stringByReplacingMatches(
            in: ns as String, range: NSRange(location: 0, length: ns.length), withTemplate: "\u{1}"
        )
        return replaced.replacingOccurrences(of: "\u{2}", with: "%")
    }

    struct Entry {
        let key: String
        let state: String?
        /// The plain English value, or the plural `other` form.
        let english: String?
        let hasSubstitutions: Bool
        /// Every English unit is `translated`: a `new` source string is left
        /// out of the compiled `.strings`, and the app would read the code's
        /// default instead of the catalog.
        let englishCompiled: Bool
    }

    /// The `state` of every `stringUnit` under `node`.
    static func unitStates(_ node: Any?) -> [String?] {
        guard let dict = node as? [String: Any] else { return [] }
        var states: [String?] = []
        if let unit = dict["stringUnit"] as? [String: Any] { states.append(unit["state"] as? String) }
        for (key, value) in dict where key != "stringUnit" { states += unitStates(value) }
        return states
    }

    static func catalog() throws -> [String: Entry] {
        let data = try Data(contentsOf: catalogURL)
        let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        XCTAssertEqual(json["sourceLanguage"] as? String, "en")
        let strings = try XCTUnwrap(json["strings"] as? [String: [String: Any]])
        var entries: [String: Entry] = [:]
        for (key, body) in strings {
            let en = (body["localizations"] as? [String: Any])?["en"] as? [String: Any]
            var english = (en?["stringUnit"] as? [String: Any])?["value"] as? String
            if english == nil,
               let plural = (en?["variations"] as? [String: Any])?["plural"] as? [String: Any],
               let other = plural["other"] as? [String: Any] {
                english = (other["stringUnit"] as? [String: Any])?["value"] as? String
            }
            entries[key] = Entry(
                key: key,
                state: body["extractionState"] as? String,
                english: english,
                hasSubstitutions: en?["substitutions"] != nil,
                englishCompiled: { let states = unitStates(en); return !states.isEmpty && states.allSatisfy { $0 == "translated" } }()
            )
        }
        return entries
    }

    static func allLookups() throws -> [Lookup] {
        try SourceFiles.allAppSources().flatMap { lookups(in: $0.text, file: $0.path) }
    }

    func testTheCatalogIsReadable() throws {
        let entries = try Self.catalog()
        XCTAssertGreaterThan(entries.count, 500)
    }

    func testEveryKeyTheCodeUsesHasAnEnglishValue() throws {
        let entries = try Self.catalog()
        let lookups = try Self.allLookups()
        XCTAssertGreaterThan(lookups.count, 500, "the scan found the lookups")
        for lookup in lookups {
            guard let entry = entries[lookup.key] else {
                XCTFail("\(lookup.file): \(lookup.key) is not in Localizable.xcstrings")
                continue
            }
            XCTAssertFalse((entry.english ?? "").isEmpty, "\(lookup.key) has no English value")
            XCTAssertTrue(entry.englishCompiled, "\(lookup.key): mark its English translated, or the build leaves it out")
        }
    }

    func testEveryKeyInTheCatalogIsUsedOrStale() throws {
        let used = Set(try Self.allLookups().map(\.key))
        for entry in try Self.catalog().values where !used.contains(entry.key) {
            XCTAssertEqual(entry.state, "stale", "\(entry.key) is in the catalog but no code uses it")
        }
    }

    func testEveryLookupUsesASemanticKeyWithADefault() throws {
        for lookup in try Self.allLookups() {
            let range = NSRange(location: 0, length: (lookup.key as NSString).length)
            XCTAssertNotNil(Self.semanticKey.firstMatch(in: lookup.key, range: range), "\(lookup.file): \(lookup.key) is not a dotted key")
            XCTAssertNotNil(lookup.defaultValue, "\(lookup.file): \(lookup.key) has no defaultValue")
        }
        for key in try Self.catalog().keys {
            let range = NSRange(location: 0, length: (key as NSString).length)
            XCTAssertNotNil(Self.semanticKey.firstMatch(in: key, range: range), "catalog key \(key.debugDescription) is not a dotted key: an inline SwiftUI literal was extracted")
        }
    }

    /// A key used twice says the same thing both times.
    func testAKeyUsedTwiceHasOneDefault() throws {
        var seen: [String: String] = [:]
        for lookup in try Self.allLookups() {
            guard let value = lookup.defaultValue else { continue }
            if let earlier = seen[lookup.key] {
                XCTAssertEqual(earlier, value, "\(lookup.key) has two different defaults")
            }
            seen[lookup.key] = value
        }
    }

    /// The catalog's English is what the code would say on its own: a
    /// changed `defaultValue` cannot leave the catalog behind.
    func testTheEnglishMatchesTheDefaults() throws {
        let entries = try Self.catalog()
        for lookup in try Self.allLookups() {
            guard let value = lookup.defaultValue, let entry = entries[lookup.key],
                  !entry.hasSubstitutions, let english = entry.english else { continue }
            XCTAssertEqual(
                Self.shape(ofCatalogValue: english), Self.shape(ofSwiftLiteral: value),
                "\(lookup.key): the catalog says \(english.debugDescription), the code \(value.debugDescription)"
            )
        }
    }

    /// The compiled catalog answers at run time, plural rules included.
    func testTheBuiltAppReadsTheCatalog() {
        XCTAssertEqual(CommonCopy.cancel, "Cancel")
        XCTAssertEqual(AuthCopy.attemptsRemaining(1), "1 attempt remaining")
        XCTAssertEqual(AuthCopy.attemptsRemaining(3), "3 attempts remaining")
        XCTAssertEqual(SendCopy.confirmations(1), "1 confirmation")
        XCTAssertEqual(SendCopy.confirmations(2), "2 confirmations")
        XCTAssertEqual(WalletsCopy.foundAccounts(count: 1, parent: "Main"), "Found 1 account with past activity in Main")
        XCTAssertEqual(WalletsCopy.foundAccounts(count: 3, parent: "Main"), "Found 3 accounts with past activity in Main")
        XCTAssertEqual(DaoCopy.estimatedReward(days: 1, amount: "0.1"), "1 day: about +0.1 CKB")
        XCTAssertEqual(DaoCopy.estimatedReward(days: 30, amount: "2"), "30 days: about +2 CKB")
        XCTAssertEqual(HomeCopy.percent(42), "42%")
        XCTAssertNotNil(Bundle.main.path(forResource: "Localizable", ofType: "strings", inDirectory: nil, forLocalization: "en"))
    }

    /// `InfoPlist.xcstrings` translates exactly the usage strings
    /// `project.yml` writes into Info.plist, with the same English.
    func testTheInfoPlistCatalogMatchesProjectYml() throws {
        let yml = try String(contentsOf: SourceFiles.appRoot.deletingLastPathComponent().appendingPathComponent("project.yml"), encoding: .utf8)
        var expected: [String: String] = [:]
        for key in ["NSFaceIDUsageDescription", "NSCameraUsageDescription"] {
            let line = try XCTUnwrap(yml.components(separatedBy: "\n").first { $0.trimmingCharacters(in: .whitespaces).hasPrefix(key + ":") })
            expected[key] = String(line.split(separator: ":", maxSplits: 1)[1]).trimmingCharacters(in: .whitespaces)
        }
        let data = try Data(contentsOf: SourceFiles.app("Resources/InfoPlist.xcstrings"))
        let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        XCTAssertEqual(json["sourceLanguage"] as? String, "en")
        let strings = try XCTUnwrap(json["strings"] as? [String: [String: Any]])
        var found: [String: String] = [:]
        for (key, body) in strings {
            let unit = ((body["localizations"] as? [String: Any])?["en"] as? [String: Any])?["stringUnit"] as? [String: Any]
            XCTAssertEqual(unit?["state"] as? String, "translated", key)
            found[key] = unit?["value"] as? String
        }
        XCTAssertEqual(found, expected)
        XCTAssertNil(strings["CFBundleDisplayName"], "the app name is a brand")
    }

    // MARK: - Negative controls

    func testTheScanReadsKeysAndDefaults() {
        let found = Self.lookups(in: #"""
            String(localized: "a.b", defaultValue: "Hi \(name) \"x\"", comment: "c")
            String(
                localized: "c.d",
                defaultValue: "Two",
                comment: "c"
            )
            String(localized: "Plain English")
            """#)
        XCTAssertEqual(found.map(\.key), ["a.b", "c.d", "Plain English"])
        XCTAssertEqual(found.map(\.defaultValue), [#"Hi \(name) \"x\""#, "Two", nil])
        XCTAssertEqual(Self.shape(ofSwiftLiteral: #"Hi \(name) \"x\""#), "Hi \u{1} \"x\"")
        XCTAssertEqual(Self.shape(ofCatalogValue: "Hi %@ \"x\""), "Hi \u{1} \"x\"")
        XCTAssertEqual(Self.shape(ofCatalogValue: "%1$lld%% of %2$@"), "\u{1}% of \u{1}")
        XCTAssertEqual(Self.shape(ofSwiftLiteral: #"Remove \u{201C}\(n)\u{201D}"#), "Remove \u{201C}\u{1}\u{201D}")
    }
}
