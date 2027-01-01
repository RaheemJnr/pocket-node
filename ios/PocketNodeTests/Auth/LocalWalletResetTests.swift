@preconcurrency import PocketNodeCore
import Security
import XCTest

@testable import PocketNode

/// What the erase's data steps did, and when.
@MainActor
final class FakeWalletDataEraser: LocalWalletDataErasing {
    private(set) var events: [String] = []
    /// Whether any key envelope was still there when the sync stack was
    /// quiesced (it must be: quiesce comes before the keys go).
    private(set) var keysPresentAtQuiesce: Bool?
    private let keychain: any KeyValueStoring
    /// Runs inside `eraseLocalData`, for a test to change the world there.
    var duringDataErase: (() -> Void)?

    init(keychain: any KeyValueStoring) {
        self.keychain = keychain
    }

    func quiesceForErase() async {
        events.append("quiesce")
        keysPresentAtQuiesce = !((try? keychain.accounts()) ?? []).isEmpty
    }

    func eraseLocalData() async {
        events.append("data")
        duringDataErase?()
    }
}

/// Forgot PIN's erase, over throwaway Keychain services, Secure Enclave
/// namespace, metadata folder and defaults suite.
@MainActor
final class LocalWalletResetTests: XCTestCase {
    let a = WalletKeyID("A1")!
    let b = WalletKeyID("B2")!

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
    private var data: FakeWalletDataEraser!
    private var memoryClears = 0
    private var backgroundCancels = 0
    private var journal: ErrorJournal?

    override func setUp() async throws {
        let token = UUID().uuidString.prefix(8)
        keyService = "com.rjnr.pocketnode.tests.reset.keys.\(token)"
        pinService = "com.rjnr.pocketnode.tests.reset.pin.\(token)"
        keyKeychain = KeychainStore(service: keyService)
        pinKeychain = KeychainStore(service: pinService)
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.reset-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        suiteName = "com.rjnr.pocketnode.tests.reset.prefs.\(token)"
        defaults = UserDefaults(suiteName: suiteName)
        lock = WalletWriteLock()
        let url = walletStore.fileURL
        keyStore = WalletKeyStore(
            keychain: keyKeychain, wrappers: wrappers, ensureInstallCleared: { true },
            listedWallets: { WalletStore.listedWallets(at: url) }
        )
        gate = makeGate()
        ids = WalletIDQueue()
        let ids = ids!
        creator = WalletCreator(
            keyStore: keyStore, walletStore: walletStore, now: { 1_700_000_000_000 },
            newWalletID: { ids.next() }, writeLock: lock,
            mayAdd: { [weak self] in await self?.gate.mayAddWallet() ?? false }
        )
        data = FakeWalletDataEraser(keychain: keyKeychain)
        memoryClears = 0
    }

    override func tearDown() async throws {
        try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: directory.path)
        try? keyKeychain.deleteAll()
        try? pinKeychain.deleteAll()
        wrappers.deleteAllKeys(ids: [a, b])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
    }

    // MARK: - Helpers

    private var preferences: UserDefaultsPreferences { UserDefaultsPreferences(defaults: defaults) }

    private func makeGate() -> LaunchGate {
        LaunchGate(
            walletStore: walletStore, walletKeyStore: keyStore, keyKeychain: keyKeychain, pinKeychain: pinKeychain,
            preferences: preferences, biometrics: StubBiometrics(availability: .unavailable), pinCost: .testing,
            writeLock: lock
        )
    }

    private func makeReset(
        keyStore: WalletKeyStore? = nil,
        protectedData: Bool = true,
        lockTimeout: Duration = .seconds(10),
        networkChoiceCleared: @escaping @MainActor () -> Void = {}
    ) -> LocalWalletReset {
        LocalWalletReset(
            walletStore: walletStore,
            walletKeyStore: keyStore ?? self.keyStore,
            keyKeychain: keyKeychain,
            pinKeychain: pinKeychain,
            preferences: preferences,
            auth: gate.auth,
            data: data,
            writeLock: lock,
            protectedDataAvailable: { protectedData },
            clearMemory: { [weak self] in self?.memoryClears += 1 },
            cancelBackground: { [weak self] in self?.backgroundCancels += 1 },
            clearJournal: { [weak self] in self?.journal?.clear() },
            networkChoiceCleared: networkChoiceCleared,
            lockTimeout: lockTimeout
        )
    }

    /// A from a phrase (backed up), a PIN, then B: created (not backed up),
    /// or imported from the second public vector.
    private func makeTwoWallets(createdSecond: Bool = true) async throws {
        ids.push(a)
        _ = try await creator.importMnemonic(words: WalletCreatorTests.testPhrase, name: "A")
        try await gate.auth.setPin("123456")
        ids.push(b)
        if createdSecond {
            _ = try await creator.addCreatedWallet(wordCount: 12, name: "B")
        } else {
            _ = try await creator.addImportedWallet(words: MultiWalletSecurityTests.secondPhrase, name: "B")
        }
        for id in [a, b] {
            preferences.setSyncMode(mode: .recent, network: .testnet, walletId: id.rawValue)
            preferences.setSyncMode(mode: .recent, network: .mainnet, walletId: id.rawValue)
            preferences.setCustomBlockHeight(height: KotlinLong(longLong: 5), network: .testnet, walletId: id.rawValue)
        }
        preferences.isBiometricEnabled = true
    }

    private var pinPresence: PinPresence { KeychainPinStore.pinPresence(keychain: pinKeychain) }
    private var markerFile: URL { directory.appendingPathComponent(InstallMarker.fileMarkerName) }

    private func snapshot() throws -> (wallet: Data?, accounts: [String], pin: PinPresence) {
        (try? Data(contentsOf: walletStore.fileURL), try keyKeychain.accounts(), pinPresence)
    }

    // MARK: - The full run

    func testTheSummaryCountsWalletsAndThoseNotBackedUp() async throws {
        try await makeTwoWallets()
        let summary = await makeReset().summary()
        XCTAssertEqual(summary, LocalWalletReset.Summary(walletCount: 2, notBackedUp: 1))
    }

    func testAFullEraseRemovesEverythingButTheMarkerAndContactsSide() async throws {
        try await makeTwoWallets()
        try Data("marker".utf8).write(to: markerFile)
        try Data("aside".utf8).write(to: directory.appendingPathComponent("wallet.unreadable.json"))

        try await makeReset().eraseEverything()

        XCTAssertFalse(walletStore.hasWallet)
        XCTAssertFalse(FileManager.default.fileExists(atPath: directory.appendingPathComponent("wallet.unreadable.json").path))
        XCTAssertEqual(try keyKeychain.accounts(), [])
        XCTAssertFalse(wrappers.perWallet(a).hasKey)
        XCTAssertFalse(wrappers.perWallet(b).hasKey)
        XCTAssertEqual(pinPresence, .absent)
        XCTAssertFalse(preferences.isBiometricEnabled)
        for id in [a, b] {
            for network in [NetworkType.testnet, .mainnet] {
                XCTAssertNil(preferences.getSyncModeOrNull(network: network, walletId: id.rawValue))
                XCTAssertNil(preferences.getCustomBlockHeight(network: network, walletId: id.rawValue))
            }
        }
        XCTAssertTrue(FileManager.default.fileExists(atPath: markerFile.path), "the install marker is kept (hazard 9)")
        XCTAssertEqual(data.events, ["quiesce", "data"])
        XCTAssertEqual(data.keysPresentAtQuiesce, true, "the sync stack is quiesced before the keys go")
        XCTAssertEqual(memoryClears, 1)
        XCTAssertEqual(gate.auth.state, .noPin)

        // And the launch lands on Welcome.
        let destination = await makeGate().launchDestination
        XCTAssertEqual(destination, .onboarding(.welcome))
    }

    func testTheEraseDropsAPendingNetworkSwitch() async throws {
        try await makeTwoWallets()
        preferences.setPendingNetwork(.mainnet)

        try? await makeReset(protectedData: false).eraseEverything()
        XCTAssertEqual(preferences.getPendingNetwork(), NetworkType.mainnet)

        try await makeReset().eraseEverything()

        XCTAssertNil(preferences.getPendingNetwork())
    }

    /// The switch model's copy follows the saved one even when the PIN step
    /// after it throws.
    func testTheSwitchModelForgetsTheChoiceWhenThePinStepFails() async throws {
        try await makeTwoWallets()
        preferences.setPendingNetwork(.mainnet)
        let model = NetworkSwitchModel(
            running: .testnet, preferences: preferences, activityGuard: WalletActivityGuard(),
            walletIds: { [] }, hasUnfinishedWork: { _, _ in false }
        )
        XCTAssertEqual(model.pending, NetworkType.mainnet)
        let keychain = keyKeychain!
        data.duringDataErase = {
            try? keychain.set(Data([1]), account: WalletKeyAccount.envelope(for: WalletKeyID("Z9")!))
        }

        await assertEraseFails(makeReset(networkChoiceCleared: { model.refresh() }), .pinRemains)

        XCTAssertNil(model.pending)
    }

    /// The journal's entries are about the erased wallets. A run refused
    /// before it touched anything keeps them.
    func testTheEraseClearsTheAppErrorJournal() async throws {
        try await makeTwoWallets()
        let file = directory.appendingPathComponent("journal-under-test.log")
        let journal = ErrorJournal(
            storage: FileJournalStorage(url: file).journalStorage, clock: SystemClock.shared,
            logger: NSLogLogger(), timeZone: DeviceTimeZoneOffset()
        )
        self.journal = journal
        journal.record(tag: "send", message: "before the erase")

        try? await makeReset(protectedData: false).eraseEverything()
        XCTAssertEqual(journal.entries().count, 1)

        try await makeReset().eraseEverything()

        XCTAssertTrue(journal.entries().isEmpty)
        XCTAssertFalse(FileManager.default.fileExists(atPath: file.path))
    }

    /// Android's factory reset puts wallet notifications back to "never asked" and clears the
    /// shown ones. After a Forgot PIN the next wallet must not be enrolled in background checks
    /// and notifications with no new consent.
    func testForgotPinResetsWalletNotificationConsent() async throws {
        try await makeTwoWallets()
        let prefs = preferences
        prefs.setSelectedNetwork(network: .testnet)
        prefs.setEventNotificationsEnabled(enabled: true)
        prefs.markEventNotificationsAsked()
        prefs.dismissEventNotificationsCard()
        prefs.recordBackgroundNetwork()
        XCTAssertNotNil(prefs.backgroundNetworkMarker)

        try await makeReset().eraseEverything()

        XCTAssertFalse(preferences.isEventNotificationsEnabled())
        XCTAssertFalse(preferences.hasAskedEventNotifications())
        XCTAssertFalse(preferences.isEventNotificationsCardDismissed())
        XCTAssertNil(preferences.backgroundNetworkMarker)
        XCTAssertEqual(backgroundCancels, 1, "queued launches cancelled and shown notifications removed")
    }

    // MARK: - Failures: each step must finish before the next (I6)

    func testALockedIPhoneTouchesNothing() async throws {
        try await makeTwoWallets()
        let before = try snapshot()
        await assertEraseFails(makeReset(protectedData: false), .deviceLocked)
        let after = try snapshot()
        XCTAssertEqual(after.wallet, before.wallet)
        XCTAssertEqual(after.accounts, before.accounts)
        XCTAssertEqual(after.pin, .present)
        XCTAssertEqual(data.events, [])
    }

    func testABusyLockTouchesNothing() async throws {
        try await makeTwoWallets()
        let before = try snapshot()
        let release = AsyncGate()
        let holder = Task { await lock.withLock { await release.wait() } }
        while !lock.isHeld { await Task.yield() }

        await assertEraseFails(makeReset(lockTimeout: .milliseconds(50)), .busy)

        release.open()
        await holder.value
        let after = try snapshot()
        XCTAssertEqual(after.wallet, before.wallet)
        XCTAssertEqual(after.accounts, before.accounts)
        XCTAssertEqual(after.pin, .present)
        XCTAssertEqual(data.events, [])
    }

    func testKeysThatRemainStopTheEraseBeforeTheMetadataAndThePin() async throws {
        try await makeTwoWallets()
        let ignoring = FailingKeyValueStore(service: keyService)
        ignoring.ignoreDeleteAll(true)
        let url = walletStore.fileURL
        let stubborn = WalletKeyStore(keychain: ignoring, wrappers: wrappers, listedWallets: { WalletStore.listedWallets(at: url) })

        await assertEraseFails(makeReset(keyStore: stubborn), .keysRemain)

        XCTAssertTrue(walletStore.hasWallet)
        XCTAssertEqual(pinPresence, .present)
        XCTAssertEqual(data.events, ["quiesce"])
        // Nothing resumes it: a relaunch routes as usual and erases nothing.
        _ = await makeGate().restoreRoute()
        XCTAssertTrue(walletStore.hasWallet)
    }

    /// Stopped after the keys: a record with no keys behind the surviving
    /// PIN, which routes to its restore behind the lock, never to PIN setup.
    func testAWalletFileThatRemainsKeepsThePinAndRoutesBehindIt() async throws {
        try await makeTwoWallets()
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: directory.path)

        await assertEraseFails(makeReset(), .walletFileRemains)

        try FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: directory.path)
        XCTAssertTrue(walletStore.hasWallet)
        XCTAssertEqual(try keyKeychain.accounts(), [], "the keys went first")
        XCTAssertEqual(pinPresence, .present, "the PIN goes last")

        let relaunched = makeGate()
        let route = await relaunched.restoreRoute()
        guard case .hold(.keysMissing(let record)) = route else { return XCTFail("\(route)") }
        XCTAssertEqual(record.id, a.rawValue)
        let destination = await relaunched.launchDestination
        XCTAssertEqual(destination, .wallet, "behind the lock, never PIN setup over a wallet")
    }

    /// The PIN is removed only on structural proof: an envelope that
    /// reappeared keeps it.
    func testAnEnvelopeThatReappearsKeepsThePin() async throws {
        try await makeTwoWallets()
        let keychain = keyKeychain!
        data.duringDataErase = {
            try? keychain.set(Data([1]), account: WalletKeyAccount.envelope(for: WalletKeyID("Z9")!))
        }

        await assertEraseFails(makeReset(), .pinRemains)

        XCTAssertEqual(pinPresence, .present)
        XCTAssertFalse(walletStore.hasWallet)
    }

    /// Stopped after the metadata: no wallet and a PIN, which the next
    /// launch clears as orphaned.
    func testAKillAfterTheMetadataLeavesAnOrphanedPinTheNextLaunchClears() async throws {
        try await makeTwoWallets()
        try await keyStore.eraseAllKeyMaterial()
        try walletStore.delete()
        XCTAssertEqual(pinPresence, .present)

        let relaunched = makeGate()

        XCTAssertEqual(pinPresence, .absent)
        let destination = await relaunched.launchDestination
        XCTAssertEqual(destination, .onboarding(.welcome))
    }

    /// I5 and I7: a restore and an add parked behind the erase run after it
    /// and refuse, writing no keys and no list.
    func testARestoreAndAnAddParkedBehindTheEraseRefuseAfterIt() async throws {
        try await makeTwoWallets(createdSecond: false)
        let recordB = try XCTUnwrap(walletStore.record(id: b.rawValue))
        try keyKeychain.delete(account: WalletKeyAccount.envelope(for: b))
        let release = AsyncGate()
        let holder = Task { await lock.withLock { await release.wait() } }
        while !lock.isHeld { await Task.yield() }

        let reset = makeReset()
        let erase = Task { try await reset.eraseEverything() }
        for _ in 0..<5 { await Task.yield() }
        let creator = creator!
        let restore = Task { try await creator.restoreMnemonic(words: MultiWalletSecurityTests.secondPhrase, replacing: recordB) }
        for _ in 0..<5 { await Task.yield() }
        ids.push(WalletKeyID("C3")!)
        let add = Task { try await creator.addImportedWallet(words: MultiWalletSecurityTests.secondPhrase, name: "C") }
        for _ in 0..<5 { await Task.yield() }

        release.open()
        await holder.value
        try await erase.value
        do {
            _ = try await restore.value
            XCTFail("the restore ran over the erase")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .doesNotMatchWallet, "the record is gone")
        }
        do {
            _ = try await add.value
            XCTFail("the add ran over the erase")
        } catch {
            XCTAssertEqual(error as? WalletCreationError, .cannotAddWallet)
        }
        XCTAssertFalse(walletStore.hasWallet, "no list was created")
        XCTAssertEqual(try keyKeychain.accounts(), [], "no keys were written")
    }

    private func assertEraseFails(_ reset: LocalWalletReset, _ expected: LocalWalletReset.Failure, line: UInt = #line) async {
        do {
            try await reset.eraseEverything()
            XCTFail("the erase finished", line: line)
        } catch {
            XCTAssertEqual(error as? LocalWalletReset.Failure, expected, line: line)
        }
    }
}
