@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The iPhone half of the error journal: the file, what Send and the DAO
/// record, and what Node Status shows of it.
@MainActor
final class ErrorJournalWiringTests: XCTestCase {

    private var fileURL: URL!
    private var journal: ErrorJournal!

    override func setUp() async throws {
        fileURL = FileManager.default.temporaryDirectory
            .appendingPathComponent(UUID().uuidString, isDirectory: true)
            .appendingPathComponent(FileJournalStorage.fileName)
        journal = makeJournal()
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: fileURL.deletingLastPathComponent())
        journal = nil
    }

    private func makeJournal() -> ErrorJournal {
        ErrorJournal(
            storage: FileJournalStorage(url: fileURL).journalStorage,
            clock: SystemClock.shared,
            logger: NSLogLogger(),
            timeZone: DeviceTimeZoneOffset()
        )
    }

    private func sendAndConfirm(_ result: Result<String, SendError>) async {
        let service = FakeSendService()
        service.sendResult = result
        let model = SendViewModel(service: service, amountLocale: .enUS, journal: journal)
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")
        await model.submit()
        await model.confirm()
        XCTAssertEqual(service.sendCalls.count, 1)
    }

    func testAFailedBroadcastRecordsOneEntryThatSurvivesARelaunch() async {
        await sendAndConfirm(.failure(SendError(message: "Could not send", detail: "PoolRejectedRBF")))

        // A second journal reads the file, not the first one's cache.
        let entries = makeJournal().entries()
        XCTAssertEqual(entries.count, 1)
        XCTAssertEqual(entries.first?.tag, "send")
        XCTAssertEqual(entries.first?.message, "PoolRejectedRBF")
    }

    func testACancelledOrAcceptedSendRecordsNothing() async {
        await sendAndConfirm(.failure(.cancelled))
        await sendAndConfirm(.success(SendFixtures.txHash))

        XCTAssertTrue(journal.entries().isEmpty)
    }

    func testAnAddressInAMessageIsRedacted() async throws {
        let address = SendFixtures.testnetAddress
        await sendAndConfirm(.failure(SendError(message: "Could not send", detail: "rejected for \(address)")))

        let stored = try String(contentsOf: fileURL, encoding: .utf8)
        XCTAssertFalse(stored.contains(address))
        XCTAssertTrue(stored.contains("rejected for ckt1"))
    }

    func testCopyAllIsNewestFirstOneLinePerEntry() {
        journal.record(tag: "send", message: "first")
        journal.record(tag: "dao", message: "second\nline")
        var copied: [String] = []
        // From the file: the shared journal flattens a message's line breaks
        // when it stores it, not in the copy it holds in memory.
        let model = AppErrorsModel(journal: makeJournal(), copy: { copied.append($0) })

        model.copyAll()

        let lines = copied.first?.components(separatedBy: "\n") ?? []
        XCTAssertEqual(lines.count, 2)
        let stamp = #"^\[\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\] "#
        XCTAssertNotNil(lines.first?.range(of: stamp + "dao: second line$", options: .regularExpression))
        XCTAssertNotNil(lines.last?.range(of: stamp + "send: first$", options: .regularExpression))
    }

    func testTheScreenShowsTheNewestFiveAndCopiesThemAll() {
        for i in 1...7 { journal.record(tag: "send", message: "error \(i)") }
        var copied = ""
        let model = AppErrorsModel(journal: journal, copy: { copied = $0 })

        model.reload()
        model.copyAll()

        XCTAssertEqual(model.entries.map(\.message), ["error 7", "error 6", "error 5", "error 4", "error 3"])
        XCTAssertEqual(copied.components(separatedBy: "\n").count, 7)
    }

    func testClearRemovesTheFileAndEmptiesTheScreen() {
        journal.record(tag: "send", message: "error")
        let model = AppErrorsModel(journal: journal, copy: { _ in })
        model.reload()
        XCTAssertTrue(FileManager.default.fileExists(atPath: fileURL.path))

        model.clear()

        XCTAssertTrue(model.entries.isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: fileURL.path))
    }

    func testAFileThatCannotBeReadOrWrittenIsNotACrash() throws {
        // A folder where the file should be: every read and write fails, and
        // the failure has to reach the shared journal as a Kotlin exception.
        try FileManager.default.createDirectory(at: fileURL, withIntermediateDirectories: true)

        XCTAssertTrue(journal.entries().isEmpty)
        journal.record(tag: "send", message: "error")

        XCTAssertEqual(journal.entries().map(\.message), ["error"])
    }

    func testAFileThatCannotBeDeletedIsNotACrash() throws {
        journal.record(tag: "send", message: "error")
        let directory = fileURL.deletingLastPathComponent().path
        try FileManager.default.setAttributes([.posixPermissions: 0o500], ofItemAtPath: directory)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: directory) }

        journal.clear()

        XCTAssertTrue(journal.entries().isEmpty)
        XCTAssertTrue(FileManager.default.fileExists(atPath: fileURL.path))
    }

    func testNothingStoredIsAnEmptyJournal() {
        XCTAssertTrue(journal.entries().isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: fileURL.path))
    }

    func testTheFileIsExcludedFromBackup() throws {
        journal.record(tag: "send", message: "error")

        let values = try fileURL.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(values.isExcludedFromBackup, true)
    }
}
