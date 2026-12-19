import Foundation

/// A small lexer over Swift source for the localization guards: finds every
/// string literal (plain, multi-line and raw), the call whose parentheses
/// enclose it, the argument label in front of it and the property it is
/// assigned to. A text scan, not a parser; see `HardcodedUiStringGuardTests`
/// for what it does and does not see.
struct SwiftSourceScanner {

    struct Literal: Equatable {
        /// Offset of the opening quote (or `#`), in characters.
        let start: Int
        /// The text, with each interpolation written as `%@`.
        let text: String
        /// 1-based line of the opening quote.
        let line: Int
        /// The call whose parentheses hold the literal (`Text`,
        /// `navigationTitle`). Wrappers that do not change what is shown
        /// (`String(...)`, `LocalizedStringKey(...)`, bare parentheses) are
        /// looked through. Nil inside a closure, an array or at top level.
        let callee: String?
        /// The argument label of the argument holding the literal
        /// (`verbatim`), if any.
        let label: String?
        /// The property the literal is assigned to (`title` for
        /// `content.title = "x"`), if any.
        let assignedTo: String?
        /// True inside a `#if DEBUG` branch.
        let inDebug: Bool
        /// True when an `i18n-allow` comment sits on the same line, or alone
        /// on the line directly above. A marker inside a literal does not count.
        let allowed: Bool

        /// True when the text has a letter once escapes and interpolations
        /// are taken out (`"\u{2022} %@"` has none).
        var hasWords: Bool {
            let stripped = text
                .replacingOccurrences(of: #"\\u\{[0-9A-Fa-f]+\}"#, with: "", options: .regularExpression)
                .replacingOccurrences(of: #"\\[nt0"'\\]"#, with: "", options: .regularExpression)
                .replacingOccurrences(of: "%@", with: "")
            return stripped.contains { $0.isLetter }
        }
    }

    /// Calls that wrap a literal without changing what is shown.
    /// `NSLocalizedString` and `LocalizedStringResource` are looked through
    /// too: they localize, but by English key, not the catalog's dotted keys.
    /// `init` is `.init("x")`.
    static let transparentCallees: Set<String> = [
        "String", "LocalizedStringKey", "LocalizedStringResource", "NSLocalizedString", "AttributedString",
        "NSAttributedString", "init",
    ]

    /// `i18n-allow:` followed by a reason.
    static func carriesAllowMarker(_ comment: String) -> Bool {
        comment.range(of: #"i18n-allow:\s*\S"#, options: .regularExpression) != nil
    }

    let literals: [Literal]

    init(_ source: String) {
        let chars = Array(source)
        // Literal bodies and comments blanked: for paren and label scans.
        var masked = chars
        // Literal bodies blanked, comments kept: for the i18n-allow marker.
        var commentsOnly = chars
        var found: [(start: Int, text: String)] = []
        var i = 0
        let n = chars.count

        func blank(_ from: Int, _ to: Int, keepComments: Bool) {
            var k = from
            while k < to && k < n {
                if masked[k] != "\n" { masked[k] = " " }
                if !keepComments && commentsOnly[k] != "\n" { commentsOnly[k] = " " }
                k += 1
            }
        }

        // Reads a literal body from `open` (just after its opening quote) up
        // to `terminator`; returns the index after the terminator and the
        // text with interpolations as %@. `pounds` is the raw-string level.
        func readBody(from open: Int, multiline: Bool, pounds: Int) -> (end: Int, text: String) {
            let close: [Character] = (multiline ? ["\"", "\"", "\""] : ["\""]) + Array(repeating: "#", count: pounds)
            let escape: [Character] = ["\\"] + Array(repeating: "#", count: pounds)
            func at(_ j: Int, _ seq: [Character]) -> Bool {
                j + seq.count <= n && Array(chars[j..<(j + seq.count)]) == seq
            }
            var j = open
            var text = ""
            while j < n {
                if at(j, close) { return (j + close.count, text) }
                if !multiline && chars[j] == "\n" { return (j, text) }
                if at(j, escape) {
                    let k = j + escape.count
                    if k < n && chars[k] == "(" {
                        var depth = 1
                        j = k + 1
                        while j < n && depth > 0 {
                            if chars[j] == "\"" {
                                j = readBody(from: j + 1, multiline: false, pounds: 0).end
                                continue
                            }
                            if chars[j] == "(" { depth += 1 }
                            if chars[j] == ")" { depth -= 1 }
                            j += 1
                        }
                        text += "%@"
                        continue
                    }
                    if k < n {
                        text.append("\\"); text.append(chars[k])
                        j = k + 1
                        continue
                    }
                }
                text.append(chars[j])
                j += 1
            }
            return (n, text)
        }

        while i < n {
            if chars[i] == "/" && i + 1 < n && chars[i + 1] == "/" {
                var e = i
                while e < n && chars[e] != "\n" { e += 1 }
                blank(i, e, keepComments: true)
                i = e
            } else if chars[i] == "/" && i + 1 < n && chars[i + 1] == "*" {
                var e = i + 2
                while e + 1 < n && !(chars[e] == "*" && chars[e + 1] == "/") { e += 1 }
                blank(i, e + 2, keepComments: true)
                i = e + 2
            } else if chars[i] == "#" || chars[i] == "\"" {
                var pounds = 0
                var q = i
                while q < n && chars[q] == "#" { pounds += 1; q += 1 }
                guard q < n, chars[q] == "\"" else { i = q + (pounds == 0 ? 1 : 0); continue }
                let multiline = q + 2 < n && chars[q + 1] == "\"" && chars[q + 2] == "\""
                let bodyStart = q + (multiline ? 3 : 1)
                let read = readBody(from: bodyStart, multiline: multiline, pounds: pounds)
                found.append((i, read.text))
                blank(q + 1, max(q + 1, read.end - 1), keepComments: false)
                i = read.end
            } else {
                i += 1
            }
        }

        let lines = source.components(separatedBy: "\n")
        let commentLines = String(commentsOnly).components(separatedBy: "\n")
        var lineStarts: [Int] = []
        var offset = 0
        for line in lines {
            lineStarts.append(offset)
            offset += line.count + 1
        }
        let debugLines = Self.debugLines(lines)

        literals = found.map { item in
            let line = (lineStarts.lastIndex { $0 <= item.start } ?? 0) + 1
            return Literal(
                start: item.start,
                text: item.text,
                line: line,
                callee: Self.callee(masked, before: item.start),
                label: Self.label(masked, before: item.start),
                assignedTo: Self.assignedProperty(masked, before: item.start),
                inDebug: debugLines.contains(line),
                allowed: Self.isAllowed(line: line, commentLines: commentLines)
            )
        }
    }

    /// `i18n-allow` in a `//` comment on the line, or in a `//` comment that
    /// is the whole of the line directly above.
    private static func isAllowed(line: Int, commentLines: [String]) -> Bool {
        func trailingComment(_ text: String) -> String? {
            text.range(of: "//").map { String(text[$0.upperBound...]) }
        }
        if let comment = trailingComment(commentLines[line - 1]), carriesAllowMarker(comment) { return true }
        guard line >= 2 else { return false }
        let above = commentLines[line - 2].trimmingCharacters(in: .whitespaces)
        return above.hasPrefix("//") && carriesAllowMarker(above)
    }

    /// The name before the innermost unclosed `(` that holds `pos`, looking
    /// through ``transparentCallees`` and bare parentheses. Nil when an
    /// unclosed `{` or `[` comes first.
    private static func callee(_ s: [Character], before pos: Int) -> String? {
        var from = pos
        while true {
            guard let (name, paren) = enclosingCall(s, before: from) else { return nil }
            if let name, !transparentCallees.contains(name) { return name }
            from = paren
        }
    }

    /// The innermost unclosed `(` before `pos` and the identifier before it
    /// (nil for a bare parenthesis).
    private static func enclosingCall(_ s: [Character], before pos: Int) -> (String?, Int)? {
        var parens = 0, braces = 0, brackets = 0
        var i = pos - 1
        while i >= 0 {
            switch s[i] {
            case ")": parens += 1
            case "}": braces += 1
            case "]": brackets += 1
            case "{":
                if braces == 0 { return nil }
                braces -= 1
            case "[":
                if brackets == 0 { return nil }
                brackets -= 1
            case "(":
                if parens == 0 && braces == 0 && brackets == 0 {
                    var e = i - 1
                    while e >= 0 && s[e] == " " { e -= 1 }
                    var b = e
                    while b >= 0 && (s[b].isLetter || s[b].isNumber || s[b] == "_") { b -= 1 }
                    return (b < e ? String(s[(b + 1)...e]) : nil, i)
                }
                if parens > 0 { parens -= 1 }
            default: break
            }
            i -= 1
        }
        return nil
    }

    /// The label of the argument the literal is part of: `verbatim` for
    /// `Text(verbatim: "x")`, and `systemImage` for both branches of
    /// `systemImage: on ? "a" : "b"`. Nil for an unlabelled argument.
    private static func label(_ s: [Character], before pos: Int) -> String? {
        var depth = 0
        var i = pos - 1
        while i >= 0 {
            let c = s[i]
            if c == ")" || c == "]" || c == "}" { depth += 1 }
            else if c == "(" || c == "[" || c == "{" {
                if depth == 0 { break }
                depth -= 1
            } else if c == "," && depth == 0 { break }
            i -= 1
        }
        var b = i + 1
        while b < pos && (s[b] == " " || s[b] == "\n") { b += 1 }
        var e = b
        while e < pos && (s[e].isLetter || s[e].isNumber || s[e] == "_") { e += 1 }
        guard e > b else { return nil }
        var colon = e
        while colon < pos && s[colon] == " " { colon += 1 }
        guard colon < pos, s[colon] == ":", colon + 1 < s.count, s[colon + 1] != ":" else { return nil }
        return String(s[b..<e])
    }

    /// `title` for `content.title = "x"` and `self.lastError = on ? "a" : b`:
    /// the last component of the target of the plain assignment the literal
    /// is the right-hand side of, on its line. Nil for anything else, `==`
    /// included, and for a literal inside a call on that right-hand side.
    private static func assignedProperty(_ s: [Character], before pos: Int) -> String? {
        var e = pos - 1
        var depth = 0
        while e >= 0 {
            let c = s[e]
            if c == "\n" || c == ";" { return nil }
            if c == ")" || c == "]" || c == "}" { depth += 1 }
            if c == "(" || c == "[" || c == "{" {
                if depth == 0 { return nil }
                depth -= 1
            }
            if c == "=" && depth == 0 {
                let before = e > 0 ? s[e - 1] : " "
                let after = e + 1 < s.count ? s[e + 1] : " "
                if !"=!<>+-*/".contains(before) && after != "=" { break }
            }
            e -= 1
        }
        guard e >= 1 else { return nil }
        e -= 1
        while e >= 0 && s[e] == " " { e -= 1 }
        var b = e
        while b >= 0 && (s[b].isLetter || s[b].isNumber || s[b] == "_") { b -= 1 }
        return b < e ? String(s[(b + 1)...e]) : nil
    }

    /// Lines inside a `#if DEBUG` branch (its `#else` is release code).
    private static func debugLines(_ lines: [String]) -> Set<Int> {
        var stack: [Bool] = []
        var result: Set<Int> = []
        for (index, raw) in lines.enumerated() {
            let line = raw.trimmingCharacters(in: .whitespaces)
            if line.hasPrefix("#if") {
                stack.append(line == "#if DEBUG")
            } else if line.hasPrefix("#else") || line.hasPrefix("#elseif") {
                if !stack.isEmpty { stack[stack.count - 1] = false }
            } else if line.hasPrefix("#endif") {
                _ = stack.popLast()
            }
            if stack.contains(true) { result.insert(index + 1) }
        }
        return result
    }
}
