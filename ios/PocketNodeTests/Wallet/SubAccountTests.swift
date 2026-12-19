@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

private typealias KeyBundle = PocketNode.WalletKeyBundle

/// HD sub-accounts: the derivation, how an account is added under its
/// parent's recovery phrase (and what it stores), restoring one, and the
/// pointers to the parent in Backup and the restore hint export.
///
/// Public BIP-39 vector only ("abandon" x11 + "about"). Throwaway Keychain
/// services, Secure Enclave namespace, folders and defaults suite.
@MainActor
final class SubAccountTests: XCTestCase {
    // MARK: Known answers

    /// `m/44'/309'/N'/0/0` for the "abandon ... about" phrase, N = 0, 1, 2.
    ///
    /// Written from the shared Kotlin implementation (`Bip39.toSeed` +
    /// `Bip32.deriveCkbPrivateKey` + `WalletDerivation`) that Android derives
    /// with too, by running it on the phrase; not typed in by hand. N = 0 is
    /// also the value `WalletCreatorTests` pins.
    static let accountKeys = [
        "b217d9a18ff657c99872cc11a2fa2aa3e970cef8c6faa7d6e424bf057cb3707b",
        "6dc721d45860c1b019c5de0aa9fcb6125a455d7093ed2c0ba591ea7f5676f9e6",
        "c2411d56d08fd4d1967052e7b5aefb75f5b8ed52b0e186899dc588bc44ad3bf7",
    ]
    static let accountTestnet = [
        "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn",
        "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdzha4gchtkcfl22p35jyaqwe6shcvk58s02ntjg",
        "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdac8k4hn5v2sz7qgdpmnrt7ueemdfxgvcmerqfd",
    ]
    static let accountMainnet = [
        "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqhp5jft",
        "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdzha4gchtkcfl22p35jyaqwe6shcvk58spccycs",
        "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqdac8k4hn5v2sz7qgdpmnrt7ueemdfxgvc4tg0r4",
    ]

    static let phrase = WalletCreatorTests.testPhrase
    static let secondPhrase = MultiWalletSecurityTests.secondPhrase

    let a = WalletKeyID("A1")!
    let b = WalletKeyID("B2")!
    let c1 = WalletKeyID("C4")!
    let c2 = WalletKeyID("D5")!
    let c3 = WalletKeyID("E6")!
    let c4 = WalletKeyID("F7")!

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
    /// Runs inside the parent unlock, where the system prompt would be up.
    private var whileUnlocking: (() throws -> Void)?
    private var unlockError: Error?
    private var progressCopies: [String] = []
    private var restoredMarks: [String] = []

    override func setUp() async throws {
        let token = UUID().uuidString.prefix(8)
        keyService = "com.rjnr.pocketnode.tests.subaccounts.keys.\(token)"
        pinService = "com.rjnr.pocketnode.tests.subaccounts.pin.\(token)"
        keyKeychain = KeychainStore(service: keyService)
        pinKeychain = KeychainStore(service: pinService)
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.subaccounts-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        suiteName = "com.rjnr.pocketnode.tests.subaccounts.prefs.\(token)"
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
        whileUnlocking = nil
        unlockError = nil
        progressCopies = []
        restoredMarks = []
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
                markCandidateRestored: { [weak self] parent, index in self?.restoredMarks.append("\(parent)#\(index)") }
            ),
            unlockParent: { [weak self] id, reason in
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
        wrappers.deleteAllKeys(ids: [a, b, c1, c2, c3, c4])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
        XCTAssertEqual(reentries, 0, "no wallet write flow took the lock twice")
    }

    // MARK: - Helpers

    @discardableResult
    private func makeFirstWallet(name: String = "Main") async throws -> WalletRecord {
        ids.push(a)
        let created = try await creator.importMnemonic(words: Self.phrase, name: name)
        try await gate.auth.setPin("123456")
        return created.record
    }

    @discardableResult
    private func addSecondWallet(name: String = "Other") async throws -> WalletRecord {
        ids.push(b)
        return try await creator.addImportedWallet(words: Self.secondPhrase, name: name).record
    }

    @discardableResult
    private func addAccount(_ id: WalletKeyID, name: String? = nil, parent: WalletKeyID? = nil) async throws -> WalletRecord {
        ids.push(id)
        return try await creator.addSubAccount(parentId: (parent ?? a).rawValue, name: name)
    }

    private func list() throws -> WalletList {
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else {
            XCTFail("no writable list")
            throw NSError(domain: "test", code: 1)
        }
        return list
    }

    private func bundle(_ id: WalletKeyID) async throws -> KeyBundle {
        try await keyStore.load(for: id, reason: "test")
    }

    private func fileBytes() throws -> Data { try Data(contentsOf: walletStore.fileURL) }

    private func makeSwitcher() -> WalletSwitcher {
        let gate = gate!
        return WalletSwitcher(
            walletStore: walletStore, writeLock: lock, activityGuard: activityGuard,
            isDaoBusy: { false },
            health: { id in await gate.health(ofWallet: id) },
            refresh: { await gate.refreshForWalletChange() },
            mayChange: { gate.mayChangeWalletsNow },
            now: { 99 }
        )
    }

    private func assertFails(
        _ expected: WalletCreationError,
        file: StaticString = #filePath,
        line: UInt = #line,
        _ body: () async throws -> Void
    ) async {
        do {
            try await body()
            XCTFail("expected \(expected)", file: file, line: line)
        } catch {
            XCTAssertEqual(error as? WalletCreationError, expected, file: file, line: line)
        }
    }

    // MARK: - Store: commitAdd keeps the parent

    func testCommitAddKeepsTheJournalledParentAccountAndPathAndTakesTheLowestUnusedColour() throws {
        try walletStore.save(WalletRecord(
            id: "P", name: "Main", type: "mnemonic", derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "ckb-P", testnetAddress: "ckt-P", createdAt: 1, colorIndex: 0
        ))
        try walletStore.beginAdd(WalletRecord(
            id: "K", name: "Sub-account 3", type: "mnemonic", derivationPath: "m/44'/309'/3'/0/0",
            mainnetAddress: "ckb-K", testnetAddress: "ckt-K", createdAt: 5,
            parentWalletId: "P", accountIndex: 3, colorIndex: 6
        ))

        try walletStore.commitAdd(id: "K")

        let child = try XCTUnwrap(walletStore.record(id: "K"))
        XCTAssertEqual(child.parentWalletId, "P", "never flattened into a top-level wallet")
        XCTAssertEqual(child.accountIndex, 3)
        XCTAssertEqual(child.derivationPath, "m/44'/309'/3'/0/0")
        XCTAssertEqual(child.colorIndex, 1, "the lowest colour no listed wallet uses")
        XCTAssertEqual(child.lastActiveAt, child.createdAt)
        XCTAssertFalse(child.hasOwnPhrase)
        XCTAssertEqual(try list().activeWalletId, "P", "an add never changes the active wallet")
    }

    // MARK: - Derivation

    func testTheAccountIndexIsTheThirdPathLevelAndMatchesThePinnedKeys() async {
        for n in 0...2 {
            let derived = await WalletCreator.derive(words: Self.phrase, accountIndex: n, storingPhrase: false)
            XCTAssertEqual(derived.privateKeyHex, Self.accountKeys[n], "m/44'/309'/\(n)'/0/0")
            XCTAssertEqual(derived.testnetAddress, Self.accountTestnet[n])
            XCTAssertEqual(derived.mainnetAddress, Self.accountMainnet[n])
            XCTAssertNil(derived.mnemonic, "an account's bundle holds no phrase")
        }
        let plain = await WalletCreator.derive(words: Self.phrase)
        XCTAssertEqual(plain.privateKeyHex, Self.accountKeys[0], "the default is account 0")
        XCTAssertEqual(plain.mnemonic, Self.phrase.joined(separator: " "), "a wallet's own key keeps its phrase")
        XCTAssertEqual(Set(Self.accountKeys).count, 3)
    }

    // MARK: - Adding an account

    func testAnAccountIsListedUnderItsParentAtTheNextIndexWithItsOwnKeyOnly() async throws {
        try await makeFirstWallet()

        let child = try await addAccount(c1)

        XCTAssertEqual(child.parentWalletId, a.rawValue)
        XCTAssertEqual(child.accountIndex, 1)
        XCTAssertEqual(child.derivationPath, "m/44'/309'/1'/0/0")
        XCTAssertEqual(child.type, WalletCreator.typeMnemonic)
        XCTAssertEqual(child.name, "Sub-account 1")
        XCTAssertEqual(child.testnetAddress, Self.accountTestnet[1])
        XCTAssertEqual(child.mainnetAddress, Self.accountMainnet[1])
        XCTAssertEqual(child.colorIndex, 1, "the lowest colour the parent does not wear")
        XCTAssertFalse(child.hasOwnPhrase)
        XCTAssertEqual(try list().activeWalletId, a.rawValue, "added non-active: the flow opens it")
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)

        let stored = try await bundle(c1)
        XCTAssertEqual(stored.privateKeyHex, Self.accountKeys[1])
        XCTAssertNil(stored.mnemonic, "the phrase belongs to the parent alone")
        let parent = try await bundle(a)
        XCTAssertEqual(parent.mnemonic, Self.phrase.joined(separator: " "))
        XCTAssertEqual(parent.privateKeyHex, Self.accountKeys[0])
    }

    func testTheNextIndexIsOnePlusTheHighestListedAndPendingAccount() async throws {
        try await makeFirstWallet()
        XCTAssertEqual(WalletCreator.nextAccountIndex(for: a.rawValue, among: []), 1)

        // A pending account at 4 and a listed one at 2.
        try walletStore.beginAdd(WalletRecord(
            id: "L", name: "L", type: "mnemonic", mainnetAddress: "m1", testnetAddress: "t1", createdAt: 2,
            parentWalletId: a.rawValue, accountIndex: 2
        ))
        try walletStore.commitAdd(id: "L")
        try walletStore.beginAdd(WalletRecord(
            id: "P", name: "P", type: "mnemonic", mainnetAddress: "m2", testnetAddress: "t2", createdAt: 3,
            parentWalletId: a.rawValue, accountIndex: 4
        ))
        let other = WalletRecord(
            id: "O", name: "O", type: "mnemonic", mainnetAddress: "m3", testnetAddress: "t3", createdAt: 4,
            parentWalletId: "someone-else", accountIndex: 9
        )
        XCTAssertEqual(
            WalletCreator.nextAccountIndex(for: a.rawValue, among: walletStore.pendingAdds() + (try list()).records + [other]),
            5,
            "pending counts, and so does nothing under another parent"
        )

        let child = try await addAccount(c1)
        XCTAssertEqual(child.accountIndex, 5)
        let expected = await WalletCreator.derive(words: Self.phrase, accountIndex: 5, storingPhrase: false)
        XCTAssertEqual(child.testnetAddress, expected.testnetAddress)
        XCTAssertEqual(child.derivationPath, "m/44'/309'/5'/0/0")
    }

    func testTheParentMustBeListedAPhraseWalletOfItsOwnAndHaveWorkingKeys() async throws {
        try await makeFirstWallet()
        ids.push(c1)
        await assertFails(.parentChanged) { _ = try await self.creator.addSubAccount(parentId: "NOPE", name: nil) }

        // An account is not a parent.
        let child = try await addAccount(c1)
        ids.push(c2)
        await assertFails(.parentIneligible) { _ = try await self.creator.addSubAccount(parentId: child.id, name: nil) }

        // A raw-key wallet has no phrase.
        ids.push(b)
        let key = try await creator.addImportedWallet(privateKeyHex: String(repeating: "7", count: 64), name: "Key")
        await assertFails(.parentIneligible) { _ = try await self.creator.addSubAccount(parentId: key.record.id, name: nil) }

        // Keys that are gone.
        try await keyStore.delete(walletID: a)
        ids.push(c2)
        await assertFails(.parentIneligible) { _ = try await self.creator.addSubAccount(parentId: self.a.rawValue, name: nil) }

        XCTAssertEqual(try list().records.count, 3, "nothing was added by a refusal")
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
    }

    func testARenameWhileThePromptIsUpIsFineAndTheAccountIsStillAdded() async throws {
        try await makeFirstWallet()
        whileUnlocking = { [unowned self] in
            try self.walletStore.update(id: self.a.rawValue) { $0.with(name: "Renamed during the prompt") }
        }

        let child = try await addAccount(c1)

        XCTAssertEqual(child.parentWalletId, a.rawValue)
        XCTAssertEqual(walletStore.record(id: a.rawValue)?.name, "Renamed during the prompt")
    }

    func testAParentRemovedWhileThePromptIsUpIsStaleAndNothingIsWritten() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        whileUnlocking = { [unowned self] in
            try self.walletStore.remove(id: self.a.rawValue, makeActive: self.b.rawValue, now: 5)
        }
        ids.push(c1)

        await assertFails(.parentChanged) { _ = try await self.creator.addSubAccount(parentId: self.a.rawValue, name: nil) }

        XCTAssertEqual(try list().records.map(\.id), [b.rawValue])
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
        let stored = await keyStore.envelopePresence(for: c1)
        XCTAssertEqual(stored, .absent, "no key was stored for an account that was refused")
    }

    func testAParentReplacedWhileThePromptIsUpIsStale() async throws {
        try await makeFirstWallet()
        whileUnlocking = { [unowned self] in
            try self.walletStore.mutate { list in
                let old = list.records[0]
                list.records[0] = WalletRecord(
                    id: old.id, name: old.name, type: old.type, derivationPath: old.derivationPath,
                    mainnetAddress: "ckb1-another", testnetAddress: "ckt1-another",
                    mnemonicBackedUp: true, createdAt: old.createdAt
                )
            }
        }
        ids.push(c1)

        await assertFails(.parentChanged) { _ = try await self.creator.addSubAccount(parentId: self.a.rawValue, name: nil) }

        XCTAssertEqual(try list().records.count, 1)
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
    }

    func testACancelledPromptWritesNothing() async throws {
        try await makeFirstWallet()
        let before = try fileBytes()
        unlockError = WalletKeyStoreError.authenticationCancelled
        ids.push(c1)

        await assertFails(.keyReadFailed(.authenticationCancelled)) {
            _ = try await self.creator.addSubAccount(parentId: self.a.rawValue, name: nil)
        }

        XCTAssertEqual(try fileBytes(), before)
        XCTAssertNil(OnboardingViewModel.message(for: WalletCreationError.keyReadFailed(.authenticationCancelled)), "a dismissed prompt is silent")
        let stored = await keyStore.envelopePresence(for: c1)
        XCTAssertEqual(stored, .absent)
        XCTAssertEqual(progressCopies, [])
    }

    func testAnInterruptedPromptWritesNothingAndSaysSo() async throws {
        try await makeFirstWallet()
        let before = try fileBytes()
        unlockError = WalletKeyStoreError.authenticationInterrupted
        ids.push(c1)

        await assertFails(.keyReadFailed(.authenticationInterrupted)) {
            _ = try await self.creator.addSubAccount(parentId: self.a.rawValue, name: nil)
        }

        XCTAssertEqual(try fileBytes(), before)
        XCTAssertEqual(
            OnboardingViewModel.message(for: WalletCreationError.keyReadFailed(.authenticationInterrupted)),
            AuthCopy.interrupted,
            "a prompt the system cancelled is not silent"
        )
    }

    func testTheOnlyPromptIsTheUnlockForAnAccount() async throws {
        try await makeFirstWallet()
        var reasons: [String] = []
        let keyStore = keyStore!
        let probe = WalletCreator(
            keyStore: keyStore, walletStore: walletStore, now: { 1 },
            newWalletID: { [c1] in c1 }, writeLock: lock,
            mayAdd: { [gate] in await gate!.mayAddWallet() },
            unlockParent: { id, reason in
                reasons.append(reason)
                return try await keyStore.load(for: id, reason: reason)
            }
        )
        _ = try await probe.addSubAccount(parentId: a.rawValue, name: nil)
        XCTAssertEqual(reasons, ["Unlock to add an account"])
    }

    func testAnAccountWhoseAddressIsAlreadyHereIsRefused() async throws {
        try await makeFirstWallet()
        // The same key, imported on its own.
        ids.push(b)
        try await creator.addImportedWallet(privateKeyHex: Self.accountKeys[1], name: "Same key")
        ids.push(c1)

        await assertFails(.walletAlreadyImported(name: "Same key")) {
            _ = try await self.creator.addSubAccount(parentId: self.a.rawValue, name: nil)
        }

        XCTAssertEqual(try list().records.count, 2)
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
    }

    func testTheParentsSyncChoiceIsCopiedForBothNetworksAndTheCandidateIsMarked() async throws {
        try await makeFirstWallet()
        prefs.setSyncMode(mode: .custom, network: .testnet, walletId: a.rawValue)
        prefs.setCustomBlockHeight(height: KotlinLong(longLong: 1_234_567), network: .testnet, walletId: a.rawValue)
        prefs.setSyncMode(mode: .recent, network: .mainnet, walletId: a.rawValue)

        let child = try await addAccount(c1)

        XCTAssertEqual(prefs.getSyncModeOrNull(network: .testnet, walletId: child.id), .custom)
        XCTAssertEqual(prefs.getCustomBlockHeight(network: .testnet, walletId: child.id)?.int64Value, 1_234_567)
        XCTAssertEqual(prefs.getSyncModeOrNull(network: .mainnet, walletId: child.id), .recent)
        XCTAssertNil(prefs.getCustomBlockHeight(network: .mainnet, walletId: child.id), "the parent has none on mainnet")
        XCTAssertEqual(progressCopies, [], "a manual add copies no progress")
        XCTAssertEqual(restoredMarks, ["\(a.rawValue)#1"])
    }

    func testAParentWithNoSyncChoiceLeavesTheChildWithNone() async throws {
        try await makeFirstWallet()

        let child = try await addAccount(c1)

        for network in [NetworkType.mainnet, .testnet] {
            XCTAssertNil(prefs.getSyncModeOrNull(network: network, walletId: child.id))
        }
    }

    /// F1: a manual add copies the parent's mode and height but no progress, so the
    /// shared coordinator (`savedBlock > 0` wins, else the mode's start) registers
    /// the account from the copied start. A discovered account inherits progress.
    func testAManualAddCopiesNoProgressButADiscoveredAccountDoes() async throws {
        let parent = try await makeFirstWallet()
        prefs.setSyncMode(mode: .custom, network: .testnet, walletId: a.rawValue)
        prefs.setCustomBlockHeight(height: KotlinLong(longLong: 777), network: .testnet, walletId: a.rawValue)
        let manual = try await addAccount(c1)
        XCTAssertEqual(progressCopies, [], "no sync_progress row for a manual add")
        XCTAssertEqual(prefs.getSyncModeOrNull(network: .testnet, walletId: manual.id), .custom)
        XCTAssertEqual(prefs.getCustomBlockHeight(network: .testnet, walletId: manual.id)?.int64Value, 777)
        XCTAssertNil(prefs.getSyncModeOrNull(network: .mainnet, walletId: manual.id), "the parent has none on mainnet")

        // The discovery path asks for the inheritance explicitly.
        ids.push(c2)
        let found = try await creator.addSubAccountsLocked(
            parent: parent, words: Self.phrase,
            requests: [SubAccountRequest(accountIndex: 2, name: nil, inheritsProgress: true)]
        )
        XCTAssertEqual(progressCopies, ["\(a.rawValue)>\(found[0].id)@2"])
    }

    func testAnOutOfRangeAccountIndexFailsCleanlyInsteadOfTrapping() async throws {
        try await makeFirstWallet()
        let child = try await addAccount(c1)
        try await keyStore.delete(walletID: c1)
        for bad in [3_000_000_000, -1, Int(Int32.max) + 1] {
            try walletStore.mutate { list in
                let i = list.records.firstIndex { $0.id == child.id }!
                let old = list.records[i]
                list.records[i] = WalletRecord(
                    id: old.id, name: old.name, type: old.type, derivationPath: old.derivationPath,
                    mainnetAddress: old.mainnetAddress, testnetAddress: old.testnetAddress,
                    createdAt: old.createdAt, parentWalletId: old.parentWalletId, accountIndex: bad
                )
            }
            let record = try XCTUnwrap(walletStore.record(id: child.id))
            await assertFails(.invalidAccountIndex) {
                _ = try await self.creator.restoreMnemonic(words: Self.phrase, replacing: record)
            }
        }
        let health = await keyStore.keyHealth(for: c1)
        XCTAssertEqual(health, .absent, "nothing was stored")
        XCTAssertTrue(WalletCreator.isValidAccountIndex(0))
        XCTAssertTrue(WalletCreator.isValidAccountIndex(Int(Int32.max)))
        XCTAssertFalse(WalletCreator.isValidAccountIndex(-1))
        let parent = try XCTUnwrap(walletStore.record(id: a.rawValue))
        await assertFails(.invalidAccountIndex) {
            _ = try await self.creator.addSubAccountsLocked(
                parent: parent, words: Self.phrase, requests: [SubAccountRequest(accountIndex: -3, name: nil)]
            )
        }
    }

    func testTheRestoreScreenForAnAccountNamesItsParentsPhrase() async throws {
        try await makeFirstWallet(name: "Main")
        let child = try await addAccount(c1)
        let model = OnboardingViewModel(creator: creator, restoring: child, hasPin: { true })
        XCTAssertEqual(model.restoreExplanation, "Enter the recovery phrase of Main. This account comes from it.")

        let orphan = WalletRecord(
            id: "O", name: "O", type: "mnemonic", mainnetAddress: "m", testnetAddress: "t", createdAt: 1,
            parentWalletId: "gone", accountIndex: 4
        )
        let orphanModel = OnboardingViewModel(creator: creator, restoring: orphan, hasPin: { true })
        XCTAssertEqual(orphanModel.restoreExplanation, "Enter the recovery phrase this account came from.")
    }

    func testAnAccountIsOpenedLikeAnyAddedWalletAndStaysListedWhenSomethingIsRunning() async throws {
        try await makeFirstWallet()
        let child = try await addAccount(c1)
        let opener = AddedWalletOpener(switcher: makeSwitcher())

        // A payment is running: the account stays listed, not active.
        let token = try XCTUnwrap(activityGuard.tryBegin(.send(walletId: a.rawValue)))
        let busy = await opener.open(child.id, expectingActive: a.rawValue)
        XCTAssertEqual(busy, .listedOnly(notice: "Added. Open it from Wallets when the current action finishes."))
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
        activityGuard.end(token)

        let opened = await opener.open(child.id, expectingActive: a.rawValue)
        XCTAssertEqual(opened, .opened)
        XCTAssertEqual(try list().activeWalletId, child.id)
    }

    // MARK: - Names

    func testTheDefaultNameIsSubAccountNSuffixedWhenTakenAndATypedNameFollowsTheRenameRules() async throws {
        try await makeFirstWallet(name: "Sub-account 1")

        let first = try await addAccount(c1)
        XCTAssertEqual(first.name, "Sub-account 1 account 1", "another wallet has \"Sub-account 1\": the parent's name is used, no ambiguous suffix")

        let second = try await addAccount(c2)
        XCTAssertEqual(second.name, "Sub-account 2")

        let typed = try await addAccount(c3, name: "  Savings  ")
        XCTAssertEqual(typed.name, "Savings", "trimmed")

        ids.push(c4)
        await assertFails(.duplicateName) { _ = try await self.creator.addSubAccount(parentId: self.a.rawValue, name: "savings") }
        await assertFails(.nameTooLong) {
            _ = try await self.creator.addSubAccount(parentId: self.a.rawValue, name: String(repeating: "x", count: 41))
        }
        XCTAssertEqual(try list().records.count, 4)
    }

    func testDefaultAccountNamesNeverReadLikeADifferentAccountNumber() {
        func rec(_ name: String) -> WalletRecord {
            WalletRecord(id: name, name: name, type: "mnemonic", mainnetAddress: name, testnetAddress: name, createdAt: 1)
        }
        XCTAssertEqual(WalletNames.accountDefault(index: 1, parentName: "Main", among: []), "Sub-account 1")
        XCTAssertEqual(WalletNames.accountDefault(index: 1, parentName: "Main", among: [rec("Sub-account 1")]), "Main account 1")
        XCTAssertEqual(
            WalletNames.accountDefault(index: 1, parentName: "Main", among: [rec("Sub-account 1"), rec("Main account 1")]),
            "Main account 1 (2)"
        )
        let long = String(repeating: "w", count: 40)
        let name = WalletNames.accountDefault(index: 12, parentName: long, among: [rec("Sub-account 12")])
        XCTAssertLessThanOrEqual(name.count, WalletNames.maxLength)
        XCTAssertTrue(name.hasSuffix(" account 12"))
    }

    /// The stored English auto name reads from the catalog; the shared matcher
    /// recognises exactly what the app stores, and nothing a person typed or
    /// the uniqueness forms.
    func testAnAutoNamedAccountReadsFromTheCatalogAndAnythingElseAsStored() {
        func rec(_ name: String) -> WalletRecord {
            WalletRecord(id: name, name: name, type: "mnemonic", mainnetAddress: name, testnetAddress: name, createdAt: 1)
        }
        let stored = WalletNames.accountDefault(index: 3, parentName: "Main", among: [])
        XCTAssertEqual(SubAccountNames.shared.autoIndex(name: stored)?.intValue, 3)
        XCTAssertEqual(SubAccountNames.shared.autoIndex(name: SubAccountPlacement(parent: rec("Main"), accountIndex: 7).defaultName)?.intValue, 7)
        // The test bundle runs in English: the catalog's English value.
        XCTAssertEqual(WalletDisplayName.name(stored), "Sub-account 3")
        for typed in ["Rent", "Main account 1", "Main account 1 (2)", "Sub-account 3 old", "sub-account 3", "Sub-account 03"] {
            XCTAssertEqual(WalletDisplayName.name(typed), typed)
        }
    }

    func testTheChipAndListNameAnAccountByItsOwnNameUnderItsParent() async throws {
        try await makeFirstWallet(name: "Main")
        let child = try await addAccount(c1)
        let records = try list().records

        XCTAssertEqual(WalletDisplayName.text(for: child, in: records), "Main \u{203A} Sub-account 1")
        let renamed = child.with(name: "Rent")
        XCTAssertEqual(WalletDisplayName.text(for: renamed, in: records + [renamed]), "Main \u{203A} Rent")
    }

    // MARK: - Removing an account frees its index (Android parity)

    func testRemovingTheTopAccountReusesItsIndexAndRemovingAnEarlierOneAdvances() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        let one = try await addAccount(c1)
        let two = try await addAccount(c2)
        XCTAssertEqual([one.accountIndex, two.accountIndex], [1, 2])

        try walletStore.remove(id: two.id, makeActive: nil, now: 5)
        let again = try await addAccount(c3)
        XCTAssertEqual(again.accountIndex, 2, "the highest account was removed: its index comes back, as on Android")
        XCTAssertEqual(again.testnetAddress, Self.accountTestnet[2])

        try walletStore.remove(id: one.id, makeActive: nil, now: 6)
        let next = try await addAccount(c4)
        XCTAssertEqual(next.accountIndex, 3, "an earlier account was removed: max + 1")
    }

    func testAParentWithAccountsCannotBeRemoved() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        try await addAccount(c1)
        let before = try fileBytes()

        XCTAssertThrowsError(try walletStore.remove(id: a.rawValue, makeActive: b.rawValue, now: 5)) {
            XCTAssertEqual($0 as? WalletStoreError, .hasSubAccounts(1))
        }
        XCTAssertEqual(try fileBytes(), before)
    }

    // MARK: - Restore

    func testAnAccountRestoresFromItsParentsPhraseAtItsOwnIndexWithoutThePhrase() async throws {
        try await makeFirstWallet()
        let child = try await addAccount(c1)
        let other = try await addAccount(c2)
        try await keyStore.delete(walletID: c2)
        let before = await keyStore.keyHealth(for: c2)
        XCTAssertEqual(before, .absent)

        let restored = try await creator.restoreMnemonic(words: Self.phrase, replacing: other)

        XCTAssertEqual(restored.record.id, other.id)
        XCTAssertEqual(restored.record.parentWalletId, a.rawValue)
        XCTAssertEqual(restored.record.accountIndex, 2)
        XCTAssertEqual(restored.record.mnemonicBackedUp, other.mnemonicBackedUp, "an account's backup flag is left alone")
        let stored = try await bundle(c2)
        XCTAssertEqual(stored.privateKeyHex, Self.accountKeys[2], "derived at its own index, not at 0")
        XCTAssertNil(stored.mnemonic)
        let after = await keyStore.keyHealth(for: c2)
        XCTAssertEqual(after, .usable)
        XCTAssertEqual(child.accountIndex, 1)
        let untouched = try await bundle(c1)
        XCTAssertEqual(untouched.privateKeyHex, Self.accountKeys[1], "its sibling is untouched")
    }

    func testAnAccountDoesNotRestoreFromAnotherPhrase() async throws {
        try await makeFirstWallet()
        let child = try await addAccount(c1)
        try await keyStore.delete(walletID: c1)

        await assertFails(.doesNotMatchWallet) {
            _ = try await self.creator.restoreMnemonic(words: Self.secondPhrase, replacing: child)
        }
        let health = await keyStore.keyHealth(for: c1)
        XCTAssertEqual(health, .absent, "nothing was stored")
    }

    // MARK: - No phrase of its own

    func testAnAccountHasNoPhraseToBackUpOrRevealAndShowsNoBadge() async throws {
        try await makeFirstWallet()
        let child = try await addAccount(c1)

        XCTAssertFalse(child.hasOwnPhrase)
        let entry = WalletEntry(record: child, displayName: child.name, isActive: false, health: .usable)
        XCTAssertEqual(entry.badges, [], "no backup nag on an account")

        // Backup: no prompt, and the parent is named.
        let auth = StubAuthGate()
        let reader = StubWalletKeyReader(result: .success(KeyBundle(privateKeyHex: "00", mnemonic: nil)))
        let model = BackupViewModel(
            walletKeyStore: reader, walletID: c1, recordId: child.id, walletStore: walletStore,
            auth: auth, isOnboarding: false, hasPin: { true }
        )
        await model.reveal()
        XCTAssertEqual(model.step, .noPhrase)
        XCTAssertEqual(model.noPhraseReason, .account(parentId: a.rawValue, parentName: "Main"))
        XCTAssertEqual(auth.requestCount, 0, "nothing secret is shown, so nothing is asked")
        XCTAssertEqual(WalletsCopy.backedUpByParent("Main"), "Backed up by Main's recovery phrase")
    }

    func testAnAccountWhoseParentIsGoneSaysWhereItsPhraseCameFrom() async throws {
        try await makeFirstWallet()
        let child = try await addAccount(c1)
        // The parent record vanishes from the list (an abnormal history).
        let parentId = a.rawValue
        try walletStore.mutate { list in
            list.records.removeAll { $0.id == parentId }
            list.activeWalletId = child.id
        }
        let model = BackupViewModel(
            walletKeyStore: StubWalletKeyReader(result: .success(KeyBundle(privateKeyHex: "00"))),
            walletID: c1, recordId: child.id, walletStore: walletStore,
            auth: StubAuthGate(), isOnboarding: false, hasPin: { true }
        )
        await model.reveal()
        XCTAssertEqual(model.noPhraseReason, .orphanAccount)
    }

    func testTheRestoreHintExportOnAnAccountPointsAtItsParentInsteadOfFailing() async throws {
        try await makeFirstWallet(name: "Main")
        let child = try await addAccount(c1)
        try walletStore.setActive(child.id, now: 7)
        let model = RestoreHintExportViewModel(
            walletKeyStore: StubWalletKeyReader(result: .success(KeyBundle(privateKeyHex: "00"))),
            walletStore: walletStore,
            auth: StubAuthGate(),
            preferences: prefs,
            sources: StubRestoreHintSources(lightStart: 1)
        )

        await model.export()

        XCTAssertNil(model.pendingDocument)
        XCTAssertEqual(model.message, RestoreHintCopy.exportSubAccount(parent: "Main"))
        XCTAssertNotEqual(model.message, RestoreHintCopy.exportFailed, "not the generic \"Try again\"")
        XCTAssertEqual(
            RestoreHintCopy.exportSubAccount(parent: "Main"),
            "This account comes from Main's recovery phrase. Export the restore hint from Main instead."
        )
    }

    // MARK: - Adopting an account's keys

    /// The record is gone but the keys remain: they come back as a raw-key
    /// wallet with no parent, because the key alone does not say where it came
    /// from. Accepted.
    func testAdoptingAnAccountsKeysBringsItBackAsARawKeyWalletWithNoParent() async throws {
        try await makeFirstWallet()
        let child = try await addAccount(c1)
        try walletStore.mutate { $0.records.removeAll { $0.id == child.id } }
        let unlisted = await gate.unlistedKeyIDs()
        XCTAssertEqual(unlisted, [c1])

        let adopted = try await creator.adoptUnlistedKeys(id: c1, reason: "test")

        XCTAssertEqual(adopted.type, WalletCreator.typeRawKey)
        XCTAssertNil(adopted.parentWalletId)
        XCTAssertEqual(adopted.accountIndex, 0)
        XCTAssertNil(adopted.derivationPath)
        XCTAssertEqual(adopted.testnetAddress, Self.accountTestnet[1], "still the same address")
    }

    // MARK: - The add flow

    func testTheAddFlowHandsAnAccountToTheHostAsASubAccount() async throws {
        try await makeFirstWallet()
        let box = AddedWalletBox()
        let model = OnboardingViewModel(creator: creator, adding: { added in box.added.append(added) })
        ids.push(c1)

        await model.addSubAccount(parentId: a.rawValue, name: "")

        XCTAssertNil(model.errorMessage)
        let added = try XCTUnwrap(box.added.first)
        XCTAssertTrue(added.isSubAccount)
        XCTAssertFalse(added.wasCreated, "no backup screen for an account")
        XCTAssertEqual(added.record.accountIndex, 1)
    }

    func testTheAddFlowShowsWordsForARefusedParent() async throws {
        try await makeFirstWallet()
        let box = AddedWalletBox()
        let model = OnboardingViewModel(creator: creator, adding: { added in box.added.append(added) })

        await model.addSubAccount(parentId: "NOPE", name: "")

        XCTAssertEqual(model.errorMessage, "The wallet list changed. Check it and try again.")
        XCTAssertTrue(box.added.isEmpty)
    }

    func testAnAccountCanOnlyBeAddedByAnAddFlow() async throws {
        try await makeFirstWallet()
        let model = OnboardingViewModel(creator: creator)
        await model.addSubAccount(parentId: a.rawValue, name: "")
        XCTAssertEqual(try list().records.count, 1)
    }

    // MARK: - Which wallets can have accounts

    func testOnlyAPhraseWalletOfItsOwnWithWorkingKeysCanHaveAccounts() {
        func entry(_ record: WalletRecord, _ health: KeyHealth?) -> WalletEntry {
            WalletEntry(record: record, displayName: record.name, isActive: false, health: health)
        }
        let phrase = WalletRecord(id: "p", name: "p", type: "mnemonic", mainnetAddress: "m", testnetAddress: "t", createdAt: 1)
        let key = WalletRecord(id: "k", name: "k", type: "raw_key", mainnetAddress: "m", testnetAddress: "t", createdAt: 1)
        let child = WalletRecord(
            id: "c", name: "c", type: "mnemonic", mainnetAddress: "m", testnetAddress: "t", createdAt: 1,
            parentWalletId: "p", accountIndex: 1
        )
        XCTAssertTrue(WalletManagerModel.canHaveAccounts(entry(phrase, .usable)))
        XCTAssertFalse(WalletManagerModel.canHaveAccounts(entry(phrase, .absent)))
        XCTAssertFalse(WalletManagerModel.canHaveAccounts(entry(phrase, .unknown)))
        XCTAssertFalse(WalletManagerModel.canHaveAccounts(entry(phrase, nil)))
        XCTAssertFalse(WalletManagerModel.canHaveAccounts(entry(key, .usable)))
        XCTAssertFalse(WalletManagerModel.canHaveAccounts(entry(child, .usable)))
    }

    // MARK: - Source guards

    func testTheLockedCoreTakesNoLockAndTheCreatorNeverFlattensAParent() throws {
        let creatorSource = try String(contentsOf: SourceFiles.app("Services/Wallet/WalletCreator.swift"), encoding: .utf8)
        let storeSource = try String(contentsOf: SourceFiles.app("Services/Wallet/WalletStore.swift"), encoding: .utf8)
        XCTAssertTrue(creatorSource.contains("func addSubAccountsLocked("))
        XCTAssertFalse(storeSource.contains("parentWalletId: nil,\n                accountIndex: 0,"), "commitAdd keeps the journalled parent")
        XCTAssertTrue(storeSource.contains("parentWalletId: journalled.parentWalletId"))
        XCTAssertTrue(storeSource.contains("accountIndex: journalled.accountIndex"))
    }
}
