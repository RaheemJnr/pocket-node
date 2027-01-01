@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The network switch: the pending choice, its promotion at the next launch,
/// the restart screen, the refusals, and background runs while it waits.
@MainActor
final class NetworkSwitchTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.network-switch"

    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!
    private var activity: WalletActivityGuard!
    private var ids: [String]? = ["A", "B"]
    private var unfinished: Set<String> = []
    private var readFails = false
    private var sendBusy = false
    private var daoBusy = false
    private var directory: URL!

    private struct ReadFailure: Error {}

    override func setUp() async throws {
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
        activity = WalletActivityGuard()
        ids = ["A", "B"]
        unfinished = []
        readFails = false
        sendBusy = false
        daoBusy = false
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.network-switch-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
    }

    override func tearDown() async throws {
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func makeModel() -> NetworkSwitchModel {
        NetworkSwitchModel(
            running: .testnet,
            preferences: preferences,
            activityGuard: activity,
            isSendBusy: { [unowned self] in self.sendBusy },
            isDaoBusy: { [unowned self] in self.daoBusy },
            walletIds: { [unowned self] in self.ids },
            hasUnfinishedWork: { [unowned self] id, network in
                XCTAssertEqual(network, NetworkType.testnet, "the running network's work")
                if self.readFails { throw ReadFailure() }
                return self.unfinished.contains(id)
            }
        )
    }

    // MARK: - Pending choice and promotion

    func testSettingAPendingChoiceLeavesSelectionAndMarker() {
        preferences.setPendingNetwork(.mainnet)

        XCTAssertEqual(preferences.getPendingNetwork(), NetworkType.mainnet)
        XCTAssertEqual(preferences.getSelectedNetwork(), NetworkType.testnet)
        XCTAssertEqual(preferences.backgroundNetworkMarker, NetworkType.testnet)
    }

    func testPromotionWritesSelectionAndMarkerAndClearsPending() {
        preferences.setPendingNetwork(.mainnet)

        preferences.promotePendingNetwork()

        XCTAssertEqual(preferences.getSelectedNetwork(), NetworkType.mainnet)
        XCTAssertEqual(preferences.backgroundNetworkMarker, NetworkType.mainnet)
        XCTAssertNil(defaults.object(forKey: "pending_network"))
    }

    func testPromotionWithNothingPendingChangesNothing() {
        preferences.promotePendingNetwork()

        XCTAssertEqual(preferences.getSelectedNetwork(), NetworkType.testnet)
        XCTAssertEqual(preferences.backgroundNetworkMarker, NetworkType.testnet)
    }

    func testPromotionIgnoresAnInvalidName() {
        defaults.set("devnet", forKey: "pending_network")

        preferences.promotePendingNetwork()

        XCTAssertEqual(preferences.getSelectedNetwork(), NetworkType.testnet)
        XCTAssertEqual(preferences.backgroundNetworkMarker, NetworkType.testnet)
    }

    func testPromotionWithUnreadableDefaultsKeepsTheChoice() throws {
        preferences.setPendingNetwork(.mainnet)
        let unreadable = try XCTUnwrap(UnreadableDefaults(suiteName: suiteName))

        UserDefaultsPreferences(defaults: unreadable).promotePendingNetwork()

        XCTAssertEqual(unreadable.writes, [], "a launch that cannot read must not write")
        XCTAssertEqual(preferences.getPendingNetwork(), NetworkType.mainnet)
        XCTAssertEqual(preferences.getSelectedNetwork(), NetworkType.testnet)
        XCTAssertEqual(preferences.backgroundNetworkMarker, NetworkType.testnet)
    }

    /// The pending choice is applied before the light client and the sync
    /// layer are built, through the code the app's own launch runs.
    func testTheLaunchBuildsTheNodeOnThePromotedNetwork() async {
        preferences.setPendingNetwork(.mainnet)

        let (lightClient, sync) = AppContainer.makeNodeStack(
            preferences: preferences, api: UniffiLightClientApi(), databaseDirectory: directory
        )

        XCTAssertEqual(lightClient.network, NetworkType.mainnet)
        XCTAssertEqual(sync.network, NetworkType.mainnet)
        XCTAssertNil(preferences.getPendingNetwork())
        await sync.shutdown()
    }

    func testAResetForTestingForgetsPerWalletSyncModes() {
        for network in [NetworkType.testnet, .mainnet] {
            preferences.setSyncMode(mode: .recent, network: network, walletId: AppContainer.seededTestWalletId)
        }
        preferences.setPendingNetwork(.mainnet)

        AppContainer.resetPreferencesForTesting(preferences)

        for network in [NetworkType.testnet, .mainnet] {
            XCTAssertNil(preferences.getSyncModeOrNull(network: network, walletId: AppContainer.seededTestWalletId))
        }
        XCTAssertNil(preferences.getPendingNetwork())
    }

    // MARK: - A node that runs on another network than the saved one

    /// A launch before the first unlock reads nothing and starts on testnet,
    /// while the saved choice reads mainnet a moment later.
    func testASavedNetworkThatDiffersNeedsARestartWithNoStay() {
        preferences.setSelectedNetwork(network: .mainnet)

        let model = makeModel()

        XCTAssertEqual(model.restart, NetworkSwitchModel.Restart(target: .mainnet, canStay: false))
    }

    /// The next launch applies the pending choice, so that is what is named,
    /// even when it is the network now running.
    func testAPendingChoiceEqualToTheRunningNetworkWithAnotherSelectionNeedsARestart() {
        preferences.setSelectedNetwork(network: .mainnet)
        preferences.setPendingNetwork(.testnet)

        XCTAssertEqual(makeModel().restart, NetworkSwitchModel.Restart(target: .testnet, canStay: false))
    }

    func testAChoiceStillOpenCanBeDropped() async {
        let model = makeModel()
        _ = await model.confirm()

        XCTAssertEqual(model.restart, NetworkSwitchModel.Restart(target: .mainnet, canStay: true))
    }

    func testRefreshPicksUpASelectionThatCouldNotBeReadAtLaunch() throws {
        preferences.setSelectedNetwork(network: .mainnet)
        let locked = try XCTUnwrap(UnreadableDefaults(suiteName: suiteName))
        let model = NetworkSwitchModel(
            running: .testnet, preferences: UserDefaultsPreferences(defaults: locked), activityGuard: activity,
            walletIds: { [] }, hasUnfinishedWork: { _, _ in false }
        )
        XCTAssertNil(model.restart)

        locked.isLocked = false
        model.refresh()

        XCTAssertEqual(model.restart, NetworkSwitchModel.Restart(target: .mainnet, canStay: false))
    }

    // MARK: - Restart screen

    func testConfirmSavesTheChoiceAndShowsTheRestartScreen() async {
        let model = makeModel()
        XCTAssertNil(model.restartTarget)

        let refusal = await model.confirm()

        XCTAssertNil(refusal)
        XCTAssertEqual(model.restartTarget, NetworkType.mainnet)
        XCTAssertEqual(preferences.getPendingNetwork(), NetworkType.mainnet)
        XCTAssertEqual(preferences.getSelectedNetwork(), NetworkType.testnet)
        XCTAssertEqual(preferences.backgroundNetworkMarker, NetworkType.testnet)
    }

    func testAPendingChoiceEqualToTheRunningNetworkShowsNothing() {
        preferences.setPendingNetwork(.testnet)

        XCTAssertNil(makeModel().restartTarget)
    }

    func testTheRestartScreenStaysBehindTheLockAndTheLaunchRouting() {
        XCTAssertEqual(RootView.restartScreenTarget(.mainnet, isUndecided: false, isGated: false), NetworkType.mainnet)
        XCTAssertNil(RootView.restartScreenTarget(.mainnet, isUndecided: true, isGated: false))
        XCTAssertNil(RootView.restartScreenTarget(.mainnet, isUndecided: false, isGated: true))
        XCTAssertNil(RootView.restartScreenTarget(nil, isUndecided: false, isGated: false))
    }

    func testEveryRootSheetThatIsUpIsClosedForTheRestartScreen() {
        XCTAssertEqual(
            Self.sheets(shown: true, erasing: false),
            [.pinChallenge, .walletSwitcher, .restore, .forgotPin]
        )
    }

    func testARunningEraseIsNeverClosed() {
        XCTAssertEqual(Self.sheets(shown: true, erasing: true), [.pinChallenge, .walletSwitcher, .restore])
    }

    func testNothingIsClosedWithoutTheRestartScreenOrASheet() {
        XCTAssertEqual(Self.sheets(shown: false, erasing: false), [])
        XCTAssertEqual(
            RootView.sheetsToCloseForRestart(
                isRestartScreenShown: true, isPinChallengeShown: false, isWalletSwitcherShown: false,
                isRestoreShown: false, isForgotPinShown: false, isErasing: false
            ),
            []
        )
    }

    /// With every sheet up.
    private static func sheets(shown: Bool, erasing: Bool) -> Set<RootView.RootSheet> {
        RootView.sheetsToCloseForRestart(
            isRestartScreenShown: shown, isPinChallengeShown: true, isWalletSwitcherShown: true,
            isRestoreShown: true, isForgotPinShown: true, isErasing: erasing
        )
    }

    func testStayClearsThePendingChoice() async {
        let model = makeModel()
        _ = await model.confirm()

        model.stay()

        XCTAssertNil(model.restartTarget)
        XCTAssertNil(preferences.getPendingNetwork())
        XCTAssertEqual(preferences.getSelectedNetwork(), NetworkType.testnet)
    }

    // MARK: - Refusals

    func testAGuardHoldRefuses() async throws {
        let model = makeModel()
        let hold = try XCTUnwrap(activity.tryBegin(.send(walletId: "A")))

        let refusal = await model.confirm()

        XCTAssertEqual(refusal, .busy(.send))
        XCTAssertNil(preferences.getPendingNetwork())
        activity.end(hold)
        let after = await model.confirm()
        XCTAssertNil(after)
    }

    /// The activity hold goes at signing; the busy flags cover the broadcast.
    func testASendOrDaoStillBroadcastingRefuses() async {
        let model = makeModel()
        sendBusy = true
        let send = await model.confirm()
        XCTAssertEqual(send, .busy(.send))

        sendBusy = false
        daoBusy = true
        let dao = await model.confirm()
        XCTAssertEqual(dao, .busy(.dao))
        XCTAssertNil(preferences.getPendingNetwork())
    }

    func testADaoThatBecomesBusyDuringTheReadsRefuses() async {
        var busy = false
        let model = NetworkSwitchModel(
            running: .testnet, preferences: preferences, activityGuard: activity,
            isDaoBusy: { busy },
            walletIds: { ["A"] },
            hasUnfinishedWork: { _, _ in
                busy = true
                return false
            }
        )

        let refusal = await model.confirm()

        XCTAssertEqual(refusal, .busy(.dao))
    }

    func testASecondTapWhileTheFirstIsBeingCheckedIsIgnored() async {
        let gate = Gate()
        var reads = 0
        let model = NetworkSwitchModel(
            running: .testnet, preferences: preferences, activityGuard: activity,
            walletIds: { ["A"] },
            hasUnfinishedWork: { _, _ in
                reads += 1
                await gate.wait()
                return false
            }
        )
        let first = Task { await model.tapped() }
        for _ in 0..<1000 where !model.isChecking { await Task.yield() }

        let second = await model.tapped()
        gate.open()
        let shown = await first.value

        XCTAssertNil(second)
        XCTAssertEqual(shown, .confirm(running: .testnet, target: .mainnet, hasUnfinishedWork: false))
        XCTAssertEqual(reads, 1)
        XCTAssertFalse(model.isChecking)
    }

    // MARK: - The app's wiring over a real database

    func testTheWiredModelSeesAPendingBroadcast() async throws {
        try await assertTheWiredModelWarns { sync in
            try await sync.pendingBroadcasts.insert(record: Self.broadcast(walletId: "A", network: "TESTNET"))
        }
    }

    func testTheWiredModelSeesAPendingDaoWithdraw() async throws {
        try await assertTheWiredModelWarns { sync in
            try await sync.pendingDaoWithdraws.upsert(row: PendingDaoWithdrawRow(
                depositTxHash: "0xd1", depositIndex: "0x0", withdrawTxHash: "0xw1",
                walletId: "A", network: "TESTNET", createdAt: 0
            ))
        }
    }

    func testTheWiredModelSeesAPendingDaoUnlock() async throws {
        try await assertTheWiredModelWarns { sync in
            try await sync.pendingDaoUnlocks.upsert(row: PendingDaoUnlockRow(
                withdrawingTxHash: "0xw1", withdrawingIndex: "0x0", unlockTxHash: "0xu1",
                walletId: "A", network: "TESTNET", createdAt: 0
            ))
        }
    }

    static func broadcast(walletId: String, network: String) -> PendingBroadcastRecord {
        PendingBroadcastRecord(
            txHash: "0x" + String(repeating: "ab", count: 32), state: "BROADCAST", reservedInputs: "[]",
            signedTxJson: "{}", walletId: walletId, network: network, submittedAtTipBlock: 1,
            nullCount: 0, createdAt: 0, lastCheckedAt: 0
        )
    }

    private func assertTheWiredModelWarns(
        file: StaticString = #filePath, line: UInt = #line,
        seed: (SyncService) async throws -> Void
    ) async throws {
        let (_, sync) = AppContainer.makeNodeStack(
            preferences: preferences, api: UniffiLightClientApi(), databaseDirectory: directory
        )
        let store = WalletStore(directory: directory)
        try store.save(WalletRecord(
            id: "A", name: "A", type: WalletCreator.typeMnemonic, derivationPath: WalletCreator.derivationPath,
            mainnetAddress: "", testnetAddress: SendFixtures.testnetAddress, createdAt: 0
        ))
        let model = AppContainer.makeNetworkSwitchModel(
            sync: sync, preferences: preferences, walletStore: store, activityGuard: activity,
            isSendBusy: { false }, isDaoBusy: { false }
        )
        let before = await model.check()
        XCTAssertEqual(before, .allowed(hasUnfinishedWork: false), file: file, line: line)

        try await seed(sync)

        let after = await model.check()
        XCTAssertEqual(after, .allowed(hasUnfinishedWork: true), file: file, line: line)
        await sync.shutdown()
    }

    /// The app's own reads over a file that is no database: the error reaches
    /// Swift, and the switch is refused.
    func testADatabaseThatCannotBeReadRefuses() async throws {
        let path = directory.appendingPathComponent("broken.db").path
        try Data(repeating: 0x5a, count: 4096).write(to: URL(fileURLWithPath: path))
        let database = createIosPocketNodeCoreDatabase(path: path, queryContext: SharedRuntime.shared.defaultContext)
        defer { database.close() }
        let model = NetworkSwitchModel(
            running: .testnet, preferences: preferences, activityGuard: activity,
            walletIds: { ["A"] },
            hasUnfinishedWork: { id, network in
                try await readUnfinishedWork(database: database, walletId: id, network: network.name).isWaiting
            }
        )

        let refusal = await model.confirm()

        XCTAssertEqual(refusal, .unreadable)
        XCTAssertNil(preferences.getPendingNetwork())
        do {
            _ = try await readRemovalHoldings(database: database, walletId: "A", network: "TESTNET")
            XCTFail("the removal's read answered for a broken database")
        } catch {}
    }

    func testUnfinishedWorkOfAnyListedWalletWarnsAndStillSwitches() async {
        unfinished = ["B"]
        let model = makeModel()

        let check = await model.check()
        XCTAssertEqual(check, .allowed(hasUnfinishedWork: true))
        let refusal = await model.confirm()

        XCTAssertNil(refusal)
        XCTAssertEqual(preferences.getPendingNetwork(), NetworkType.mainnet)
        XCTAssertEqual(model.restartTarget, NetworkType.mainnet)
    }

    func testOnlyUnfinishedWorkAddsTheWarningToTheDialog() async {
        let model = makeModel()
        let quiet = await model.check()
        XCTAssertEqual(quiet, .allowed(hasUnfinishedWork: false))

        let body = NetworkSwitchCopy.confirmBody(running: .testnet)
        let warning = NetworkSwitchCopy.unfinishedWarning(running: .testnet)
        XCTAssertEqual(
            NetworkSwitchAlert.confirm(running: .testnet, target: .mainnet, hasUnfinishedWork: false).message,
            body
        )
        XCTAssertEqual(
            NetworkSwitchAlert.confirm(running: .testnet, target: .mainnet, hasUnfinishedWork: true).message,
            body + "\n\n" + warning
        )
        XCTAssertTrue(warning.contains("Testnet"), warning)
    }

    /// An action that starts while the records are being read still refuses.
    func testAHoldTakenDuringTheReadsRefuses() async {
        let guardian = activity!
        let model = NetworkSwitchModel(
            running: .testnet, preferences: preferences, activityGuard: guardian,
            walletIds: { ["A"] },
            hasUnfinishedWork: { _, _ in
                _ = guardian.tryBegin(.dao(walletId: "A"))
                return false
            }
        )

        let refusal = await model.confirm()

        XCTAssertEqual(refusal, .busy(.dao))
        XCTAssertNil(preferences.getPendingNetwork())
    }

    func testWhatCannotBeReadRefuses() async {
        readFails = true
        let failed = await makeModel().confirm()
        XCTAssertEqual(failed, .unreadable)

        readFails = false
        ids = nil
        let noList = await makeModel().confirm()
        XCTAssertEqual(noList, .unreadable)
        XCTAssertNil(preferences.getPendingNetwork())
    }

    // MARK: - Background runs while a choice waits

    func testBackgroundRefreshStillRunsForTheOldNetwork() async throws {
        preferences.setEventNotificationsEnabled(enabled: true)
        preferences.setPendingNetwork(.mainnet)
        let log = OrderLog()
        let detector = FakeEventDetector(log: log)
        detector.activeIds = ["A"]
        let list: WalletList? = BackgroundFixtures.list(["A"])
        let clock = Date(timeIntervalSince1970: 1_800_000_000)
        let runner = EventPassRunner(
            detector: detector, poster: FakePoster(log: log), settings: preferences, network: .testnet,
            readableList: { list },
            isAppInForeground: { false },
            now: { clock }
        )
        let refresh = BackgroundRefresh(
            node: FakeBackgroundNode(log: log), catchUp: FakeCatchUp(log: log), runner: runner,
            detector: detector, settings: preferences, submitter: FakeSubmitter(log: log), network: .testnet,
            readableList: { list },
            isLowPower: { false },
            refreshAvailable: { true },
            authorization: { .authorized },
            now: { clock }
        )
        let handle = RecordingTaskHandle()

        refresh.handle(handle, kind: .refresh)
        for _ in 0..<600 where handle.completions.isEmpty {
            try await Task.sleep(for: .milliseconds(5))
        }

        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(detector.passes.count, 1)
        XCTAssertEqual(preferences.backgroundNetworkMarker, NetworkType.testnet)
    }
}

/// Answers every string read as a launch before the first unlock does, while
/// ``isLocked``.
private final class UnreadableDefaults: UserDefaults {
    var isLocked = true
    private(set) var writes: [String] = []

    override func string(forKey defaultName: String) -> String? {
        isLocked ? nil : super.string(forKey: defaultName)
    }
    override func set(_ value: Any?, forKey defaultName: String) { writes.append(defaultName) }
    override func removeObject(forKey defaultName: String) { writes.append(defaultName) }
}
