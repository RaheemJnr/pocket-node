import Foundation
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// Home's balance before the node has answered: the last balance the wallet
/// computed is on screen from activation, a read that fails keeps it, and it
/// is never another wallet's or another network's.
///
/// No test here marks the verification handoff done until it says so: the
/// handoff needs a running node, and the cached figure must not wait for one.
@MainActor
final class CachedBalanceWhileSyncingTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.cachedBalance.prefs"
    private var directory: URL!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!
    private var api: GatedCapacityApi!
    private var sync: SyncService!

    private let addressA = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn"
    private let addressB = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgcexzrj"
    private let mainnetA = "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqhp5jft"

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.cachedBalance-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        api = GatedCapacityApi()
    }

    override func tearDown() async throws {
        await sync?.shutdown()
        sync = nil
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func makeSync(_ network: NetworkType = .testnet, verified: Bool = false) async -> SyncService {
        preferences.setSelectedNetwork(network: network)
        let service = SyncService(
            lightClient: LightClientService(network: network, autoStart: false),
            api: api,
            preferences: preferences,
            databaseDirectory: directory
        )
        if verified { await service.markCacheVerifiedForTesting() }
        return service
    }

    private func record(_ id: String, testnet: String, mainnet: String = "") -> WalletRecord {
        WalletRecord(
            id: id, name: "Wallet", type: WalletCreator.typeMnemonic,
            derivationPath: WalletCreator.derivationPath,
            mainnetAddress: mainnet, testnetAddress: testnet, createdAt: 0, lastActiveAt: 0
        )
    }

    private func list(active: String) -> WalletList {
        WalletList(
            records: [record("A", testnet: addressA, mainnet: mainnetA), record("B", testnet: addressB)],
            activeWalletId: active
        )
    }

    private func waitUntil(_ seconds: Double, _ condition: () -> Bool) async {
        let end = Date().addingTimeInterval(seconds)
        while !condition() && Date() < end {
            try? await Task.sleep(nanoseconds: 20_000_000)
        }
    }

    /// Computes and caches wallet A's balance on `network`, the way a previous
    /// launch did, then closes that launch.
    private func seedCache(network: NetworkType = .testnet, wallets: [String] = ["A"]) async throws {
        let seeding = await makeSync(network, verified: true)
        for id in wallets {
            let address = network == .mainnet ? mainnetA : (id == "A" ? addressA : addressB)
            let script = AddressUtils.shared.parseAddress(address: address)
            _ = try await seeding.activity.refreshBalance(address: address, script: script, network: network, walletId: id)
        }
        await seeding.shutdown()
    }

    // MARK: - Shown while syncing

    func testTheCachedBalanceIsOnScreenBeforeTheNodeOrTheHandoffIsUp() async throws {
        try await seedCache()
        sync = await makeSync()

        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }

        XCTAssertTrue(sync.balance.hasValue, "the last known balance shows without a node")
        XCTAssertTrue(sync.balance.isCached)
        XCTAssertEqual(sync.balance.shannons, 100_000_000)
    }

    /// The offline caption names this block (#657), so it has to survive the
    /// trip through the cache.
    func testTheCachedBalanceKeepsItsOwnBlock() async throws {
        try await seedCache()
        sync = await makeSync()

        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }

        XCTAssertEqual(sync.balance.asOfBlock, 1)
    }

    func testAFailedReadKeepsTheCachedBalance() async throws {
        try await seedCache()
        sync = await makeSync()
        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }
        await sync.markCacheVerifiedForTesting()
        api.capacityJson = nil

        await sync.refreshBalanceAndWait()

        XCTAssertTrue(sync.balance.hasValue, "a failed read does not take the number away")
        XCTAssertTrue(sync.balance.isCached)
        XCTAssertEqual(sync.balance.shannons, 100_000_000)
    }

    func testASuccessfulReadReplacesTheCachedBalance() async throws {
        try await seedCache()
        sync = await makeSync()
        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }
        await sync.markCacheVerifiedForTesting()

        await sync.refreshBalanceAndWait()

        XCTAssertTrue(sync.balance.hasValue)
        XCTAssertFalse(sync.balance.isCached)
    }

    func testNoCacheAndAFailedReadHasNoBalance() async throws {
        api.capacityJson = nil
        sync = await makeSync(verified: true)

        sync.activate(list: list(active: "A"))
        await sync.refreshBalanceAndWait()
        try await Task.sleep(nanoseconds: 200_000_000)

        XCTAssertFalse(sync.balance.hasValue)
    }

    // MARK: - Scoping

    func testSwitchingWalletNeverShowsTheOldWalletsCache() async throws {
        try await seedCache()
        sync = await makeSync()
        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }
        XCTAssertTrue(sync.balance.hasValue)

        sync.activate(list: list(active: "B"))
        XCTAssertFalse(sync.balance.hasValue, "B has no reading, and A's is gone at once")
        try await Task.sleep(nanoseconds: 300_000_000)

        XCTAssertFalse(sync.balance.hasValue, "A's cache never lands under B")
    }

    func testSwitchingBackShowsTheWalletsOwnCacheAgain() async throws {
        try await seedCache()
        sync = await makeSync()
        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }
        sync.activate(list: list(active: "B"))
        try await Task.sleep(nanoseconds: 200_000_000)

        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }

        XCTAssertTrue(sync.balance.hasValue)
        XCTAssertTrue(sync.balance.isCached)
    }

    func testAnotherNetworksCacheIsNeverShown() async throws {
        try await seedCache(network: .testnet)
        sync = await makeSync(.mainnet)

        sync.activate(list: list(active: "A"))
        try await Task.sleep(nanoseconds: 400_000_000)

        XCTAssertFalse(sync.balance.hasValue, "the testnet cache is not mainnet's")
    }

    // MARK: - No flash

    /// The published balance goes cached, then live. It never goes back to
    /// "nothing" between the two, not even while the handoff completes.
    func testTheBalanceNeverPassesThroughNothingBetweenCachedAndLive() async throws {
        try await seedCache()
        sync = await makeSync()
        let watched = sync!
        var seen: [String] = []
        let sampler = Task { @MainActor in
            while !Task.isCancelled {
                let b = watched.balance
                let label = !b.hasValue ? "none" : (b.isCached ? "cached" : "live")
                if seen.last != label { seen.append(label) }
                try? await Task.sleep(nanoseconds: 2_000_000)
            }
        }

        watched.activate(list: list(active: "A"))
        await waitUntil(3) { watched.balance.hasValue }
        XCTAssertTrue(watched.balance.isCached, "cached is up before the handoff")
        await watched.markCacheVerifiedForTesting()
        await watched.refreshBalanceAndWait()
        try await Task.sleep(nanoseconds: 100_000_000)
        sampler.cancel()

        XCTAssertEqual(seen, ["none", "cached", "live"], "published sequence")
    }
    // MARK: - Handoff and swap

    /// A cache read that is out when the handoff discards the cache must not
    /// put the discarded figure back when it returns.
    func testACacheReadHeldAcrossTheHandoffCleanupIsDropped() async throws {
        try await seedCache()
        sync = await makeSync()
        var release: CheckedContinuation<Void, Never>?
        var held = false
        sync.cacheLoadHold = {
            held = true
            await withCheckedContinuation { release = $0 }
        }

        sync.activate(list: list(active: "A"))
        await waitUntil(3) { held }
        XCTAssertTrue(held, "the read is out")
        sync.discardCachedBalances()
        release?.resume()
        try await Task.sleep(nanoseconds: 300_000_000)

        XCTAssertFalse(sync.balance.hasValue, "the discarded chain's figure did not come back")
    }

    /// What the handoff does when it finds the cache belongs to another chain.
    func testTheHandoffDiscardingTheCacheDropsTheFigureOnScreen() async throws {
        try await seedCache()
        sync = await makeSync()
        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }
        XCTAssertTrue(sync.balance.isCached)

        sync.discardCachedBalances()

        XCTAssertFalse(sync.balance.hasValue)
        XCTAssertEqual(sync.balanceBox.get(), BalanceReading())
    }

    func testTheHandoffDiscardingTheCacheKeepsALiveFigure() async throws {
        sync = await makeSync(verified: true)
        sync.activate(list: list(active: "A"))
        sync.publish(BalanceResponse(address: addressA, capacity: "0x64", capacityCkb: "0", asOfBlock: "0x1"), isCached: false)

        sync.discardCachedBalances()

        XCTAssertTrue(sync.balance.hasValue)
        XCTAssertFalse(sync.balance.isCached)
    }

    /// Two wallets that both have a cache: the swap puts the second one up in
    /// the same turn, with nothing in between.
    func testSwappingBetweenTwoCachedWalletsNeverShowsThePlaceholder() async throws {
        try await seedCache(wallets: ["A", "B"])
        sync = await makeSync()
        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }
        // Let the other wallet's cache finish loading.
        try await Task.sleep(nanoseconds: 300_000_000)

        sync.activate(list: list(active: "B"))
        XCTAssertTrue(sync.balance.hasValue, "B's cache is up as the swap lands")
        XCTAssertTrue(sync.balance.isCached)
        try await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertTrue(sync.balance.hasValue)

        sync.activate(list: list(active: "A"))
        XCTAssertTrue(sync.balance.hasValue)
    }

    /// A purged wallet's remembered figure goes with its rows: if the id comes
    /// back on the list, the deleted wallet's number is not shown for it.
    func testAPurgedWalletsRememberedFigureIsNotShownIfItsIdReturns() async throws {
        try await seedCache(wallets: ["A", "B"])
        sync = await makeSync()
        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }
        // Let B's cache finish loading into the remembered figures.
        try await Task.sleep(nanoseconds: 300_000_000)

        let onlyA = WalletList(records: [record("A", testnet: addressA, mainnet: mainnetA)], activeWalletId: "A")
        sync.activate(list: onlyA)
        _ = await sync.purgeWallet("B")

        sync.activate(list: list(active: "B"))
        try await Task.sleep(nanoseconds: 200_000_000)

        XCTAssertFalse(sync.balance.hasValue, "the purged wallet's figure must not come back")
    }

    func testSwappingToAWalletWithNoCacheNeverKeepsTheOldFigure() async throws {
        try await seedCache(wallets: ["A"])
        sync = await makeSync()
        sync.activate(list: list(active: "A"))
        await waitUntil(3) { sync.balance.hasValue }
        try await Task.sleep(nanoseconds: 300_000_000)

        sync.activate(list: list(active: "B"))

        XCTAssertFalse(sync.balance.hasValue)
    }
}

/// Send's Available stays the lower of the balance and the node's spendable
/// reading: a cached balance does not stop it, and the poller's starting balance
/// is the same box the poller compares against.
@MainActor
final class SendKeepsSpendableAuthorityTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.sendCached.prefs"
    private var directory: URL!
    private var defaults: UserDefaults!
    private var sync: SyncService!
    private var send: SendService!

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.sendCached-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        let preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
        sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: GatedCapacityApi(), preferences: preferences, databaseDirectory: directory
        )
        await sync.markCacheVerifiedForTesting()
        let store = WalletStore(directory: directory)
        let record = WalletRecord(
            id: "A", name: "Wallet", type: WalletCreator.typeMnemonic,
            derivationPath: WalletCreator.derivationPath, mainnetAddress: "",
            testnetAddress: SendFixtures.testnetAddress, createdAt: 0
        )
        try store.save(record)
        send = SendService(
            sync: sync, walletStore: store, walletKeyStore: FakeKeyLoader(), auth: StubAuthGate(),
            preferences: preferences, activityGuard: WalletActivityGuard()
        )
        sync.activate(list: WalletList(records: [record], activeWalletId: "A"))
    }

    override func tearDown() async throws {
        send.shutdown()
        await sync.shutdown()
        send = nil
        sync = nil
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    func testTheServiceStillReportsACachedBalance() {
        sync.publish(balanceResponse(), isCached: true)

        XCTAssertEqual(send.availableShannons, 5 * 100_000_000, "the form takes the lower of this and the spendable reading")
    }

    func testTheStartingBalanceIsTheBoxThePollerComparesAgainst() {
        sync.publish(balanceResponse(), isCached: true)

        send.recordBalanceAtSend()

        XCTAssertEqual(send.balanceAtSend.get(), sync.balanceBox.get())
        XCTAssertTrue(send.balanceAtSend.get().isCached)
        XCTAssertEqual(send.balanceAtSend.get().shannons, 5 * 100_000_000)
    }

    /// With the cached figure first and the same figure live next, the poller
    /// does not see a move.
    func testACachedStartThenAnEqualLiveReadingIsNotAMove() {
        sync.publish(balanceResponse(), isCached: true)
        send.recordBalanceAtSend()
        let moved = SendService.balanceChangedSupplier(latest: sync.balanceBox, baseline: send.balanceAtSend)

        XCTAssertFalse(moved().boolValue)
        sync.publish(balanceResponse(), isCached: false)
        XCTAssertFalse(moved().boolValue)
    }

    private func balanceResponse() -> BalanceResponse {
        BalanceResponse(
            address: SendFixtures.testnetAddress, capacity: "0x" + String(5 * 100_000_000, radix: 16),
            capacityCkb: "5", asOfBlock: "0x1"
        )
    }
}

@MainActor
final class SendFormWithACachedBalanceTests: XCTestCase {
    /// 1000 CKB cached, 800 spendable: Available shows the spendable amount
    /// and a send of 100 reaches its review.
    func testASpendableReadingDecidesAvailableAndThePreviewIsReachable() async {
        let service = FakeSendService()
        service.availableShannons = 1_000 * SendFixtures.ckb
        service.spendableAnswer = 800 * SendFixtures.ckb
        let model = SendViewModel(service: service, amountLocale: .enUS)
        await model.refreshSpendable()

        XCTAssertEqual(model.availableText, "800.00")
        XCTAssertTrue(model.isMaxEnabled)

        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")
        await model.submit()

        XCTAssertNotNil(model.review)
        XCTAssertNil(model.alert)
    }
}
