@preconcurrency import PocketNodeCore
import UserNotifications
import XCTest

@testable import PocketNode

/// The production handler behind the background refresh and the processing
/// task, driven with fakes: what it completes, when, and what it never does.
@MainActor
final class BackgroundRefreshHandlerTests: XCTestCase {
    private var log: OrderLog!
    private var node: FakeBackgroundNode!
    private var catchUp: FakeCatchUp!
    private var detector: FakeEventDetector!
    private var poster: FakePoster!
    private var settings: FakeSettings!
    private var submitter: FakeSubmitter!
    private var lowPower = false
    private var foreground = false
    private var authorization: UNAuthorizationStatus = .authorized
    private var refreshAvailable = true
    private var clock = Date(timeIntervalSince1970: 1_800_000_000)
    private var list: WalletList? = BackgroundFixtures.list(["A", "B"])

    override func setUp() async throws {
        log = OrderLog()
        node = FakeBackgroundNode(log: log)
        catchUp = FakeCatchUp(log: log)
        detector = FakeEventDetector(log: log)
        detector.activeIds = ["A", "B"]
        detector.events = [BackgroundFixtures.received("A")]
        poster = FakePoster(log: log)
        settings = FakeSettings()
        submitter = FakeSubmitter(log: log)
        lowPower = false
        foreground = false
        authorization = .authorized
        refreshAvailable = true
        clock = Date(timeIntervalSince1970: 1_800_000_000)
        list = BackgroundFixtures.list(["A", "B"])
    }

    private func makeRefresh() -> BackgroundRefresh {
        let runner = EventPassRunner(
            detector: detector, poster: poster, settings: settings, network: .testnet,
            readableList: { [unowned self] in self.list },
            isAppInForeground: { [unowned self] in self.foreground },
            now: { [unowned self] in self.clock }
        )
        return BackgroundRefresh(
            node: node, catchUp: catchUp, runner: runner, detector: detector, settings: settings,
            submitter: submitter, network: .testnet,
            readableList: { [unowned self] in self.list },
            isLowPower: { [unowned self] in self.lowPower },
            refreshAvailable: { [unowned self] in self.refreshAvailable },
            authorization: { [unowned self] in self.authorization },
            now: { [unowned self] in self.clock }
        )
    }

    /// Runs one launch and waits for its completion, then gives a stray second
    /// completion every chance to land.
    private func run(_ refresh: BackgroundRefresh, kind: BackgroundRefresh.Kind = .refresh) async throws -> RecordingTaskHandle {
        let handle = RecordingTaskHandle()
        refresh.handle(handle, kind: kind)
        try await waitUntil { !handle.completions.isEmpty }
        try await Task.sleep(for: .milliseconds(40))
        return handle
    }

    private func waitUntil(_ condition: @MainActor () -> Bool) async throws {
        for _ in 0..<600 {
            if condition() { return }
            try await Task.sleep(for: .milliseconds(5))
        }
        XCTFail("condition not reached")
    }

    // MARK: - Completion (B5)

    func testCompletesExactlyOnceOnSuccess() async throws {
        let handle = try await run(makeRefresh())

        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(detector.passes.count, 1, "the work ran")
        XCTAssertEqual(poster.posted.count, 1)
        XCTAssertEqual(node.reconciled, [["A", "B"]], "the read-only reconcile covers the watched wallets")
    }

    func testCompletesOnceOnExpiryThenWorkFinishes() async throws {
        catchUp.delay = .milliseconds(150)
        let handle = RecordingTaskHandle()
        makeRefresh().handle(handle, kind: .refresh)
        try await waitUntil { handle.hasExpirationHandler && self.log.entries.contains("catchUp") }

        handle.fireExpiration()
        try await waitUntil { !handle.completions.isEmpty }
        // The catch-up now finishes; nothing may complete the task again or
        // carry on with the pass.
        try await Task.sleep(for: .milliseconds(250))

        XCTAssertEqual(handle.completions, [false])
        XCTAssertTrue(detector.passes.isEmpty, "an expired run does no further work")
    }

    func testCompletesOnEveryEarlyExit() async throws {
        // Opted out.
        settings.eventNotificationsEnabled = false
        var handle = try await run(makeRefresh())
        XCTAssertEqual(handle.completions, [true], "opted out")

        // The recorded network does not match the node's.
        settings.eventNotificationsEnabled = true
        settings.backgroundNetworkMarker = .mainnet
        handle = try await run(makeRefresh())
        XCTAssertEqual(handle.completions, [true], "network mismatch")

        // The marker cannot be read.
        settings.backgroundNetworkMarker = nil
        handle = try await run(makeRefresh())
        XCTAssertEqual(handle.completions, [true], "marker unreadable")

        // Low Power Mode.
        settings.backgroundNetworkMarker = .testnet
        lowPower = true
        handle = try await run(makeRefresh())
        XCTAssertEqual(handle.completions, [true], "low power")

        // The node does not come up.
        lowPower = false
        node.readyResult = false
        handle = try await run(makeRefresh())
        XCTAssertEqual(handle.completions, [false], "node not ready")
    }

    // MARK: - Never stops the node (B4)

    func testNeverStopsNode() async throws {
        _ = try await run(makeRefresh())
        XCTAssertEqual(node.stopCalls, 0)

        catchUp.delay = .milliseconds(100)
        let handle = RecordingTaskHandle()
        makeRefresh().handle(handle, kind: .refresh)
        try await waitUntil { handle.hasExpirationHandler && self.log.entries.filter { $0 == "catchUp" }.count == 2 }
        handle.fireExpiration()
        try await Task.sleep(for: .milliseconds(200))
        XCTAssertEqual(node.stopCalls, 0)
        XCTAssertEqual(handle.completions, [false])
    }

    // MARK: - Scheduling

    func testSchedulesNextBeforeWork() async throws {
        _ = try await run(makeRefresh())

        let refresh = try XCTUnwrap(log.index(of: "submitRefresh"))
        let processing = try XCTUnwrap(log.index(of: "submitProcessing"))
        let work = try XCTUnwrap(log.index(of: "catchUp"))
        XCTAssertLessThan(refresh, work, "the next refresh is queued before any work")
        XCTAssertLessThan(processing, work, "and so is the next processing task")
        XCTAssertEqual(submitter.refreshes, [clock.addingTimeInterval(30 * 60)])
        XCTAssertEqual(submitter.processings, [clock.addingTimeInterval(60 * 60)])
    }

    func testSchedulingIsGatedOnOptInRefreshStatusWatchRowsAndAuthorization() async {
        let refresh = makeRefresh()

        settings.eventNotificationsEnabled = false
        await refresh.schedule()
        XCTAssertTrue(submitter.refreshes.isEmpty, "off")

        settings.eventNotificationsEnabled = true
        refreshAvailable = false
        await refresh.schedule()
        XCTAssertTrue(submitter.refreshes.isEmpty, "Background App Refresh off")

        refreshAvailable = true
        authorization = .denied
        await refresh.schedule()
        XCTAssertTrue(submitter.refreshes.isEmpty, "notifications denied")

        authorization = .notDetermined
        detector.activeIds = []
        await refresh.schedule()
        XCTAssertTrue(submitter.refreshes.isEmpty, "no watched wallet")

        detector.activeIds = ["A"]
        await refresh.schedule()
        XCTAssertEqual(submitter.refreshes.count, 1)
        XCTAssertEqual(submitter.processings.count, 1)
    }

    func testAnOptOutDuringSchedulingLeavesNothingQueued() async {
        let refresh = makeRefresh()
        detector.onActiveWatchIds = { [unowned self] in self.settings.eventNotificationsEnabled = false }

        await refresh.schedule()

        XCTAssertTrue(submitter.refreshes.isEmpty)
        XCTAssertTrue(submitter.processings.isEmpty)
    }

    func testTurningOnRecordsTheNetworkSeedsAndSchedules() async {
        let refresh = makeRefresh()
        await refresh.eventNotificationsTurnedOn()

        XCTAssertEqual(settings.recorded, 1)
        XCTAssertEqual(detector.watched.count, 1)
        XCTAssertEqual(submitter.refreshes.count, 1)

        refresh.eventNotificationsTurnedOff()
        XCTAssertEqual(submitter.cancels, 1)
    }

    func testTheLastWatchedWalletGoingCancelsTheQueuedLaunches() async {
        let refresh = makeRefresh()
        detector.activeIds = ["A"]
        await refresh.cancelIfNothingWatched()
        XCTAssertEqual(submitter.cancels, 0)

        detector.activeIds = []
        await refresh.cancelIfNothingWatched()
        XCTAssertEqual(submitter.cancels, 1)
    }

    // MARK: - Gates

    func testLowPowerCompletesImmediately() async throws {
        lowPower = true
        let handle = try await run(makeRefresh())

        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(node.readyCalls, 0, "the node is not even asked")
        XCTAssertTrue(detector.passes.isEmpty)
        XCTAssertFalse(log.entries.contains("catchUp"))
    }

    func testNetworkMarkerMismatchExits() async throws {
        settings.backgroundNetworkMarker = .mainnet
        var handle = try await run(makeRefresh())
        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(node.readyCalls, 0)

        settings.backgroundNetworkMarker = nil
        handle = try await run(makeRefresh())
        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(node.readyCalls, 0, "an unreadable marker refuses the run too")
        XCTAssertTrue(detector.passes.isEmpty)
    }

    func testRunningNodeIsReused() async throws {
        node.isRunning = true
        let handle = try await run(makeRefresh())

        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(node.readyCalls, 1)
        XCTAssertEqual(node.startCalls, 0, "an already running node is not started again")
    }

    func testPrefOffDoesNoDetectorWork() async throws {
        settings.eventNotificationsEnabled = false
        let refresh = makeRefresh()

        let handle = try await run(refresh)
        XCTAssertEqual(handle.completions, [true])
        await refresh.schedule()
        await refresh.cancelIfNothingWatched()
        let runner = EventPassRunner(
            detector: detector, poster: poster, settings: settings, network: .testnet,
            readableList: { [unowned self] in self.list }, isAppInForeground: { false }
        )
        let posted = try await runner.runPass(deadline: clock.addingTimeInterval(10), reason: "test")
        await runner.onSyncTick()
        await runner.seedWatchRows()

        XCTAssertEqual(posted, 0)
        XCTAssertEqual(detector.totalCalls, 0, "no seeding, no reads, no pass")
        XCTAssertEqual(node.readyCalls, 0)
        XCTAssertFalse(log.entries.contains("submitRefresh"), "nothing is scheduled")
        XCTAssertEqual(submitter.cancels, 0)
    }

    // MARK: - The processing task (4b)

    func testProcessingTaskUsesSameGuards() async throws {
        // Opted out.
        settings.eventNotificationsEnabled = false
        var handle = try await run(makeRefresh(), kind: .processing)
        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(node.readyCalls, 0)

        // Network marker.
        settings.eventNotificationsEnabled = true
        settings.backgroundNetworkMarker = .mainnet
        handle = try await run(makeRefresh(), kind: .processing)
        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(node.readyCalls, 0)

        // Low power.
        settings.backgroundNetworkMarker = .testnet
        lowPower = true
        handle = try await run(makeRefresh(), kind: .processing)
        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(node.readyCalls, 0)

        // The same body otherwise, with the longer deadline.
        lowPower = false
        handle = try await run(makeRefresh(), kind: .processing)
        XCTAssertEqual(handle.completions, [true])
        XCTAssertEqual(detector.passes.count, 1)
        let deadline = try XCTUnwrap(catchUp.deadlines.last)
        XCTAssertEqual(deadline, Int64(clock.addingTimeInterval(240).timeIntervalSince1970 * 1000))

        _ = try await run(makeRefresh(), kind: .refresh)
        let refreshDeadline = try XCTUnwrap(catchUp.deadlines.last)
        XCTAssertEqual(refreshDeadline, Int64(clock.addingTimeInterval(25).timeIntervalSince1970 * 1000))
    }

    func testRequestsAreSystemRequestsWithTheRightShape() {
        XCTAssertEqual(BackgroundRefreshIdentifier.refresh, "com.rjnr.pocketnode.refresh")
        XCTAssertEqual(BackgroundRefreshIdentifier.catchup, "com.rjnr.pocketnode.catchup")
        XCTAssertNotEqual(BackgroundRefreshIdentifier.spike, BackgroundRefreshIdentifier.refresh)
        XCTAssertLessThan(BackgroundRefresh.Kind.refresh.budget, BackgroundRefresh.Kind.processing.budget)
        XCTAssertLessThanOrEqual(BackgroundRefresh.Kind.processing.budget, 5 * 60, "bounded")
    }

    // MARK: - Pass runner (B2, B6, B9)

    private func makeRunner() -> EventPassRunner {
        EventPassRunner(
            detector: detector, poster: poster, settings: settings, network: .testnet,
            readableList: { [unowned self] in self.list },
            isAppInForeground: { [unowned self] in self.foreground },
            now: { [unowned self] in self.clock }
        )
    }

    func testForegroundAtPostTimePostsNothing() async throws {
        // The app is in the background when the pass starts and in front by the
        // time it has events: the claims stand, nothing is shown.
        detector.onPass = { [unowned self] in self.foreground = true }
        let posted = try await makeRunner().runPass(deadline: clock.addingTimeInterval(10), reason: "test")

        XCTAssertEqual(posted, 0)
        XCTAssertTrue(poster.posted.isEmpty)
        XCTAssertEqual(detector.passes.first?.appInForeground, false, "it ran as a background pass")
    }

    func testAForegroundPassClaimsSilently() async throws {
        foreground = true
        let posted = try await makeRunner().runPass(deadline: clock.addingTimeInterval(10), reason: "test")

        XCTAssertEqual(posted, 0)
        XCTAssertEqual(detector.passes.count, 1, "the pass still ran and claimed")
        XCTAssertTrue(poster.posted.isEmpty, "nothing is shown while the app is in front")
    }

    /// The detector is never told the app is in front: it claims either way, and only the post
    /// decides. Foreground at the start and background by post time must still post.
    func testForegroundAtPassStartStillPostsWhenTheUserLeaves() async throws {
        foreground = true
        detector.onPass = { [unowned self] in self.foreground = false }

        let posted = try await makeRunner().runPass(deadline: clock.addingTimeInterval(30), reason: "test")

        XCTAssertEqual(detector.passes.first?.appInForeground, false, "the detector never withholds events")
        XCTAssertEqual(posted, 1)
        XCTAssertEqual(poster.posted.count, 1, "the user left during the pass; the claimed event posts")
    }

    /// Claimed events are posted even when the task was cancelled after the pass returned.
    func testCancelAfterClaimStillPostsClaimedEvents() async throws {
        detector.passDelay = .milliseconds(100)
        let runner = makeRunner()
        let deadline = clock.addingTimeInterval(30)
        let task = Task { try await runner.runPass(deadline: deadline, reason: "test") }
        try await waitUntil { !self.detector.passes.isEmpty }

        task.cancel()
        do {
            _ = try await task.value
            XCTFail("a cancelled run still reports the cancellation")
        } catch is CancellationError {
        }

        XCTAssertEqual(poster.posted.count, 1, "the claimed event is posted, not lost")
    }

    /// The marker guard holds for the foreground tick as well as the background handler.
    func testTheTickAppliesTheNetworkMarkerGuard() async throws {
        settings.backgroundNetworkMarker = .mainnet
        let runner = makeRunner()

        await runner.onSyncTick()
        let posted = try await runner.runPass(deadline: clock.addingTimeInterval(10), reason: "test")

        XCTAssertEqual(posted, 0)
        XCTAssertEqual(detector.totalCalls, 0, "a mismatched network scans and seeds nothing")

        settings.backgroundNetworkMarker = nil
        await runner.onSyncTick()
        XCTAssertEqual(detector.totalCalls, 0, "an unreadable marker refuses too")
    }

    // MARK: - Unreadable watch table, deadline race

    func testAnUnreadableWatchTableIsNotNothingWatched() async {
        detector.activeIdsUnreadable = true
        let refresh = makeRefresh()

        await refresh.cancelIfNothingWatched()
        XCTAssertEqual(submitter.cancels, 0, "a read error leaves the queued launches alone")

        await refresh.schedule()
        XCTAssertEqual(submitter.refreshes.count, 1, "and the chain of runs stays alive")
    }

    func testDeadlineRaceReturnsPromptlyWhenCancelled() async throws {
        let started = Date()
        let task = Task { @MainActor in
            await DeadlineRace.run(until: Date().addingTimeInterval(1.0), now: { Date() }) { () async -> Int in
                try? await Task.sleep(for: .seconds(10))
                return 1
            }
        }
        try await Task.sleep(for: .milliseconds(20))
        task.cancel()
        let result = await task.value

        XCTAssertNil(result)
        XCTAssertLessThan(Date().timeIntervalSince(started), 0.3, "a cancelled race does not wait for its deadline")
    }

    func testDeadlineRaceStillReturnsTheResultAndTheTimeout() async {
        let quick = await DeadlineRace.run(until: Date().addingTimeInterval(1), now: { Date() }) { () async -> Int in 7 }
        XCTAssertEqual(quick, 7)
        let slow = await DeadlineRace.run(until: Date().addingTimeInterval(0.05), now: { Date() }) { () async -> Int in
            try? await Task.sleep(for: .seconds(5))
            return 1
        }
        XCTAssertNil(slow)
    }

    func testWalletRemovedDuringPassIsNotPosted() async throws {
        detector.events = [BackgroundFixtures.received("A"), BackgroundFixtures.received("B", key: "rx:TESTNET:B:0x2")]
        detector.onPass = { [unowned self] in self.list = BackgroundFixtures.list(["A"]) }

        let posted = try await makeRunner().runPass(deadline: clock.addingTimeInterval(10), reason: "test")

        XCTAssertEqual(posted, 1)
        XCTAssertEqual(poster.posted.map(\.walletId), ["A"], "B was removed while the pass ran")
    }

    /// Opting out while the pass awaits reads: the events are claimed but nothing is shown.
    func testNotificationsTurnedOffDuringThePassPostNothing() async throws {
        detector.onPass = { [unowned self] in self.settings.eventNotificationsEnabled = false }

        let posted = try await makeRunner().runPass(deadline: clock.addingTimeInterval(10), reason: "test")

        XCTAssertEqual(posted, 0)
        XCTAssertTrue(poster.posted.isEmpty, "the user opted out mid-pass")
        XCTAssertEqual(detector.passes.count, 1, "the pass ran, so its events stay claimed")
    }

    func testAnUnreadableListLeavesTheRowsAndEventsAlone() async throws {
        list = nil
        let posted = try await makeRunner().runPass(deadline: clock.addingTimeInterval(10), reason: "test")

        XCTAssertEqual(posted, 1)
        XCTAssertTrue(detector.watched.isEmpty, "nothing to seed from")
        XCTAssertNil(detector.passes.first?.listFilter, "the watch rows stand as they are")
    }

    func testAReadableListSeedsAndFiltersThePass() async throws {
        _ = try await makeRunner().runPass(deadline: clock.addingTimeInterval(10), reason: "test")

        XCTAssertEqual(detector.watched.first?.map(\.walletId), ["A", "B"])
        XCTAssertEqual(detector.passes.first?.listFilter, ["A", "B"])
        XCTAssertLessThan(try XCTUnwrap(log.index(of: "watch")), try XCTUnwrap(log.index(of: "pass")))
    }

    func testOneFailedPostDoesNotDropTheRest() async throws {
        detector.events = [
            BackgroundFixtures.received("A", key: "rx:1"),
            BackgroundFixtures.received("A", key: "rx:2"),
            BackgroundFixtures.received("B", key: "rx:3"),
        ]
        poster.failing = ["rx:2"]

        let posted = try await makeRunner().runPass(deadline: clock.addingTimeInterval(10), reason: "test")

        XCTAssertEqual(posted, 2)
        XCTAssertEqual(poster.posted.map(\.claimKey), ["rx:1", "rx:3"])
    }

    func testTheForegroundTickRunsAtMostOncePerMinute() async throws {
        foreground = true
        let runner = makeRunner()

        await runner.onSyncTick()
        await runner.onSyncTick()
        XCTAssertEqual(detector.passes.count, 1)

        clock = clock.addingTimeInterval(59)
        await runner.onSyncTick()
        XCTAssertEqual(detector.passes.count, 1)

        clock = clock.addingTimeInterval(2)
        await runner.onSyncTick()
        XCTAssertEqual(detector.passes.count, 2)
    }

    func testTriggersTakeTurns() async throws {
        // Two passes started together never overlap: the second waits for the
        // first, and reads the foreground state only when its own turn comes.
        detector.passDelay = .milliseconds(30)
        let runner = makeRunner()
        let deadline = clock.addingTimeInterval(10)
        async let a = runner.runPass(deadline: deadline, reason: "a")
        async let b = runner.runPass(deadline: deadline, reason: "b")
        _ = try await (a, b)
        XCTAssertEqual(detector.passes.count, 2)
        XCTAssertEqual(detector.maxConcurrent, 1, "the second trigger waits for the first")
    }
}
