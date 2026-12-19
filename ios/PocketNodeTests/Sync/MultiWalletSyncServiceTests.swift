@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// `SyncService.activate(list:)`, the one path a change of the active wallet
/// takes: what a list that keeps the active wallet does (nothing but push the
/// list), what a switch resets, and the late results a switch must drop.
///
/// A real `SyncService` over a throwaway database and a light client that is
/// never started: nothing here needs the node, and every activation is left
/// waiting for it.
@MainActor
final class MultiWalletSyncServiceTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.multiWalletSync.prefs"

    private var directory: URL!
    private var defaults: UserDefaults!
    private var sync: SyncService!
    private var preferences: UserDefaultsPreferences!

    private let addressA = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn"
    private let addressB = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgcexzrj"

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.multiWalletSync-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
        sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
        // These tests hand readings to `publish` directly; there is no node to
        // run the verification handoff that gates them in the app.
        await sync.markCacheVerifiedForTesting()
    }

    override func tearDown() async throws {
        await sync.shutdown()
        sync = nil
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func record(_ id: String, address: String, name: String = "Wallet", lastActiveAt: Int64 = 0) -> WalletRecord {
        WalletRecord(
            id: id,
            name: name,
            type: WalletCreator.typeMnemonic,
            derivationPath: WalletCreator.derivationPath,
            mainnetAddress: "",
            testnetAddress: address,
            createdAt: 0,
            lastActiveAt: lastActiveAt
        )
    }

    private func list(active: String, bName: String = "B", bLastActive: Int64 = 0) -> WalletList {
        WalletList(
            records: [record("A", address: addressA), record("B", address: addressB, name: bName, lastActiveAt: bLastActive)],
            activeWalletId: active
        )
    }

    private func reading(for address: String, shannons: Int64) -> BalanceResponse {
        BalanceResponse(
            address: address,
            capacity: "0x" + String(shannons, radix: 16),
            capacityCkb: "0",
            asOfBlock: "0x1"
        )
    }

    func testTheFirstActivationActivatesTheActiveWallet() {
        sync.activate(list: list(active: "A"))

        XCTAssertEqual(sync.activeWalletId, "A")
        XCTAssertEqual(sync.activationCount, 1)
    }

    func testTheSameListAgainDoesNothing() {
        sync.activate(list: list(active: "A"))
        sync.activate(list: list(active: "A"))

        XCTAssertEqual(sync.activationCount, 1)
    }

    /// A rename, or another wallet's record changing, is not a reason to
    /// cancel the activation in flight or register again.
    func testAChangeThatKeepsTheActiveWalletOnlyPushesTheList() {
        sync.activate(list: list(active: "A"))
        sync.publish(reading(for: addressA, shannons: 100), isCached: false)

        sync.activate(list: list(active: "A", bName: "Renamed", bLastActive: 42))

        XCTAssertEqual(sync.activationCount, 1, "no new activation")
        XCTAssertEqual(sync.activeWalletId, "A")
        XCTAssertEqual(sync.balance.shannons, 100, "the balance on screen stays")
    }

    // MARK: - A changed wallet set registers again

    private func listWithThird(active: String) -> WalletList {
        WalletList(
            records: [
                record("A", address: addressA),
                record("B", address: addressB),
                record("C", address: addressA),
            ],
            activeWalletId: active
        )
    }

    /// Added or removed wallets change what the node must watch, even with the
    /// active wallet unchanged.
    func testAddingAWalletBesideTheActiveOneRegistersAgainOnce() {
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: "A")
        sync.activate(list: list(active: "A"))
        XCTAssertEqual(sync.membershipReregisterRequests, 0)

        sync.activate(list: listWithThird(active: "A"))

        XCTAssertEqual(sync.activationCount, 1, "not an activation")
        XCTAssertEqual(sync.membershipReregisterRequests, 1)

        sync.activate(list: listWithThird(active: "A"))
        XCTAssertEqual(sync.membershipReregisterRequests, 1, "the same list again does nothing")
    }

    func testRemovingAWalletRegistersAgainToo() {
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: "A")
        sync.activate(list: listWithThird(active: "A"))

        sync.activate(list: list(active: "A"))

        XCTAssertEqual(sync.membershipReregisterRequests, 1)
    }

    func testARenameOrAnActivityStampDoesNotRegisterAgain() {
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: "A")
        sync.activate(list: list(active: "A"))

        sync.activate(list: list(active: "A", bName: "Renamed", bLastActive: 42))

        XCTAssertEqual(sync.membershipReregisterRequests, 0)
    }

    func testAWalletWithNoModeHasNothingToRegister() {
        sync.activate(list: list(active: "A"))

        sync.activate(list: listWithThird(active: "A"))

        XCTAssertNil(sync.mode)
        XCTAssertEqual(sync.membershipReregisterRequests, 0)
    }

    /// An erase quiesces everything the sync layer started, this too.
    func testErasingCancelsAPendingMembershipRegistration() async {
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: "A")
        sync.activate(list: list(active: "A"))
        sync.activate(list: listWithThird(active: "A"))
        XCTAssertTrue(sync.hasMembershipReregistration)

        await sync.quiesceForErase()

        XCTAssertFalse(sync.hasMembershipReregistration)
    }

    func testASwitchIsTheActivationPathNotAMembershipRegistration() {
        preferences.setSyncMode(mode: .recent, network: .testnet, walletId: "A")
        sync.activate(list: list(active: "A"))

        sync.activate(list: listWithThird(active: "B"))

        XCTAssertEqual(sync.activationCount, 2)
        XCTAssertEqual(sync.membershipReregisterRequests, 0)
    }

    func testASwitchStartsANewActivationAndClearsTheOldBalance() {
        sync.activate(list: list(active: "A"))
        sync.publish(reading(for: addressA, shannons: 100), isCached: false)
        XCTAssertEqual(sync.balanceBox.get(), BalanceReading(shannons: 100, isCached: false))

        sync.activate(list: list(active: "B"))

        XCTAssertEqual(sync.activeWalletId, "B")
        XCTAssertEqual(sync.activationCount, 2)
        XCTAssertEqual(sync.balance, BalanceStatus(), "A's balance is not B's")
        XCTAssertEqual(sync.balanceBox.get(), BalanceReading(), "nor for the send poller")
    }

    func testALateReadingForTheOldWalletIsDropped() {
        sync.activate(list: list(active: "A"))
        sync.activate(list: list(active: "B"))

        sync.publish(reading(for: addressA, shannons: 100), isCached: false)
        sync.publish(reading(for: addressA, shannons: 200), isCached: true)

        XCTAssertFalse(sync.balance.hasValue, "neither a live nor a cached reading for A lands on B")
        XCTAssertEqual(sync.balanceBox.get(), BalanceReading())

        sync.publish(reading(for: addressB, shannons: 300), isCached: false)
        XCTAssertEqual(sync.balance.shannons, 300, "B's own reading does")
    }

    func testAModeChosenForTheOldWalletIsNotTheNewOnes() {
        sync.activate(list: list(active: "A"))
        sync.activate(list: list(active: "B"))

        XCTAssertFalse(sync.adoptChosenMode(.recent, chosenFor: "A"))
        XCTAssertNil(sync.mode)

        XCTAssertTrue(sync.adoptChosenMode(.recent, chosenFor: "B"))
        XCTAssertEqual(sync.mode, .recent)
    }

    func testRetryActivatesTheSameListAgainWithoutClearingTheBalance() {
        sync.activate(list: list(active: "A"))
        sync.publish(reading(for: addressA, shannons: 100), isCached: false)

        sync.retry()

        XCTAssertEqual(sync.activationCount, 2)
        XCTAssertEqual(sync.activeWalletId, "A")
        XCTAssertEqual(sync.balance.shannons, 100)
    }

    /// A list the shared engine refuses (built by hand here; the store never
    /// loads one) leaves both sides on the previous wallet, and does not
    /// claim the fingerprint, so a later good list still activates.
    func testAListTheEngineRefusesChangesNothing() {
        sync.activate(list: list(active: "A"))
        let refused = WalletList(
            records: [record("A", address: addressA), record(" ", address: addressB)],
            activeWalletId: " "
        )
        // A whitespace id: Swift's own check now refuses it too.
        XCTAssertFalse(refused.isStructurallyValid)

        sync.activate(list: refused)

        XCTAssertNotNil(sync.lastError)
        XCTAssertEqual(sync.activeWalletId, "A", "still on the previous wallet")
        XCTAssertEqual(sync.activationCount, 1, "no activation for a refused list")

        sync.activate(list: list(active: "B"))
        XCTAssertEqual(sync.activeWalletId, "B")
        XCTAssertEqual(sync.activationCount, 2)
        XCTAssertNil(sync.lastError)
    }

    func testAnActiveAddressThatDoesNotDecodeClaimsNothing() {
        let broken = WalletList(records: [record("A", address: "ckt1notanaddress")], activeWalletId: "A")

        sync.activate(list: broken)

        XCTAssertNotNil(sync.lastError)
        XCTAssertNil(sync.activeWalletId)
        XCTAssertEqual(sync.activationCount, 0)

        sync.activate(list: list(active: "A"))
        XCTAssertEqual(sync.activeWalletId, "A", "the next good list still activates")
    }
}
