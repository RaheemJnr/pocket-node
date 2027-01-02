import Foundation
@preconcurrency import PocketNodeCore

/// The iPhone half of the shared journal's storage: one UTF-8 file in the
/// app's Application Support folder, beside `wallet.json`.
///
/// Readable after the first unlock, so a failure that happens while the phone
/// is locked can still be recorded, and excluded from backup like the rest of
/// that folder. The shared `ErrorJournal` redacts the text before it gets here.
///
/// A failure is reported as nil or false; the shared `JournalFileStorage`
/// turns it into the exception the journal catches and logs.
final class FileJournalStorage: NSObject, JournalFile, @unchecked Sendable {
    static let fileName = "error_journal.log"

    private let url: URL

    init(url: URL = AppDirectories.url().appendingPathComponent(FileJournalStorage.fileName)) {
        self.url = url
    }

    /// This file as the storage the shared journal takes.
    var journalStorage: JournalFileStorage { JournalFileStorage(file: self) }

    func exists() -> Bool {
        FileManager.default.fileExists(atPath: url.path)
    }

    func readText() -> String? {
        do {
            // Tolerant: one bad byte must not make the file unreadable for
            // good, which would stop anything being saved again.
            return String(decoding: try Data(contentsOf: url), as: UTF8.self)
        } catch {
            NSLog("FileJournalStorage read: %@", String(describing: error))
            return nil
        }
    }

    func writeText(text: String) -> Bool {
        do {
            try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
            try Data(text.utf8).write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        } catch {
            NSLog("FileJournalStorage write: %@", String(describing: error))
            return false
        }
        // An atomic write replaces the file, so the flag is set every time.
        var file = url
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? file.setResourceValues(values)
        return true
    }

    func deleteFile() -> Bool {
        guard exists() else { return true }
        do {
            try FileManager.default.removeItem(at: url)
            return true
        } catch {
            NSLog("FileJournalStorage delete: %@", String(describing: error))
            return false
        }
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
