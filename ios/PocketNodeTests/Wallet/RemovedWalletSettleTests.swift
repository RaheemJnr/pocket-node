import Security
import XCTest

@testable import PocketNode

/// `LaunchGate.settleRemovedWallets()`: the launch finishes a removal the
/// process was killed in, deletes keys only for a tombstoned id that is not
/// listed or pending, and never on an answer that could be stale or empty.
///
/// Real Keychain items and software Enclave keys under throwaway names; the
/// metadata is a real `WalletStore` in a temporary directory.
@MainActor
final class RemovedWalletSettleTests: XCTestCase {
    private let a = WalletKeyID("A1")!
    private let b = WalletKeyID("B2")!
    private let c = WalletKeyID("C3")!

    private var token: String!
    private var keychain: ScriptableKeychain!
    private var pinKeychain: KeychainStore!
    private var wrappers: TestKeyWrappers!
    private var directory: URL!
    private var walletStore: WalletStore!
    private var defaults: UserDefaults!
    private var suiteName: String!
    private var lock: WalletWriteLock!
    private var keyStore: WalletKeyStore!
    private var gate: LaunchGate!
    private var purgeCalls: [String] = []
    private var clearCalls: [String] = []
    private var purgeResult: Set<String> = ["mainnet", "testnet"]
    private var reentries = 0

    override func setUp() async throws {
        token = String(UUID().uuidString.prefix(8))
        keychain = ScriptableKeychain(service: "com.rjnr.pocketnode.tests.settle.keys.\(token!)")
        pinKeychain = KeychainStore(service: "com.rjnr.pocketnode.tests.settle.pin.\(token!)")
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.settle-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        suiteName = "com.rjnr.pocketnode.tests.settle.prefs.\(token!)"
        defaults = UserDefaults(suiteName: suiteName)
        reentries = 0
        lock = WalletWriteLock(onReentry: { [weak self] in self?.reentries += 1 })
        purgeCalls = []
        clearCalls = []
        purgeResult = ["mainnet", "testnet"]
        keyStore = makeKeyStore(keychain: keychain)
        gate = makeGate(keyStore: keyStore, keychain: keychain)
    }

    override func tearDown() async throws {
        try? KeychainStore(service: "com.rjnr.pocketnode.tests.settle.keys.\(token!)").deleteAll()
        try? pinKeychain.deleteAll()
        wrappers.deleteAllKeys(ids: [a, b, c])
        try? FileManager.default.removeItem(at: directory)
        defaults.removePersistentDomain(forName: suiteName)
    }

    // MARK: - Helpers

    private func makeKeyStore(keychain: any KeyValueStoring) -> WalletKeyStore {
        let url = walletStore.fileURL
        return WalletKeyStore(
            keychain: keychain,
            wrappers: wrappers,
            ensureInstallCleared: { true },
            listedWallets: { WalletStore.listedWallets(at: url) }
        )
    }

    private func makeGate(keyStore: WalletKeyStore, keychain: any KeyValueStoring) -> LaunchGate {
        let gate = LaunchGate(
            walletStore: walletStore,
            walletKeyStore: keyStore,
            keyKeychain: keychain,
            pinKeychain: pinKeychain,
            preferences: UserDefaultsPreferences(defaults: defaults),
            biometrics: StubBiometrics(availability: .unavailable),
            pinCost: .testing,
            writeLock: lock
        )
        gate.purgeRemovedWalletData = { [weak self] id in
            self?.purgeCalls.append(id)
            return self?.purgeResult ?? []
        }
        gate.clearRemovedWalletState = { [weak self] id in self?.clearCalls.append(id) }
        return gate
    }

    private func record(_ id: WalletKeyID) -> WalletRecord {
        WalletRecord(
            id: id.rawValue, name: "W\(id.rawValue)", type: WalletCreator.typeRawKey,
            mainnetAddress: "ckb1-\(id.rawValue)", testnetAddress: "ckt1-\(id.rawValue)", createdAt: 1
        )
    }

    /// A, B and C listed with keys for each; A active.
    private func seedThreeWalletsWithKeys() async throws {
        try walletStore.save(record(a))
        for id in [b, c] {
            try walletStore.beginAdd(record(id))
            try walletStore.commitAdd(id: id.rawValue)
        }
        for id in [a, b, c] {
            try await keyStore.storeAdditional(LegacyFixtures.otherBundle, for: id, listed: [a, b, c])
        }
        keychain.resetMutations()
    }

    private func hasEnvelope(_ id: WalletKeyID) -> Bool { keychain.raw(WalletKeyAccount.envelope(for: id)) != nil }
    private func hasEnclaveKey(_ id: WalletKeyID) -> Bool { wrappers.perWallet(id).hasKey }

    // MARK: - Kill after the removal

    func testAKillAfterTheRemovalIsFinishedByTheNextRestoreRouteWithNoPrompt() async throws {
        try await seedThreeWalletsWithKeys()
        let stubB = wrappers.stub(forTag: wrappers.perWalletTag(b))
        let stubA = wrappers.stub(forTag: wrappers.perWalletTag(a))
        // The process "dies" right after the write that dropped B.
        try walletStore.remove(id: b.rawValue, makeActive: nil, now: 10)
        XCTAssertTrue(hasEnvelope(b), "the keys are still there at the moment of the kill")
        XCTAssertEqual(walletStore.removedWallets().map(\.id), [b.rawValue])

        let route = await gate.restoreRoute()

        XCTAssertEqual(route, .none)
        XCTAssertFalse(hasEnvelope(b))
        XCTAssertFalse(hasEnclaveKey(b))
        XCTAssertEqual(purgeCalls, [b.rawValue])
        XCTAssertEqual(clearCalls, [b.rawValue])
        XCTAssertTrue(walletStore.removedWallets().isEmpty, "the tombstone is dropped once everything is clean")
        XCTAssertEqual(stubB.decryptAttempts, 0, "no prompt, no decrypt")
        XCTAssertEqual(stubA.decryptAttempts, 0)
        XCTAssertTrue(hasEnvelope(a) && hasEnvelope(c), "the other wallets' keys are untouched")
        XCTAssertTrue(hasEnclaveKey(a) && hasEnclaveKey(c))
        XCTAssertNil(gate.auth.challenge)
    }

    func testARemovedWalletIsNeverOfferedAsFoundKeysBeforeTheSettle() async throws {
        try await seedThreeWalletsWithKeys()
        try walletStore.remove(id: b.rawValue, makeActive: nil, now: 10)
        let unlisted = await gate.unlistedKeyIDs()
        XCTAssertEqual(unlisted, [], "the tombstoned id is neither listed nor adoptable")

        let creatorUnlisted = await UnlistedKeys.ids(keyStore: keyStore, walletStore: walletStore)
        XCTAssertEqual(creatorUnlisted, [])
    }

    func testKeysWithNoRecordAndNoTombstoneAreStillKeptAndReported() async throws {
        try await seedThreeWalletsWithKeys()
        // A downgrade dropped C from the list without leaving a tombstone.
        try walletStore.mutate { $0.records.removeAll { $0.id == "C3" } }
        _ = await gate.restoreRoute()
        XCTAssertTrue(hasEnvelope(c), "no tombstone, no delete")
        let unlisted = await gate.unlistedKeyIDs()
        XCTAssertEqual(unlisted, [c])
    }

    // MARK: - An answer that cannot be trusted waits

    func testAKeychainRefusalKeepsTheTombstoneAndDeletesNothingAcrossThreeRelaunches() async throws {
        try await seedThreeWalletsWithKeys()
        try walletStore.remove(id: b.rawValue, makeActive: nil, now: 10)
        let before = try Data(contentsOf: walletStore.fileURL)
        keychain.script(failAccounts: true)

        for launch in 1...3 {
            // A relaunch: a new key store and gate over the same stores.
            let relaunchedStore = makeKeyStore(keychain: keychain)
            let relaunched = makeGate(keyStore: relaunchedStore, keychain: keychain)
            _ = await relaunched.restoreRoute()
            XCTAssertEqual(walletStore.removedWallets().map(\.id), [b.rawValue], "launch \(launch)")
        }

        XCTAssertEqual(try Data(contentsOf: walletStore.fileURL), before, "the metadata was not rewritten")
        XCTAssertTrue(keychain.mutations.isEmpty, "not one Keychain write or delete")
        keychain.script()
        XCTAssertTrue(hasEnvelope(b))
        XCTAssertTrue(hasEnclaveKey(b))
        XCTAssertTrue(purgeCalls.isEmpty, "rows are not purged while the keys are unconfirmed")

        // Once the Keychain answers, the same tombstone is finished.
        _ = await gate.restoreRoute()
        XCTAssertFalse(hasEnvelope(b))
        XCTAssertTrue(walletStore.removedWallets().isEmpty)
    }

    func testAFailedKeyDeleteLeavesTheTombstoneForTheNextPass() async throws {
        try await seedThreeWalletsWithKeys()
        try walletStore.remove(id: b.rawValue, makeActive: nil, now: 10)
        keychain.script(failDeletes: [WalletKeyAccount.envelope(for: b)])

        await gate.settleRemovedWallets()
        XCTAssertEqual(walletStore.removedWallets().first?.keysGone, false)
        XCTAssertTrue(hasEnvelope(b))
        XCTAssertTrue(purgeCalls.isEmpty)

        keychain.script()
        await gate.settleRemovedWallets()
        XCTAssertTrue(walletStore.removedWallets().isEmpty)
        XCTAssertFalse(hasEnvelope(b))
    }

    // MARK: - The lock

    func testTheSettleIsSkippedWhileTheLockIsHeld() async throws {
        try await seedThreeWalletsWithKeys()
        try walletStore.remove(id: b.rawValue, makeActive: nil, now: 10)

        try await lock.withLock {
            await gate.settleRemovedWallets()
            XCTAssertTrue(hasEnvelope(b), "the settle stayed out")
            XCTAssertEqual(walletStore.removedWallets().map(\.id), [b.rawValue])
        }
        reentries = 0 // the test called the settle from inside the lock on purpose

        await gate.settleRemovedWallets()
        XCTAssertFalse(hasEnvelope(b))
    }

    // MARK: - Purge progress

    func testAPurgeThatOnlyLandedOnOneNetworkIsRetriedForTheOther() async throws {
        try await seedThreeWalletsWithKeys()
        try walletStore.remove(id: b.rawValue, makeActive: nil, now: 10)
        purgeResult = ["testnet"]

        await gate.settleRemovedWallets()
        let entry = try XCTUnwrap(walletStore.removedWallets().first)
        XCTAssertTrue(entry.keysGone)
        XCTAssertEqual(entry.purgedNetworks, ["testnet"])
        XCTAssertFalse(purgeCalls.isEmpty)

        purgeResult = ["mainnet", "testnet"]
        await gate.settleRemovedWallets()
        XCTAssertTrue(walletStore.removedWallets().isEmpty)
    }

    func testAPurgeThatKeepsFailingEndsThePassInsteadOfLooping() async throws {
        try await seedThreeWalletsWithKeys()
        try walletStore.remove(id: b.rawValue, makeActive: nil, now: 10)
        purgeResult = []

        await gate.settleRemovedWallets()

        XCTAssertEqual(purgeCalls.count, 1, "one attempt per pass")
        XCTAssertEqual(walletStore.removedWallets().first?.keysGone, true)
        XCTAssertEqual(walletStore.removedWallets().first?.purgedNetworks, [])
    }

    func testAnIdThatCannotNameAKeySlotHasNothingToDelete() async throws {
        try walletStore.save(record(a))
        let odd = WalletRecord(
            id: "odd.id", name: "Odd", type: WalletCreator.typeRawKey, mainnetAddress: "m", testnetAddress: "t", createdAt: 1
        )
        try walletStore.beginAdd(odd)
        try walletStore.commitAdd(id: "odd.id")
        try walletStore.remove(id: "odd.id", makeActive: nil, now: 3)

        await gate.settleRemovedWallets()

        XCTAssertTrue(walletStore.removedWallets().isEmpty)
        XCTAssertTrue(keychain.mutations.isEmpty)
    }

    func testTheSettleDoesNothingOverAnUnreadableList() async throws {
        try await seedThreeWalletsWithKeys()
        try walletStore.remove(id: b.rawValue, makeActive: nil, now: 10)
        let before = try Data(contentsOf: walletStore.fileURL)
        let unreadable = WalletStore(directory: directory, readData: { _ in throw CocoaError(.fileReadNoPermission) })
        let blind = LaunchGate(
            walletStore: unreadable,
            walletKeyStore: keyStore,
            keyKeychain: keychain,
            pinKeychain: pinKeychain,
            preferences: UserDefaultsPreferences(defaults: defaults),
            biometrics: StubBiometrics(availability: .unavailable),
            pinCost: .testing,
            writeLock: lock
        )

        await blind.settleRemovedWallets()

        XCTAssertEqual(try Data(contentsOf: walletStore.fileURL), before)
        XCTAssertTrue(hasEnvelope(b))
    }
}
