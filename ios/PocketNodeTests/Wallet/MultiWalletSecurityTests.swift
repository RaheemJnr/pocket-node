import Security
import XCTest

@testable import PocketNode

/// Hands out wallet ids in order, for `WalletCreator`'s `newWalletID`.
final class WalletIDQueue: @unchecked Sendable {
    private let lock = NSLock()
    private var ids: [WalletKeyID]

    init(_ ids: [WalletKeyID] = []) { self.ids = ids }

    func push(_ more: WalletKeyID...) {
        lock.lock(); defer { lock.unlock() }
        ids.append(contentsOf: more)
    }

    func next() -> WalletKeyID {
        lock.lock(); defer { lock.unlock() }
        return ids.isEmpty ? WalletKeyID.random() : ids.removeFirst()
    }
}

/// The security paths for several wallets on one iPhone, over throwaway
/// Keychain services, a throwaway Secure Enclave namespace, a temporary
/// metadata directory and defaults suite. The key store reads the real
/// `wallet.json` through the production ``WalletStore/listedWallets(at:)``
/// closure, so the legacy-envelope gate is the one the app runs.
@MainActor
final class MultiWalletSecurityTests: XCTestCase {
    static let secondPhrase = "legal winner thank year wave sausage worth useful legal winner thank yellow"
        .split(separator: " ").map(String.init)

    let a = WalletKeyID("A1")!
    let b = WalletKeyID("B2")!
    let x = WalletKeyID("X3")!

    private var keyService: String!
    private var pinService: String!
    private var keyKeychain: KeychainStore!
    private var pinKeychain: KeychainStore!
    private var wrappers: TestKeyWrappers!
    private var directory: URL!
    private var walletStore: WalletStore!
    private var suiteName: String!
    private var defaults: UserDefaults!
    private var lock: WalletWriteLock!
    private var keyStore: WalletKeyStore!
    private var gate: LaunchGate!
    private var ids: WalletIDQueue!
    private var creator: WalletCreator!
    /// When set, what `mayAdd` answers instead of asking the gate.
    private var mayAddOverride: Bool?
    private var reentries = 0

    override func setUp() async throws {
        let token = UUID().uuidString.prefix(8)
        keyService = "com.rjnr.pocketnode.tests.multi.keys.\(token)"
        pinService = "com.rjnr.pocketnode.tests.multi.pin.\(token)"
        keyKeychain = KeychainStore(service: keyService)
        pinKeychain = KeychainStore(service: pinService)
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.multi-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        suiteName = "com.rjnr.pocketnode.tests.multi.prefs.\(token)"
        defaults = UserDefaults(suiteName: suiteName)
        lock = WalletWriteLock(onReentry: { [weak self] in self?.reentries += 1 })
        keyStore = makeKeyStore()
        gate = makeGate()
        ids = WalletIDQueue()
        mayAddOverride = nil
        reentries = 0
        let ids = ids!
        creator = WalletCreator(
            keyStore: keyStore,
            walletStore: walletStore,
            now: { 1_700_000_000_000 },
            newWalletID: { ids.next() },
            writeLock: lock,
            mayAdd: { [weak self] in
                guard let self else { return false }
                if let override = self.mayAddOverride { return override }
                return await self.gate.mayAddWallet()
            }
        )
    }

    override func tearDown() async throws {
        try? keyKeychain.deleteAll()
        try? pinKeychain.deleteAll()
        wrappers.deleteAllKeys(ids: [a, b, x])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
        XCTAssertEqual(reentries, 0, "no wallet write flow took the lock twice")
    }

    // MARK: - Helpers

    private var preferences: UserDefaultsPreferences { UserDefaultsPreferences(defaults: defaults) }
    private var walletFile: URL { walletStore.fileURL }

    private func makeKeyStore(
        keychain: (any KeyValueStoring)? = nil,
        installCleared: Bool = true,
        listedWallets: (@Sendable () -> WalletStore.ListedWallets)? = nil
    ) -> WalletKeyStore {
        let url = walletStore.fileURL
        return WalletKeyStore(
            keychain: keychain ?? keyKeychain,
            wrappers: wrappers,
            ensureInstallCleared: { installCleared },
            listedWallets: listedWallets ?? { WalletStore.listedWallets(at: url) }
        )
    }

    private func makeGate(keyStore: WalletKeyStore? = nil, keychain: (any KeyValueStoring)? = nil, store: WalletStore? = nil) -> LaunchGate {
        LaunchGate(
            walletStore: store ?? walletStore,
            walletKeyStore: keyStore ?? self.keyStore,
            keyKeychain: keychain ?? keyKeychain,
            pinKeychain: pinKeychain,
            preferences: preferences,
            biometrics: StubBiometrics(availability: .unavailable),
            pinCost: .testing,
            writeLock: lock,
            activityGuard: activityGuard
        )
    }

    private let activityGuard = WalletActivityGuard()

    /// Wallet A from the "abandon ... about" phrase, then a PIN, which
    /// leaves the session unlocked.
    @discardableResult
    private func makeFirstWallet() async throws -> WalletRecord {
        ids.push(a)
        let created = try await creator.importMnemonic(words: WalletCreatorTests.testPhrase, name: "A")
        try await gate.auth.setPin("123456")
        XCTAssertEqual(gate.auth.state, .unlocked)
        return created.record
    }

    /// Wallet B from the second public vector, added beside A.
    @discardableResult
    private func addSecondWallet() async throws -> WalletRecord {
        ids.push(b)
        return try await creator.addImportedWallet(words: Self.secondPhrase, name: "B").record
    }

    private struct NoWritableList: Error {}

    private func list() throws -> WalletList {
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else {
            XCTFail("no writable list")
            throw NoWritableList()
        }
        return list
    }

    private func fileBytes() throws -> Data { try Data(contentsOf: walletFile) }

    private func envelope(_ id: WalletKeyID) throws -> Data? { try keyKeychain.get(account: WalletKeyAccount.envelope(for: id)) }

    private func removeKeys(of id: WalletKeyID) throws {
        try keyKeychain.delete(account: WalletKeyAccount.envelope(for: id))
        try wrappers.perWallet(id).deleteKey()
    }

    private func plantLegacy(_ bundle: WalletKeyBundle = LegacyFixtures.otherBundle) async throws {
        try await LegacyFixtures(keychainService: keyService, wrappers: wrappers).plantLegacy(bundle)
    }

    private func record(_ id: WalletKeyID, name: String = "W", mainnet: String? = nil) -> WalletRecord {
        WalletRecord(
            id: id.rawValue,
            name: name,
            type: WalletCreator.typeRawKey,
            mainnetAddress: mainnet ?? "ckb1-\(id.rawValue)",
            testnetAddress: "ckt1-\(id.rawValue)",
            createdAt: 1
        )
    }

    private func writeList(active: WalletKeyID, _ records: [WalletRecord]) throws {
        try? walletStore.delete()
        try walletStore.save(records.first { $0.id == active.rawValue }!)
        for other in records where other.id != active.rawValue {
            try walletStore.beginAdd(other)
            try walletStore.commitAdd(id: other.id)
        }
    }

    // MARK: - I1: the list only grows through beginAdd then commitAdd

    func testOnboardingEntriesNeverAddASecondWallet() async throws {
        try await makeFirstWallet()
        let before = try fileBytes()
        ids.push(x)

        for attempt in 0..<3 {
            do {
                switch attempt {
                case 0: _ = try await creator.createWallet(wordCount: 12, name: "N")
                case 1: _ = try await creator.importMnemonic(words: Self.secondPhrase, name: "N")
                default: _ = try await creator.importPrivateKey(hex: String(repeating: "1", count: 64), name: "N")
                }
                XCTFail("attempt \(attempt) added a wallet")
            } catch {
                XCTAssertEqual(error as? WalletCreationError, .walletAlreadyExists)
            }
        }
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertNil(try envelope(x))
    }

    func testAnAddedPhraseWalletIsListedNonActiveAndBackedUp() async throws {
        let first = try await makeFirstWallet()
        let added = try await addSecondWallet()

        let list = try list()
        XCTAssertEqual(list.activeWalletId, first.id, "an added wallet is never made active")
        XCTAssertEqual(list.records.map(\.id), [a.rawValue, b.rawValue])
        XCTAssertEqual(added.colorIndex, 1)
        XCTAssertTrue(added.mnemonicBackedUp, "the user typed the phrase in")
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
        XCTAssertNotNil(try envelope(b))
        let health = await keyStore.keyHealth(for: b)
        XCTAssertEqual(health, .usable)
    }

    func testAnAddedCreatedWalletIsNotBackedUpAndReturnsItsPhrase() async throws {
        try await makeFirstWallet()
        ids.push(b)
        let created = try await creator.addCreatedWallet(wordCount: 12, name: "Fresh")
        XCTAssertEqual(created.mnemonic.count, 12)
        XCTAssertFalse(created.record.mnemonicBackedUp)
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
    }

    func testAnAddedPrivateKeyWalletIsListed() async throws {
        try await makeFirstWallet()
        ids.push(b)
        let created = try await creator.addImportedWallet(privateKeyHex: String(repeating: "1", count: 64), name: "Key")
        XCTAssertEqual(created.record.type, WalletCreator.typeRawKey)
        XCTAssertEqual(try list().records.map(\.id), [a.rawValue, b.rawValue])
    }

    func testAnAddIsRefusedWithNothingWrittenWhenItMayNotAdd() async throws {
        try await makeFirstWallet()
        let before = try fileBytes()

        mayAddOverride = false
        await assertAddRefused(.cannotAddWallet)

        // Locked session: the gate itself says no.
        mayAddOverride = nil
        gate.auth.lock()
        await assertAddRefused(.cannotAddWallet)

        XCTAssertEqual(try fileBytes(), before)
        XCTAssertNil(try envelope(b))
    }

    func testAnAddIsRefusedUntilTheInstallIsCleared() async throws {
        try await makeFirstWallet()
        let pendingStore = makeKeyStore(installCleared: false)
        let ids = WalletIDQueue([b])
        let refusing = WalletCreator(
            keyStore: pendingStore, walletStore: walletStore, newWalletID: { ids.next() },
            writeLock: lock, mayAdd: { true }
        )
        do {
            _ = try await refusing.addImportedWallet(words: Self.secondPhrase, name: "B")
            XCTFail("added before the install was cleared")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .keyStorageFailed(.installCleanupPending))
        }
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
        XCTAssertNil(try envelope(b))
    }

    func testAnAddIsRefusedOverAMissingUnreadableOrNewerList() async throws {
        mayAddOverride = true
        await assertAddRefused(.cannotAddWallet)
        XCTAssertFalse(walletStore.hasWallet, "an add never creates the first list")

        var newer = try JSONSerialization.jsonObject(with: JSONEncoder().encode(record(a))) as! [String: Any]
        newer["format"] = 3
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        try JSONSerialization.data(withJSONObject: newer).write(to: walletFile)
        await assertAddRefused(.cannotAddWallet)

        try Data("not json".utf8).write(to: walletFile)
        await assertAddRefused(.cannotAddWallet)
        XCTAssertNil(try envelope(b))
    }

    private func assertAddRefused(_ expected: WalletCreationError, file: StaticString = #filePath, line: UInt = #line) async {
        ids.push(b)
        do {
            _ = try await creator.addImportedWallet(words: Self.secondPhrase, name: "B")
            XCTFail("the add went through", file: file, line: line)
        } catch {
            XCTAssertEqual(error as? WalletCreationError, expected, file: file, line: line)
        }
    }

    func testADuplicateOfAUsableWalletIsAlreadyImported() async throws {
        try await makeFirstWallet()
        ids.push(b)
        do {
            _ = try await creator.addImportedWallet(words: WalletCreatorTests.testPhrase, name: "Again")
            XCTFail("a duplicate was added")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .walletAlreadyImported(name: "A"))
        }
        XCTAssertEqual(try list().records.count, 1)
    }

    func testADuplicateOfAWalletWhoseKeysNeedRestoringPointsAtItsRestore() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        try removeKeys(of: b)
        ids.push(x)
        do {
            _ = try await creator.addImportedWallet(words: Self.secondPhrase, name: "Again")
            XCTFail("a duplicate was added")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .walletNeedsRestore(recordId: b.rawValue))
        }
        XCTAssertNil(try envelope(x))
    }

    func testAFailedJournalWriteStoresNoKeys() async throws {
        try await makeFirstWallet()
        let inventoryBefore = try keyKeychain.accounts()
        // The id minted collides twice: the journal refuses it.
        ids.push(a, a)
        do {
            _ = try await creator.addImportedWallet(words: Self.secondPhrase, name: "B")
            XCTFail("added under a taken id")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .metadataStorageFailed)
        }
        XCTAssertEqual(try keyKeychain.accounts(), inventoryBefore)
        XCTAssertEqual(try list().records.count, 1)
    }

    func testAFailedKeyWriteDropsTheJournalEntry() async throws {
        try await makeFirstWallet()
        wrappers.stub(forTag: wrappers.perWalletTag(b)).fail(with: .operationFailed("refused"))
        do {
            try await addSecondWallet()
            XCTFail("added without keys")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .keyStorageFailed(.wrapping("refused")))
        }
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
        XCTAssertNil(try envelope(b))
        XCTAssertEqual(try list().records.count, 1)
    }

    /// I6's sibling for adds: a list write that fails after the keys landed
    /// deletes nothing. The journal and the keys roll forward at the next
    /// settle, with no prompt.
    func testAFailedCommitKeepsTheKeysAndTheNextSettleListsTheWallet() async throws {
        try await makeFirstWallet()
        let folder = directory!
        let stub = wrappers.stub(forTag: wrappers.perWalletTag(b))
        stub.afterWrap = {
            // The list write after the key write cannot land.
            try? FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: folder.path)
        }
        do {
            try await addSecondWallet()
            XCTFail("the commit could not land")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .addedPendingSave)
        }
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: folder.path)
        stub.afterWrap = nil

        XCTAssertNotNil(try envelope(b), "the keys are never deleted on a failed list write")
        XCTAssertEqual(walletStore.pendingAdds().map(\.id), [b.rawValue])
        XCTAssertNil(walletStore.record(id: b.rawValue))

        let route = await gate.restoreRoute()
        XCTAssertEqual(route, .none)
        XCTAssertEqual(try list().records.map(\.id), [a.rawValue, b.rawValue])
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
        XCTAssertEqual(stub.decryptAttempts, 0, "rolling forward needs no prompt")
    }

    // MARK: - Settling the journal

    /// A process killed between the key write and the commit: the next
    /// reroute lists the wallet, non-active, with no prompt.
    func testSettleCommitsAJournalledWalletWhoseKeysLanded() async throws {
        try await makeFirstWallet()
        let stub = wrappers.stub(forTag: wrappers.perWalletTag(x))
        try walletStore.beginAdd(record(x))
        try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [a])

        let route = await gate.restoreRoute()

        XCTAssertEqual(route, .none, "the active wallet is fine, and a committed wallet never routes")
        XCTAssertEqual(try list().records.map(\.id), [a.rawValue, x.rawValue])
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
        XCTAssertEqual(stub.decryptAttempts, 0)
    }

    func testSettleDropsAJournalledWalletWhoseKeysNeverLanded() async throws {
        try await makeFirstWallet()
        try walletStore.beginAdd(record(x))
        wrappers.resetRequests()

        _ = await gate.restoreRoute()

        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
        XCTAssertNil(walletStore.record(id: x.rawValue))
        XCTAssertFalse(wrappers.requestedTags.contains(wrappers.perWalletTag(x)), "no key action at all")
    }

    func testSettleWaitsWhileTheKeychainCannotAnswer() async throws {
        try await makeFirstWallet()
        try walletStore.beginAdd(record(x))
        let refusing = FailingKeyValueStore(service: keyService)
        refusing.failAccounts(errSecInteractionNotAllowed)
        let lockedGate = makeGate(keyStore: makeKeyStore(keychain: refusing), keychain: refusing)
        let before = try fileBytes()

        await lockedGate.settlePendingWallets()

        XCTAssertEqual(try fileBytes(), before, "nothing written")
        XCTAssertEqual(walletStore.pendingAdds().map(\.id), [x.rawValue])
    }

    func testSettleDoesNothingOverAnUnreadableList() async throws {
        try await makeFirstWallet()
        try walletStore.beginAdd(record(x))
        let before = try fileBytes()
        let unreadable = WalletStore(directory: directory, readData: { _ in throw CocoaError(.fileReadNoPermission) })
        let lockedGate = makeGate(store: unreadable)

        await lockedGate.settlePendingWallets()

        XCTAssertEqual(try fileBytes(), before)
    }

    /// I5: the settle never runs while an add holds the write lock, so it
    /// can never drop or commit an add that is still running.
    func testSettleIsSkippedWhileAnAddHoldsTheLock() async throws {
        try await makeFirstWallet()
        try await lock.withLock {
            try walletStore.beginAdd(record(x))
            // Keys not stored yet: a settle now would drop the entry.
            await gate.settlePendingWallets()
            XCTAssertEqual(walletStore.pendingAdds().map(\.id), [x.rawValue], "the settle stayed out")
            try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [a])
            try walletStore.commitAdd(id: x.rawValue)
        }
        XCTAssertEqual(try list().records.map(\.id), [a.rawValue, x.rawValue])
        reentries = 0 // the test itself called the settle from inside the lock on purpose
    }

    // MARK: - I3: only the active wallet routes

    func testABrokenNonActiveWalletNeverBlocks() async throws {
        let stubA = wrappers.stub(forTag: wrappers.perWalletTag(a))
        try await makeFirstWallet()
        try await addSecondWallet()
        try removeKeys(of: b)

        let route = await gate.restoreRoute()
        let maySync = await gate.maySync(pendingRestore: false)

        XCTAssertEqual(route, .none)
        XCTAssertTrue(maySync)
        let health = await gate.walletHealth()
        XCTAssertEqual(health.map(\.record.id), [a.rawValue, b.rawValue], "active first")
        XCTAssertEqual(health.map(\.health), [.usable, .absent], "reported, prompt-free")
        XCTAssertEqual(stubA.decryptAttempts, 0)
    }

    func testABrokenActiveWalletRoutesToItsRestoreWhateverTheOthers() async throws {
        let first = try await makeFirstWallet()
        try await addSecondWallet()
        try removeKeys(of: a)

        let route = await gate.restoreRoute()

        XCTAssertEqual(route, .restore(.keysMissing(first)))
    }

    func testTwoInvalidatedWalletsRouteTheActiveOne() async throws {
        let first = try await makeFirstWallet()
        try await addSecondWallet()
        try wrappers.perWallet(a).deleteKey()
        try wrappers.perWallet(b).deleteKey()

        let route = await gate.restoreRoute()

        XCTAssertEqual(route, .restore(.keysInvalidated(first)))
    }

    func testAnUnknownActiveWalletWaitsWhateverTheOthers() async throws {
        let first = try await makeFirstWallet()
        try await addSecondWallet()
        try removeKeys(of: b)
        let refusing = FailingKeyValueStore(service: keyService)
        refusing.failAccounts(errSecInteractionNotAllowed)
        let lockedGate = makeGate(keyStore: makeKeyStore(keychain: refusing), keychain: refusing)

        let fresh = await lockedGate.restoreRoute()
        let held = await lockedGate.restoreRoute(pending: .keysMissing(first))

        XCTAssertEqual(fresh, .none)
        XCTAssertEqual(held, .hold(.keysMissing(first)))
    }

    /// I4: keys with no record beside a list are reported, never deleted,
    /// across relaunches.
    func testKeysWithNoRecordBesideTheListAreReportedAndNeverDeleted() async throws {
        try await makeFirstWallet()
        try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [a])
        let stored = try envelope(x)

        for _ in 0..<3 {
            let relaunched = makeGate()
            let route = await relaunched.restoreRoute()
            XCTAssertEqual(route, .none)
        }

        XCTAssertEqual(try envelope(x), stored)
        let unlisted = await gate.unlistedKeyIDs()
        XCTAssertEqual(unlisted, [x])
    }

    // MARK: - Use a different wallet

    func testSwitchAwayFromABrokenActiveWallet() async throws {
        let first = try await makeFirstWallet()
        let second = try await addSecondWallet()
        try removeKeys(of: a)

        let targets = await gate.switchTargets(from: first)
        XCTAssertEqual(targets.map(\.record.id), [second.id])

        let switched = await gate.switchAway(from: first.id, to: second.id)

        XCTAssertTrue(switched)
        XCTAssertEqual(try list().activeWalletId, second.id)
        let route = await gate.restoreRoute()
        XCTAssertEqual(route, .none, "the wallet switched to is usable")
    }

    func testSwitchAwayToABrokenWalletIsAllowed() async throws {
        let first = try await makeFirstWallet()
        let second = try await addSecondWallet()
        try removeKeys(of: a)
        try removeKeys(of: b)

        let switched = await gate.switchAway(from: first.id, to: second.id)

        XCTAssertTrue(switched)
        let route = await gate.restoreRoute()
        guard case .restore(.keysMissing(let restoring)) = route else { return XCTFail("\(route)") }
        XCTAssertEqual(restoring.id, second.id, "the switched-to wallet reaches its own restore")
    }

    func testSwitchAwayRechecksAndWritesNothingOnAMismatch() async throws {
        let first = try await makeFirstWallet()
        let second = try await addSecondWallet()

        // A is usable: nothing to switch away from.
        var before = try fileBytes()
        var switched = await gate.switchAway(from: first.id, to: second.id)
        XCTAssertFalse(switched)
        XCTAssertEqual(try fileBytes(), before)

        try removeKeys(of: a)
        // The target is not listed.
        before = try fileBytes()
        switched = await gate.switchAway(from: first.id, to: x.rawValue)
        XCTAssertFalse(switched)
        // Not the active wallet any more.
        switched = await gate.switchAway(from: second.id, to: first.id)
        XCTAssertFalse(switched)
        XCTAssertEqual(try fileBytes(), before)

        // A target whose id names no key slot has unknown health.
        try walletStore.beginAdd(WalletRecord(id: "bad.id", name: "Bad", type: WalletCreator.typeRawKey, mainnetAddress: "m", testnetAddress: "t", createdAt: 1))
        try walletStore.commitAdd(id: "bad.id")
        before = try fileBytes()
        switched = await gate.switchAway(from: first.id, to: "bad.id")
        XCTAssertFalse(switched)
        XCTAssertEqual(try fileBytes(), before)
        let targets = await gate.switchTargets(from: first)
        XCTAssertEqual(targets.map(\.record.id), [second.id], "unknown health and the active wallet are not offered")

        // A newer build's list is never written.
        var doc = try JSONSerialization.jsonObject(with: fileBytes()) as! [String: Any]
        doc["format"] = 3
        try JSONSerialization.data(withJSONObject: doc).write(to: walletFile)
        before = try fileBytes()
        switched = await gate.switchAway(from: first.id, to: second.id)
        XCTAssertFalse(switched)
        XCTAssertEqual(try fileBytes(), before)
    }

    // MARK: - Switching away under the activity guard

    func testSwitchAwayIsRefusedWhileAPaymentOrADaoOperationIsRunning() async throws {
        let first = try await makeFirstWallet()
        let second = try await addSecondWallet()
        try removeKeys(of: a)
        let before = try fileBytes()

        let send = try XCTUnwrap(activityGuard.tryBegin(.send(walletId: first.id)))
        var result = await gate.switchAwayResult(from: first.id, to: second.id)
        XCTAssertEqual(result, .busy(.send))
        activityGuard.end(send)

        let dao = try XCTUnwrap(activityGuard.tryBegin(.dao(walletId: first.id)))
        result = await gate.switchAwayResult(from: first.id, to: second.id)
        XCTAssertEqual(result, .busy(.dao))
        activityGuard.end(dao)

        XCTAssertEqual(try fileBytes(), before, "nothing written while busy")
        XCTAssertEqual(BusyReason.dao.message, "Wait for the Nervos DAO transaction to finish, then try again.")

        result = await gate.switchAwayResult(from: first.id, to: second.id)
        XCTAssertEqual(result, .switched)
        XCTAssertFalse(activityGuard.blocksWalletChange, "the hold is released")
    }

    /// A UI switch waits a short while for another wallet flow, then reports
    /// busy instead of waiting for it to finish.
    func testSwitchAwayWaitsBrieflyForTheLockThenReportsBusy() async throws {
        let first = try await makeFirstWallet()
        let second = try await addSecondWallet()
        try removeKeys(of: a)
        let lock = self.lock!
        gate.switchAwayLockTimeout = .milliseconds(100)

        let holder = Task { @MainActor in await lock.withLock { try? await Task.sleep(for: .milliseconds(600)) } }
        await Task.yield()
        let busy = await gate.switchAwayResult(from: first.id, to: second.id)
        XCTAssertEqual(busy, .busy(.walletChange))
        await holder.value

        let free = await gate.switchAwayResult(from: first.id, to: second.id)
        XCTAssertEqual(free, .switched)
    }

    func testSwitchAwayRunsTheAfterChangeStepsWithTheNewActiveWallet() async throws {
        let first = try await makeFirstWallet()
        let second = try await addSecondWallet()
        try removeKeys(of: a)
        var seen: [String] = []
        gate.afterSwitchAway = { seen.append($0) }

        _ = await gate.switchAway(from: first.id, to: "bad.id")
        XCTAssertTrue(seen.isEmpty, "a refused switch hides nothing")
        _ = await gate.switchAway(from: first.id, to: second.id)

        XCTAssertEqual(seen, [second.id])
    }

    // MARK: - mayAddWallet

    func testMayAddWalletTable() async throws {
        var may = await gate.mayAddWallet()
        XCTAssertFalse(may, "no list, no PIN")

        try await makeFirstWallet()
        may = await gate.mayAddWallet()
        XCTAssertTrue(may, "unlocked with a writable list")

        gate.auth.lock()
        may = await gate.mayAddWallet()
        XCTAssertFalse(may, "locked")

        try pinKeychain.deleteAll()
        may = await gate.mayAddWallet()
        XCTAssertFalse(may, "no PIN: security setup is pending")
    }

    func testMayAddWalletIsFalseOverAnUnreadableOrNewerList() async throws {
        try await makeFirstWallet()
        var doc = try JSONSerialization.jsonObject(with: fileBytes()) as! [String: Any]
        doc["format"] = 3
        try JSONSerialization.data(withJSONObject: doc).write(to: walletFile)
        var may = await gate.mayAddWallet()
        XCTAssertFalse(may)

        let unreadable = WalletStore(directory: directory, readData: { _ in throw CocoaError(.fileReadNoPermission) })
        let other = makeGate(store: unreadable)
        let unlocked = await other.auth.unlock(pin: "123456")
        XCTAssertTrue(unlocked)
        may = await other.mayAddWallet()
        XCTAssertFalse(may)
    }

    // MARK: - I2: the legacy envelope beside several wallets

    func testTheLegacyEnvelopeNeverRoutesForASecondWalletWithoutKeys() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        try removeKeys(of: b)
        try await plantLegacy()
        let legacy = try XCTUnwrap(keyKeychain.get(account: WalletKeyAccount.legacyEnvelope))

        let health = await keyStore.keyHealth(for: b)
        XCTAssertEqual(health, .unknown, "never absent, never the legacy keys")

        do {
            _ = try await keyStore.load(for: b, reason: "test")
            XCTFail("loaded another wallet's keys")
        } catch {}
        do {
            try await keyStore.delete(walletID: b)
            XCTFail("deleted through the legacy slot")
        } catch {}
        do {
            try await keyStore.replaceUnusableKeys(for: b, with: LegacyFixtures.bundle, allowingSuspended: true)
            XCTFail("replaced through the legacy slot")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .notReplaceable)
        }
        let routes = await keyStore.routes(b, toEnvelope: legacy)
        XCTAssertFalse(routes)
        XCTAssertEqual(try keyKeychain.get(account: WalletKeyAccount.legacyEnvelope), legacy, "the legacy envelope is untouched")

        // And the migration waits beside the list: nothing is adopted.
        let outcome = await keyStore.migrateLegacyKeysIfNeeded(metadata: .from(walletStore.loadState()))
        XCTAssertEqual(outcome, .waiting(.ambiguous))
        XCTAssertFalse(try keyKeychain.contains(account: WalletKeyAccount.adopted(for: a)))
    }

    func testTheLegacyEnvelopeStillServesASingleWalletList() async throws {
        try walletStore.save(record(a))
        try await plantLegacy()

        let health = await keyStore.keyHealth(for: a)

        XCTAssertEqual(health, .usable, "a single-wallet device is unchanged")
    }

    func testAnUnreadableListMakesTheLegacyEnvelopeUnknown() async throws {
        try walletStore.save(record(a))
        try await plantLegacy()
        let unknownList = makeKeyStore(listedWallets: { .unknown })

        let health = await unknownList.keyHealth(for: a)

        XCTAssertEqual(health, .unknown)
    }

    // MARK: - storeAdditional and the other key store additions

    func testStoreAdditionalBesideTheLegacyEnvelope() async throws {
        try await plantLegacy()
        // A listed wallet still on the legacy key: refused.
        do {
            try await keyStore.storeAdditional(LegacyFixtures.bundle, for: x, listed: [a])
            XCTFail("stored beside a wallet still on the legacy key")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .migrationPending)
        }
        // Every listed wallet has its own envelope: allowed.
        let legacy = try keyKeychain.get(account: WalletKeyAccount.legacyEnvelope)
        try keyKeychain.delete(account: WalletKeyAccount.legacyEnvelope)
        try await keyStore.store(LegacyFixtures.bundle, for: a)
        try keyKeychain.set(legacy!, account: WalletKeyAccount.legacyEnvelope)
        try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [a])
        XCTAssertNotNil(try envelope(x))
        // Its own slot taken: refused.
        do {
            try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [a])
            XCTFail("overwrote a slot")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .slotOccupied)
        }
    }

    func testStoreAdditionalRefusesAMalformedInventoryAndAPendingInstall() async throws {
        try keyKeychain.set(Data([1]), account: "wallet.envelope.a.b")
        do {
            try await keyStore.storeAdditional(LegacyFixtures.bundle, for: x, listed: [])
            XCTFail("stored beside a malformed account")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .keychain(errSecDecode))
        }
        try keyKeychain.delete(account: "wallet.envelope.a.b")
        do {
            try await makeKeyStore(installCleared: false).storeAdditional(LegacyFixtures.bundle, for: x, listed: [])
            XCTFail("stored before the install was cleared")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .installCleanupPending)
        }
        XCTAssertNil(try envelope(x))
    }

    func testStoreBesideUnmatchedKeysIsRefusedBesideAList() async throws {
        try keyKeychain.set(Data([1]), account: "wallet.envelope.a.b")
        let withList = makeKeyStore(listedWallets: { .one })
        do {
            try await withList.storeBesideUnmatchedKeys(LegacyFixtures.bundle, for: x)
            XCTFail("restored over unmatched keys beside a list")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .notReplaceable)
        }
        let noList = makeKeyStore(listedWallets: { .none })
        try await noList.storeBesideUnmatchedKeys(LegacyFixtures.bundle, for: x)
        XCTAssertNotNil(try envelope(x))
    }

    func testEnvelopePresenceTable() async throws {
        var presence = await keyStore.envelopePresence(for: x)
        XCTAssertEqual(presence, .absent)

        try await keyStore.store(LegacyFixtures.bundle, for: a)
        presence = await keyStore.envelopePresence(for: a)
        XCTAssertEqual(presence, .present, "per-wallet")

        try keyKeychain.set(Data([1]), account: WalletKeyAccount.adopted(for: x))
        presence = await keyStore.envelopePresence(for: x)
        XCTAssertEqual(presence, .present, "adopted")

        try keyKeychain.set(Data([1]), account: WalletKeyAccount.legacyEnvelope)
        presence = await keyStore.envelopePresence(for: b)
        XCTAssertEqual(presence, .absent, "the legacy envelope is no one id's")

        try keyKeychain.set(Data([1]), account: "wallet.envelope.a.b")
        presence = await keyStore.envelopePresence(for: b)
        XCTAssertEqual(presence, .unknown, "malformed with no exact match")
        presence = await keyStore.envelopePresence(for: a)
        XCTAssertEqual(presence, .present, "malformed beside an exact match")

        let refusing = FailingKeyValueStore(service: keyService)
        refusing.failAccounts(errSecInteractionNotAllowed)
        presence = await makeKeyStore(keychain: refusing).envelopePresence(for: a)
        XCTAssertEqual(presence, .unknown, "refused")
    }

    // MARK: - Erasing every key (Forgot PIN)

    func testEraseAllKeyMaterialRemovesEveryEnvelopeAndOwnedKey() async throws {
        try await keyStore.store(LegacyFixtures.bundle, for: a)
        try await plantLegacy()
        try keyKeychain.set(Data([1]), account: WalletKeyAccount.adopted(for: x))
        try keyKeychain.set(Data([1]), account: "wallet.envelope.a.b")
        let foreign = SecureEnclaveKeyWrapper(tag: "com.rjnr.pocketnode.tests.foreign.\(UUID().uuidString)")
        _ = try foreign.wrap(Data(repeating: 2, count: 32))
        defer { try? foreign.deleteKey() }
        XCTAssertTrue(wrappers.perWallet(a).hasKey)
        XCTAssertTrue(wrappers.legacy.hasKey)

        try await keyStore.eraseAllKeyMaterial()

        XCTAssertEqual(try keyKeychain.accounts(), [])
        XCTAssertFalse(wrappers.perWallet(a).hasKey)
        XCTAssertFalse(wrappers.legacy.hasKey)
        XCTAssertTrue(foreign.hasKey, "a key this app does not own is left alone")
    }

    func testEraseRetriesARefusedTagListOnce() async throws {
        try await keyStore.store(LegacyFixtures.bundle, for: a)
        wrappers.failStoredTags(KeychainError(status: errSecInteractionNotAllowed), times: 1)

        try await keyStore.eraseAllKeyMaterial()

        XCTAssertFalse(wrappers.perWallet(a).hasKey, "the second listing swept the key")
    }

    func testEraseReportsKeysThatRemain() async throws {
        try await keyStore.store(LegacyFixtures.bundle, for: a)
        let ignoring = FailingKeyValueStore(service: keyService)
        ignoring.ignoreDeleteAll(true)
        do {
            try await makeKeyStore(keychain: ignoring).eraseAllKeyMaterial()
            XCTFail("an erase that left an envelope reported success")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .keysRemain)
        }
    }

    // MARK: - I7: restores re-read the record

    func testRestoringANonActiveWalletWritesOnlyItsKeys() async throws {
        try await makeFirstWallet()
        let second = try await addSecondWallet()
        try removeKeys(of: b)
        let envelopeA = try envelope(a)

        let restored = try await creator.restoreMnemonic(words: Self.secondPhrase, replacing: second)

        XCTAssertEqual(restored.record.id, second.id)
        XCTAssertNotNil(try envelope(b))
        XCTAssertEqual(try envelope(a), envelopeA, "the other wallet's keys are untouched")
        XCTAssertEqual(try list().activeWalletId, a.rawValue, "the active wallet is unchanged")
    }

    func testARestoreForARecordRemovedMeanwhileWritesNoKeys() async throws {
        try await makeFirstWallet()
        let second = try await addSecondWallet()
        try removeKeys(of: b)
        try walletStore.mutate { $0.records.removeAll { $0.id == second.id } }

        do {
            _ = try await creator.restoreMnemonic(words: Self.secondPhrase, replacing: second)
            XCTFail("restored a wallet no longer listed")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .doesNotMatchWallet)
        }
        XCTAssertNil(try envelope(b))
    }

    func testARestoreWhoseListVanishesNeverCreatesOne() async throws {
        let first = try await makeFirstWallet()
        try removeKeys(of: a)
        let file = walletFile
        wrappers.stub(forTag: wrappers.perWalletTag(a)).afterWrap = {
            try? FileManager.default.removeItem(at: file)
        }

        _ = try await creator.restoreMnemonic(words: WalletCreatorTests.testPhrase, replacing: first)

        XCTAssertFalse(walletStore.hasWallet, "update never creates a list")
    }

    func testRetryUnlockRechecksTheRecordAfterThePrompt() async throws {
        let first = try await makeFirstWallet()
        let second = try await addSecondWallet()
        // The list as it is once A has gone: B alone, active.
        let elsewhere = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.multi-only-b-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: elsewhere) }
        let onlyB = WalletStore(directory: elsewhere)
        try onlyB.save(second)
        let withoutA = try Data(contentsOf: onlyB.fileURL)
        let file = walletFile
        wrappers.stub(forTag: wrappers.perWalletTag(a)).beforeUnwrap = {
            // While the prompt is up, A leaves the list.
            try? withoutA.write(to: file)
        }

        do {
            try await creator.retryUnlock(reason: "test", matching: first)
            XCTFail("unlocked a wallet no longer listed")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .doesNotMatchWallet)
        }
    }

    // MARK: - Bringing back keys whose record is gone

    func testAdoptUnlistedKeysListsThemNonActive() async throws {
        try await makeFirstWallet()
        try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [a])

        let adopted = try await creator.adoptUnlistedKeys(id: x, reason: "test")

        XCTAssertEqual(adopted.id, x.rawValue)
        XCTAssertEqual(adopted.name, WalletCreator.defaultName)
        XCTAssertEqual(adopted.type, WalletCreator.typeRawKey)
        XCTAssertFalse(adopted.mnemonicBackedUp)
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
        let unlisted = await gate.unlistedKeyIDs()
        XCTAssertEqual(unlisted, [])
    }

    func testAdoptUnlistedKeysRefusesAndNeverDeletes() async throws {
        try await makeFirstWallet()
        // Listed: refused.
        await assertAdoptRefused(a, .cannotAddWallet)
        // A duplicate of a listed wallet's address: refused.
        try await keyStore.storeAdditional(LegacyFixtures.bundle, for: x, listed: [a])
        await assertAdoptRefused(x, .walletAlreadyImported(name: "A"))
        XCTAssertNotNil(try envelope(x), "never deleted")
        // A newer build's list: refused.
        var doc = try JSONSerialization.jsonObject(with: fileBytes()) as! [String: Any]
        doc["format"] = 3
        try JSONSerialization.data(withJSONObject: doc).write(to: walletFile)
        await assertAdoptRefused(x, .cannotAddWallet)
        XCTAssertNotNil(try envelope(x))
        XCTAssertNotNil(try envelope(a))
    }

    private func assertAdoptRefused(_ id: WalletKeyID, _ expected: WalletCreationError, line: UInt = #line) async {
        do {
            _ = try await creator.adoptUnlistedKeys(id: id, reason: "test")
            XCTFail("adopted", line: line)
        } catch {
            XCTAssertEqual(error as? WalletCreationError, expected, line: line)
        }
    }
}
