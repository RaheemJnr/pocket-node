import XCTest

/// W3: no wallet write flow takes the write lock while it already holds it.
///
/// The lock is not reentrant: a nested `withLock` waits for itself forever.
/// Three shapes are flagged, inside any `...Locked` function and inside any
/// closure handed to the lock:
/// 1. a literal `withLock` or `withLockIfFree`;
/// 2. a call to a function whose own body takes the lock;
/// 3. the same, one level further (a helper that calls such a function).
///
/// A text scan, not a parser. A taker is any function whose body calls
/// `.withLock(` or `.withLockIfFree(` on any receiver (every call site today
/// is on a `WalletWriteLock`; `NSLock.withLock` would be a false positive).
/// A function body starts at the first `{` after its parameter list, so a
/// closure default argument is not mistaken for it. Known limits: a closure
/// stored in a property and called inside a lock body, a call through a
/// protocol witness, a name shared with a function that does not take the
/// lock (only unqualified and `self.` calls count then), and nesting deeper
/// than two calls are not seen.
final class LockNestingSourceGuardTests: XCTestCase {

    func testNoLockIsTakenInsideALockedCoreOrALockBody() throws {
        let sources = try SourceFiles.allAppSources()
            .filter { !$0.path.hasSuffix("Services/Wallet/WalletWriteLock.swift") }
            .map { ($0.path, Self.strippingComments($0.text)) }
        let takers = Self.lockTakingFunctions(in: sources.map(\.1))
        var checkedLocked = 0
        var checkedBodies = 0
        for (path, text) in sources {
            var bodies: [String] = []
            for body in Self.bodies(afterMatching: #"func\s+\w+Locked\b"#, in: text) {
                checkedLocked += 1
                bodies.append(body)
            }
            for body in Self.lockBodies(in: text) {
                checkedBodies += 1
                bodies.append(body)
            }
            for body in bodies {
                XCTAssertFalse(body.contains("withLock"), "\(path): a lock is taken inside a lock")
                if let name = Self.callsATaker(takers, in: body) {
                    XCTFail("\(path): calls \(name), which takes the lock, from inside a lock")
                }
            }
        }
        XCTAssertGreaterThan(checkedBodies, 3, "the scan found the lock call sites")
        XCTAssertGreaterThanOrEqual(checkedLocked, 1, "the switcher's core is one")
        XCTAssertFalse(takers.isEmpty, "the scan found functions that take the lock")
    }

    // MARK: - Negative controls

    func testTheScanSeesALiteralNestedLock() {
        let bad = Self.strippingComments("""
            func applyLocked() async { await writeLock.withLock { } }
            func other() async { await writeLock.withLock(timeout: .seconds(3)) { await writeLock.withLockIfFree { } } }
            """)
        XCTAssertTrue(Self.bodies(afterMatching: #"func\s+\w+Locked\b"#, in: bad).contains { $0.contains("withLock") })
        XCTAssertTrue(Self.lockBodies(in: bad).contains { $0.contains("withLock") })
    }

    /// The H1 shape: the body does not say `withLock`, it calls a helper that
    /// does.
    func testTheScanSeesAHelperThatTakesTheLock() {
        let source = Self.strippingComments("""
            func settle() async { await writeLock.withLockIfFree { } }
            func outer() async { await writeLock.withLock(timeout: .seconds(3)) { await settle() } }
            func innerLocked() async { await settle() }
            func fine() async { await writeLock.withLock { plain() } }
            """)
        let takers = Self.lockTakingFunctions(in: [source])
        XCTAssertTrue(takers.contains("settle"))
        XCTAssertTrue(takers.contains("outer"), "a function that takes the lock takes it")
        XCTAssertFalse(takers.contains("plain"))
        let offending = Self.lockBodies(in: source).filter { Self.callsATaker(takers, in: $0) != nil }
        XCTAssertEqual(offending.count, 1)
        let lockedOffending = Self.bodies(afterMatching: #"func\s+\w+Locked\b"#, in: source).filter {
            Self.callsATaker(takers, in: $0) != nil
        }
        XCTAssertEqual(lockedOffending.count, 1)
    }

    /// One level further: a helper that calls a function that takes the lock.
    func testTheScanSeesAHelperOfAHelper() {
        let source = Self.strippingComments("""
            func settle() async { await writeLock.withLockIfFree { } }
            func helper() async { await settle() }
            func outer() async { await writeLock.withLock { await helper() } }
            """)
        let takers = Self.lockTakingFunctions(in: [source])
        XCTAssertTrue(takers.contains("helper"))
        XCTAssertTrue(Self.lockBodies(in: source).contains { Self.callsATaker(takers, in: $0) != nil })
    }

    /// A closure default argument is not the function's body.
    func testAClosureDefaultArgumentIsNotTheBody() {
        let source = Self.strippingComments("""
            func settle(now: @escaping () -> Int = { 0 }) async { await writeLock.withLock { } }
            func other(now: @escaping () -> Int = { 0 }) async { plain() }
            """)
        let takers = Self.lockTakingFunctions(in: [source])
        XCTAssertTrue(takers.contains("settle"))
        XCTAssertFalse(takers.contains("other"))
    }

    /// Any receiver counts, not only `writeLock`.
    func testAnyReceiverNameTakesTheLock() {
        let source = Self.strippingComments("""
            func settle() async { await lock.withLock { } }
            func outer() async { await writeLock.withLock { await settle() } }
            """)
        let takers = Self.lockTakingFunctions(in: [source])
        XCTAssertTrue(takers.contains("settle"))
        XCTAssertTrue(Self.lockBodies(in: source).contains { Self.callsATaker(takers, in: $0) != nil })
    }

    func testCommentStrippingKeepsStringLiterals() {
        let stripped = Self.strippingComments(#"let url = "https://example.com/a" // comment withLock"#)
        XCTAssertTrue(stripped.contains("https://example.com/a"))
        XCTAssertFalse(stripped.contains("withLock"))
    }

    // MARK: - Scanning

    /// Functions that take the lock: those whose bodies call the write lock,
    /// plus (one level) those whose bodies call one of those. A name is
    /// `qualified` when every function of that name takes the lock, so a call
    /// through any receiver counts; otherwise only an unqualified call does,
    /// since `keyStore.foo()` may be a different `foo`.
    struct Takers {
        var names: Set<String> = []
        var qualified: Set<String> = []
        var isEmpty: Bool { names.isEmpty }
        func contains(_ name: String) -> Bool { names.contains(name) }
    }

    private static func lockTakingFunctions(in sources: [String]) -> Takers {
        var definitions: [String: [String]] = [:]
        guard let regex = try? NSRegularExpression(pattern: #"func\s+(\w+)"#) else { return Takers() }
        for text in sources {
            let range = NSRange(text.startIndex..., in: text)
            for match in regex.matches(in: text, range: range) {
                guard let full = Range(match.range, in: text), let nameRange = Range(match.range(at: 1), in: text),
                      let open = bodyBrace(afterFunctionNameAt: full.upperBound, in: text)
                else { continue }
                // A requirement has no body: the next line already declares something else.
                let signature = text[full.upperBound..<open]
                if signature.range(of: #"\n\s*(///|func |var |let |init|\}|case |@)"#, options: .regularExpression) != nil { continue }
                guard let body = braced(text, from: open) else { continue }
                definitions[String(text[nameRange]), default: []].append(body)
            }
        }
        func takes(_ body: String) -> Bool { body.contains(".withLock(") || body.contains(".withLockIfFree(") || body.contains(".withLock {") || body.contains(".withLockIfFree {") }
        var direct: Set<String> = []
        for (name, bodies) in definitions where bodies.contains(where: takes) { direct.insert(name) }
        var result = Takers(names: direct)
        for (name, bodies) in definitions where !direct.contains(name) {
            if bodies.contains(where: { body in direct.contains { calls($0, in: body, qualifiedToo: false) } }) {
                result.names.insert(name)
            }
        }
        for name in result.names {
            let all = definitions[name] ?? []
            if all.allSatisfy({ body in takes(body) || result.names.contains(where: { calls($0, in: body, qualifiedToo: false) }) }) {
                result.qualified.insert(name)
            }
        }
        return result
    }

    private static func calls(_ name: String, in body: String, qualifiedToo: Bool) -> Bool {
        let escaped = NSRegularExpression.escapedPattern(for: name)
        let pattern = qualifiedToo ? #"(?<!func )\b"# + escaped + #"\("# : #"(?<![\w.])"# + escaped + #"\(|\bself\."# + escaped + #"\("#
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return false }
        return regex.firstMatch(in: body, range: NSRange(body.startIndex..., in: body)) != nil
    }

    /// Whether `body` calls a function that takes the lock.
    private static func callsATaker(_ takers: Takers, in body: String) -> String? {
        takers.names.first { calls($0, in: body, qualifiedToo: takers.qualified.contains($0)) }
    }

    /// Removes `//` comments, leaving string literals alone.
    private static func strippingComments(_ text: String) -> String {
        var out = ""
        var inString = false
        var iterator = text.makeIterator()
        var previous: Character?
        var skipping = false
        while let ch = iterator.next() {
            if skipping {
                if ch == "\n" { skipping = false; out.append(ch); previous = ch }
                continue
            }
            if inString {
                out.append(ch)
                if ch == "\"", previous != "\\" { inString = false }
                previous = (ch == "\\" && previous == "\\") ? nil : ch
                continue
            }
            if ch == "\"" { inString = true; out.append(ch); previous = ch; continue }
            if ch == "/", previous == "/" {
                out.removeLast()
                skipping = true
                previous = nil
                continue
            }
            out.append(ch)
            previous = ch
        }
        return out
    }

    /// The text between the braces that follow each match of `pattern`.
    private static func bodies(afterMatching pattern: String, in text: String) -> [String] {
        guard let regex = try? NSRegularExpression(pattern: pattern) else { return [] }
        let range = NSRange(text.startIndex..., in: text)
        return regex.matches(in: text, range: range).compactMap { match in
            guard let r = Range(match.range, in: text),
                  let open = bodyBrace(afterFunctionNameAt: r.upperBound, in: text)
            else { return nil }
            return braced(text, from: open)
        }
    }

    /// The `{` that opens a function's body: the first one after its
    /// parameter list closes, so a closure default argument does not count.
    private static func bodyBrace(afterFunctionNameAt start: String.Index, in text: String) -> String.Index? {
        var index = start
        if index < text.endIndex, text[index] == "<" {
            var depth = 0
            while index < text.endIndex {
                if text[index] == "<" { depth += 1 }
                if text[index] == ">" {
                    depth -= 1
                    if depth == 0 { index = text.index(after: index); break }
                }
                index = text.index(after: index)
            }
        }
        guard index < text.endIndex, text[index] == "(" else { return text[start...].firstIndex(of: "{") }
        var depth = 0
        while index < text.endIndex {
            if text[index] == "(" { depth += 1 }
            if text[index] == ")" {
                depth -= 1
                if depth == 0 { index = text.index(after: index); break }
            }
            index = text.index(after: index)
        }
        return text[index...].firstIndex(of: "{")
    }

    /// The closure bodies of every `withLock { }`, `withLock(timeout: x) { }`
    /// and `withLockIfFree { }` call.
    private static func lockBodies(in text: String) -> [String] {
        guard let regex = try? NSRegularExpression(pattern: #"\.withLock(IfFree)?\b"#) else { return [] }
        let range = NSRange(text.startIndex..., in: text)
        return regex.matches(in: text, range: range).compactMap { match in
            guard let r = Range(match.range, in: text) else { return nil }
            var index = r.upperBound
            if index < text.endIndex, text[index] == "(" {
                var depth = 0
                while index < text.endIndex {
                    if text[index] == "(" { depth += 1 }
                    if text[index] == ")" {
                        depth -= 1
                        if depth == 0 { index = text.index(after: index); break }
                    }
                    index = text.index(after: index)
                }
            }
            while index < text.endIndex, text[index].isWhitespace { index = text.index(after: index) }
            guard index < text.endIndex, text[index] == "{" else { return nil }
            return braced(text, from: index)
        }
    }

    private static func braced(_ text: String, from open: String.Index) -> String? {
        var depth = 0
        var index = open
        while index < text.endIndex {
            if text[index] == "{" { depth += 1 }
            if text[index] == "}" {
                depth -= 1
                if depth == 0 { return String(text[text.index(after: open)..<index]) }
            }
            index = text.index(after: index)
        }
        return nil
    }
}
