import XCTest

@testable import PocketNode

/// Round trips for the M2 single-wallet JSON store. Runs against a throwaway
/// directory under the process's temporary directory, so nothing here can
/// touch a real wallet file on the maintainer's simulator.
final class WalletStoreTests: XCTestCase {
    private var directory: URL!
    private var store: WalletStore!

    override func setUp() {
        super.setUp()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.walletStore-\(UUID().uuidString)")
        store = WalletStore(directory: directory)
    }

    override func tearDown() {
        try? FileManager.default.removeItem(at: directory)
        directory = nil
        store = nil
        super.tearDown()
    }

    private func makeRecord(id: String = "w1") -> WalletRecord {
        WalletRecord(
            id: id,
            name: "Main Wallet",
            type: "mnemonic",
            derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqjmpk4",
            testnetAddress: "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqjmpk4",
            mnemonicBackedUp: false,
            createdAt: 1_700_000_000_000
        )
    }

    func testHasWalletIsFalseBeforeAnySave() {
        XCTAssertFalse(store.hasWallet)
        XCTAssertNil(store.load())
    }

    func testSaveThenLoadRoundTrips() throws {
        let record = makeRecord()

        try store.save(record)

        XCTAssertTrue(store.hasWallet)
        XCTAssertEqual(store.load(), record)
    }

    func testSaveOverwritesPreviousRecord() throws {
        try store.save(makeRecord(id: "w1"))
        let updated = makeRecord(id: "w1").withBackedUp(true)

        try store.save(updated)

        XCTAssertEqual(store.load(), updated)
    }

    func testDeleteRemovesTheRecord() throws {
        try store.save(makeRecord())
        XCTAssertTrue(store.hasWallet)

        try store.delete()

        XCTAssertFalse(store.hasWallet)
        XCTAssertNil(store.load())
    }

    func testDeleteWithoutAPriorSaveDoesNotThrow() {
        XCTAssertNoThrow(try store.delete())
    }

    func testRawKeyWalletHasNoDerivationPath() throws {
        let record = WalletRecord(
            id: "w2",
            name: "Imported Key",
            type: "raw_key",
            mainnetAddress: "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqjmpk4",
            testnetAddress: "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqjmpk4",
            createdAt: 1_700_000_000_000
        )

        try store.save(record)

        let loaded = try XCTUnwrap(store.load())
        XCTAssertNil(loaded.derivationPath)
        XCTAssertEqual(loaded.type, "raw_key")
    }

    /// Pins the on-disk JSON field names to Android's `WalletEntity`, so the
    /// list can move to a shared table without renaming anything, and the
    /// version 2 document's own keys beside the active record's.
    func testJSONFieldNamesMatchAndroidWalletEntity() throws {
        try store.save(makeRecord())

        let data = try Data(contentsOf: directory.appendingPathComponent("wallet.json"))
        let json = try XCTUnwrap(
            JSONSerialization.jsonObject(with: data) as? [String: Any]
        )

        let recordKeys: Set<String> = [
            "id", "name", "type", "derivationPath",
            "mainnetAddress", "testnetAddress", "mnemonicBackedUp", "createdAt",
            "parentWalletId", "accountIndex", "colorIndex", "lastActiveAt"
        ]
        // A nil `parentWalletId` is left out rather than written as null, the
        // way `derivationPath` always has been.
        let presentRecordKeys = recordKeys.subtracting(["parentWalletId"])
        XCTAssertEqual(Set(json.keys), presentRecordKeys.union(["format", "activeWalletId", "wallets"]))
        let wallets = try XCTUnwrap(json["wallets"] as? [[String: Any]])
        XCTAssertEqual(wallets.count, 1)
        XCTAssertEqual(Set(wallets[0].keys), presentRecordKeys)
    }

    // MARK: - The wallet list: decode table

    private var walletFile: URL { directory.appendingPathComponent("wallet.json") }

    private func writeJSON(_ object: Any) throws {
        let data = try JSONSerialization.data(withJSONObject: object)
        try data.write(to: walletFile)
    }

    private func fileBytes() throws -> Data { try Data(contentsOf: walletFile) }

    /// A record as a JSON object, the way this build encodes it.
    private func object(_ record: WalletRecord) throws -> [String: Any] {
        let data = try JSONEncoder().encode(record)
        return try XCTUnwrap(JSONSerialization.jsonObject(with: data) as? [String: Any])
    }

    /// A version 2 document built by hand: `projection` at the top level, the
    /// list beside it.
    private func document(
        format: Any = 2,
        active: String,
        wallets: [WalletRecord],
        projection: WalletRecord? = nil
    ) throws -> [String: Any] {
        var doc = try object(projection ?? wallets.first { $0.id == active } ?? makeRecord())
        doc["format"] = format
        doc["activeWalletId"] = active
        doc["wallets"] = try wallets.map(object)
        return doc
    }

    private func listRecord(
        id: String,
        name: String = "Wallet",
        parent: String? = nil,
        accountIndex: Int = 0,
        colorIndex: Int = 0,
        lastActiveAt: Int64? = nil
    ) -> WalletRecord {
        WalletRecord(
            id: id,
            name: name,
            type: "mnemonic",
            derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "ckb1-\(id)",
            testnetAddress: "ckt1-\(id)",
            mnemonicBackedUp: false,
            createdAt: 1_700_000_000_000,
            parentWalletId: parent,
            accountIndex: accountIndex,
            colorIndex: colorIndex,
            lastActiveAt: lastActiveAt
        )
    }

    /// A store whose read fails with `error` whatever is on disk.
    private func storeFailingReads(with error: Error) -> WalletStore {
        WalletStore(directory: directory, readData: { _ in throw error })
    }

    private static let permissionDenied = NSError(domain: NSCocoaErrorDomain, code: NSFileReadNoPermissionError)

    func testAnAbsentFileIsMissing() {
        XCTAssertEqual(store.loadState(), .missing)
        XCTAssertFalse(store.hasUndecodableRecord)
    }

    func testOnlyAConfirmedAbsenceIsMissing() throws {
        // The read fails although the file is there (a locked device).
        try store.save(makeRecord())
        let locked = storeFailingReads(with: Self.permissionDenied)

        XCTAssertEqual(locked.loadState(), .unreadable)
        XCTAssertNil(locked.load())
        XCTAssertFalse(locked.hasUndecodableRecord, "nothing is known about a file that cannot be read")

        // The same failing read with no file at all is a missing list.
        try store.delete()
        XCTAssertEqual(locked.loadState(), .missing)
    }

    func testAVersion1FileIsAOneWalletListAndAReadNeverRewritesIt() throws {
        let legacy = LegacyWalletRecord(
            id: "w1", name: "Main Wallet", type: "mnemonic", derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "ckb1", testnetAddress: "ckt1", mnemonicBackedUp: true, createdAt: 1_700_000_000_123
        )
        try JSONEncoder().encode(legacy).write(to: walletFile)
        let before = try fileBytes()

        guard case .loaded(let list, let readOnly) = store.loadState() else { return XCTFail("not loaded") }
        XCTAssertFalse(readOnly)
        XCTAssertEqual(list.activeWalletId, "w1")
        let record = try XCTUnwrap(list.records.first)
        XCTAssertEqual(list.records.count, 1)
        XCTAssertEqual(record.lastActiveAt, 1_700_000_000_123, "last active defaults to created")
        XCTAssertEqual(record.colorIndex, 0)
        XCTAssertEqual(record.accountIndex, 0)
        XCTAssertNil(record.parentWalletId)
        XCTAssertTrue(record.mnemonicBackedUp)
        XCTAssertEqual(store.load(), record)
        XCTAssertFalse(store.hasUndecodableRecord)

        XCTAssertEqual(try fileBytes(), before, "loading never writes")
    }

    /// The downgrade check: a list this build writes still opens in the
    /// build before the list (b531cf90), whose decoder is copied below as
    /// `LegacyWalletRecord`, and what it sees is the active wallet.
    func testTheFirstSaveWritesFormat2AndAnOlderBuildStillReadsTheActiveWallet() throws {
        let legacy = LegacyWalletRecord(
            id: "w1", name: "Main Wallet", type: "mnemonic", derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "ckb1", testnetAddress: "ckt1", mnemonicBackedUp: false, createdAt: 5
        )
        try JSONEncoder().encode(legacy).write(to: walletFile)
        let stored = try XCTUnwrap(store.load())

        try store.save(stored.with(mnemonicBackedUp: true))

        let json = try XCTUnwrap(JSONSerialization.jsonObject(with: try fileBytes()) as? [String: Any])
        XCTAssertEqual(json["format"] as? Int, 2)
        XCTAssertEqual(json["activeWalletId"] as? String, "w1")
        XCTAssertEqual(try JSONDecoder().decode(WalletRecord.self, from: try fileBytes()), store.load())

        let older = try JSONDecoder().decode(LegacyWalletRecord.self, from: try fileBytes())
        XCTAssertEqual(older, LegacyWalletRecord(
            id: "w1", name: "Main Wallet", type: "mnemonic", derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "ckb1", testnetAddress: "ckt1", mnemonicBackedUp: true, createdAt: 5
        ))
    }

    func testAnOlderBuildReadsTheActiveWalletOfATwoWalletList() throws {
        try store.save(listRecord(id: "A"))
        try store.mutate { $0.records.append(self.listRecord(id: "B", name: "Second")) }
        try store.setActive("B", now: 9)

        let older = try JSONDecoder().decode(LegacyWalletRecord.self, from: try fileBytes())

        XCTAssertEqual(older.id, "B")
        XCTAssertEqual(older.name, "Second")
    }

    func testTheProjectionOfAFormat2FileIsNeverRead() throws {
        let a = listRecord(id: "A")
        let b = listRecord(id: "B")
        let tampered = listRecord(id: "Z", name: "Tampered")
        try writeJSON(try document(active: "B", wallets: [a, b], projection: tampered))

        XCTAssertEqual(store.loadState(), .loaded(WalletList(records: [a, b], activeWalletId: "B"), isReadOnly: false))
        XCTAssertEqual(store.load(), b)
    }

    func testStructurallyInvalidListsAreUndecodable() throws {
        let a = listRecord(id: "A")
        let cases: [(String, [String: Any])] = [
            ("no wallets", try document(active: "A", wallets: [], projection: a)),
            ("a duplicate id", try document(active: "A", wallets: [a, a])),
            ("a blank id", try document(active: "A", wallets: [a, listRecord(id: "")])),
            ("an active id not in the list", try document(active: "C", wallets: [a], projection: a)),
            // Blank the way the shared SyncWalletDirectory reads it, so Swift
            // never loads a list the sync engine would refuse.
            ("a whitespace id", try document(active: "A", wallets: [a, listRecord(id: " ")])),
            ("a newline id", try document(active: "A", wallets: [a, listRecord(id: "\n\t")])),
        ]
        for (name, doc) in cases {
            try writeJSON(doc)
            XCTAssertEqual(store.loadState(), .undecodable, name)
            XCTAssertTrue(store.hasUndecodableRecord, name)
            XCTAssertNil(store.load(), name)
        }
    }

    func testAnIdThatCannotNameAKeySlotStillDecodes() throws {
        // Structure only: such a record reaches LaunchGate as unreadable
        // metadata, as it always has, never as a corrupt file to set aside.
        let odd = listRecord(id: "not a key id!")
        try writeJSON(try document(active: odd.id, wallets: [odd]))

        XCTAssertEqual(store.load(), odd)
        XCTAssertNil(store.load()?.keyID)
        XCTAssertFalse(store.hasUndecodableRecord)
    }

    func testANewerFormatIsReadThroughItsProjectionAndNeverWritten() throws {
        let projection = listRecord(id: "P", name: "From a newer build")
        var doc = try document(format: 3, active: "P", wallets: [projection, listRecord(id: "Q")])
        doc["somethingNew"] = ["x": 1]
        try writeJSON(doc)
        let before = try fileBytes()

        XCTAssertEqual(store.loadState(), .loaded(WalletList(records: [projection], activeWalletId: "P"), isReadOnly: true))
        XCTAssertEqual(store.load(), projection, "the wallet shows and syncs")
        XCTAssertFalse(store.hasUndecodableRecord, "never set aside")
        XCTAssertThrowsError(try store.save(projection.with(mnemonicBackedUp: true))) {
            XCTAssertEqual($0 as? WalletStoreError, .newerFormat)
        }
        XCTAssertThrowsError(try store.mutate { _ in }) { XCTAssertEqual($0 as? WalletStoreError, .newerFormat) }
        XCTAssertThrowsError(try store.setActive("P", now: 1)) { XCTAssertEqual($0 as? WalletStoreError, .newerFormat) }
        XCTAssertEqual(try fileBytes(), before)
    }

    /// A newer build whose record shape changed (here: no testnet address).
    /// Not corrupt, just beyond this build: unreadable, never undecodable, so
    /// nothing sets it aside, rebuilds it or writes over it.
    func testANewerFormatWhoseProjectionDoesNotDecodeIsUnreadableAndNeverWritten() throws {
        let record: [String: Any] = [
            "id": "P", "name": "x", "type": "signer", "createdAt": 0, "mnemonicBackedUp": false, "mainnetAddress": "ckb1",
        ]
        var doc = record
        doc["format"] = 3
        doc["activeWalletId"] = "P"
        doc["wallets"] = [record]
        try writeJSON(doc)
        let before = try fileBytes()

        XCTAssertEqual(store.loadState(), .unreadable)
        XCTAssertFalse(store.hasUndecodableRecord, "never classed corrupt")
        XCTAssertNil(store.load())
        XCTAssertTrue(store.hasWallet)
        XCTAssertThrowsError(try store.save(makeRecord())) { XCTAssertEqual($0 as? WalletStoreError, .unreadable) }
        XCTAssertThrowsError(try store.mutate { _ in }) { XCTAssertEqual($0 as? WalletStoreError, .unreadable) }
        XCTAssertEqual(try fileBytes(), before)
    }

    func testAnythingElseIsUndecodable() throws {
        let a = try object(listRecord(id: "A"))
        var formatOne = a
        formatOne["format"] = 1
        var formatString = a
        formatString["format"] = "two"
        let inputs: [(String, Data)] = [
            ("not json", Data("not json".utf8)),
            ("an array", Data("[]".utf8)),
            ("an empty object", Data("{}".utf8)),
            ("format 1", try JSONSerialization.data(withJSONObject: formatOne)),
            ("a format that is not a number", try JSONSerialization.data(withJSONObject: formatString)),
            ("format 2 with no list", try JSONSerialization.data(withJSONObject: ["format": 2])),
        ]
        for (name, data) in inputs {
            try data.write(to: walletFile)
            XCTAssertEqual(store.loadState(), .undecodable, name)
            XCTAssertTrue(store.hasUndecodableRecord, name)
        }
    }

    // MARK: - The wallet list: writes

    func testSavingOverAnUnreadableFileThrowsAndWritesNothing() throws {
        try store.save(makeRecord())
        let before = try fileBytes()
        let locked = storeFailingReads(with: Self.permissionDenied)

        XCTAssertThrowsError(try locked.save(makeRecord(id: "w9"))) {
            XCTAssertEqual($0 as? WalletStoreError, .unreadable)
        }
        XCTAssertThrowsError(try locked.mutate { _ in }) { XCTAssertEqual($0 as? WalletStoreError, .unreadable) }
        XCTAssertEqual(try fileBytes(), before)
    }

    func testSavingAKnownIdKeepsTheListFieldsAndTheActiveWallet() throws {
        let a = listRecord(id: "A", parent: "X", accountIndex: 2, colorIndex: 3, lastActiveAt: 77)
        let b = listRecord(id: "B")
        try writeJSON(try document(active: "B", wallets: [a, b]))

        // What the backup flow or a rebuild hands in: a record built without
        // the list fields.
        try store.save(listRecord(id: "A", name: "Renamed").with(mnemonicBackedUp: true))

        guard case .loaded(let list, _) = store.loadState() else { return XCTFail("not loaded") }
        XCTAssertEqual(list.activeWalletId, "B")
        let stored = try XCTUnwrap(list.records.first { $0.id == "A" })
        XCTAssertEqual(stored.name, "Renamed")
        XCTAssertTrue(stored.mnemonicBackedUp)
        XCTAssertEqual(stored.parentWalletId, "X")
        XCTAssertEqual(stored.accountIndex, 2)
        XCTAssertEqual(stored.colorIndex, 3)
        XCTAssertEqual(stored.lastActiveAt, 77)
        XCTAssertEqual(list.records.map(\.id), ["A", "B"], "order kept")
    }

    /// I1: a save never adds an id to a loaded list, however many wallets it
    /// holds. The single-wallet overwrite is gone: a second wallet joins only
    /// through `beginAdd` and `commitAdd`.
    func testSavingANewIdOverASoleWalletThrowsAndWritesNothing() throws {
        try store.save(makeRecord(id: "w1"))
        let before = try fileBytes()

        XCTAssertThrowsError(try store.save(makeRecord(id: "w2"))) {
            XCTAssertEqual($0 as? WalletStoreError, .walletIdMismatch)
        }
        XCTAssertEqual(try fileBytes(), before, "the first wallet is untouched")
        XCTAssertEqual(store.load()?.id, "w1")
    }

    func testSavingWithNoFileStillCreatesTheFirstList() throws {
        try store.save(makeRecord(id: "w1"))

        XCTAssertEqual(store.loadState(), .loaded(WalletList(records: [makeRecord(id: "w1")], activeWalletId: "w1"), isReadOnly: false))
    }

    func testSavingANewIdBesideTwoWalletsThrowsAndWritesNothing() throws {
        try writeJSON(try document(active: "A", wallets: [listRecord(id: "A"), listRecord(id: "B")]))
        let before = try fileBytes()

        XCTAssertThrowsError(try store.save(listRecord(id: "C"))) {
            XCTAssertEqual($0 as? WalletStoreError, .walletIdMismatch)
        }
        XCTAssertEqual(try fileBytes(), before)
    }

    /// Never written over: the callers that replace a corrupt file (the
    /// rebuild, the replace-keys import and the unmatched-keys restore in
    /// `WalletCreator`) set it aside first, which leaves no file, and their
    /// save then lands. Those paths are pinned end to end by
    /// `KeyHealthRecoveryTests.testUndecodableMetadataWithUsableKeysIsSetAsideAndRebuilt`
    /// and the `WalletCreator` restore tests.
    func testSavingOverAnUndecodableFileIsRefusedUntilItIsSetAside() throws {
        let corrupt = Data("not json".utf8)
        try corrupt.write(to: walletFile)

        XCTAssertThrowsError(try store.save(makeRecord())) { XCTAssertEqual($0 as? WalletStoreError, .unreadable) }
        XCTAssertEqual(try fileBytes(), corrupt, "the corrupt bytes are kept")

        try store.setAsideUndecodableRecord()
        XCTAssertEqual(store.loadState(), .missing)
        try store.save(makeRecord())

        XCTAssertEqual(store.load(), makeRecord())
        let aside = directory.appendingPathComponent("wallet.unreadable.json")
        XCTAssertEqual(try Data(contentsOf: aside), corrupt, "kept aside for diagnosis")
    }

    func testNoWriteLeavesAnEmptyOrInvalidList() throws {
        try store.save(listRecord(id: "A"))
        let before = try fileBytes()

        XCTAssertThrowsError(try store.mutate { $0.records = [] }) {
            XCTAssertEqual($0 as? WalletStoreError, .emptyList)
        }
        XCTAssertThrowsError(try store.mutate { $0.records.append(self.listRecord(id: "A")) }) {
            XCTAssertEqual($0 as? WalletStoreError, .walletIdMismatch)
        }
        XCTAssertThrowsError(try store.mutate { $0.activeWalletId = "nobody" }) {
            XCTAssertEqual($0 as? WalletStoreError, .walletIdMismatch)
        }
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertTrue(store.hasWallet)
    }

    func testMutateNeedsAListItMayWrite() throws {
        XCTAssertThrowsError(try store.mutate { _ in }) { XCTAssertEqual($0 as? WalletStoreError, .emptyList) }
        XCTAssertFalse(store.hasWallet, "nothing created")

        try Data("not json".utf8).write(to: walletFile)
        XCTAssertThrowsError(try store.mutate { _ in }) { XCTAssertEqual($0 as? WalletStoreError, .unreadable) }
    }

    func testSetActiveSwitchesAndStampsTheWalletInOneWrite() throws {
        try store.save(listRecord(id: "A"))
        try store.mutate { $0.records.append(self.listRecord(id: "B", lastActiveAt: 1)) }

        try store.setActive("B", now: 1_800_000_000_000)

        guard case .loaded(let list, _) = store.loadState() else { return XCTFail("not loaded") }
        XCTAssertEqual(list.activeWalletId, "B")
        XCTAssertEqual(list.active.lastActiveAt, 1_800_000_000_000)
        XCTAssertEqual(store.load()?.id, "B")
        XCTAssertThrowsError(try store.setActive("C", now: 1)) {
            XCTAssertEqual($0 as? WalletStoreError, .walletIdMismatch)
        }
    }

    func testIdsRoundTripVerbatim() throws {
        let ids = ["6F1C2A9E-3B4D-4E5F-8A6B-7C8D9E0F1A2B", "6f1c2a9e-3b4d-4e5f-8a6b-7c8d9e0f1a2b", "ui-test-wallet"]
        try store.save(listRecord(id: ids[0]))
        try store.mutate { list in
            list.records.append(self.listRecord(id: ids[1]))
            list.records.append(self.listRecord(id: ids[2]))
        }

        guard case .loaded(let list, _) = store.loadState() else { return XCTFail("not loaded") }
        XCTAssertEqual(list.records.map(\.id), ids, "never case folded")
    }

    func testAListWriteKeepsTheBackupExclusionAndCompleteProtection() throws {
        try store.save(listRecord(id: "A"))
        try store.mutate { $0.records.append(self.listRecord(id: "B")) }

        XCTAssertTrue(store.isExcludedFromBackup)
        XCTAssertTrue(store.isDirectoryExcludedFromBackup)
        let attributes = try FileManager.default.attributesOfItem(atPath: walletFile.path)
        // The simulator does not report a protection class at all; a device
        // does, and there it must be `.complete`.
        #if targetEnvironment(simulator)
        XCTAssertNil(attributes[.protectionKey], "if the simulator starts reporting it, assert it here too")
        #else
        XCTAssertEqual(attributes[.protectionKey] as? FileProtectionType, .complete)
        #endif
    }

    func testTheStoreAndTheInstallMarkerNameTheSameFile() {
        XCTAssertEqual(store.fileURL.lastPathComponent, InstallMarker.walletFileName)
    }

    // MARK: - Adding a wallet (beginAdd / commitAdd)

    private func journal() throws -> [[String: Any]]? {
        let object = try XCTUnwrap(JSONSerialization.jsonObject(with: try fileBytes()) as? [String: Any])
        return object["pendingWallets"] as? [[String: Any]]
    }

    func testBeginThenCommitAppendsANonActiveWalletInOneWrite() throws {
        try store.save(listRecord(id: "A"))
        let added = listRecord(id: "B", colorIndex: 5, lastActiveAt: 9)

        try store.beginAdd(added)
        XCTAssertEqual(store.pendingAdds().map(\.id), ["B"])
        XCTAssertNil(store.record(id: "B"), "a pending add is not listed")

        try store.commitAdd(id: "B")

        guard case .loaded(let list, isReadOnly: false) = store.loadState() else { return XCTFail() }
        XCTAssertEqual(list.activeWalletId, "A", "an add never changes the active wallet")
        XCTAssertEqual(list.records.map(\.id), ["A", "B"])
        let committed = try XCTUnwrap(store.record(id: "B"))
        XCTAssertEqual(committed.colorIndex, 1, "the lowest colour no listed wallet uses")
        XCTAssertEqual(committed.accountIndex, 0)
        XCTAssertNil(committed.parentWalletId)
        XCTAssertEqual(committed.lastActiveAt, committed.createdAt)
        XCTAssertTrue(store.pendingAdds().isEmpty, "the journal is emptied in the same write")
        XCTAssertNil(try journal(), "an empty journal is not written at all")
    }

    func testTheColourFallsBackToTheCountModuloEightWhenEveryColourIsTaken() throws {
        try writeJSON(try document(active: "W0", wallets: (0..<8).map { listRecord(id: "W\($0)", colorIndex: $0) }))
        try store.beginAdd(listRecord(id: "N"))
        try store.commitAdd(id: "N")
        XCTAssertEqual(store.record(id: "N")?.colorIndex, 0)
    }

    /// Decision 11: a colour freed by a gap is reused before any repeat.
    /// `count % 8` would give 2 here, a colour a listed wallet still wears.
    func testTheNewWalletTakesTheLowestUnusedColour() throws {
        try writeJSON(try document(active: "A", wallets: [
            listRecord(id: "A", colorIndex: 0),
            listRecord(id: "B", colorIndex: 2),
        ]))
        try store.beginAdd(listRecord(id: "N"))
        try store.commitAdd(id: "N")
        XCTAssertEqual(store.record(id: "N")?.colorIndex, 1)

        try store.beginAdd(listRecord(id: "M"))
        try store.commitAdd(id: "M")
        XCTAssertEqual(store.record(id: "M")?.colorIndex, 3, "the next gap is above both")
    }

    func testNextColorIndexIgnoresSubAccountsNoDifferentlyFromOtherWallets() {
        let records = [
            listRecord(id: "A", colorIndex: 0),
            listRecord(id: "B", parent: "A", accountIndex: 1, colorIndex: 1),
        ]
        XCTAssertEqual(WalletStore.nextColorIndex(among: records), 2)
        XCTAssertEqual(WalletStore.nextColorIndex(among: []), 0)
    }

    func testCommitAddIsIdempotent() throws {
        try store.save(listRecord(id: "A"))
        try store.beginAdd(listRecord(id: "B"))
        try store.commitAdd(id: "B")
        let before = try fileBytes()

        XCTAssertNoThrow(try store.commitAdd(id: "B"))

        XCTAssertEqual(try fileBytes(), before, "a second commit writes nothing")
    }

    func testCommitAddOfAnUnknownIdThrows() throws {
        try store.save(listRecord(id: "A"))
        XCTAssertThrowsError(try store.commitAdd(id: "Z")) { XCTAssertEqual($0 as? WalletStoreError, .walletIdMismatch) }
    }

    func testBeginAddOfAListedOrPendingIdIsADuplicate() throws {
        try store.save(listRecord(id: "A"))
        XCTAssertThrowsError(try store.beginAdd(listRecord(id: "A"))) { XCTAssertEqual($0 as? WalletStoreError, .duplicateId) }
        try store.beginAdd(listRecord(id: "B"))
        XCTAssertThrowsError(try store.beginAdd(listRecord(id: "B"))) { XCTAssertEqual($0 as? WalletStoreError, .duplicateId) }
    }

    func testAddingNeedsAList() {
        XCTAssertThrowsError(try store.beginAdd(listRecord(id: "B"))) { XCTAssertEqual($0 as? WalletStoreError, .emptyList) }
        XCTAssertThrowsError(try store.commitAdd(id: "B")) { XCTAssertEqual($0 as? WalletStoreError, .emptyList) }
        XCTAssertFalse(store.hasWallet, "an add never creates the first list")
    }

    func testAbandonAddDropsTheEntryAndIsANoOpWhenAbsent() throws {
        try store.save(listRecord(id: "A"))
        XCTAssertNoThrow(try store.abandonAdd(id: "B"))
        try store.beginAdd(listRecord(id: "B"))
        try store.abandonAdd(id: "B")
        XCTAssertTrue(store.pendingAdds().isEmpty)
        XCTAssertNil(store.record(id: "B"))
        try store.delete()
        XCTAssertNoThrow(try store.abandonAdd(id: "B"), "no file: nothing to abandon")
    }

    func testTheJournalSurvivesEveryOtherWrite() throws {
        try store.save(listRecord(id: "A"))
        try store.beginAdd(listRecord(id: "P"))

        try store.save(listRecord(id: "A", name: "Renamed"))
        XCTAssertEqual(store.pendingAdds().map(\.id), ["P"], "save")
        try store.mutate { $0.records[0] = $0.records[0].with(lastActiveAt: 7) }
        XCTAssertEqual(store.pendingAdds().map(\.id), ["P"], "mutate")
        try store.update(id: "A") { $0.with(mnemonicBackedUp: true) }
        XCTAssertEqual(store.pendingAdds().map(\.id), ["P"], "update")
        try store.setActive("A", now: 9)
        XCTAssertEqual(store.pendingAdds().map(\.id), ["P"], "setActive")
    }

    func testABadJournalNeverMakesTheListUnreadable() throws {
        // Not an array.
        var doc = try document(active: "A", wallets: [listRecord(id: "A")])
        doc["pendingWallets"] = "nonsense"
        try writeJSON(doc)
        XCTAssertEqual(store.load()?.id, "A")
        XCTAssertTrue(store.pendingAdds().isEmpty)

        // A blank id, a duplicate, and an id already listed are all dropped.
        doc["pendingWallets"] = [
            try object(listRecord(id: " ")),
            try object(listRecord(id: "P")),
            try object(listRecord(id: "P")),
            try object(listRecord(id: "A")),
        ]
        try writeJSON(doc)
        XCTAssertEqual(store.load()?.id, "A")
        XCTAssertEqual(store.pendingAdds().map(\.id), ["P"])
    }

    func testADocumentWithoutTheJournalStillDecodes() throws {
        try writeJSON(try document(active: "A", wallets: [listRecord(id: "A"), listRecord(id: "B")]))
        XCTAssertTrue(store.pendingAdds().isEmpty)
        XCTAssertEqual(store.record(id: "B")?.id, "B")
    }

    func testUpdateNeverCreatesAListOrAddsAWallet() throws {
        XCTAssertThrowsError(try store.update(id: "A") { $0 }) { XCTAssertEqual($0 as? WalletStoreError, .emptyList) }
        XCTAssertFalse(store.hasWallet)

        try store.save(listRecord(id: "A"))
        let before = try fileBytes()
        XCTAssertThrowsError(try store.update(id: "B") { $0 }) { XCTAssertEqual($0 as? WalletStoreError, .walletIdMismatch) }
        XCTAssertEqual(try fileBytes(), before)
    }

    func testUpdateChangesOnlyThatRecord() throws {
        try writeJSON(try document(active: "A", wallets: [listRecord(id: "A"), listRecord(id: "B")]))
        try store.update(id: "B") { $0.with(mnemonicBackedUp: true) }
        XCTAssertEqual(store.record(id: "B")?.mnemonicBackedUp, true)
        XCTAssertEqual(store.record(id: "A")?.mnemonicBackedUp, false)
        XCTAssertEqual(store.load()?.id, "A")
    }

    // MARK: - listedWallets(at:)

    func testListedWalletsTable() throws {
        XCTAssertEqual(WalletStore.listedWallets(at: walletFile), .none, "absent")

        try Data("not json".utf8).write(to: walletFile)
        XCTAssertEqual(WalletStore.listedWallets(at: walletFile), .none, "undecodable")

        try JSONEncoder().encode(makeRecord()).write(to: walletFile)
        XCTAssertEqual(WalletStore.listedWallets(at: walletFile), .one, "version 1")

        try writeJSON(try document(active: "A", wallets: [listRecord(id: "A")]))
        XCTAssertEqual(WalletStore.listedWallets(at: walletFile), .one, "one record")

        try writeJSON(try document(active: "A", wallets: [listRecord(id: "A"), listRecord(id: "B")]))
        XCTAssertEqual(WalletStore.listedWallets(at: walletFile), .many, "two records")

        try writeJSON(try document(format: 3, active: "A", wallets: [listRecord(id: "A")]))
        XCTAssertEqual(WalletStore.listedWallets(at: walletFile), .unknown, "a newer build's file")
    }

    func testListedWalletsIsUnknownWhenTheFileCannotBeRead() throws {
        // A directory where the file should be: present, but no read works.
        try FileManager.default.createDirectory(at: walletFile, withIntermediateDirectories: true)
        XCTAssertEqual(WalletStore.listedWallets(at: walletFile), .unknown)
    }
}

/// `WalletRecord` exactly as the build before the wallet list (b531cf90)
/// declared it, with its synthesized decoder: what an older build reads from
/// `wallet.json` after a downgrade.
private struct LegacyWalletRecord: Codable, Equatable {
    let id: String
    let name: String
    let type: String
    let derivationPath: String?
    let mainnetAddress: String
    let testnetAddress: String
    let mnemonicBackedUp: Bool
    let createdAt: Int64
}

private extension WalletRecord {
    func withBackedUp(_ backedUp: Bool) -> WalletRecord {
        WalletRecord(
            id: id,
            name: name,
            type: type,
            derivationPath: derivationPath,
            mainnetAddress: mainnetAddress,
            testnetAddress: testnetAddress,
            mnemonicBackedUp: backedUp,
            createdAt: createdAt
        )
    }
}
