import CkbLightClient
import Observation
import XCTest

@testable import PocketNode

/// A runner whose start fails on demand and whose status read can be held, so a
/// test can look at the service between the failure and the refresh after it.
private actor HoldingRunner: NodeRunner {
    private(set) var startCalls = 0
    private var started: [CheckedContinuation<Void, Never>] = []
    private var startError: Error?
    private var holdStatus = false
    private var statusWaiters: [CheckedContinuation<Void, Never>] = []
    private(set) var statusWaiting = 0

    func initialize(configPath: String, dataDir: String, listener: StatusListener?) async throws {}

    func start() async throws {
        startCalls += 1
        await withCheckedContinuation { started.append($0) }
        if let startError { throw startError }
    }

    func finishStart(failing error: Error?) {
        startError = error
        let waiting = started
        started = []
        for continuation in waiting { continuation.resume() }
    }

    func setHold(_ value: Bool) { holdStatus = value }

    func releaseStatus() {
        let waiting = statusWaiters
        statusWaiters = []
        for continuation in waiting { continuation.resume() }
    }

    func isInitialized() async -> Bool { true }
    func stop() async throws {}

    func status() async -> UInt8 {
        if holdStatus {
            statusWaiting += 1
            await withCheckedContinuation { statusWaiters.append($0) }
        }
        return 0
    }

    func tipHeader() async throws -> String { "{}" }
    func nodeInfo() async throws -> String { "{}" }
}

@MainActor
private final class Flag { var fired = false }

/// Node Status's Start button reads `controls.canStart`. After a failed start
/// the only thing that changes is the in-flight flag, so it has to be observed
/// or the button stays disabled.
@MainActor
final class LightClientServiceObservationTests: XCTestCase {
    private func waitUntil(_ condition: @MainActor () async -> Bool) async throws {
        for _ in 0..<600 {
            if await condition() { return }
            try await Task.sleep(for: .milliseconds(5))
        }
        XCTFail("condition not reached")
    }

    func testCanStartFlipAfterAFailedStartIsObserved() async throws {
        let runner = HoldingRunner()
        let service = LightClientService(network: .testnet, autoStart: false, runner: runner)
        await service.refresh()
        let start = Task { await service.start() }
        try await waitUntil { await runner.startCalls == 1 }
        await runner.setHold(true)
        await runner.finishStart(failing: LightClientError.Network(reason: "no peers"))
        // The failure has landed and the refresh after it is suspended: the view
        // re-renders now, with the start still in flight.
        try await waitUntil { await runner.statusWaiting == 1 }
        let flag = Flag()
        let seenCanStart = withObservationTracking { service.controls.canStart } onChange: {
            Task { @MainActor in flag.fired = true }
        }
        await runner.setHold(false)
        await runner.releaseStatus()
        await start.value
        try await Task.sleep(for: .milliseconds(50))

        XCTAssertFalse(seenCanStart)
        XCTAssertTrue(service.controls.canStart)
        XCTAssertTrue(flag.fired, "the Start button must be told it can be enabled again")
    }
}
