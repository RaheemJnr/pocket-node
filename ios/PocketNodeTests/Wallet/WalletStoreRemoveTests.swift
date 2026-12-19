import XCTest

@testable import PocketNode

/// `WalletStore.remove(id:makeActive:now:)` and the removed-wallet journal
/// (`removedWallets`): the record and its tombstone in one atomic write, every
/// refusal leaving the bytes alone, and the journal carried through every
/// other write.
final class WalletStoreRemoveTests: XCTestCase {
    private var directory: URL!
    private var counter: WriteCountingFileManager!
    private var store: WalletStore!

    override func setUp() {
        super.setUp()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.walletStoreRemove-\(UUID().uuidString)")
        counter = WriteCountingFileManager()
        store = WalletStore(directory: directory, fileManager: counter)
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: directory)
        directory = nil
        counter = nil
        store = nil
        super.tearDown()
    }

    private var walletFile: URL { directory.appendingPathComponent("wallet.json") }
    private func fileBytes() throws -> Data { try Data(contentsOf: walletFile) }

    private func record(
        _ id: String,
        parent: String? = nil,
        accountIndex: Int = 0,
        lastActiveAt: Int64? = nil
    ) -> WalletRecord {
        WalletRecord(
            id: id,
            name: "Wallet \(id)",
            type: "mnemonic",
            derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "ckb1-\(id)",
            testnetAddress: "ckt1-\(id)",
            createdAt: 1_700_000_000_000,
            parentWalletId: parent,
            accountIndex: accountIndex,
            lastActiveAt: lastActiveAt
        )
    }

    /// A list of `ids`, the first active.
    private func seed(_ ids: [String]) throws {
        try store.save(record(ids[0]))
        for id in ids.dropFirst() {
            try store.beginAdd(record(id))
            try store.commitAdd(id: id)
        }
    }

    private func object() throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: try fileBytes()) as? [String: Any])
    }

    private func writeJSON(_ object: Any) throws {
        try JSONSerialization.data(withJSONObject: object).write(to: walletFile)
    }

    private func encoded(_ record: WalletRecord) throws -> [String: Any] {
        try XCTUnwrap(JSONSerialization.jsonObject(with: try JSONEncoder().encode(record)) as? [String: Any])
    }

    private func document(
        format: Int = 2,
        active: String,
        wallets: [WalletRecord],
        removed: Any? = nil
    ) throws -> [String: Any] {
        var doc = try encoded(wallets.first { $0.id == active } ?? wallets[0])
        doc["format"] = format
        doc["activeWalletId"] = active
        doc["wallets"] = try wallets.map(encoded)
        if let removed { doc["removedWallets"] = removed }
        return doc
    }

    private func tombstone(_ id: String, keysGone: Bool = false, purged: [String] = []) -> [String: Any] {
        ["id": id, "removedAt": 5, "keysGone": keysGone, "purgedNetworks": purged]
    }

    // MARK: - One write

    func testRemovingANonActiveWalletIsOneWriteThatDropsTheRecordAndCreatesTheTombstone() throws {
        try seed(["A", "B", "C"])
        let writesBefore = counter.writes

        try store.remove(id: "B", makeActive: nil, now: 50)

        XCTAssertEqual(counter.writes - writesBefore, 1, "record and tombstone land in ONE write")
        guard case .loaded(let list, isReadOnly: false) = store.loadState() else { return XCTFail() }
        XCTAssertEqual(list.records.map(\.id), ["A", "C"])
        XCTAssertEqual(list.activeWalletId, "A")
        XCTAssertEqual(store.removedWallets(), [RemovedWallet(id: "B", removedAt: 50)])
        // The same file holds both halves.
        let doc = try object()
        XCTAssertEqual((doc["wallets"] as? [[String: Any]])?.count, 2)
        XCTAssertEqual((doc["removedWallets"] as? [[String: Any]])?.first?["id"] as? String, "B")
    }

    func testRemovingTheActiveWalletMakesTheNextActiveInTheSameWrite() throws {
        try seed(["A", "B", "C"])
        let writesBefore = counter.writes

        try store.remove(id: "A", makeActive: "C", now: 77)

        XCTAssertEqual(counter.writes - writesBefore, 1)
        guard case .loaded(let list, isReadOnly: false) = store.loadState() else { return XCTFail() }
        XCTAssertEqual(list.records.map(\.id), ["B", "C"])
        XCTAssertEqual(list.activeWalletId, "C")
        XCTAssertEqual(list.active.lastActiveAt, 77, "the new active wallet is stamped")
        XCTAssertEqual(store.removedWallets().map(\.id), ["A"])
        XCTAssertEqual(try object()["activeWalletId"] as? String, "C")
        XCTAssertEqual(try object()["id"] as? String, "C", "the v1 projection follows the active record")
    }

    func testANextWalletIsIgnoredWhenTheRemovedWalletIsNotActive() throws {
        try seed(["A", "B", "C"])
        try store.remove(id: "B", makeActive: "C", now: 9)
        guard case .loaded(let list, isReadOnly: false) = store.loadState() else { return XCTFail() }
        XCTAssertEqual(list.activeWalletId, "A")
        XCTAssertNotEqual(list.records.first { $0.id == "C" }?.lastActiveAt, 9)
    }

    // MARK: - Every refusal leaves the bytes alone

    private func assertRefusal(
        _ expected: WalletStoreError,
        id: String,
        next: String? = nil,
        file: StaticString = #filePath,
        line: UInt = #line
    ) throws {
        let before = try fileBytes()
        let writes = counter.writes
        XCTAssertThrowsError(try store.remove(id: id, makeActive: next, now: 1), file: file, line: line) {
            XCTAssertEqual($0 as? WalletStoreError, expected, file: file, line: line)
        }
        XCTAssertEqual(try fileBytes(), before, "bytes unchanged", file: file, line: line)
        XCTAssertEqual(counter.writes, writes, "nothing written", file: file, line: line)
    }

    func testAnUnlistedIdIsRefused() throws {
        try seed(["A", "B"])
        try assertRefusal(.walletIdMismatch, id: "Z")
    }

    func testTheOnlyWalletCannotBeRemoved() throws {
        try seed(["A"])
        try assertRefusal(.emptyList, id: "A", next: "A")
    }

    func testAWalletWithAListedSubAccountIsRefusedWithTheCount() throws {
        try seed(["A", "B"])
        // A real account: journalled, then listed by `commitAdd`, which keeps
        // its parent fields.
        try store.beginAdd(record("C", parent: "A", accountIndex: 1))
        try store.commitAdd(id: "C")
        XCTAssertEqual(store.record(id: "C")?.parentWalletId, "A")
        try assertRefusal(.hasSubAccounts(1), id: "A", next: "B")
    }

    func testAWalletWithAPendingSubAccountIsRefused() throws {
        try seed(["A", "B"])
        try store.beginAdd(record("P", parent: "A", accountIndex: 1))
        try assertRefusal(.hasSubAccounts(1), id: "A", next: "B")
        try assertRefusal(.hasSubAccounts(1), id: "A", next: nil)
    }

    func testListedAndPendingChildrenAreBothCounted() throws {
        try seed(["A", "B"])
        try store.beginAdd(record("L", parent: "A", accountIndex: 2))
        try store.commitAdd(id: "L")
        try store.beginAdd(record("P", parent: "A", accountIndex: 1))
        try assertRefusal(.hasSubAccounts(2), id: "A", next: "B")
    }

    func testTheActiveWalletNeedsAUsableNext() throws {
        try seed(["A", "B"])
        try assertRefusal(.walletIdMismatch, id: "A", next: nil)
        try assertRefusal(.walletIdMismatch, id: "A", next: "Z")
        try assertRefusal(.walletIdMismatch, id: "A", next: "A")
    }

    func testAReadOnlyListIsNeverWritten() throws {
        try writeJSON(try document(format: 3, active: "A", wallets: [record("A"), record("B")]))
        let before = try fileBytes()
        XCTAssertThrowsError(try store.remove(id: "B", makeActive: nil, now: 1)) {
            XCTAssertEqual($0 as? WalletStoreError, .newerFormat)
        }
        XCTAssertEqual(try fileBytes(), before)
    }

    func testAnUnreadableOrMissingListIsRefused() throws {
        XCTAssertThrowsError(try store.remove(id: "A", makeActive: nil, now: 1)) {
            XCTAssertEqual($0 as? WalletStoreError, .emptyList)
        }
        XCTAssertFalse(store.hasWallet)
        try Data("not json".utf8).write(to: walletFile)
        XCTAssertThrowsError(try store.remove(id: "A", makeActive: nil, now: 1)) {
            XCTAssertEqual($0 as? WalletStoreError, .unreadable)
        }
    }

    // MARK: - The journal rides through every other write

    func testRemovedWalletsSurviveEveryOtherWrite() throws {
        try seed(["A", "B", "C"])
        try store.remove(id: "C", makeActive: nil, now: 3)
        func tombstones() -> [String] { store.removedWallets().map(\.id) }
        XCTAssertEqual(tombstones(), ["C"])

        try store.save(record("A"))
        XCTAssertEqual(tombstones(), ["C"], "save")
        try store.mutate { $0.records[0] = $0.records[0].with(lastActiveAt: 7) }
        XCTAssertEqual(tombstones(), ["C"], "mutate")
        try store.update(id: "A") { $0.with(name: "Renamed") }
        XCTAssertEqual(tombstones(), ["C"], "update")
        try store.setActive("B", now: 9)
        XCTAssertEqual(tombstones(), ["C"], "setActive")
        try store.beginAdd(record("N"))
        XCTAssertEqual(tombstones(), ["C"], "beginAdd")
        try store.commitAdd(id: "N")
        XCTAssertEqual(tombstones(), ["C"], "commitAdd")
        try store.beginAdd(record("Q"))
        try store.abandonAdd(id: "Q")
        XCTAssertEqual(tombstones(), ["C"], "abandonAdd")
        try store.remove(id: "N", makeActive: nil, now: 11)
        XCTAssertEqual(tombstones(), ["C", "N"], "a second removal")
        try store.markRemoved(id: "C", keysGone: true)
        XCTAssertEqual(tombstones(), ["C", "N"], "markRemoved")
    }

    func testAListWithNoTombstonesWritesNoJournalKey() throws {
        try seed(["A", "B"])
        XCTAssertNil(try object()["removedWallets"], "encoded only when non-empty")
        try store.remove(id: "B", makeActive: nil, now: 1)
        XCTAssertNotNil(try object()["removedWallets"])
        try store.dropRemoved(id: "B")
        XCTAssertNil(try object()["removedWallets"])
    }

    func testADocumentWithoutTheJournalStillDecodes() throws {
        try writeJSON(try document(active: "A", wallets: [record("A"), record("B")]))
        XCTAssertTrue(store.removedWallets().isEmpty)
        XCTAssertEqual(store.record(id: "B")?.id, "B")
    }

    // MARK: - Lenient decode

    func testABadJournalNeverMakesTheListUnreadable() throws {
        try writeJSON(try document(active: "A", wallets: [record("A")], removed: "nonsense"))
        XCTAssertEqual(store.load()?.id, "A")
        XCTAssertTrue(store.removedWallets().isEmpty)

        try writeJSON(try document(active: "A", wallets: [record("A")], removed: [["id": 5]]))
        XCTAssertEqual(store.load()?.id, "A")
        XCTAssertTrue(store.removedWallets().isEmpty)
    }

    func testOneBadEntryDoesNotCostTheValidOnes() throws {
        try writeJSON(try document(
            active: "A",
            wallets: [record("A")],
            removed: [tombstone("X"), ["id": "Y"], tombstone("Z", keysGone: true, purged: ["mainnet"])]
        ))
        XCTAssertEqual(store.removedWallets(), [
            RemovedWallet(id: "X", removedAt: 5),
            RemovedWallet(id: "Z", removedAt: 5, keysGone: true, purgedNetworks: ["mainnet"]),
        ])
    }

    func testBlankDuplicateListedAndPendingIdsAreDropped() throws {
        var doc = try document(
            active: "A",
            wallets: [record("A"), record("B")],
            removed: [tombstone(" "), tombstone("X"), tombstone("X"), tombstone("A"), tombstone("P")]
        )
        doc["pendingWallets"] = [try encoded(record("P"))]
        try writeJSON(doc)
        XCTAssertEqual(store.removedWallets().map(\.id), ["X"], "a listed or pending id never keeps a tombstone")
    }

    func testAReadOnlyListReportsNoTombstones() throws {
        try writeJSON(try document(format: 3, active: "A", wallets: [record("A")], removed: [tombstone("X")]))
        XCTAssertTrue(store.removedWallets().isEmpty)
    }

    // MARK: - Tombstoned ids are not reused

    func testBeginAddRefusesATombstonedId() throws {
        try seed(["A", "B"])
        try store.remove(id: "B", makeActive: nil, now: 1)
        let before = try fileBytes()
        XCTAssertThrowsError(try store.beginAdd(record("B"))) {
            XCTAssertEqual($0 as? WalletStoreError, .duplicateId)
        }
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertTrue(store.pendingAdds().isEmpty)
    }

    func testOnceTheTombstoneIsDroppedTheIdCanBeAddedAgain() throws {
        try seed(["A", "B"])
        try store.remove(id: "B", makeActive: nil, now: 1)
        try store.dropRemoved(id: "B")
        XCTAssertNoThrow(try store.beginAdd(record("B")))
    }

    // MARK: - markRemoved / dropRemoved

    func testMarkRemovedOnlyAdvancesAndNeverCreates() throws {
        try seed(["A", "B"])
        try store.markRemoved(id: "B", keysGone: true, purged: ["mainnet"])
        XCTAssertTrue(store.removedWallets().isEmpty, "no tombstone, nothing created")

        try store.remove(id: "B", makeActive: nil, now: 4)
        try store.markRemoved(id: "B", keysGone: true)
        try store.markRemoved(id: "B", purged: ["testnet"])
        try store.markRemoved(id: "B", purged: ["mainnet", "testnet"])
        try store.markRemoved(id: "B", keysGone: false)
        let entry = try XCTUnwrap(store.removedWallets().first)
        XCTAssertTrue(entry.keysGone, "keysGone is never turned back off")
        XCTAssertEqual(entry.purgedNetworks, ["testnet", "mainnet"], "added once, in the order they landed")
        XCTAssertEqual(entry.removedAt, 4)
    }

    func testDropRemovedIsANoOpWhenThereIsNone() throws {
        try seed(["A", "B"])
        let before = try fileBytes()
        XCTAssertNoThrow(try store.dropRemoved(id: "Z"))
        XCTAssertEqual(try fileBytes(), before)
    }
}

/// Counts `createDirectory`, which `WalletStore` calls exactly once per write
/// of the file, so a test can prove an operation was ONE write.
final class WriteCountingFileManager: FileManager, @unchecked Sendable {
    private let lock = NSLock()
    private var _count = 0

    /// Writes since the store was built (the directory call in `init` is not
    /// counted).
    var writes: Int {
        lock.lock(); defer { lock.unlock() }
        return max(0, _count - 1)
    }

    override func createDirectory(
        at url: URL,
        withIntermediateDirectories createIntermediates: Bool,
        attributes: [FileAttributeKey: Any]? = nil
    ) throws {
        lock.lock(); _count += 1; lock.unlock()
        try super.createDirectory(at: url, withIntermediateDirectories: createIntermediates, attributes: attributes)
    }
}
