@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// Collects what the add flow hands its host.
@MainActor
final class AddedWalletBox {
    var added: [OnboardingViewModel.AddedWallet] = []
}

/// The Wallets screen's logic: the list's order and badges, rename, the add
/// flow's sync start and typed name, opening an added wallet, wallets found
/// on the phone, and the restore that never switches. Throwaway Keychain
/// services, Secure Enclave namespace, folders and defaults suite.
@MainActor
final class WalletsScreenTests: XCTestCase {
    static let secondPhrase = MultiWalletSecurityTests.secondPhrase

    let a = WalletKeyID("A1")!
    let b = WalletKeyID("B2")!
    let x = WalletKeyID("X3")!
    let y = WalletKeyID("Y5")!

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
    /// What the node reports as its tip while a created wallet is added.
    private var tip: Int64?
    private var daoBusy = false

    override func setUp() async throws {
        let token = UUID().uuidString.prefix(8)
        keyService = "com.rjnr.pocketnode.tests.wallets.keys.\(token)"
        pinService = "com.rjnr.pocketnode.tests.wallets.pin.\(token)"
        keyKeychain = KeychainStore(service: keyService)
        pinKeychain = KeychainStore(service: pinService)
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.wallets-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        suiteName = "com.rjnr.pocketnode.tests.wallets.prefs.\(token)"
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
        tip = nil
        daoBusy = false
        reentries = 0
        let ids = ids!
        let prefs = prefs!
        creator = WalletCreator(
            keyStore: keyStore, walletStore: walletStore, now: { 1_700_000_000_000 },
            newWalletID: { ids.next() }, writeLock: lock,
            mayAdd: { [weak self] in await self?.gate.mayAddWallet() ?? false },
            syncStart: SyncStartPinning(
                preferences: prefs,
                network: { .testnet },
                tipHeight: { [weak self] in self?.tip }
            )
        )
    }

    override func tearDown() async throws {
        try? keyKeychain.deleteAll()
        try? pinKeychain.deleteAll()
        wrappers.deleteAllKeys(ids: [a, b, x, y])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
        XCTAssertEqual(reentries, 0, "no wallet write flow took the lock twice")
    }

    // MARK: - Helpers

    private func rec(
        _ id: String,
        name: String? = nil,
        type: String = "mnemonic",
        parent: String? = nil,
        accountIndex: Int = 0,
        createdAt: Int64 = 1,
        colorIndex: Int = 0,
        backedUp: Bool = false
    ) -> WalletRecord {
        WalletRecord(
            id: id, name: name ?? "W-\(id)", type: type,
            derivationPath: type == "mnemonic" ? "m/44'/309'/\(accountIndex)'/0/0" : nil,
            mainnetAddress: "ckb1-\(id)", testnetAddress: "ckt1-\(id)", mnemonicBackedUp: backedUp,
            createdAt: createdAt, parentWalletId: parent, accountIndex: accountIndex, colorIndex: colorIndex
        )
    }

    private func makeManager(lockTimeout: Duration = .seconds(3)) -> WalletManager {
        let gate = gate!
        let creator = creator!
        return WalletManager(
            walletStore: walletStore, writeLock: lock,
            health: { await gate.walletHealth() },
            unlisted: { await gate.unlistedKeyIDs() },
            adopt: { id in try await creator.adoptUnlistedKeys(id: id, reason: "test") },
            lockTimeout: lockTimeout
        )
    }

    private func makeSwitcher() -> WalletSwitcher {
        let gate = gate!
        return WalletSwitcher(
            walletStore: walletStore, writeLock: lock, activityGuard: activityGuard,
            isDaoBusy: { [unowned self] in self.daoBusy },
            health: { id in await gate.health(ofWallet: id) },
            refresh: { await gate.refreshForWalletChange() },
            mayChange: { gate.mayChangeWalletsNow },
            now: { 99 }
        )
    }

    /// Wallet A from the "abandon ... about" phrase, then a PIN (the session
    /// is unlocked after it).
    @discardableResult
    private func makeFirstWallet(name: String = "A") async throws -> WalletRecord {
        ids.push(a)
        let created = try await creator.importMnemonic(words: WalletCreatorTests.testPhrase, name: name)
        try await gate.auth.setPin("123456")
        return created.record
    }

    @discardableResult
    private func addSecondWallet(name: String = "B") async throws -> WalletRecord {
        ids.push(b)
        return try await creator.addImportedWallet(words: Self.secondPhrase, name: name).record
    }

    private func list() throws -> WalletList {
        guard case .loaded(let list, isReadOnly: false) = walletStore.loadState() else {
            XCTFail("no writable list")
            throw NSError(domain: "test", code: 1)
        }
        return list
    }

    private func addModel(_ box: AddedWalletBox) -> OnboardingViewModel {
        OnboardingViewModel(creator: creator, adding: { added in box.added.append(added) })
    }

    // MARK: - Names

    func testANameIsTrimmedOneToFortyCharactersAndUniqueIgnoringCase() {
        let records = [rec("1", name: "Main"), rec("2", name: "Savings")]
        XCTAssertEqual(WalletNames.check("  Trip  ", among: records), .ok("Trip"))
        XCTAssertEqual(WalletNames.check("   ", among: records), .empty)
        XCTAssertEqual(WalletNames.check(String(repeating: "x", count: 40), among: records), .ok(String(repeating: "x", count: 40)))
        XCTAssertEqual(WalletNames.check(String(repeating: "x", count: 41), among: records), .tooLong)
        XCTAssertEqual(WalletNames.check("main", among: records), .duplicate)
        XCTAssertEqual(WalletNames.check(" SAVINGS ", among: records), .duplicate)
        XCTAssertEqual(WalletNames.check("main", among: records, excluding: "1"), .ok("main"), "a wallet may change its own case")
    }

    func testTheDefaultNameTakesASuffixInsteadOfFailing() {
        XCTAssertEqual(WalletNames.uniqueDefault("My Wallet", among: []), "My Wallet")
        let one = [rec("1", name: "My Wallet")]
        XCTAssertEqual(WalletNames.uniqueDefault("My Wallet", among: one), "My Wallet 2")
        let two = one + [rec("2", name: "my wallet 2")]
        XCTAssertEqual(WalletNames.uniqueDefault("My Wallet", among: two), "My Wallet 3")
    }

    func testASubAccountReadsParentArrowAccountNumberWhenItsParentIsListed() {
        let parent = rec("P", name: "Main")
        let child = rec("C", name: "Account 2", parent: "P", accountIndex: 1)
        let orphan = rec("O", name: "Lost", parent: "gone", accountIndex: 3)
        let records = [parent, child, orphan]
        XCTAssertEqual(WalletDisplayName.text(for: parent, in: records), "Main")
        XCTAssertEqual(WalletDisplayName.text(for: child, in: records), "Main \u{203A} Account 2")
        XCTAssertEqual(WalletDisplayName.text(for: orphan, in: records), "Lost", "no listed parent: the plain name")
    }

    // MARK: - Order and badges

    func testWalletsAreListedOldestFirstEachFollowedByItsAccounts() {
        let records = [
            rec("late", createdAt: 30),
            rec("child2", parent: "main", accountIndex: 2, createdAt: 50),
            rec("main", createdAt: 10),
            rec("child1", parent: "main", accountIndex: 1, createdAt: 60),
            rec("mid", createdAt: 20),
            rec("orphan", parent: "removed", accountIndex: 1, createdAt: 25),
        ]
        XCTAssertEqual(
            WalletListOrder.ordered(records).map(\.id),
            ["main", "child1", "child2", "mid", "orphan", "late"]
        )
    }

    func testAnEqualCreationTimeKeepsTheListOrder() {
        let records = [rec("b", createdAt: 5), rec("a", createdAt: 5), rec("c", createdAt: 5)]
        XCTAssertEqual(WalletListOrder.ordered(records).map(\.id), ["b", "a", "c"])
    }

    func testTheActiveWalletIsNotMovedToTheTop() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        try walletStore.setActive(b.rawValue, now: 5)

        let rows = await makeManager().rows()

        XCTAssertEqual(rows.map(\.id), [a.rawValue, b.rawValue])
        XCTAssertEqual(rows.map(\.isActive), [false, true])
    }

    func testBadgesNotBackedUpAndNeedsRestoreAndNoBadgeWhileUnknown() {
        func row(_ record: WalletRecord, _ health: KeyHealth?) -> WalletEntry {
            WalletEntry(record: record, displayName: record.name, isActive: false, health: health)
        }
        let phrase = rec("p")
        XCTAssertEqual(row(phrase, .usable).badges, [.notBackedUp])
        XCTAssertEqual(row(rec("done", backedUp: true), .usable).badges, [])
        XCTAssertEqual(row(rec("key", type: "raw_key"), .usable).badges, [], "a raw key has no phrase to back up")
        XCTAssertEqual(row(rec("sub", parent: "p", accountIndex: 1), .usable).badges, [], "a sub-account is backed up by its parent")
        for broken in [KeyHealth.absent, .invalidated, .suspended] {
            XCTAssertEqual(row(rec("d", backedUp: true), broken).badges, [.needsRestore], "\(broken)")
        }
        XCTAssertEqual(row(rec("u", backedUp: true), .unknown).badges, [], "no badge while unknown")
        XCTAssertEqual(row(rec("n", backedUp: true), nil).badges, [])
        XCTAssertEqual(row(phrase, .absent).badges, [.notBackedUp, .needsRestore])
    }

    func testRowsCarryTheKeyHealthTheGateReads() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        try await keyStore.delete(walletID: b)

        let rows = await makeManager().rows()

        XCTAssertEqual(rows.first { $0.id == a.rawValue }?.health, .usable)
        XCTAssertEqual(rows.first { $0.id == b.rawValue }?.health, .absent)
        XCTAssertTrue(rows.first { $0.id == b.rawValue }?.needsRestore == true)
    }

    // MARK: - Restore in place

    /// "Restore" on a row opens the restore for that record and never
    /// switches.
    func testRestoreOnARowOpensTheRestoreAndDoesNotSwitch() async throws {
        try await makeFirstWallet()
        let second = try await addSecondWallet()
        try await keyStore.delete(walletID: b)
        var switched: [String] = []
        var restored: [(String, KeyHealth)] = []
        let model = WalletManagerModel(
            manager: makeManager(),
            switchTo: { id, _ in switched.append(id); return nil },
            restore: { record, health in restored.append((record.id, health)) }
        )
        await model.reload()

        let row = try XCTUnwrap(model.row(id: b.rawValue))
        model.restore(row)
        model.restore(try XCTUnwrap(model.row(id: a.rawValue)))

        XCTAssertEqual(restored.map(\.0), [second.id], "only the wallet that needs it")
        XCTAssertEqual(restored.first?.1, .absent)
        XCTAssertEqual(switched, [])
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
    }

    func testRestoringAnInactiveWalletBringsItsKeysBackAndLeavesTheActiveWalletAlone() async throws {
        try await makeFirstWallet()
        let second = try await addSecondWallet()
        try await keyStore.delete(walletID: b)
        let manager = makeManager()
        let before = await manager.rows()
        XCTAssertTrue(before.first { $0.id == b.rawValue }?.needsRestore == true)

        try await creator.restoreMnemonic(words: Self.secondPhrase, replacing: second)

        let after = await manager.rows()
        XCTAssertEqual(after.first { $0.id == b.rawValue }?.health, .usable)
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
    }

    func testASwitchToAWalletWithoutKeysAsksForItsRestoreAndWritesNothing() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        try await keyStore.delete(walletID: b)

        let outcome = await makeSwitcher().switchActive(to: b.rawValue, expectingActive: a.rawValue)

        XCTAssertEqual(outcome, .needsRestore(b.rawValue))
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
        XCTAssertNil(WalletsCopy.switchMessage(for: outcome), "the restore opens instead of a line")
    }

    // MARK: - Rename

    func testRenameTrimsAndSavesAndKeepsEveryOtherField() async throws {
        try await makeFirstWallet()
        let before = try XCTUnwrap(walletStore.record(id: a.rawValue))

        let outcome = await makeManager().rename(id: a.rawValue, to: "  Main wallet  ")

        XCTAssertEqual(outcome, .renamed("Main wallet"))
        let after = try XCTUnwrap(walletStore.record(id: a.rawValue))
        XCTAssertEqual(after.name, "Main wallet")
        XCTAssertEqual(after, before.with(name: "Main wallet"))
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
    }

    func testRenameRefusesEmptyAndOverlongNames() async throws {
        try await makeFirstWallet()
        let manager = makeManager()

        let empty = await manager.rename(id: a.rawValue, to: "   ")
        let long = await manager.rename(id: a.rawValue, to: String(repeating: "n", count: 41))
        let edge = await manager.rename(id: a.rawValue, to: String(repeating: "n", count: 40))

        XCTAssertEqual(empty, .invalid)
        XCTAssertEqual(long, .invalid)
        XCTAssertEqual(edge, .renamed(String(repeating: "n", count: 40)))
        XCTAssertEqual(WalletsCopy.renameMessage(for: .invalid), "Enter a name between 1 and 40 characters.")
    }

    /// Mutation probe (d): a rename without this check lets two wallets share
    /// a name.
    func testRenameRefusesAnotherWalletsNameIgnoringCase() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        let manager = makeManager()

        let clash = await manager.rename(id: b.rawValue, to: "  a ")

        XCTAssertEqual(clash, .duplicate)
        XCTAssertEqual(walletStore.record(id: b.rawValue)?.name, "B", "nothing written")
        XCTAssertEqual(WalletsCopy.renameMessage(for: clash), "A wallet with this name already exists.")
    }

    func testRenameToTheNameItAlreadyHasIsUnchangedAndAKeptDuplicateDoesNotBlockAnotherName() async throws {
        try await makeFirstWallet(name: "Same")
        try await addSecondWallet(name: "Other")
        // An older build allowed two wallets with one name.
        try walletStore.update(id: b.rawValue) { $0.with(name: "Same") }
        let manager = makeManager()

        let same = await manager.rename(id: b.rawValue, to: "Same")
        let fresh = await manager.rename(id: b.rawValue, to: "Fresh")

        XCTAssertEqual(same, .unchanged, "its own name, existing duplicate tolerated")
        XCTAssertEqual(fresh, .renamed("Fresh"))
    }

    func testRenameOfAWalletRemovedWhileEditingSaysSo() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        try walletStore.mutate { $0.records.removeAll { $0.id == "B2" } }

        let outcome = await makeManager().rename(id: b.rawValue, to: "Anything")

        XCTAssertEqual(outcome, .removed)
        XCTAssertEqual(WalletsCopy.renameMessage(for: outcome), "That wallet was removed.")
        XCTAssertEqual(try list().records.map(\.id), [a.rawValue])
    }

    func testRenameReportsBusyWhenAnotherWalletFlowHoldsTheLockPastTheWait() async throws {
        try await makeFirstWallet()
        let lock = lock!
        let holder = Task { @MainActor in
            _ = await lock.withLock { try? await Task.sleep(for: .milliseconds(600)) }
        }
        try await Task.sleep(for: .milliseconds(50))

        let outcome = await makeManager(lockTimeout: .milliseconds(100)).rename(id: a.rawValue, to: "Late")

        XCTAssertEqual(outcome, .busy)
        XCTAssertEqual(walletStore.record(id: a.rawValue)?.name, "A", "the body did not run")
        await holder.value
    }

    /// Names are not in the sync fingerprint: a rename never re-registers.
    func testARenameDoesNotChangeTheSyncFingerprint() async throws {
        try await makeFirstWallet()
        let before = SyncService.fingerprint(of: try list())

        _ = await makeManager().rename(id: a.rawValue, to: "Renamed")

        XCTAssertEqual(SyncService.fingerprint(of: try list()), before)
    }

    // MARK: - Add flow

    /// Decision 8: a created wallet starts at the tip read at creation, on
    /// the open network. Mutation probe (c): always a plain new wallet.
    func testACreatedWalletIsPinnedToTheTipOnTheOpenNetwork() async throws {
        try await makeFirstWallet()
        ids.push(b)
        tip = 12_345_678
        let box = AddedWalletBox()

        await addModel(box).createWallet(wordCount: 12, name: "Fresh")

        XCTAssertEqual(box.added.map(\.record.id), [b.rawValue])
        XCTAssertEqual(box.added.map(\.wasCreated), [true])
        XCTAssertTrue(prefs.getSyncModeOrNull(network: .testnet, walletId: b.rawValue) == .custom)
        XCTAssertEqual(prefs.getCustomBlockHeight(network: .testnet, walletId: b.rawValue)?.int64Value, 12_345_678)
        XCTAssertTrue(
            prefs.getSyncModeOrNull(network: .mainnet, walletId: b.rawValue) == .theNewWallet,
            "a height from one network means nothing on the other"
        )
        XCTAssertNil(prefs.getCustomBlockHeight(network: .mainnet, walletId: b.rawValue))
    }

    func testACreatedWalletWithNoKnownTipIsAPlainNewWallet() async throws {
        try await makeFirstWallet()
        ids.push(b)
        tip = nil
        let box = AddedWalletBox()

        await addModel(box).createWallet(wordCount: 12, name: "Fresh")

        XCTAssertEqual(box.added.count, 1)
        for network in [NetworkType.testnet, .mainnet] {
            XCTAssertTrue(prefs.getSyncModeOrNull(network: network, walletId: b.rawValue) == .theNewWallet, "\(network)")
            XCTAssertNil(prefs.getCustomBlockHeight(network: network, walletId: b.rawValue))
        }
    }

    func testAZeroTipIsNotAPinnedHeight() async throws {
        try await makeFirstWallet()
        ids.push(b)
        tip = 0

        await addModel(AddedWalletBox()).createWallet(wordCount: 12, name: "Fresh")

        XCTAssertTrue(prefs.getSyncModeOrNull(network: .testnet, walletId: b.rawValue) == .theNewWallet)
    }

    func testAnImportGetsNoSyncModeSoTheSheetIsTheOptIn() async throws {
        try await makeFirstWallet()
        ids.push(b)
        tip = 777
        let box = AddedWalletBox()

        await addModel(box).importMnemonic(words: Self.secondPhrase, name: "Imported")

        XCTAssertEqual(box.added.map(\.wasCreated), [false])
        for network in [NetworkType.testnet, .mainnet] {
            XCTAssertNil(prefs.getSyncModeOrNull(network: network, walletId: b.rawValue), "\(network)")
        }
    }

    func testAnImportedPrivateKeyIsAddedWithoutAModeOrAPhrase() async throws {
        try await makeFirstWallet()
        ids.push(b)
        let box = AddedWalletBox()

        await addModel(box).importPrivateKey(hex: String(repeating: "1", count: 64), name: "Key")

        let record = try XCTUnwrap(box.added.first?.record)
        XCTAssertEqual(record.type, WalletCreator.typeRawKey)
        XCTAssertFalse(record.hasOwnPhrase)
        XCTAssertNil(prefs.getSyncModeOrNull(network: .testnet, walletId: b.rawValue))
    }

    func testATypedNameIsRequiredAndUniqueAndNothingIsWrittenOtherwise() async throws {
        try await makeFirstWallet()
        ids.push(b)
        let box = AddedWalletBox()
        let model = addModel(box)

        await model.createWallet(wordCount: 12, name: "   ")
        XCTAssertEqual(model.errorMessage, "Enter a wallet name")

        await model.createWallet(wordCount: 12, name: " a ")
        XCTAssertEqual(model.errorMessage, "A wallet with this name already exists.")

        await model.importMnemonic(words: Self.secondPhrase, name: "A")
        XCTAssertEqual(model.errorMessage, "A wallet with this name already exists.")

        await model.createWallet(wordCount: 12, name: String(repeating: "n", count: 41))
        XCTAssertEqual(model.errorMessage, "Use a name of 40 characters or fewer.")

        XCTAssertTrue(box.added.isEmpty)
        XCTAssertEqual(try list().records.map(\.id), [a.rawValue])
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
        let unlisted = await gate.unlistedKeyIDs()
        XCTAssertEqual(unlisted, [], "no key was stored for a refused name")
        XCTAssertNil(prefs.getSyncModeOrNull(network: .testnet, walletId: b.rawValue))
    }

    func testTheAddFlowIsBusyWhileItRunsAndNeverKeepsAPhrase() async throws {
        try await makeFirstWallet()
        ids.push(b)
        let box = AddedWalletBox()
        let model = addModel(box)
        XCTAssertEqual(model.purpose, .add)
        XCTAssertFalse(model.isRestoring)
        XCTAssertFalse(model.offersRestoreHint, "no restore hint file in an add")

        await model.createWallet(wordCount: 24, name: "Fresh")

        XCTAssertFalse(model.isBusy)
        XCTAssertNil(model.errorMessage)
        XCTAssertEqual(model.step, .welcome, "no PIN step, no backup step inside the add flow")
        let stored = try await keyStore.load(for: b, reason: "test")
        XCTAssertEqual(stored.mnemonic?.split(separator: " ").count, 24, "the phrase is in the keys, not in the flow")
    }

    // MARK: - Opening an added wallet

    func testAnAddedWalletBecomesActiveWhenNothingIsRunning() async throws {
        try await makeFirstWallet()
        let added = try await addSecondWallet()

        let result = await AddedWalletOpener(switcher: makeSwitcher()).open(added.id, expectingActive: a.rawValue)

        XCTAssertEqual(result, .opened)
        XCTAssertEqual(try list().activeWalletId, b.rawValue)
    }

    /// Mutation probe (a): an add that switches around the activity guard.
    func testAnAddedWalletStaysListedWhileASendIsRunning() async throws {
        try await makeFirstWallet()
        let added = try await addSecondWallet()
        let hold = try XCTUnwrap(activityGuard.tryBegin(.send(walletId: a.rawValue)))

        let result = await AddedWalletOpener(switcher: makeSwitcher()).open(added.id, expectingActive: a.rawValue)

        XCTAssertEqual(result, .listedOnly(notice: "Added. Open it from Wallets when the current action finishes."))
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
        XCTAssertNotNil(walletStore.record(id: added.id), "listed")
        activityGuard.end(hold)
    }

    func testAnAddedWalletStaysListedWhileADaoOperationIsRunningOrTheActiveWalletMovedOn() async throws {
        try await makeFirstWallet()
        let added = try await addSecondWallet()
        let opener = AddedWalletOpener(switcher: makeSwitcher())

        daoBusy = true
        let busy = await opener.open(added.id, expectingActive: a.rawValue)
        daoBusy = false
        let stale = await opener.open(added.id, expectingActive: "someone-else")

        XCTAssertEqual(busy, .listedOnly(notice: "Added. Open it from Wallets when the current action finishes."))
        XCTAssertEqual(stale, .listedOnly(notice: "The wallet list changed. Check it and try again."))
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
        XCTAssertEqual(WalletsCopy.addedNotOpened, "Added. Open it from Wallets when the current action finishes.")
    }

    func testAnAddedWalletStaysListedWhileAnotherWalletChangeHoldsTheGuard() async throws {
        try await makeFirstWallet()
        let added = try await addSecondWallet()
        let hold = try XCTUnwrap(activityGuard.tryBegin(.walletChange))

        let result = await AddedWalletOpener(switcher: makeSwitcher()).open(added.id, expectingActive: a.rawValue)

        XCTAssertEqual(result, .listedOnly(notice: WalletsCopy.addedNotOpened))
        activityGuard.end(hold)
    }

    /// Each outcome that is not a switch has its own words: only a running
    /// action says "when the current action finishes".
    func testEveryNonSwitchOutcomeHasItsOwnNotice() {
        let busy = "Added. Open it from Wallets when the current action finishes."
        let plain = "Added. Open it from Wallets."
        XCTAssertEqual(AddedWalletOpener.result(for: .switched), .opened)
        XCTAssertEqual(AddedWalletOpener.result(for: .busy(.send)), .listedOnly(notice: busy))
        XCTAssertEqual(AddedWalletOpener.result(for: .busy(.dao)), .listedOnly(notice: busy))
        XCTAssertEqual(AddedWalletOpener.result(for: .busy(.walletChange)), .listedOnly(notice: busy))
        XCTAssertEqual(AddedWalletOpener.result(for: .stale), .listedOnly(notice: "The wallet list changed. Check it and try again."))
        XCTAssertEqual(AddedWalletOpener.result(for: .refused), .listedOnly(notice: plain))
        XCTAssertEqual(AddedWalletOpener.result(for: .needsRestore("x")), .listedOnly(notice: plain))
        XCTAssertEqual(AddedWalletOpener.result(for: .unchanged), .listedOnly(notice: plain))
        XCTAssertEqual(WalletsCopy.addedOpenFromWallets, plain)
    }

    func testARefusedSwitchAfterAnAddNeverSaysWhenTheCurrentActionFinishes() async throws {
        try await makeFirstWallet()
        let added = try await addSecondWallet()
        // The target's key health cannot be read: refused, though nothing runs.
        try await keyStore.delete(walletID: b)
        let result = await AddedWalletOpener(switcher: makeSwitcher()).open(added.id, expectingActive: a.rawValue)

        XCTAssertEqual(result, .listedOnly(notice: "Added. Open it from Wallets."))
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
    }

    /// Leaving Backup early leaves an active wallet whose phrase is not
    /// backed up, and Home keeps nagging.
    func testLeavingBackupEarlyLeavesTheActiveWalletWithTheHomeNag() async throws {
        try await makeFirstWallet()
        ids.push(b)
        let box = AddedWalletBox()
        await addModel(box).createWallet(wordCount: 12, name: "Fresh")
        let added = try XCTUnwrap(box.added.first)

        let result = await AddedWalletOpener(switcher: makeSwitcher()).open(added.record.id, expectingActive: a.rawValue)
        XCTAssertEqual(result, .opened)
        // The Backup screen is left without finishing the quiz: nothing wrote
        // the flag.
        let home = HomeViewModel(walletStore: walletStore, preferences: prefs, amountLocale: .enUS)

        XCTAssertEqual(home.walletName, "Fresh")
        XCTAssertTrue(home.needsBackup)
        XCTAssertEqual(walletStore.record(id: b.rawValue)?.mnemonicBackedUp, false)
    }

    // MARK: - hasOwnPhrase

    func testOnlyATopLevelPhraseWalletHasItsOwnPhrase() {
        XCTAssertTrue(rec("m").hasOwnPhrase)
        XCTAssertFalse(rec("k", type: "raw_key").hasOwnPhrase)
        XCTAssertFalse(rec("c", parent: "m", accountIndex: 1).hasOwnPhrase)
        XCTAssertFalse(rec("c", type: "raw_key", parent: "m", accountIndex: 1).hasOwnPhrase)
    }

    func testASubAccountNeitherNagsOnHomeNorOnReceive() throws {
        try walletStore.save(rec("P", name: "Main", backedUp: true))
        try walletStore.mutate { list in
            list.records.append(self.rec("C", name: "Account 2", parent: "P", accountIndex: 1))
            list.activeWalletId = "C"
        }
        let home = HomeViewModel(walletStore: walletStore, preferences: prefs, amountLocale: .enUS)
        let receive = ReceiveViewModel(walletStore: walletStore, preferences: prefs, hasPin: { true }, onBackUp: {})

        XCTAssertFalse(home.needsBackup)
        XCTAssertFalse(receive.showBackupPrompt)
        XCTAssertEqual(home.walletTitle, "Main \u{203A} Account 2")
        XCTAssertEqual(home.walletName, "Account 2")
    }

    func testASubAccountResumesOnboardingAtThePinNotTheBackup() {
        XCTAssertEqual(OnboardingViewModel.resumeStep(for: rec("c", parent: "m", accountIndex: 1)), .pinSetup)
        XCTAssertEqual(OnboardingViewModel.resumeStep(for: rec("m")), .backup)
        XCTAssertEqual(OnboardingViewModel.resumeStep(for: rec("k", type: "raw_key")), .pinSetup)
    }

    func testTheEraseSummaryDoesNotCountASubAccountAsAnUnbackedPhrase() async throws {
        try walletStore.save(rec("P", name: "Main", backedUp: true))
        try walletStore.mutate { list in
            list.records.append(WalletRecord(
                id: "C", name: "Account 2", type: "mnemonic", mainnetAddress: "ckb1-C", testnetAddress: "ckt1-C",
                mnemonicBackedUp: false, createdAt: 2, parentWalletId: "P", accountIndex: 1
            ))
        }
        let reset = LocalWalletReset(
            walletStore: walletStore, walletKeyStore: keyStore, keyKeychain: keyKeychain, pinKeychain: pinKeychain,
            preferences: prefs, auth: gate.auth, data: FakeWalletDataEraser(keychain: keyKeychain), writeLock: lock,
            protectedDataAvailable: { true }, clearMemory: {}, clearJournal: {}
        )

        let summary = await reset.summary()

        XCTAssertEqual(summary.notBackedUp, 0)
    }

    func testTheBackupOfASubAccountSaysThereIsNothingToRevealWithoutAPrompt() async throws {
        try walletStore.save(rec("P", name: "Main", backedUp: true))
        try walletStore.mutate { list in
            list.records.append(WalletRecord(
                id: "C", name: "Account 2", type: "mnemonic", mainnetAddress: "ckb1-C", testnetAddress: "ckt1-C",
                mnemonicBackedUp: false, createdAt: 2, parentWalletId: "P", accountIndex: 1
            ))
        }
        let auth = StubAuthGate()
        let model = BackupViewModel(
            walletKeyStore: StubWalletKeyReader(result: .success(WalletKeyBundle(privateKeyHex: "00", mnemonic: "abandon"))),
            walletID: WalletKeyID("C"), recordId: "C", walletStore: walletStore, auth: auth,
            isOnboarding: false, hasPin: { true }
        )

        await model.reveal()

        XCTAssertEqual(model.step, .noPhrase)
        XCTAssertTrue(model.words.isEmpty)
        XCTAssertEqual(auth.requestCount, 0, "no prompt for a wallet with no phrase of its own")
    }

    // MARK: - Wallets found on this iPhone

    func testFoundKeysListUnlistedEnvelopesAndBringBackListsThemNonActiveWithAUniqueDefaultName() async throws {
        try await makeFirstWallet(name: "My Wallet")
        try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [a])
        let manager = makeManager()

        let found = await manager.foundKeys()
        XCTAssertEqual(found, [x])

        let outcome = await manager.bringBack(x)

        guard case .brought(let record) = outcome else { return XCTFail("\(outcome)") }
        XCTAssertEqual(record.id, x.rawValue)
        XCTAssertEqual(record.name, "My Wallet 2", "the default takes a suffix instead of failing on a clash")
        XCTAssertEqual(try list().activeWalletId, a.rawValue)
        let after = await manager.foundKeys()
        XCTAssertEqual(after, [])
    }

    func testBringBackBesideTheLegacyEnvelopeIsRefusedWithTheLegacyCopy() async throws {
        let n = WalletKeyID("N4")!
        defer { wrappers.deleteAllKeys(ids: [n]) }
        try walletStore.save(rec(n.rawValue))
        try await keyStore.storeAdditional(MultiWalletHardeningTests.thirdBundle, for: n, listed: [])
        // x's keys only as an adopted copy, with the legacy envelope still there.
        let fixtures = LegacyFixtures(keychainService: keyService, wrappers: wrappers)
        try await fixtures.plantLegacy(LegacyFixtures.otherBundle, version1: false)
        let bytes = try XCTUnwrap(keyKeychain.get(account: WalletKeyAccount.legacyEnvelope))
        try keyKeychain.delete(account: WalletKeyAccount.legacyEnvelope)
        try keyKeychain.set(bytes, account: WalletKeyAccount.adopted(for: x))
        try await fixtures.plantLegacy(LegacyFixtures.bundle)
        let manager = makeManager()

        let outcome = await manager.bringBack(x)

        XCTAssertEqual(outcome, .legacyKeysPresent)
        XCTAssertEqual(
            WalletsCopy.bringBackLegacy,
            "Not available yet: this iPhone still holds keys from an older version of Pocket Node."
        )
        XCTAssertNil(walletStore.record(id: x.rawValue), "nothing was listed")
        let found = await manager.foundKeys()
        XCTAssertEqual(found, [x], "still reported, never deleted")
    }

    func testTheModelShowsTheLegacyRefusalAndKeepsTheFoundRow() async throws {
        let n = WalletKeyID("N4")!
        defer { wrappers.deleteAllKeys(ids: [n]) }
        try walletStore.save(rec(n.rawValue))
        try await keyStore.storeAdditional(MultiWalletHardeningTests.thirdBundle, for: n, listed: [])
        let fixtures = LegacyFixtures(keychainService: keyService, wrappers: wrappers)
        try await fixtures.plantLegacy(LegacyFixtures.otherBundle, version1: false)
        let bytes = try XCTUnwrap(keyKeychain.get(account: WalletKeyAccount.legacyEnvelope))
        try keyKeychain.delete(account: WalletKeyAccount.legacyEnvelope)
        try keyKeychain.set(bytes, account: WalletKeyAccount.adopted(for: x))
        try await fixtures.plantLegacy(LegacyFixtures.bundle)
        let model = WalletManagerModel(manager: makeManager(), switchTo: { _, _ in nil }, restore: { _, _ in })
        await model.reload()
        XCTAssertEqual(model.found, [x])

        await model.bringBack(x)

        XCTAssertEqual(model.message(for: .list), WalletsCopy.bringBackLegacy)
        XCTAssertEqual(model.found, [x])
    }

    func testNoFoundRowsWhenEveryEnvelopeIsListed() async throws {
        try await makeFirstWallet()
        let found = await makeManager().foundKeys()
        XCTAssertEqual(found, [])
    }

    // MARK: - The model

    func testAnOpenThatDoesNotLandKeepsItsWordsAndReloadsTheList() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        let model = WalletManagerModel(
            manager: makeManager(),
            switchTo: { _, _ in WalletsCopy.stale },
            restore: { _, _ in }
        )
        await model.reload()

        await model.open(b.rawValue, surface: .list)

        XCTAssertEqual(model.message(for: .list), "The wallet list changed. Check it and try again.")
        XCTAssertEqual(model.rows.map(\.id), [a.rawValue, b.rawValue])
    }

    func testTheModelRenameReloadsTheRows() async throws {
        try await makeFirstWallet()
        let model = WalletManagerModel(manager: makeManager(), switchTo: { _, _ in nil }, restore: { _, _ in })
        await model.reload()

        let outcome = await model.rename(id: a.rawValue, to: "Renamed")

        XCTAssertEqual(outcome, .renamed("Renamed"))
        XCTAssertEqual(model.row(id: a.rawValue)?.record.name, "Renamed")
    }

    func testSwitchOutcomesHaveTheirOwnCopy() {
        XCTAssertNil(WalletsCopy.switchMessage(for: .switched))
        XCTAssertNil(WalletsCopy.switchMessage(for: .unchanged))
        XCTAssertEqual(WalletsCopy.switchMessage(for: .stale), "The wallet list changed. Check it and try again.")
        XCTAssertEqual(WalletsCopy.switchMessage(for: .refused), "Could not read that wallet's keys right now. Try again.")
        XCTAssertEqual(WalletsCopy.switchMessage(for: .busy(.send)), "Finish the payment in progress, then try again.")
        XCTAssertEqual(WalletsCopy.switchMessage(for: .busy(.walletChange)), BusyReason.walletChange.message)
    }

    // MARK: - Review round 1

    /// An add that lands after another add began is ignored: it leaves the
    /// new flow and its path alone. The wallet it stored is listed either way.
    func testALateAddFromASupersededFlowChangesNothing() async throws {
        try await makeFirstWallet()
        ids.push(b)
        let coordinator = AddFlowCoordinator()
        let opener = AddedWalletOpener(switcher: makeSwitcher())
        let creator = creator!
        var completions: [AddFlowCoordinator.Completion] = []
        let first = coordinator.begin(
            expectingActive: a.rawValue, basePathCount: 1, opener: opener,
            makeModel: { OnboardingViewModel(creator: creator, adding: $0) },
            onCompletion: { completions.append($0) }
        )
        // The user started a second add before the first one landed.
        let second = coordinator.begin(
            expectingActive: a.rawValue, basePathCount: 3, opener: opener,
            makeModel: { OnboardingViewModel(creator: creator, adding: $0) },
            onCompletion: { completions.append($0) }
        )

        await first.importMnemonic(words: Self.secondPhrase, name: "Late")

        XCTAssertEqual(completions, [.ignored])
        XCTAssertTrue(coordinator.current === second, "the new flow is untouched")
        XCTAssertEqual(coordinator.basePathCount, 3, "the new flow's path base is untouched")
        XCTAssertEqual(try list().activeWalletId, a.rawValue, "an ignored add switches nothing")
        XCTAssertNotNil(walletStore.record(id: b.rawValue), "the wallet it stored is still listed")
    }

    func testTheCurrentFlowOpensAndThenEnds() async throws {
        try await makeFirstWallet()
        ids.push(b)
        let coordinator = AddFlowCoordinator()
        let creator = creator!
        var completions: [AddFlowCoordinator.Completion] = []
        let model = coordinator.begin(
            expectingActive: a.rawValue, basePathCount: 2, opener: AddedWalletOpener(switcher: makeSwitcher()),
            makeModel: { OnboardingViewModel(creator: creator, adding: $0) },
            onCompletion: { completions.append($0) }
        )

        await model.importPrivateKey(hex: String(repeating: "1", count: 64), name: "Key")

        guard case .opened(let added, let isCurrent)? = completions.first else { return XCTFail("\(completions)") }
        XCTAssertEqual(added.record.id, b.rawValue)
        XCTAssertTrue(isCurrent)
        XCTAssertNil(coordinator.current, "the flow ends once its result was carried out")
        XCTAssertEqual(try list().activeWalletId, b.rawValue)
    }

    func testAnAddWaitingOnTheLockPastTheWaitReportsBusyAndWritesNothing() async throws {
        try await makeFirstWallet()
        let busyCreator = WalletCreator(
            keyStore: keyStore, walletStore: walletStore, now: { 1_700_000_000_000 },
            newWalletID: { [ids = ids!] in ids.next() }, writeLock: lock,
            mayAdd: { [weak self] in await self?.gate.mayAddWallet() ?? false },
            lockTimeout: .milliseconds(100)
        )
        let lock = lock!
        let holder = Task { @MainActor in
            _ = await lock.withLock { try? await Task.sleep(for: .milliseconds(600)) }
        }
        try await Task.sleep(for: .milliseconds(50))
        let model = OnboardingViewModel(creator: busyCreator, adding: { _ in XCTFail("nothing was added") })

        await model.importMnemonic(words: Self.secondPhrase, name: "Late")

        XCTAssertEqual(model.errorMessage, "Pocket Node is finishing another wallet change. Try again in a moment.")
        XCTAssertEqual(try list().records.map(\.id), [a.rawValue])
        XCTAssertTrue(walletStore.pendingAdds().isEmpty)
        await holder.value
    }

    func testBringBackWaitingOnTheLockPastTheWaitReportsBusy() async throws {
        try await makeFirstWallet()
        try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: x, listed: [a])
        let busyCreator = WalletCreator(
            keyStore: keyStore, walletStore: walletStore, writeLock: lock,
            mayAdd: { [weak self] in await self?.gate.mayAddWallet() ?? false },
            lockTimeout: .milliseconds(100)
        )
        let lock = lock!
        let holder = Task { @MainActor in
            _ = await lock.withLock { try? await Task.sleep(for: .milliseconds(600)) }
        }
        try await Task.sleep(for: .milliseconds(50))

        do {
            _ = try await busyCreator.adoptUnlistedKeys(id: x, reason: "test")
            XCTFail("adopted past the wait")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .walletChangeBusy)
        }
        XCTAssertNil(walletStore.record(id: x.rawValue))
        await holder.value
    }

    /// The wait bounds only GETTING the lock: a prompt inside the body (here
    /// the permission check) that outlasts the wait is not cut off.
    func testThePromptInsideTheBodyIsNotBoundedByTheLockWait() async throws {
        try await makeFirstWallet()
        ids.push(b)
        let slowCreator = WalletCreator(
            keyStore: keyStore, walletStore: walletStore, now: { 1_700_000_000_000 },
            newWalletID: { [ids = ids!] in ids.next() }, writeLock: lock,
            mayAdd: { [weak self] in
                try? await Task.sleep(for: .milliseconds(400))
                return await self?.gate.mayAddWallet() ?? false
            },
            lockTimeout: .milliseconds(100)
        )

        let created = try await slowCreator.addImportedWallet(words: Self.secondPhrase, name: "Slow")

        XCTAssertEqual(created.record.id, b.rawValue)
    }

    func testRenamingASubAccountChangesWhatEverySurfaceShows() async throws {
        try await makeFirstWallet(name: "Main")
        try walletStore.mutate { list in
            list.records.append(self.rec("C", name: "Sub-account 1", parent: self.a.rawValue, accountIndex: 1, createdAt: 2))
        }
        let manager = makeManager()
        let before = await manager.rows()
        XCTAssertEqual(before.first { $0.id == "C" }?.displayName, "Main \u{203A} Sub-account 1")

        let outcome = await manager.rename(id: "C", to: "Savings")

        XCTAssertEqual(outcome, .renamed("Savings"))
        let after = await manager.rows()
        XCTAssertEqual(after.first { $0.id == "C" }?.displayName, "Main \u{203A} Savings")
        try walletStore.setActive("C", now: 9)
        let home = HomeViewModel(walletStore: walletStore, preferences: prefs, amountLocale: .enUS)
        XCTAssertEqual(home.walletTitle, "Main \u{203A} Savings", "the chip follows the rename")
    }

    /// Open passes the wallet that was active when the list was shown, so a
    /// change between showing and tapping reports stale.
    func testOpenFromAListShownBeforeTheActiveWalletChangedReportsStale() async throws {
        try await makeFirstWallet()
        try await addSecondWallet()
        ids.push(y)
        let third = try await creator.addImportedWallet(privateKeyHex: String(repeating: "1", count: 64), name: "C").record
        let switcher = makeSwitcher()
        let model = WalletManagerModel(
            manager: makeManager(),
            switchTo: { target, expecting in
                WalletsCopy.switchMessage(for: await switcher.switchActive(to: target, expectingActive: expecting))
            },
            restore: { _, _ in }
        )
        await model.reload()
        XCTAssertEqual(model.rows.first { $0.isActive }?.id, a.rawValue)
        // Something else makes C active after the list was drawn.
        try walletStore.setActive(third.id, now: 5)

        model.setMessage("old", for: .list)
        await model.open(b.rawValue, surface: .list)

        XCTAssertEqual(model.message(for: .list), "The wallet list changed. Check it and try again.")
        XCTAssertEqual(try list().activeWalletId, third.id, "nothing was switched")
    }

    func testMessagesAreScopedToTheirSurfaceAndClearedOnDismiss() async throws {
        try await makeFirstWallet()
        let model = WalletManagerModel(manager: makeManager(), switchTo: { _, _ in "switcher says no" }, restore: { _, _ in })
        await model.reload()

        await model.open("anything", surface: .switcher)

        XCTAssertEqual(model.message(for: .switcher), "switcher says no")
        XCTAssertNil(model.message(for: .list))
        XCTAssertNil(model.message(for: .detail(a.rawValue)))
        model.clearMessage(for: .switcher)
        XCTAssertNil(model.message(for: .switcher))
    }

    func testASubAccountIsNeverSealedIntoARestoreHintAsItsOwnPhrase() {
        let child = rec("C", parent: "P", accountIndex: 1)
        let words = PocketNode.WalletKeyBundle(privateKeyHex: String(repeating: "1", count: 64), mnemonic: "abandon abandon about")
        XCTAssertNil(RestoreHintExportViewModel.material(for: child, bundle: words), "a child exports nothing of its own")
        XCTAssertNotNil(RestoreHintExportViewModel.material(for: rec("P"), bundle: words))
        XCTAssertNotNil(
            RestoreHintExportViewModel.material(for: rec("K", type: "raw_key"), bundle: words),
            "a raw key still seals its key"
        )
    }
}
