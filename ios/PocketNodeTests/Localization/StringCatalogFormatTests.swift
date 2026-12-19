import XCTest
@testable import PocketNode

/// The format specifiers of every English catalog value agree with the code:
/// one argument per interpolation, in the code's order, of the code's type,
/// in the plain value, every plural form and every substitution. A swapped
/// positional pair (`from %2$@ to %1$@`) or an `%@` where the code passes an
/// `Int` fails here.
final class StringCatalogFormatTests: XCTestCase {

    /// One argument as a format names it: its position and its type
    /// (`@`, `lld`, `lf`).
    struct Argument: Equatable, CustomStringConvertible {
        let index: Int
        let type: String
        var description: String { "%\(index)$\(type)" }
    }

    /// The specifiers in `format`, in reading order. Plain ones are numbered
    /// as they come; `%#@name@` takes its argument from `substitutions`.
    static func arguments(in format: String, substitutions: [String: (arg: Int, type: String)] = [:]) -> [Argument] {
        let pattern = try! NSRegularExpression(pattern: #"%%|%(\d+)\$(@|lld|ld|d|lu|u|lf|f)|%(@|lld|ld|d|lu|u|lf|f)|%#@(\w+)@|%arg"#)
        let ns = format as NSString
        var next = 1
        var result: [Argument] = []
        for match in pattern.matches(in: format, range: NSRange(location: 0, length: ns.length)) {
            func group(_ i: Int) -> String? {
                match.range(at: i).location == NSNotFound ? nil : ns.substring(with: match.range(at: i))
            }
            if let index = group(1).flatMap(Int.init), let type = group(2) {
                result.append(Argument(index: index, type: type)); next = index + 1
            } else if let type = group(3) {
                result.append(Argument(index: next, type: type)); next += 1
            } else if let name = group(4), let sub = substitutions[name] {
                result.append(Argument(index: sub.arg, type: sub.type)); next = sub.arg + 1
            }
        }
        return result
    }

    /// Every English form of `entry`: (form name, value, substitutions).
    static func englishForms(_ body: [String: Any]) -> [(form: String, value: String, subs: [String: (arg: Int, type: String)])] {
        guard let en = (body["localizations"] as? [String: Any])?["en"] as? [String: Any] else { return [] }
        var forms: [(String, String, [String: (arg: Int, type: String)])] = []
        var subs: [String: (arg: Int, type: String)] = [:]
        if let substitutions = en["substitutions"] as? [String: [String: Any]] {
            for (name, sub) in substitutions {
                subs[name] = ((sub["argNum"] as? Int) ?? 0, (sub["formatSpecifier"] as? String) ?? "")
                let plural = (sub["variations"] as? [String: Any])?["plural"] as? [String: [String: Any]] ?? [String: [String: Any]]()
                for (category, unit) in plural {
                    if let value = (unit["stringUnit"] as? [String: Any])?["value"] as? String {
                        forms.append(("substitution \(name).\(category)", value, [:]))
                    }
                }
            }
        }
        if let value = (en["stringUnit"] as? [String: Any])?["value"] as? String {
            forms.append(("value", value, subs))
        }
        let plural = (en["variations"] as? [String: Any])?["plural"] as? [String: [String: Any]] ?? [String: [String: Any]]()
        for (category, unit) in plural {
            if let value = (unit["stringUnit"] as? [String: Any])?["value"] as? String {
                forms.append(("plural.\(category)", value, subs))
            }
        }
        return forms
    }

    /// The interpolated expressions of a Swift literal, in order.
    static func interpolations(_ literal: String) -> [String] {
        let chars = Array(literal)
        var result: [String] = []
        var i = 0
        while i < chars.count {
            if chars[i] == "\\", i + 1 < chars.count, chars[i + 1] == "(" {
                var depth = 1
                var j = i + 2
                var expr = ""
                while j < chars.count {
                    if chars[j] == "(" { depth += 1 }
                    if chars[j] == ")" { depth -= 1; if depth == 0 { break } }
                    expr.append(chars[j]); j += 1
                }
                result.append(expr.trimmingCharacters(in: .whitespaces))
                i = j + 1
                continue
            }
            if chars[i] == "\\" { i += 2; continue }
            i += 1
        }
        return result
    }

    /// The format type Swift's `String.LocalizationValue` gives a plain
    /// identifier, from its nearest declaration in `before`: a parameter
    /// (`count: Int`) or an annotated or obviously typed `let`. Nil when the
    /// type cannot be read from the text.
    static func formatType(of expression: String, before: String) -> String? {
        guard expression.range(of: #"^[A-Za-z_][A-Za-z0-9_]*$"#, options: .regularExpression) != nil else { return nil }
        let name = NSRegularExpression.escapedPattern(for: expression)
        let declared = try! NSRegularExpression(pattern: #"(?:\b|_ )"# + name + #"\s*:\s*(Int64|Int32|Int|UInt|String|Double)\b"#)
        let assigned = try! NSRegularExpression(pattern: #"\blet\s+"# + name + #"\s*=\s*(.+)"#)
        let ns = before as NSString
        let range = NSRange(location: 0, length: ns.length)
        var type: String?
        var at = -1
        if let match = declared.matches(in: before, range: range).last {
            at = match.range.location
            type = ns.substring(with: match.range(at: 1))
        }
        if let match = assigned.matches(in: before, range: range).last, match.range.location > at {
            let rhs = ns.substring(with: match.range(at: 1))
            if rhs.contains(".formatted(") || rhs.hasPrefix("format") || rhs.contains("String(") || rhs.contains(".capitalized") {
                type = "String"
            } else {
                type = nil
            }
        }
        switch type {
        case "Int", "Int64", "Int32", "UInt": return "lld"
        case "String": return "@"
        case "Double": return "lf"
        default: return nil
        }
    }

    func testEverySpecifierMatchesTheCodeInOrderAndType() throws {
        let data = try Data(contentsOf: StringCatalogTests.catalogURL)
        let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        let strings = try XCTUnwrap(json["strings"] as? [String: [String: Any]])
        var checkedTypes = 0
        var checkedForms = 0
        var seen: Set<String> = []
        for lookup in try StringCatalogTests.allLookups() {
            guard let literal = lookup.defaultValue, let body = strings[lookup.key], seen.insert(lookup.key).inserted else { continue }
            let expressions = Self.interpolations(literal)
            let expected: [String?] = expressions.map { Self.formatType(of: $0, before: lookup.before) }
            for form in Self.englishForms(body) {
                checkedForms += 1
                let args = Self.arguments(in: form.value, substitutions: form.subs)
                if form.form.hasPrefix("substitution") {
                    // A substitution form speaks only of its own argument.
                    XCTAssertTrue(form.value.contains("%arg"), "\(lookup.key) \(form.form): no %arg in \(form.value.debugDescription)")
                    continue
                }
                XCTAssertEqual(args.map(\.index), Array(1...max(expressions.count, 1)).prefix(expressions.count).map { $0 },
                               "\(lookup.key) \(form.form): the arguments are not in the code's order: \(args) for \(expressions)")
                for (arg, type) in zip(args, expected) {
                    guard let type else { continue }
                    checkedTypes += 1
                    XCTAssertEqual(arg.type, type, "\(lookup.key) \(form.form): \(arg) where the code passes \(type)")
                }
            }
        }
        XCTAssertGreaterThan(checkedForms, 700)
        XCTAssertGreaterThan(checkedTypes, 40, "the declared types were found")
    }

    /// The English singular of every plural, pinned: the catalog is the only
    /// place it is written, so nothing else would notice it change.
    static let englishOneForms: [String: String] = [
        "auth.attempts_remaining": "%lld attempt remaining",
        "auth.wrong_pin": "Wrong PIN. %lld attempt remaining.",
        "auth.change_pin_current_wrong": "Current PIN could not be verified. %lld attempt remaining.",
        "auth.forgot_pin_confirm_title_count": "Erase %lld wallet?",
        "auth.forgot_pin_confirm_message_some_not_backed_up": "This cannot be undone. %lld of them has not been backed up.",
        "dao.outside_window_banner": "%lld deposit was made before this wallet's sync window.",
        "contacts.use_count": "Sent to %lld time",
        "wallets.restored_accounts": "Restored %lld account. Open it from Wallets.",
        "wallets.remove_confirming": "%lld transaction from this wallet is still confirming.",
        "wallets.blocked_sub_accounts": "Remove its %lld account first. It comes from this wallet's recovery phrase.",
        "send.status.confirmations": "%lld confirmation",
        "send.status.line.fully_confirmed": "Fully confirmed with %lld confirmation",
        "backup.write_down": "Write this %lld word down in order. Never share it with anyone.",
        "activity.elapsed.minutes": "%lld min",
        "activity.elapsed.hours": "%lld hr",
        "activity.elapsed.days": "%lld d",
        "home.eta.seconds": "~%llds remaining",
        "home.eta.minutes": "~%lld min remaining",
        "home.eta.hours": "~%lld hr remaining",
        "wallets.found_accounts#accounts": "%arg account",
        "dao.estimated_reward#days": "%arg day",
        "send.status.line.confirming#confirmations": "%arg confirmation",
    ]

    func testEveryEnglishSingularIsTheOnePinnedHere() throws {
        let data = try Data(contentsOf: StringCatalogTests.catalogURL)
        let json = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        let strings = try XCTUnwrap(json["strings"] as? [String: [String: Any]])
        var found: [String: String] = [:]
        for (key, body) in strings {
            for form in Self.englishForms(body) {
                if form.form == "plural.one" { found[key] = form.value }
                if form.form.hasPrefix("substitution "), form.form.hasSuffix(".one") {
                    let name = form.form.dropFirst("substitution ".count).dropLast(".one".count)
                    found["\(key)#\(name)"] = form.value
                }
            }
        }
        XCTAssertEqual(found, Self.englishOneForms)
    }

    // MARK: - Negative controls

    func testTheParserReadsOrderAndType() {
        XCTAssertEqual(Self.arguments(in: "Catching up from %1$@ to %2$@").map(\.description), ["%1$@", "%2$@"])
        XCTAssertEqual(Self.arguments(in: "Catching up from %2$@ to %1$@").map(\.index), [2, 1])
        XCTAssertEqual(Self.arguments(in: "%lld%% of %@").map(\.description), ["%1$lld", "%2$@"])
        XCTAssertEqual(Self.arguments(in: "%#@days@: about +%2$@ CKB", substitutions: ["days": (1, "lld")]).map(\.description), ["%1$lld", "%2$@"])
        XCTAssertEqual(Self.interpolations(#"From \(a.formatted()) to \(b)"#), ["a.formatted()", "b"])
        XCTAssertEqual(Self.formatType(of: "count", before: "static func f(_ count: Int) -> String {"), "lld")
        XCTAssertEqual(Self.formatType(of: "name", before: "func f(name: String) {"), "@")
        XCTAssertEqual(Self.formatType(of: "x", before: "let x = y.formatted()"), "@")
        XCTAssertNil(Self.formatType(of: "x", before: "let x = seconds / 60"))
    }
}
