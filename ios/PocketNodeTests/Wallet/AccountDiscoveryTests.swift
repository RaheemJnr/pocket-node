@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// Account-axis discovery on iOS: the candidate args derived at import, the
/// banner (FOUND minus listed or pending accounts), the one-prompt restore of
/// found accounts, and "Scan for accounts".
///
/// Public BIP-39 vectors only. Throwaway Keychain services, Secure Enclave
/// namespace, folders and defaults suite.
@MainActor
final class AccountDiscoveryTests: XCTestCase {
    static let phrase = SubAccountTests.phrase

    let a = WalletKeyID("A1")!
    let b = WalletKeyID("B2")!
    let c1 = WalletKeyID("C4")!
    let c2 = WalletKeyID("D5")!
    let c3 = WalletKeyID("E6")!

    private var keyService: String!
    private var pinService: String!
    private var keyKeychain: KeychainStore!
    private var pinKeychain: KeychainStore!
    private var wrappers: TestKeyWrappers!
    private var directory: URL!
    private var walletStore: WalletStore!
    private var suiteName: String!
    private var defaults: UserDefaults!
    private var prefs: UserDefaultsPreferences!
    private var lock: WalletWriteLock!
    private var keyStore: WalletKeyStore!
    private var gate: LaunchGate!
    private var ids: WalletIDQueue!
    private var creator: WalletCreator!
    private var activityGuard: WalletActivityGuard!
    private var reentries = 0

    /// What the sync layer was asked to record: parent id and its candidates.
    private var recorded: [(parent: String, candidates: [DiscoveryCandidate])] = []
    /// The account indices the sync layer reports FOUND (for the parent `a`).
    private var found: [Int] = []
    private var withCandidates: Set<String> = []
    private var progressCopies: [String] = []
    private var restoredMarks: [String] = []
    private var noScanMarks: [String] = []
    /// Every parent unlock: the reason the prompt would show.
    private var prompts: [String] = []
    /// Runs inside the parent unlock, where the system prompt would be up.
    private var whileUnlocking: (() throws -> Void)?
    private var unlockError: Error?

    override func setUp() async throws {
        let token = UUID().uuidString.prefix(8)
        keyService = "com.rjnr.pocketnode.tests.discovery.keys.\(token)"
        pinService = "com.rjnr.pocketnode.tests.discovery.pin.\(token)"
        keyKeychain = KeychainStore(service: keyService)
        pinKeychain = KeychainStore(service: pinService)
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.discovery-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        suiteName = "com.rjnr.pocketnode.tests.discovery.prefs.\(token)"
        defaults = UserDefaults(suiteName: suiteName)
        prefs = UserDefaultsPreferences(defaults: defaults)
        lock = WalletWriteLock(onReentry: { [weak self] in self?.reentries += 1 })
        activityGuard = WalletActivityGuard()
        let url = walletStore.fileURL
        keyStore = WalletKeyStore(
            keychain: keyKeychain, wrappers: wrappers, ensureInstallCleared: { true },
            listedWallets: { WalletStore.listedWallets(at: url) }
        )
        gate = LaunchGate(
            walletStore: walletStore, walletKeyStore: keyStore, keyKeychain: keyKeychain, pinKeychain: pinKeychain,
            preferences: prefs, biometrics: StubBiometrics(availability: .unavailable), pinCost: .testing,
            writeLock: lock, activityGuard: activityGuard
        )
        ids = WalletIDQueue()
        recorded = []
        found = []
        withCandidates = []
        progressCopies = []
        restoredMarks = []
        noScanMarks = []
        prompts = []
        whileUnlocking = nil
        unlockError = nil
        reentries = 0
        let ids = ids!
        let prefs = prefs!
        let keyStore = keyStore!
        creator = WalletCreator(
            keyStore: keyStore, walletStore: walletStore, now: { 1_700_000_000_000 },
            newWalletID: { ids.next() }, writeLock: lock,
            mayAdd: { [weak self] in await self?.gate.mayAddWallet() ?? false },
            subAccounts: SubAccountSupport(
                preferences: prefs,
                copyProgress: { [weak self] parent, child, index in self?.progressCopies.append("\(parent)>\(child)@\(index)") },
                markScanNotNeeded: { [weak self] parent in self?.noScanMarks.append(parent) },
                markCandidateRestored: { [weak self] parent, index in self?.restoredMarks.append("\(parent)#\(index)") },
                recordCandidates: { [weak self] parent, candidates in
                    self?.recorded.append((parent, candidates))
                    self?.withCandidates.insert(parent)
                },
                foundIndices: { [weak self] _ in self?.found ?? [] },
                hasCandidates: { [weak self] id in self?.withCandidates.contains(id) ?? false }
            ),
            unlockParent: { [weak self] id, reason in
                self?.prompts.append(reason)
                if let error = self?.unlockError { throw error }
                let bundle = try await keyStore.load(for: id, reason: reason)
                try self?.whileUnlocking?()
                return bundle
            }
        )
    }

    override func tearDown() async throws {
        try? keyKeychain.deleteAll()
        try? pinKeychain.deleteAll()
        wrappers.deleteAllKeys(ids: [a, b, c1, c2, c3])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
        XCTAssertEqual(reentries, 0, "no wallet write flow took the lock twice")
    }

    // MARK: - Helpers

    @discardableResult
    private func makeFirstWallet(name: String = "Main") async throws -> CreatedWallet {
        ids.push(a)
        let created = try await creator.importMnemonic(words: Self.phrase, name: name)
        try await gate.auth.setPin("123456")
        return created
    }

    private func list() throws -> WalletList {
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else {
            XCTFail("no writable list")
            throw NSError(domain: "test", code: 1)
        }
        return list
    }

    private func fileBytes() throws -> Data { try Data(contentsOf: walletStore.fileURL) }

    private func makeDiscovery() -> AccountDiscovery {
        AccountDiscovery(
            walletStore: walletStore,
            creator: creator,
            found: { [weak self] in
                guard let self else { return [] }
                return self.found.map { FoundCandidate(parentId: self.a.rawValue, accountIndex: $0) }
            },
            hasCandidates: { [weak self] id in self?.withCandidates.contains(id) ?? false }
        )
    }

    private func makeModel(discovery: AccountDiscovery) -> WalletManagerModel {
        let gate = gate!
        let creator = creator!
        let manager = WalletManager(
            walletStore: walletStore, writeLock: lock,
            health: { await gate.walletHealth() },
            unlisted: { await gate.unlistedKeyIDs() },
            adopt: { id in try await creator.adoptUnlistedKeys(id: id, reason: "test") }
        )
        return WalletManagerModel(
            manager: manager,
            switchTo: { _, _ in nil },
            restore: { _, _ in },
            discovery: discovery
        )
    }

    private func args(ofKeyHex hex: String) -> String {
        var bytes: [UInt8] = []
        var index = hex.startIndex
        while index < hex.endIndex {
            let next = hex.index(index, offsetBy: 2)
            bytes.append(UInt8(hex[index..<next], radix: 16)!)
            index = next
        }
        let key = KotlinByteArray.from(bytes)
        defer { key.zeroOut() }
        return WalletDerivation.shared.walletInfo(privateKey: key).script.args
    }

    private func children(of parent: String) throws -> [WalletRecord] {
        try list().records.filter { $0.parentWalletId == parent }.sorted { $0.accountIndex < $1.accountIndex }
    }

    // MARK: - Derivation

    func testCandidateArgsForAccounts1To10MatchThePinnedKeys() async {
        let candidates = await WalletCreator.discoveryCandidates(words: Self.phrase)

        XCTAssertEqual(candidates.map(\.accountIndex), Array(1...10))
        XCTAssertEqual(candidates.map(\.derivationPath), (1...10).map { "m/44'/309'/\($0)'/0/0" })
        // The PR4 known answers: account 1 is key 6dc721d4..., account 2 is c2411d56...
        XCTAssertEqual(candidates[0].scriptArgs, args(ofKeyHex: SubAccountTests.accountKeys[1]))
        XCTAssertEqual(candidates[1].scriptArgs, args(ofKeyHex: SubAccountTests.accountKeys[2]))
        // And the same args the known addresses carry.
        for index in 1...2 {
            let fromAddress = WalletDerivation.shared.lockScriptFromAddress(address: SubAccountTests.accountTestnet[index]).args
            XCTAssertEqual(candidates[index - 1].scriptArgs, fromAddress, "account \(index)")
        }
        XCTAssertEqual(Set(candidates.map(\.scriptArgs)).count, 10, "ten different scripts")
        let own = args(ofKeyHex: SubAccountTests.accountKeys[0])
        XCTAssertFalse(candidates.map(\.scriptArgs).contains(own), "account 0 is the wallet itself")
        XCTAssertTrue(candidates.allSatisfy { $0.scriptArgs.hasPrefix("0x") && $0.scriptArgs.count == 42 })
    }

    func testTheDerivationKeepsNoKeyAndWipesTheSeedAndEveryKey() throws {
        let source = try String(contentsOf: SourceFiles.app("Services/Wallet/WalletCreator.swift"), encoding: .utf8)
        let start = try XCTUnwrap(source.range(of: "static func discoveryCandidates(words:"))
        let tail = source[start.lowerBound...]
        let end = try XCTUnwrap(tail.range(of: "/// Shared tail of both derivations."))
        let body = String(tail[..<end.lowerBound])
        XCTAssertTrue(body.contains("defer { seed.zeroOut() }"), "the seed is wiped")
        XCTAssertTrue(body.contains("privateKey.zeroOut()"), "every key is wiped")
        XCTAssertFalse(body.contains("privateKeyHex"), "no key is encoded")
        XCTAssertFalse(body.contains("bundle"), "nothing is bundled for storage")
        // What leaves is the public args only.
        let candidate = try String(contentsOf: SourceFiles.app("Services/Wallet/SubAccountSupport.swift"), encoding: .utf8)
        let struct1 = try XCTUnwrap(candidate.range(of: "struct DiscoveryCandidate"))
        let declaration = String(candidate[struct1.lowerBound...].prefix(400))
        XCTAssertFalse(declaration.lowercased().contains("privatekey"))
    }

    // MARK: - Recording at import

    func testTheFirstImportRecordsTenAccountAxisCandidatesAfterTheSave() async throws {
        var listedAtRecordTime = false
        let walletStore = walletStore!
        let aId = a.rawValue
        creator = makeCreator(onRecord: { _ in listedAtRecordTime = walletStore.record(id: aId) != nil })

        let created = try await makeFirstWallet()

        XCTAssertEqual(recorded.count, 1)
        XCTAssertEqual(recorded.first?.parent, a.rawValue)
        XCTAssertEqual(recorded.first?.candidates.map(\.accountIndex), Array(1...10))
        XCTAssertEqual(created.discovery, recorded.first?.candidates)
        XCTAssertTrue(listedAtRecordTime, "recorded after the wallet is listed, never before")
    }

    func testAnAddedPhraseRecordsItsCandidatesAfterTheCommit() async throws {
        try await makeFirstWallet()
        recorded = []
        ids.push(b)

        let added = try await creator.addImportedWallet(words: MultiWalletSecurityTests.secondPhrase, name: "Other")

        XCTAssertEqual(recorded.map(\.parent), [b.rawValue])
        XCTAssertEqual(recorded.first?.candidates.count, 10)
        XCTAssertEqual(added.discovery, recorded.first?.candidates)
        let expected = await WalletCreator.discoveryCandidates(words: MultiWalletSecurityTests.secondPhrase)
        XCTAssertEqual(recorded.first?.candidates, expected, "the second phrase's own accounts, not the first's")
    }

    func testAnAddWhoseListWriteFailsRecordsNothing() async throws {
        try await makeFirstWallet()
        recorded = []
        let folder = directory!
        let stub = wrappers.stub(forTag: wrappers.perWalletTag(b))
        stub.afterWrap = {
            try? FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: folder.path)
        }
        ids.push(b)
        do {
            try await creator.addImportedWallet(words: MultiWalletSecurityTests.secondPhrase, name: "Other")
            XCTFail("the commit could not land")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .addedPendingSave)
        }
        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: folder.path)
        stub.afterWrap = nil

        XCTAssertTrue(recorded.isEmpty, "an addedPendingSave add gets no candidates")
    }

    func testAPrivateKeyAndACreatedWalletRecordNothing() async throws {
        try await makeFirstWallet()
        recorded = []
        ids.push(b)
        let key = String(repeating: "11", count: 32)
        let imported = try await creator.addImportedWallet(privateKeyHex: key, name: "Key wallet")
        XCTAssertTrue(imported.discovery.isEmpty)
        ids.push(c1)
        let made = try await creator.addCreatedWallet(wordCount: 12, name: "Fresh")
        XCTAssertTrue(made.discovery.isEmpty)
        XCTAssertTrue(recorded.isEmpty)
    }

    func testRecordedSlotsAreAccountAxisOnlyNeverChainAxis() async throws {
        try await makeFirstWallet()
        let all = recorded.flatMap(\.candidates)
        XCTAssertEqual(all.count, 10)
        for candidate in all {
            XCTAssertGreaterThanOrEqual(candidate.accountIndex, 1)
            XCTAssertEqual(candidate.derivationPath, "m/44'/309'/\(candidate.accountIndex)'/0/0")
            XCTAssertTrue(candidate.derivationPath.hasSuffix("'/0/0"), "chain 0, address 0: no gap-limit slot")
        }
        // And nothing in the app asks for a chain-axis candidate.
        for file in try SourceFiles.allAppSources() {
            XCTAssertFalse(file.text.contains("deriveChainCandidates"), file.path)
        }
    }

    // MARK: - Scan offers (created vs imported)

    /// Chosen: a created wallet is marked "needs no scan" at creation (it has no past
    /// activity to find), so having no candidates on record does not offer one. An import
    /// that has none on record (a failed write, `addedPendingSave`) still does.
    func testACreatedWalletIsMarkedNeedingNoScanAndAnImportIsNot() async throws {
        try await makeFirstWallet()
        XCTAssertEqual(noScanMarks, [], "an imported phrase may have history: it is not marked")
        ids.push(b)
        let made = try await creator.addCreatedWallet(wordCount: 12, name: "Fresh")
        XCTAssertEqual(noScanMarks, [made.record.id])
        ids.push(c1)
        let imported = try await creator.addImportedWallet(words: MultiWalletSecurityTests.secondPhrase, name: "Second")
        XCTAssertFalse(noScanMarks.contains(imported.record.id))
    }

    func testTheFirstCreatedWalletIsMarkedToo() async throws {
        ids.push(a)
        let created = try await creator.createWallet(wordCount: 12, name: "First")
        XCTAssertEqual(noScanMarks, [created.record.id])
    }

    func testTheContainerOffersNoScanForAMarkedWalletEvenWithNoCandidates() throws {
        let source = try String(contentsOf: SourceFiles.app("AppContainer.swift"), encoding: .utf8)
        XCTAssertTrue(source.contains("if sync.isScanNotNeeded(id) { return true }"))
        XCTAssertTrue(source.contains("markScanNotNeeded: { parent in syncForTip.markScanNotNeeded(parent) }"))
    }

    // MARK: - The banner follows the sync layer

    func testTheBannerAppearsWhenACandidateTurnsFoundWhileTheScreenIsOpen() async throws {
        try await makeFirstWallet(name: "Main")
        found = []
        let model = makeModel(discovery: makeDiscovery())
        await model.reload()
        XCTAssertEqual(model.foundBanners, [])

        found = [1]
        await model.reloadDiscovery()

        XCTAssertEqual(model.foundBanners, [FoundAccounts(parentId: a.rawValue, parentName: "Main", indices: [1])])
    }

    // MARK: - The banner

    private func record(_ id: String, parent: String? = nil, index: Int = 0, type: String = "mnemonic", name: String? = nil) -> WalletRecord {
        WalletRecord(
            id: id, name: name ?? "W-\(id)", type: type, derivationPath: nil,
            mainnetAddress: "ckb1-\(id)", testnetAddress: "ckt1-\(id)", mnemonicBackedUp: true,
            createdAt: 1, parentWalletId: parent, accountIndex: index
        )
    }

    func testTheBannerIsFoundMinusListedAndPendingAccountsOfThatParent() {
        let parent = record("P", name: "Main")
        let listedChild = record("C1", parent: "P", index: 1)
        let pendingChild = record("C3", parent: "P", index: 3)
        let found = [1, 2, 3, 4].map { FoundCandidate(parentId: "P", accountIndex: $0) }

        let banners = AccountDiscoveryPlan.banners(found: found, listed: [parent, listedChild], pending: [pendingChild])

        XCTAssertEqual(banners, [FoundAccounts(parentId: "P", parentName: "Main", indices: [2, 4])])
    }

    func testAManualAddOfTheSameIndexClearsTheBanner() {
        let parent = record("P")
        let found = [FoundCandidate(parentId: "P", accountIndex: 1)]
        XCTAssertEqual(AccountDiscoveryPlan.banners(found: found, listed: [parent], pending: []).count, 1)
        let manual = record("C1", parent: "P", index: 1)
        XCTAssertEqual(AccountDiscoveryPlan.banners(found: found, listed: [parent, manual], pending: []), [])
    }

    func testAnotherParentsAccountAtTheSameIndexDoesNotClearIt() {
        let p = record("P"), q = record("Q")
        let qChild = record("QC", parent: "Q", index: 1)
        let found = [FoundCandidate(parentId: "P", accountIndex: 1)]
        XCTAssertEqual(AccountDiscoveryPlan.banners(found: found, listed: [p, q, qChild], pending: []).map(\.parentId), ["P"])
    }

    func testAFoundRowOfAParentThatIsNotListedOrHasNoPhraseOffersNothing() {
        let rawKey = record("K", type: "raw_key")
        let child = record("C", parent: "P", index: 2)
        let found = [
            FoundCandidate(parentId: "GONE", accountIndex: 1),
            FoundCandidate(parentId: "K", accountIndex: 1),
            FoundCandidate(parentId: "C", accountIndex: 1),
            FoundCandidate(parentId: "K", accountIndex: 0),
        ]
        XCTAssertEqual(AccountDiscoveryPlan.banners(found: found, listed: [rawKey, record("P"), child], pending: []), [])
    }

    func testBannersFollowListOrderAndAscendingIndices() {
        let first = record("P1", name: "One"), second = record("P2", name: "Two")
        let found = [
            FoundCandidate(parentId: "P2", accountIndex: 3), FoundCandidate(parentId: "P1", accountIndex: 5),
            FoundCandidate(parentId: "P1", accountIndex: 2), FoundCandidate(parentId: "P2", accountIndex: 3),
        ]
        let banners = AccountDiscoveryPlan.banners(found: found, listed: [first, second], pending: [])
        XCTAssertEqual(banners.map(\.parentId), ["P1", "P2"])
        XCTAssertEqual(banners.map(\.indices), [[2, 5], [3]])
    }

    // MARK: - Restore

    func testRestoringSeveralFoundAccountsPromptsOnceAndAddsThemAllNonActive() async throws {
        let parent = try await makeFirstWallet().record
        prefs.setSyncMode(mode: .recent, network: .testnet, walletId: a.rawValue)
        found = [1, 2, 3]
        ids.push(c1); ids.push(c2); ids.push(c3)

        let outcome = await makeDiscovery().restore(parentId: parent.id)

        XCTAssertEqual(outcome, .restored(3))
        XCTAssertEqual(prompts, [WalletCreator.addAccountReason], "one prompt however many accounts")
        let added = try children(of: a.rawValue)
        XCTAssertEqual(added.map(\.accountIndex), [1, 2, 3])
        XCTAssertEqual(try list().activeWalletId, a.rawValue, "nothing became active")
        XCTAssertEqual(
            added.map { $0.parentWalletId }, [a.rawValue, a.rawValue, a.rawValue]
        )
        XCTAssertEqual(progressCopies.count, 3, "each took the parent's progress")
        XCTAssertEqual(restoredMarks, ["\(a.rawValue)#1", "\(a.rawValue)#2", "\(a.rawValue)#3"])
        XCTAssertEqual(
            added.map { prefs.getSyncModeOrNull(network: .testnet, walletId: $0.id) }, [.recent, .recent, .recent],
            "and the parent's sync choice"
        )
        XCTAssertEqual(reentries, 0)
    }

    func testRestoredAccountsHoldTheirOwnKeyOnlyAtTheirOwnIndex() async throws {
        try await makeFirstWallet()
        found = [1, 2]
        ids.push(c1); ids.push(c2)
        _ = await makeDiscovery().restore(parentId: a.rawValue)

        let added = try children(of: a.rawValue)
        XCTAssertEqual(added.count, 2)
        for (offset, record) in added.enumerated() {
            let bundle = try await keyStore.load(for: record.keyID!, reason: "test")
            XCTAssertEqual(bundle.privateKeyHex, SubAccountTests.accountKeys[offset + 1])
            XCTAssertNil(bundle.mnemonic)
            XCTAssertEqual(record.testnetAddress, SubAccountTests.accountTestnet[offset + 1])
        }
    }

    func testADismissedPromptWritesNothingAndIsSilent() async throws {
        try await makeFirstWallet()
        found = [1, 2]
        unlockError = WalletKeyStoreError.authenticationCancelled
        let before = try fileBytes()

        let outcome = await makeDiscovery().restore(parentId: a.rawValue)

        XCTAssertEqual(outcome, .cancelled)
        XCTAssertNil(WalletsCopy.discoveryMessage(for: outcome, scanning: false))
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertEqual(prompts.count, 1)
        XCTAssertTrue(progressCopies.isEmpty)
        XCTAssertTrue(restoredMarks.isEmpty)
    }

    func testAnInterruptedPromptWritesNothingAndSaysSo() async throws {
        try await makeFirstWallet()
        found = [1, 2]
        unlockError = WalletKeyStoreError.authenticationInterrupted
        let before = try fileBytes()

        let outcome = await makeDiscovery().restore(parentId: a.rawValue)

        XCTAssertEqual(outcome, .failed(.keyReadFailed(.authenticationInterrupted)))
        XCTAssertEqual(WalletsCopy.discoveryMessage(for: outcome, scanning: false), AuthCopy.interrupted)
        XCTAssertEqual(try fileBytes(), before)
        XCTAssertTrue(restoredMarks.isEmpty)
    }

    func testNothingFoundOrEverythingAlreadyHereShowsNoPrompt() async throws {
        try await makeFirstWallet()
        found = []
        var outcome = await makeDiscovery().restore(parentId: a.rawValue)
        XCTAssertEqual(outcome, .nothingToRestore)

        ids.push(c1)
        _ = try await creator.addSubAccount(parentId: a.rawValue, name: nil)
        prompts = []
        found = [1]
        outcome = await makeDiscovery().restore(parentId: a.rawValue)
        XCTAssertEqual(outcome, .nothingToRestore)
        XCTAssertTrue(prompts.isEmpty, "no prompt for nothing to restore")
    }

    func testAFoundIndexAddedWhileThePromptWasUpIsSkippedNotDuplicated() async throws {
        try await makeFirstWallet()
        found = [1, 2, 3]
        let store = walletStore!
        let parentId = a.rawValue
        whileUnlocking = {
            // The prompt is up: account 2 lands in the list by another route.
            try store.mutate { list in
                list.records.append(
                    WalletRecord(
                        id: "OTHER-2", name: "Raced", type: "mnemonic", derivationPath: "m/44'/309'/2'/0/0",
                        mainnetAddress: SubAccountTests.accountMainnet[2], testnetAddress: SubAccountTests.accountTestnet[2],
                        mnemonicBackedUp: false, createdAt: 5, parentWalletId: parentId, accountIndex: 2
                    )
                )
            }
        }
        ids.push(c1); ids.push(c3)

        let outcome = await makeDiscovery().restore(parentId: a.rawValue)

        XCTAssertEqual(outcome, .restored(2))
        XCTAssertEqual(try children(of: a.rawValue).map(\.accountIndex), [1, 2, 3])
        XCTAssertEqual(try children(of: a.rawValue).filter { $0.accountIndex == 2 }.count, 1, "one account 2")
        XCTAssertEqual(prompts.count, 1)
    }

    func testAnIndexListedByAManualAddBeforeTheRestoreIsLeftOut() async throws {
        try await makeFirstWallet()
        ids.push(c1)
        let manual = try await creator.addSubAccount(parentId: a.rawValue, name: "Manual")
        prompts = []
        found = [1, 2]
        ids.push(c2)

        let outcome = await makeDiscovery().restore(parentId: a.rawValue)

        XCTAssertEqual(outcome, .restored(1))
        XCTAssertEqual(try children(of: a.rawValue).map(\.accountIndex), [1, 2])
        XCTAssertEqual(try children(of: a.rawValue).first?.id, manual.id)
    }

    func testRestoreTakesTheWriteLockOnceAndNeverNests() throws {
        // `restoreDiscoveredAccounts` is one `withUILock`; its body calls the
        // lock-free core only. The nesting guard (LockNestingSourceGuardTests)
        // also scans it. Here: the creator never takes the lock a second time.
        let source = try String(contentsOf: SourceFiles.app("Services/Wallet/WalletCreator.swift"), encoding: .utf8)
        let start = try XCTUnwrap(source.range(of: "func restoreDiscoveredAccounts(parentId:"))
        let tail = source[start.lowerBound...]
        let end = try XCTUnwrap(tail.range(of: "/// The found account indices for"))
        let body = String(tail[..<end.lowerBound])
        XCTAssertEqual(body.components(separatedBy: "withUILock").count - 1, 1)
        XCTAssertTrue(body.contains("addSubAccountsLocked"))
        XCTAssertFalse(body.contains("addSubAccount(parentId"))
    }

    // MARK: - Scan for accounts

    func testScanForAccountsDerivesAndRecordsTheSlotsBehindOnePrompt() async throws {
        try await makeFirstWallet()
        recorded = []
        withCandidates = []
        let discovery = makeDiscovery()
        let parent = try XCTUnwrap(walletStore.record(id: a.rawValue))
        let needed = await discovery.needsScan(parent)
        XCTAssertTrue(needed, "nothing is on record for this wallet")

        let outcome = await discovery.scan(parentId: a.rawValue)

        XCTAssertEqual(outcome, .scanned)
        XCTAssertEqual(prompts, [WalletCreator.scanAccountsReason])
        XCTAssertEqual(recorded.map(\.parent), [a.rawValue])
        XCTAssertEqual(recorded.first?.candidates.map(\.accountIndex), Array(1...10))
        let after = await discovery.needsScan(parent)
        XCTAssertFalse(after, "the offer goes away once the slots are on record")
    }

    func testScanForAccountsRefusesAWalletThatHasNoPhraseOfItsOwn() async throws {
        try await makeFirstWallet()
        ids.push(c1)
        let child = try await creator.addSubAccount(parentId: a.rawValue, name: nil)
        recorded = []
        prompts = []

        let outcome = await makeDiscovery().scan(parentId: child.id)

        guard case .failed = outcome else { return XCTFail("an account has no phrase to scan: \(outcome)") }
        XCTAssertTrue(prompts.isEmpty)
        XCTAssertTrue(recorded.isEmpty)
        let needs = await makeDiscovery().needsScan(child)
        XCTAssertFalse(needs)
    }

    func testADismissedScanPromptRecordsNothing() async throws {
        try await makeFirstWallet()
        recorded = []
        unlockError = WalletKeyStoreError.authenticationCancelled

        let outcome = await makeDiscovery().scan(parentId: a.rawValue)

        XCTAssertEqual(outcome, .cancelled)
        XCTAssertTrue(recorded.isEmpty)
    }

    // MARK: - The model (banner, "Restoring...", message)

    func testTheModelShowsTheBannerRestoresAndClearsIt() async throws {
        try await makeFirstWallet(name: "Main")
        found = [1, 2]
        ids.push(c1); ids.push(c2)
        let model = makeModel(discovery: makeDiscovery())
        await model.reload()

        XCTAssertEqual(model.foundBanners, [FoundAccounts(parentId: a.rawValue, parentName: "Main", indices: [1, 2])])
        XCTAssertEqual(
            WalletsCopy.foundAccounts(count: 2, parent: "Main"), "Found 2 accounts with past activity in Main"
        )

        var restoringDuringPrompt: String?
        whileUnlocking = { restoringDuringPrompt = model.restoringParentId }
        await model.restoreFound(parentId: a.rawValue)

        XCTAssertEqual(restoringDuringPrompt, a.rawValue, "the button reads Restoring... while it runs")
        XCTAssertNil(model.restoringParentId)
        XCTAssertEqual(model.foundBanners, [], "the accounts are listed now, so the banner subtracts them")
        XCTAssertEqual(model.rows.filter { $0.record.parentWalletId == a.rawValue }.count, 2)
        XCTAssertTrue(model.rows.filter { $0.record.parentWalletId != nil }.allSatisfy { !$0.isActive })
        XCTAssertEqual(model.message(for: .list), "Restored 2 accounts. Open one from Wallets.")
    }

    func testTheModelOffersScanForAWalletWithNothingOnRecord() async throws {
        try await makeFirstWallet()
        withCandidates = []
        let model = makeModel(discovery: makeDiscovery())
        await model.reload()
        XCTAssertEqual(model.scanNeeded, [a.rawValue])

        await model.scanForAccounts(parentId: a.rawValue)

        XCTAssertEqual(model.scanNeeded, [])
        XCTAssertEqual(model.message(for: .detail(a.rawValue)), WalletsCopy.scanStarted)
    }

    func testTheCopyIsPinnedAndHasNoEmDash() {
        XCTAssertEqual(WalletsCopy.foundAccounts(count: 3, parent: "Main"), "Found 3 accounts with past activity in Main")
        XCTAssertEqual(WalletsCopy.foundAccounts(count: 1, parent: "Main"), "Found 1 account with past activity in Main")
        XCTAssertEqual(WalletsCopy.restoreAccounts, "Restore")
        XCTAssertEqual(WalletsCopy.restoringAccounts, "Restoring...")
        XCTAssertEqual(WalletsCopy.scanAccounts, "Scan for accounts")
        for text in WalletsCopy.all {
            XCTAssertFalse(text.contains("\u{2014}"), text)
            XCTAssertFalse(text.contains("\u{2013}"), text)
        }
    }

    // MARK: - Wiring

    func testTheContainerWiresTheRealHooksIntoTheCreatorAndTheRemover() throws {
        let source = try String(contentsOf: SourceFiles.app("AppContainer.swift"), encoding: .utf8)
        XCTAssertTrue(source.contains("markCandidateRestored: { parent, index in"))
        XCTAssertTrue(source.contains("syncForTip.markCandidateRestored(parentId: parent, accountIndex: index)"))
        XCTAssertTrue(source.contains("syncForTip.recordCandidates(parentId: parent, candidates: candidates)"))
        XCTAssertTrue(source.contains("resetParentCandidate: { parent, index in"))
        XCTAssertTrue(source.contains("syncForRemoval.resetCandidate(parentId: parent, accountIndex: index)"))
    }

    // MARK: - Creator with a hook on record

    private func makeCreator(onRecord: @escaping @MainActor ([DiscoveryCandidate]) -> Void) -> WalletCreator {
        let ids = ids!
        let prefs = prefs!
        let keyStore = keyStore!
        return WalletCreator(
            keyStore: keyStore, walletStore: walletStore, now: { 1_700_000_000_000 },
            newWalletID: { ids.next() }, writeLock: lock,
            mayAdd: { [weak self] in await self?.gate.mayAddWallet() ?? false },
            subAccounts: SubAccountSupport(
                preferences: prefs,
                recordCandidates: { [weak self] parent, candidates in
                    onRecord(candidates)
                    self?.recorded.append((parent, candidates))
                }
            )
        )
    }
}
