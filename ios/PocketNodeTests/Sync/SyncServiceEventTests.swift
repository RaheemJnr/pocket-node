@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// What the sync layer does for wallet event notifications: seeds a watch row
/// per listed wallet without a baseline, retires the ones that are gone, and
/// does nothing at all while the preference is off.
@MainActor
final class SyncServiceEventTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.syncEvents.prefs"

    private var directory: URL!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.syncEvents-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
    }

    override func tearDown() async throws {
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func makeSync() -> SyncService {
        let sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
        addTeardownBlock { [sync] in await sync.shutdown() }
        return sync
    }

    func testActivateSeedsWatchRowsWithoutBaseline() async throws {
        preferences.setEventNotificationsEnabled(enabled: true)
        let sync = makeSync()

        sync.activate(list: BackgroundFixtures.list(["A", "B"]))
        await sync.eventSeeding?.value

        let rows = await sync.eventDetector.watchRows(network: .testnet)
        XCTAssertEqual(Set(rows.map(\.walletId)), ["A", "B"])
        for row in rows {
            XCTAssertNil(row.baselineBlock, "a baseline waits for a fresh tip in the first pass")
            XCTAssertEqual(row.scannedBlock, 0)
            XCTAssertFalse(row.retired)
        }
        let byId = Dictionary(uniqueKeysWithValues: rows.map { ($0.walletId, $0.lockArgs) })
        XCTAssertNotEqual(byId["A"], byId["B"], "each wallet is watched on its own lock args")
        XCTAssertTrue(byId["A"]?.hasPrefix("0x") == true)
    }

    func testAnotherListKeepsExistingRowsAndRetiresRecordsNoLongerListed() async throws {
        preferences.setEventNotificationsEnabled(enabled: true)
        let sync = makeSync()
        sync.activate(list: BackgroundFixtures.list(["A", "B"]))
        await sync.eventSeeding?.value

        sync.activate(list: BackgroundFixtures.list(["A"]))
        await sync.eventSeeding?.value

        let live = await sync.eventDetector.activeWatchIds(network: .testnet)
        XCTAssertEqual(live, ["A"], "B is no longer listed")

        // A stale list that still names B must not bring it back.
        sync.activate(list: BackgroundFixtures.list(["A", "B"]))
        await sync.eventSeeding?.value
        let afterStale = await sync.eventDetector.activeWatchIds(network: .testnet)
        XCTAssertEqual(afterStale, ["A"], "watching never un-retires")
    }

    func testPrefOffSeedsNothing() async throws {
        let sync = makeSync()

        sync.activate(list: BackgroundFixtures.list(["A", "B"]))

        XCTAssertNil(sync.eventSeeding, "no seeding task at all while notifications are off")
        let live = await sync.eventDetector.activeWatchIds(network: .testnet)
        XCTAssertEqual(live, [])
    }

    func testRetireEventWatchRetiresOnBothNetworks() async throws {
        preferences.setEventNotificationsEnabled(enabled: true)
        let sync = makeSync()
        sync.activate(list: BackgroundFixtures.list(["A", "B"]))
        await sync.eventSeeding?.value

        // The other network's database, with a live row for B.
        let otherPath = SyncService.databasePath(network: .mainnet, in: directory)
        let other = createIosPocketNodeCoreDatabase(path: otherPath, queryContext: SharedRuntime.shared.defaultContext)
        let otherStore = RoomKmpChainEventStore(dao: other.chainEvents())
        try await otherStore.upsertWatch(
            wallets: [WatchedWallet(walletId: "B", lockArgs: "0xaa")], network: "MAINNET", nowMs: 1
        )
        other.close()

        await sync.retireEventWatch("B")

        let live = await sync.eventDetector.activeWatchIds(network: .testnet)
        XCTAssertEqual(live, ["A"])
        let reopened = createIosPocketNodeCoreDatabase(path: otherPath, queryContext: SharedRuntime.shared.defaultContext)
        let remaining = try await RoomKmpChainEventStore(dao: reopened.chainEvents()).activeWatches(network: "MAINNET")
        reopened.close()
        XCTAssertTrue(remaining.isEmpty, "retired on the other network's file too")
    }

    /// Two seedings in flight together, an older list without B and a newer one with it: the older
    /// one must never retire B (watching never un-retires, so B would never notify again).
    func testConcurrentSeedsNeverRetireANewlyAddedWallet() async throws {
        let sync = makeSync()
        let detector = sync.eventDetector
        var lost: [String] = []
        for i in 0..<30 {
            let a = BackgroundFixtures.record("A")
            let b = WalletRecord(
                id: "B\(i)", name: "x", type: WalletCreator.typeMnemonic,
                derivationPath: WalletCreator.derivationPath, mainnetAddress: "",
                testnetAddress: BackgroundFixtures.addressB, createdAt: 0
            )
            let older = WalletList(records: [a], activeWalletId: "A")
            let newer = WalletList(records: [a, b], activeWalletId: "A")
            let first = Task { @MainActor in await WatchSeeding.apply(list: older, network: .testnet, to: detector) }
            let second = Task { @MainActor in await WatchSeeding.apply(list: newer, network: .testnet, to: detector) }
            await first.value
            await second.value
            if await detector.activeWatchIds(network: .testnet)?.contains("B\(i)") != true { lost.append("B\(i)") }
        }
        XCTAssertTrue(lost.isEmpty, "newly listed wallets retired for good by a concurrent older seed: \(lost.count)/30")
    }

    /// A row that cannot be read is not a reason to retire anything.
    func testSeedingLeavesRowsAloneWhenTheyCannotBeRead() async {
        let log = OrderLog()
        let detector = FakeEventDetector(log: log)
        detector.activeIds = ["A", "GONE"]
        detector.activeIdsUnreadable = true

        await WatchSeeding.apply(list: BackgroundFixtures.list(["A"]), network: .testnet, to: detector)

        XCTAssertTrue(detector.retired.isEmpty)
    }

    /// Removal retires the row and the purge afterwards keeps it, so a later seed from a stale list
    /// cannot bring the wallet back.
    func testPurgeKeepsTheRetiredWatchRow() async throws {
        preferences.setEventNotificationsEnabled(enabled: true)
        let sync = makeSync()
        sync.activate(list: BackgroundFixtures.list(["A", "B"]))
        await sync.eventSeeding?.value

        await sync.retireEventWatch("B")
        _ = await sync.purgeWallet("B")
        // A stale seed that still names B.
        await sync.eventDetector.watch(
            WatchSeeding.locks(for: BackgroundFixtures.list(["A", "B"]), network: .testnet), network: .testnet
        )

        let live = await sync.eventDetector.activeWatchIds(network: .testnet)
        XCTAssertEqual(live, ["A"], "the retired row survived the purge, so B stays retired")
    }

    // MARK: - Startup reconciler wiring

    /// The Kotlin launcher is covered by `BackgroundFacadesTest` (the gate runs
    /// the first pass at once, falls back to 15 s). This pins the Swift side of
    /// the wiring: the launcher gets the catch-up as its gate, is started from
    /// the activation task, and reads the active wallet through a box a Kotlin
    /// thread may read, never through `self`.
    func testStartupReconcilerGateWired() throws {
        let sync = try source("Services/Sync/SyncService.swift")
        XCTAssertTrue(sync.contains("StartupReconcileLauncher("))
        XCTAssertTrue(sync.contains("catchUp: gateCatchUp"), "the catch-up is the launcher's ready gate")
        XCTAssertTrue(sync.contains("pollMs: 5_000"), "the gate polls every 5 s, not every second")
        XCTAssertTrue(sync.contains("ReconcileContextBox(network: network.name)"), "the node's network, not a preference read")
        XCTAssertTrue(sync.contains("reconcileLauncher.launch("))
        XCTAssertTrue(sync.contains("context: reconcileContext"))
        XCTAssertTrue(sync.contains("reconcileContext.set(walletId: wallet.id)"))
        XCTAssertFalse(sync.contains("currentContext: {"), "no closure over self handed to a Kotlin thread")
        // After the poll starts, inside the activation task.
        let poll = try XCTUnwrap(sync.range(of: "self.service.startPolling()"))
        let launch = try XCTUnwrap(sync.range(of: "await self.launchStartupReconcile("))
        XCTAssertLessThan(poll.lowerBound, launch.lowerBound)
    }

    func testTheContextBoxIsReadableFromAnyThread() async {
        let box = ReconcileContextBox(network: "TESTNET")
        XCTAssertNil(box.activeWalletId())
        box.set(walletId: "A")
        let seen = await Task.detached { box.activeWalletId() }.value
        XCTAssertEqual(seen, "A")
        XCTAssertEqual(box.networkName(), "TESTNET")
        box.set(walletId: nil)
        XCTAssertNil(box.activeWalletId())
    }

    private func source(_ relative: String) throws -> String {
        let root = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()  // Sync
            .deletingLastPathComponent()  // PocketNodeTests
            .deletingLastPathComponent()  // ios
        return try String(contentsOf: root.appendingPathComponent("PocketNode/\(relative)"), encoding: .utf8)
    }
}
