import Foundation
@preconcurrency import PocketNodeCore

/// The iPhone half of the shared `JournalStorage`: one UTF-8 file in the
/// app's Application Support folder, beside `wallet.json`.
///
/// Readable after the first unlock, so a failure that happens while the phone
/// is locked can still be recorded, and excluded from backup like the rest of
/// that folder. The shared `ErrorJournal` redacts the text before it gets here.
///
/// The conformance is added at run time (``journalStorage``). The shared
/// `read(): String?` is a throwing Objective-C requirement with an optional
/// result, which Swift cannot declare: a `String?` witness is refused, and a
/// `String` one crashes the compiler (Swift 6) or the app (Swift 5). So the
/// three methods carry the protocol's selectors themselves.
final class FileJournalStorage: NSObject, @unchecked Sendable {
    static let fileName = "error_journal.log"

    private let url: URL

    init(url: URL = AppDirectories.url().appendingPathComponent(FileJournalStorage.fileName)) {
        self.url = url
    }

    /// This file as the protocol the shared journal takes.
    var journalStorage: any JournalStorage {
        _ = Self.conformance
        // Succeeds once the protocol is added; the journal tests would trap.
        return (self as AnyObject) as! any JournalStorage
    }

    private static let conformance: Bool = class_addProtocol(FileJournalStorage.self, JournalStorage.self as Protocol)

    /// Nil with no error is "nothing stored"; nil with an error is a failure.
    @objc(readAndReturnError:)
    func read(error: NSErrorPointer) -> NSString? {
        guard FileManager.default.fileExists(atPath: url.path) else { return nil }
        do {
            return try String(contentsOf: url, encoding: .utf8) as NSString
        } catch let failure {
            error?.pointee = failure as NSError
            return nil
        }
    }

    @objc(writeText:error:)
    func write(text: String) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data(text.utf8).write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        // An atomic write replaces the file, so the flag is set every time.
        var file = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? file.setResourceValues(values)
    }

    @objc(deleteAndReturnError:)
    func delete() throws {
        guard FileManager.default.fileExists(atPath: url.path) else { return }
        try FileManager.default.removeItem(at: url)
    }
}

/// The device's time zone for the journal's copy-all text, per timestamp so
/// daylight saving applies.
final class DeviceTimeZoneOffset: NSObject, TimeZoneOffset, @unchecked Sendable {
    func offsetMs(atMs: Int64) -> Int64 {
        let date = Date(timeIntervalSince1970: TimeInterval(atMs) / 1000)
        return Int64(TimeZone.current.secondsFromGMT(for: date)) * 1000
    }
}
