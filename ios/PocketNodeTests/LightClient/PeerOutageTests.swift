import CkbLightClient
import XCTest

@testable import PocketNode

/// A monotonic clock the test moves by hand.
final class FakeMonotonicClock {
    private(set) var now = ContinuousClock.now
    func advance(_ seconds: Int) { now = now.advanced(by: .seconds(seconds)) }
}

/// A running node whose peer count the test sets, and whose peer read can fail.
actor PeerCountRunner: NodeRunner {
    private var peers = 0
    private var failing = false
    private var rawStatus: UInt8 = 1
    private var holding = false
    private var held: CheckedContinuation<Void, Never>?
    private var heldArrived: CheckedContinuation<Void, Never>?

    func set(peers: Int) { self.peers = peers; failing = false }
    func failPeerReads() { failing = true }
    func set(status: UInt8) { rawStatus = status }

    /// The next peer read takes its count, then waits for `releasePeerRead`.
    func holdNextPeerRead() { holding = true }
    func waitForHeldPeerRead() async {
        guard held == nil else { return }
        await withCheckedContinuation { heldArrived = $0 }
    }
    func releasePeerRead() {
        held?.resume()
        held = nil
    }

    func initialize(configPath: String, dataDir: String, listener: StatusListener?) async throws {}
    func start() async throws {}
    func isInitialized() async -> Bool { true }
    func stop() async throws {}
    func status() async -> UInt8 { rawStatus }
    func tipHeader() async throws -> String { "{}" }
    func nodeInfo() async throws -> String {
        if failing { throw LightClientError.Network(reason: "unreadable") }
        let count = peers
        if holding {
            holding = false
            await withCheckedContinuation {
                held = $0
                heldArrived?.resume()
                heldArrived = nil
            }
        }
        return "{\"connections\":\"0x\(String(count, radix: 16))\"}"
    }
}

/// Offline is only claimed on a peer count that was read, and not before the
/// node has had time to find a peer (#657).
final class PeerOutageTests: XCTestCase {
    fileprivate let clock = FakeMonotonicClock()

    fileprivate func makeOutage() -> PeerOutage {
        PeerOutage(now: { [clock] in clock.now })
    }

    func testNothingReadSaysNothing() {
        XCTAssertEqual(makeOutage().connection, .unknown)
    }

    func testZeroBeforeAnyPeerIsOfflineOnlyAfterTheGrace() {
        var outage = makeOutage()
        outage.record(peerCount: 0)
        XCTAssertEqual(outage.connection, .findingPeers)
        clock.advance(19)
        outage.record(peerCount: 0)
        XCTAssertEqual(outage.connection, .findingPeers)
        clock.advance(1)
        outage.record(peerCount: 0)
        XCTAssertEqual(outage.connection, .offline)
    }

    func testLosingEveryPeerIsOfflineAtOnce() {
        var outage = makeOutage()
        outage.record(peerCount: 3)
        XCTAssertEqual(outage.connection, .connected)
        outage.record(peerCount: 0)
        XCTAssertEqual(outage.connection, .offline)
    }

    func testRestartingTheGraceGivesZeroAnotherTwentySeconds() {
        var outage = makeOutage()
        outage.record(peerCount: 3)
        outage.record(peerCount: 0)
        clock.advance(600)

        outage.restartGrace()
        XCTAssertEqual(outage.connection, .findingPeers)
        outage.record(peerCount: 0)
        XCTAssertEqual(outage.connection, .findingPeers)
        clock.advance(20)
        outage.record(peerCount: 0)
        XCTAssertEqual(outage.connection, .offline)
    }
}

extension PeerOutageTests {
    /// The light client still counts dead peers for a while.
    func testNoNetworkIsOfflineAtOnceWhateverThePeerCountSays() {
        var outage = makeOutage()
        outage.record(peerCount: 3)
        outage.record(hasNetwork: false)
        XCTAssertEqual(outage.connection, .offline)
        outage.record(peerCount: 3)
        XCTAssertEqual(outage.connection, .offline)
    }

    func testTheNetworkComingBackStartsTheGraceAgain() {
        var outage = makeOutage()
        outage.record(peerCount: 3)
        outage.record(hasNetwork: false)
        clock.advance(600)
        outage.record(hasNetwork: true)
        XCTAssertEqual(outage.connection, .findingPeers)
        outage.record(peerCount: 0)
        XCTAssertEqual(outage.connection, .findingPeers)
        clock.advance(20)
        outage.record(peerCount: 0)
        XCTAssertEqual(outage.connection, .offline)
    }

    /// iOS reports the path once at launch too, which changes nothing.
    func testANetworkThatWasThereAllAlongSaysNothing() {
        var outage = makeOutage()
        outage.record(hasNetwork: true)
        XCTAssertEqual(outage.connection, .unknown)
        outage.record(peerCount: 3)
        outage.record(hasNetwork: true)
        XCTAssertEqual(outage.connection, .connected)
    }

    func testRestartingTheGraceWithoutANetworkStaysOffline() {
        var outage = makeOutage()
        outage.record(hasNetwork: false)
        outage.restartGrace()
        XCTAssertEqual(outage.connection, .offline)
    }
}

/// The same rules as the service feeds them from the node.
@MainActor
final class LightClientServicePeerTests: XCTestCase {
    private let clock = FakeMonotonicClock()
    private let runner = PeerCountRunner()

    private func makeService() -> LightClientService {
        LightClientService(network: .testnet, autoStart: false, runner: runner, now: { [clock] in clock.now })
    }

    func testAFailedPeerReadKeepsTheLastAnswer() async {
        let service = makeService()
        await runner.set(peers: 2)
        await service.refresh()
        await runner.failPeerReads()

        await service.refresh()

        XCTAssertEqual(service.connection, .connected)
    }

    func testANodeThatIsNotRunningFeedsNothing() async {
        let service = makeService()
        await runner.set(status: 0)

        await service.refresh()

        XCTAssertEqual(service.connection, .unknown)
    }

    func testAStoppedNodeIsOffline() async {
        let service = makeService()
        await runner.set(peers: 2)
        await service.refresh()
        await runner.set(status: 2)

        await service.refresh()

        XCTAssertTrue(service.isOffline)
    }

    func testComingBackFromTheBackgroundRestartsTheGrace() async {
        let service = makeService()
        service.becameActive()
        await runner.set(peers: 2)
        await service.refresh()
        service.enteredBackground()
        await runner.set(peers: 0)
        await service.refresh()
        XCTAssertEqual(service.connection, .connected, "background reads do not count")

        service.becameActive()
        await service.refresh()

        XCTAssertTrue(service.isFindingPeers)
        XCTAssertFalse(service.isOffline)
    }

    /// Its count is from before the app was suspended, so taking it would end
    /// the grace and the next 0 would say offline at once.
    func testAPeerReadFromBeforeTheBackgroundIsDroppedAfterTheReturn() async {
        let service = makeService()
        service.becameActive()
        await runner.set(peers: 2)
        await runner.holdNextPeerRead()
        let slowRead = Task { await service.refresh() }
        await runner.waitForHeldPeerRead()

        service.enteredBackground()
        service.becameActive()
        await runner.releasePeerRead()
        await slowRead.value
        await runner.set(peers: 0)
        await service.refresh()

        XCTAssertTrue(service.isFindingPeers)
        XCTAssertFalse(service.isOffline)
    }

    func testALostNetworkIsOfflineWithoutWaitingForAPeerRead() async {
        let service = makeService()
        await runner.set(peers: 2)
        await service.refresh()

        service.networkChanged(isAvailable: false)
        XCTAssertTrue(service.isOffline)
        await service.refresh()
        XCTAssertTrue(service.isOffline, "the node still counts dead peers")

        service.networkChanged(isAvailable: true)
        XCTAssertTrue(service.isFindingPeers)
        await service.refresh()
        XCTAssertEqual(service.connection, .connected)
    }

    func testAStoppedNodeStaysOfflineWhenTheNetworkComesBack() async {
        let service = makeService()
        await runner.set(status: 2)
        await service.refresh()
        service.networkChanged(isAvailable: false)
        service.networkChanged(isAvailable: true)
        XCTAssertTrue(service.isOffline)
    }

    func testAStoppedNodeStaysOfflineAfterTheReturn() async {
        let service = makeService()
        service.becameActive()
        await runner.set(status: 2)
        await service.refresh()
        service.enteredBackground()

        service.becameActive()

        XCTAssertTrue(service.isOffline)
    }

    /// `.inactive` and back reaches `becameActive` with no background between.
    func testBecomingActiveAgainWithoutABackgroundKeepsTheOutage() async {
        let service = makeService()
        service.becameActive()
        await runner.set(peers: 2)
        await service.refresh()
        await runner.set(peers: 0)
        await service.refresh()

        service.becameActive()
        await service.refresh()

        XCTAssertTrue(service.isOffline)
    }
}
