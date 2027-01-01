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
    }

    override func tearDown() async throws {
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
    }

    private func makeModel() -> NetworkSwitchModel {
        NetworkSwitchModel(
            running: .testnet,
            preferences: preferences,
            activityGuard: activity,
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

    /// Promotion comes before the first read of the network at launch.
    func testTheContainerPromotesBeforeReadingTheNetwork() throws {
        let source = try String(contentsOf: SourceFiles.app("AppContainer.swift"), encoding: .utf8)
        let promotion = try XCTUnwrap(source.range(of: "preferences.promotePendingNetwork()"))
        let initStart = try XCTUnwrap(source.range(of: "    init() {"))
        let firstRead = try XCTUnwrap(source.range(of: "getSelectedNetwork()", range: initStart.upperBound..<source.endIndex))
        XCTAssertLessThan(promotion.lowerBound, firstRead.lowerBound)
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

/// Answers every string read as a launch before the first unlock does.
private final class UnreadableDefaults: UserDefaults {
    private(set) var writes: [String] = []

    override func string(forKey defaultName: String) -> String? { nil }
    override func set(_ value: Any?, forKey defaultName: String) { writes.append(defaultName) }
    override func removeObject(forKey defaultName: String) { writes.append(defaultName) }
}
