import XCTest
@testable import PocketNode

/// Every monospaced text (addresses, hashes, hex) is typeset with
/// `.machineText()`, so a hyphenating UI language such as Spanish cannot
/// break an address with a "-". Source scan: the modifier must follow the
/// monospaced font within the next few lines of the same view.
final class MachineTextGuardTests: XCTestCase {

    static let monospaced = try! NSRegularExpression(pattern: #"\.monospaced\(\)|design: \.monospaced|\.fontDesign\((?:\.monospaced|monospaced \?)"#)

    static func offenders(in text: String, path: String) -> [String] {
        let lines = text.components(separatedBy: "\n")
        var out: [String] = []
        for (i, line) in lines.enumerated() {
            let range = NSRange(location: 0, length: (line as NSString).length)
            guard monospaced.firstMatch(in: line, range: range) != nil else { continue }
            let window = lines[i..<min(lines.count, i + 5)].joined(separator: "\n")
            if !window.contains(".machineText(") { out.append("\(path):\(i + 1): \(line.trimmingCharacters(in: .whitespaces))") }
        }
        return out
    }

    func testEveryMonospacedTextIsTypesetAsMachineText() throws {
        let files = try SourceFiles.allAppSources().filter { !$0.path.hasSuffix("Theme/MachineText.swift") }
        var checked = 0
        var offenders: [String] = []
        for file in files {
            checked += file.text.components(separatedBy: "monospaced").count - 1
            offenders += Self.offenders(in: file.text, path: file.path)
        }
        XCTAssertGreaterThan(checked, 10, "the scan found the monospaced texts")
        XCTAssertEqual(offenders, [], offenders.joined(separator: "\n"))
    }

    func testTheScanCatchesAMissingModifier() {
        let bad = """
            Text(address)
                .font(.footnote.monospaced())
                .foregroundStyle(.secondary)
            """
        XCTAssertEqual(Self.offenders(in: bad, path: "x").count, 1)
        let good = bad + "\n        .machineText()"
        XCTAssertEqual(Self.offenders(in: good, path: "x"), [])
    }
}
