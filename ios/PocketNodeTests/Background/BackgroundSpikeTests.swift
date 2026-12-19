#if DEBUG
import XCTest

@testable import PocketNode

/// A system task that records how often it was completed.
@MainActor
private final class FakeTaskHandle: BackgroundTaskHandle {
    private(set) var completions: [Bool] = []
    private var expiration: (@Sendable () -> Void)?

    func setExpirationHandler(_ handler: @escaping @Sendable () -> Void) {
        expiration = handler
    }

    func setTaskCompleted(success: Bool) {
        completions.append(success)
    }

    var hasExpirationHandler: Bool { expiration != nil }

    func fireExpiration() {
        expiration?()
    }
}

/// A node that is already running and counts the calls the spike must never
/// make.
@MainActor
private final class FakeProbe: SpikeNodeProbe {
    var canStart = false
    var lastError: String?
    var sampleDelay: Duration = .milliseconds(1)
    private(set) var startCalls = 0
    private(set) var stopCalls = 0
    private(set) var samples = 0

    func sample() async -> SpikeNodeSample {
        samples += 1
        try? await Task.sleep(for: sampleDelay)
        return SpikeNodeSample(
            isInitialized: true, isRunning: true, peers: 3,
            tipNumber: 1_000, tipTimestampMs: Int(Date().timeIntervalSince1970 * 1000),
            minScriptBlock: 995
        )
    }

    func start() async { startCalls += 1 }

    /// Not part of `SpikeNodeProbe`: a spike that learns to stop the node has
    /// to add it to the protocol, and this counter then catches the call.
    func stop() async { stopCalls += 1 }

    func environment() -> SpikeEnvironment {
        SpikeEnvironment(
            lowPower: false, thermal: "nominal", protectedData: true,
            defaultsReadable: true, walletJson: "loaded", network: "testnet"
        )
    }
}

@MainActor
final class BackgroundSpikeTests: XCTestCase {
    private var logURL: URL!

    override func setUp() async throws {
        try await super.setUp()
        logURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.bgspike-\(UUID().uuidString)")
            .appendingPathComponent("bg-spike.jsonl")
    }

    override func tearDown() async throws {
        try? FileManager.default.removeItem(at: logURL.deletingLastPathComponent())
        try await super.tearDown()
    }

    private func spike(_ probe: FakeProbe, window: Duration = .milliseconds(40)) -> BackgroundSpike {
        BackgroundSpike(
            probe: probe, logURL: logURL,
            interval: .milliseconds(2), maxDuration: window,
            processStart: Date().addingTimeInterval(-1)
        )
    }

    private func lines() throws -> [[String: Any]] {
        let text = try String(contentsOf: logURL, encoding: .utf8)
        return try text.split(separator: "\n").map {
            try XCTUnwrap(JSONSerialization.jsonObject(with: Data($0.utf8)) as? [String: Any])
        }
    }

    func testAppendsOneLinePerRun() async throws {
        let probe = FakeProbe()
        await spike(probe).run(task: FakeTaskHandle())
        XCTAssertEqual(try lines().count, 1)
        await spike(probe).run(task: FakeTaskHandle())
        let all = try lines()
        XCTAssertEqual(all.count, 2)

        let expected: Set<String> = [
            "t_launch_ms", "t_init_ms", "t_running_ms", "t_first_peer_ms", "peers_max",
            "t_tip_fresh_ms", "tip_start", "tip_end", "min_script_start", "min_script_end",
            "blocks_per_s", "behind_start", "behind_end", "caught_up", "expired", "cold",
            "low_power", "thermal", "protected_data", "defaults_readable", "wallet_json", "network",
        ]
        XCTAssertTrue(expected.isSubset(of: Set(all[0].keys)), "missing: \(expected.subtracting(all[0].keys))")
        XCTAssertEqual(all[0]["peers_max"] as? Int, 3)
        XCTAssertEqual(all[0]["behind_end"] as? Int, 5)
        XCTAssertEqual(all[0]["caught_up"] as? Bool, true)
        XCTAssertEqual(all[0]["cold"] as? Bool, false)
        XCTAssertEqual(all[0]["expired"] as? Bool, false)
        XCTAssertEqual(all[0]["network"] as? String, "testnet")
    }

    func testNeverStopsNode() async throws {
        let probe = FakeProbe()
        await spike(probe).run(task: FakeTaskHandle())
        XCTAssertEqual(probe.stopCalls, 0)

        let expiring = FakeProbe()
        let handle = FakeTaskHandle()
        let run = Task { await spike(expiring, window: .seconds(5)).run(task: handle) }
        try await waitUntil { handle.hasExpirationHandler && expiring.samples > 0 }
        handle.fireExpiration()
        await run.value
        XCTAssertEqual(expiring.stopCalls, 0)
    }

    func testStartsAColdNodeButOnlyOnce() async throws {
        let probe = ColdProbe()
        await BackgroundSpike(
            probe: probe, logURL: logURL, interval: .milliseconds(2),
            maxDuration: .milliseconds(40), processStart: nil
        ).run(task: FakeTaskHandle())
        XCTAssertEqual(probe.startCalls, 1)
        XCTAssertEqual(try lines().first?["cold"] as? Bool, true)
    }

    func testCompletesExactlyOnceOnSuccess() async throws {
        let handle = FakeTaskHandle()
        await spike(FakeProbe()).run(task: handle)
        XCTAssertEqual(handle.completions, [true])
    }

    func testCompletesOnceOnExpiryThenWorkFinishes() async throws {
        let handle = FakeTaskHandle()
        let probe = FakeProbe()
        let run = Task { await spike(probe, window: .seconds(5)).run(task: handle) }
        try await waitUntil { handle.hasExpirationHandler && probe.samples > 0 }
        handle.fireExpiration()
        await run.value
        // Give a stray second completion every chance to land.
        try await Task.sleep(for: .milliseconds(30))
        XCTAssertEqual(handle.completions, [false])
        let logged = try lines()
        XCTAssertEqual(logged.count, 1)
        XCTAssertEqual(logged.first?["expired"] as? Bool, true)
    }

    private func waitUntil(_ condition: @MainActor () -> Bool) async throws {
        for _ in 0..<400 {
            if condition() { return }
            try await Task.sleep(for: .milliseconds(5))
        }
        XCTFail("condition not reached")
    }
}

/// A node that is initialised but not running until it is started.
@MainActor
private final class ColdProbe: SpikeNodeProbe {
    private(set) var startCalls = 0
    private var running = false
    var lastError: String?
    var canStart: Bool { !running }

    func sample() async -> SpikeNodeSample {
        SpikeNodeSample(isInitialized: true, isRunning: running)
    }

    func start() async {
        startCalls += 1
        running = true
    }

    /// See `FakeProbe.stop()`.
    func stop() async {}

    func environment() -> SpikeEnvironment { SpikeEnvironment() }
}
#endif
