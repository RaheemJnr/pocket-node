import CkbLightClient
import XCTest

@testable import PocketNode

/// A runner whose `start` suspends until the test lets it finish, and which
/// counts how many times the bridge was asked to start.
private actor SuspendedStartRunner: NodeRunner {
    private(set) var startCalls = 0
    /// Every start currently suspended, so a second bridge call is released
    /// too instead of hanging the test.
    private var released: [CheckedContinuation<Void, Never>] = []
    private var rawStatus: UInt8 = 0
    private var startError: Error?

    func initialize(configPath: String, dataDir: String, listener: StatusListener?) async throws {}

    func start() async throws {
        startCalls += 1
        await withCheckedContinuation { released.append($0) }
        if let startError { throw startError }
        rawStatus = 1
    }

    func finishStart(failing error: Error? = nil) {
        startError = error
        let waiting = released
        released = []
        for continuation in waiting { continuation.resume() }
    }

    func isInitialized() async -> Bool { true }
    func stop() async throws {}
    func status() async -> UInt8 { rawStatus }
    func tipHeader() async throws -> String { "{}" }
    func nodeInfo() async throws -> String { "{}" }
}

/// Rust's start is check-then-set: a second call while the first is suspended
/// answers `NotInitialized`, which Node Status then shows as an error. The
/// background handler and the foreground activation can both reach a start, so
/// the service lets one through and has the rest wait for it.
@MainActor
final class LightClientServiceStartTests: XCTestCase {
    private func waitUntil(_ condition: @MainActor () async -> Bool) async throws {
        for _ in 0..<400 {
            if await condition() { return }
            try await Task.sleep(for: .milliseconds(5))
        }
        XCTFail("condition not reached")
    }

    func testConcurrentStartsReachRustOnce() async throws {
        let runner = SuspendedStartRunner()
        let service = LightClientService(network: .testnet, autoStart: false, runner: runner)

        let first = Task { await service.start() }
        try await waitUntil { await runner.startCalls == 1 }
        let second = Task { await service.start() }
        let third = Task { await service.start() }
        // Give the later callers every chance to reach the runner.
        for _ in 0..<20 { await Task.yield() }
        try await Task.sleep(for: .milliseconds(30))

        let callsWhileSuspended = await runner.startCalls
        XCTAssertEqual(callsWhileSuspended, 1, "a start in flight is awaited, not repeated")

        await runner.finishStart()
        await first.value
        await second.value
        await third.value

        let calls = await runner.startCalls
        XCTAssertEqual(calls, 1)
        XCTAssertNil(service.lastError, "no spurious NotInitialized from a second start")
        XCTAssertEqual(service.status, .running)
    }

    func testStartIsNotOfferedWhileOneIsInFlight() async throws {
        let runner = SuspendedStartRunner()
        let service = LightClientService(network: .testnet, autoStart: false, runner: runner)
        await service.refresh()
        XCTAssertTrue(service.controls.canStart, "an initialised node waiting in INIT is startable")

        let start = Task { await service.start() }
        try await waitUntil { await runner.startCalls == 1 }
        XCTAssertFalse(service.controls.canStart, "status has not moved yet, but a start is in flight")

        await runner.finishStart()
        await start.value
        XCTAssertFalse(service.controls.canStart)
    }

    func testAFailedStartCanBeTriedAgain() async throws {
        let runner = SuspendedStartRunner()
        let service = LightClientService(network: .testnet, autoStart: false, runner: runner)
        await service.refresh()

        let failing = Task { await service.start() }
        try await waitUntil { await runner.startCalls == 1 }
        await runner.finishStart(failing: LightClientError.Network(reason: "no peers"))
        await failing.value
        XCTAssertNotNil(service.lastError)
        XCTAssertTrue(service.controls.canStart, "the flag clears when a start ends, whatever its outcome")
    }
}
