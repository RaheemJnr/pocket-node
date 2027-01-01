import CkbLightClient
import Foundation
import Network
import os
@preconcurrency import PocketNodeCore

/// Lifecycle state reported by the Rust light client.
enum NodeStatus: UInt8 {
    case initializing = 0
    case running = 1
    case stopped = 2

    var label: String {
        switch self {
        case .initializing: return String(localized: "node.status.initializing", defaultValue: "Init", comment: "Node status: the light client is starting")
        case .running: return String(localized: "node.status.running", defaultValue: "Running", comment: "Node status")
        case .stopped: return String(localized: "node.status.stopped", defaultValue: "Stopped", comment: "Node status")
        }
    }
}

/// Enable/disable rules for the Node Status lifecycle buttons.
///
/// A plain value rather than logic inside the view, so the rules can be
/// exercised offline — in particular the one that is easy to get wrong:
/// stopping is terminal, so Start must stay disabled afterwards (#487).
struct NodeControls: Equatable {
    let status: NodeStatus
    let isInitialized: Bool
    /// A start is already in flight (see ``LightClientService/start()``).
    /// `status` only moves on the next refresh, so without this a second
    /// caller would see a startable node and call the bridge again.
    let isStarting: Bool

    init(status: NodeStatus, isInitialized: Bool, isStarting: Bool = false) {
        self.status = status
        self.isInitialized = isInitialized
        self.isStarting = isStarting
    }

    /// Startable only from the resting INIT state, and only while no start is
    /// in flight. `.stopped` is a dead end: the Rust globals live in
    /// `OnceLock`s that stop cannot clear, so the bridge would answer
    /// `Stopped` and the node would never come back.
    var canStart: Bool {
        isInitialized && status == .initializing && !isStarting
    }

    /// Only a running node has anything to shut down.
    var canStop: Bool {
        status == .running
    }

    /// Whether to tell the user that Start is not coming back this launch.
    var showsRelaunchNotice: Bool {
        status == .stopped
    }
}

/// Runs an actor's jobs on a dedicated serial `DispatchQueue`.
///
/// A plain actor runs on the cooperative thread pool, which is sized to the
/// core count and assumes its jobs never block. The UniFFI lifecycle calls do
/// block - `initLightClient` opens the store and brings the P2P service up,
/// `stopLightClient` drains the network for up to two seconds - so leaving them
/// on the pool takes a core away from every other task in the process for the
/// duration. A private queue gives them a thread of their own to block.
private final class SerialQueueExecutor: SerialExecutor {
    // i18n-allow: a dispatch queue label
    private let queue = DispatchQueue(label: "com.rjnr.pocketnode.lightclient")

    func enqueue(_ job: consuming ExecutorJob) {
        let job = UnownedJob(job)
        let executor = asUnownedSerialExecutor()
        queue.async { job.runSynchronously(on: executor) }
    }

    func asUnownedSerialExecutor() -> UnownedSerialExecutor {
        UnownedSerialExecutor(ordinary: self)
    }
}

/// The UniFFI lifecycle calls, as the service uses them. A seam so a test can
/// put a start that suspends behind it; the app always uses ``LightClientRunner``.
protocol NodeRunner: Sendable {
    func initialize(configPath: String, dataDir: String, listener: StatusListener?) async throws
    func start() async throws
    func isInitialized() async -> Bool
    func stop() async throws
    func status() async -> UInt8
    func tipHeader() async throws -> String
    func nodeInfo() async throws -> String
}

/// Serializes every UniFFI call off the main actor, onto the private queue
/// above: `initLightClient` and `startLightClient` block while the P2P service
/// comes up, so none of them may run on the main actor.
actor LightClientRunner: NodeRunner {
    private let executor = SerialQueueExecutor()

    nonisolated var unownedExecutor: UnownedSerialExecutor {
        executor.asUnownedSerialExecutor()
    }

    func initialize(configPath: String, dataDir: String, listener: StatusListener?) throws {
        try initLightClient(configPath: configPath, dataDir: dataDir, listener: listener)
    }

    func start() throws { try startLightClient() }
    func isInitialized() -> Bool { CkbLightClient.isInitialized() }
    func stop() throws { try stopLightClient() }
    func status() -> UInt8 { getStatus() }
    func tipHeader() throws -> String { try getTipHeader() }
    func nodeInfo() throws -> String { try localNodeInfo() }
}

/// Bridges `StatusListener` callbacks, which arrive on a Rust thread, back onto
/// the main actor.
private final class StatusRelay: StatusListener {
    private let handler: @Sendable (UInt8) -> Void

    init(handler: @escaping @Sendable (UInt8) -> Void) {
        self.handler = handler
    }

    func onStatus(status: UInt8) {
        handler(status)
    }
}

/// Owns the embedded CKB light client. Which network it points at comes from
/// `NetworkPreferences` (read once, at construction, by `AppContainer`); both
/// `mainnet.toml` and `testnet.toml` are bundled.
@MainActor
@Observable
final class LightClientService {
    private(set) var status: NodeStatus = .initializing
    /// `status == .initializing` is ambiguous on its own: it covers both "init
    /// has not finished" and "initialized, waiting for Start".
    private(set) var isInitialized = false
    private(set) var tipNumber: Int = 0
    private(set) var tipHash: String = ""
    private(set) var peerCount: Int = 0
    private(set) var lastError: String?

    /// What the peer reads add up to (#657). Written only when it changes, so
    /// a poll that found nothing new redraws nothing.
    private(set) var connection = PeerOutage.Connection.unknown

    /// No peers: the balance is the last known one and a send cannot reach the
    /// network.
    var isOffline: Bool { connection == .offline }

    /// No peer yet, too early to call it offline.
    var isFindingPeers: Bool { connection == .findingPeers }

    @ObservationIgnored private var outage: PeerOutage
    @ObservationIgnored private let pathMonitor = NWPathMonitor()
    @ObservationIgnored private var isBackgrounded = false
    @ObservationIgnored private var hasBeenActive = false
    /// Moves on every trip to the background and back. A peer read that began
    /// before the move describes sockets iOS may have killed since.
    @ObservationIgnored private var activation = 0

    static let peerPollInterval = Duration.seconds(5)

    private let network: NetworkType
    private let runner: any NodeRunner

    /// The one start in flight, if any. A second `start()` awaits it instead
    /// of calling the bridge again: Rust's start is check-then-set, so a
    /// second call while the first is suspended answers `NotInitialized`,
    /// which would then show on Node Status as a spurious error.
    @ObservationIgnored private var startTask: Task<Void, Never>?

    /// Whether a start is in flight. Observed, unlike `startTask`: `controls.canStart` reads it,
    /// so the Start button re-enables when a failed start ends (no other state moves then).
    private(set) var isStarting = false
    private let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "LightClientService")

    /// `autoStart` is off under XCTest: the unit tests run inside the app host,
    /// and a node spinning up in the background would race their assertions and
    /// leave a store behind.
    init(
        network: NetworkType,
        autoStart: Bool = !ProcessInfo.processInfo.isRunningTests,
        runner: any NodeRunner = LightClientRunner(),
        now: @escaping () -> ContinuousClock.Instant = { ContinuousClock.now }
    ) {
        self.network = network
        self.runner = runner
        self.outage = PeerOutage(now: now)
        guard autoStart else { return }
        watchNetwork()
        Task { await bootstrap() }
    }

    /// Refreshes `<network>.toml` from the bundle and hands its directory to
    /// the light client as the data directory.
    ///
    /// Initialises only. What moves the node on to running is sync activation:
    /// `SyncService.waitForNode` starts it, because a wallet cannot ask its
    /// owner to go and find the Start button on Node Status before their
    /// balance will sync. `NodeControls.canStart` still gates it, so a node
    /// that has been stopped stays stopped for the rest of the launch.
    private func bootstrap() async {
        do {
            let dataDir = try Self.prepareDataDirectory(network: network.configName)
            let configPath = try Self.installConfig(named: network.configName, into: dataDir)
            let relay = StatusRelay { [weak self] raw in
                Task { @MainActor in self?.apply(rawStatus: raw) }
            }
            logger.info("initLightClient dataDir=\(dataDir.path, privacy: .public)")
            try await runner.initialize(
                configPath: configPath.path,
                dataDir: dataDir.path,
                listener: relay
            )
            lastError = nil
            logger.info("light client initialized")
        } catch {
            report(error)
        }
        await refresh()
    }

    /// Lifecycle button state for the Node Status screen.
    var controls: NodeControls {
        NodeControls(status: status, isInitialized: isInitialized, isStarting: isStarting)
    }

    /// Re-runs init after a failed bootstrap. The Rust side publishes its globals
    /// only once init fully succeeds, so retrying after a failure is clean.
    func retryInit() async {
        guard !isInitialized else { return }
        lastError = nil
        await bootstrap()
    }

    /// Starts the node. Concurrent callers share one start: the first calls
    /// the bridge, the rest wait for it and return when it has finished.
    func start() async {
        if let startTask {
            await startTask.value
            return
        }
        let task = Task { @MainActor [self] in
            do {
                try await runner.start()
                lastError = nil
                logger.info("light client started")
            } catch {
                report(error)
            }
            await refresh()
            startTask = nil
            isStarting = false
        }
        startTask = task
        isStarting = true
        await task.value
    }

    /// Shuts the node down for the rest of this launch. The bridge cannot
    /// restart it in-process, so `controls.canStart` stays false afterwards and
    /// the screen says so.
    func stop() async {
        do {
            try await runner.stop()
            lastError = nil
            logger.info("light client stopped; it stays stopped until relaunch")
        } catch {
            report(error)
        }
        await refresh()
    }

    /// Pulls status, tip header and peer count. The chain queries reject
    /// anything but the running state, so they are skipped before the node is
    /// started and again once it is stopped — otherwise the 5s poll on Node
    /// Status would log a `NotInitialized` failure every tick after a stop.
    /// Individual failures while running are transient and leave the affected
    /// field at its last value. The tip height and hash update together or
    /// not at all, since the restore-hint export reads them straight off this
    /// service and a mismatched pair would export a height paired with an
    /// older hash (#567).
    func refresh() async {
        apply(rawStatus: await runner.status())
        isInitialized = await runner.isInitialized()

        if status == .stopped {
            outage.recordStopped()
            publishConnection()
        }
        guard status == .running else { return }

        do {
            let json = try await runner.tipHeader()
            if let tip = Self.parseTip(json) {
                tipNumber = tip.number
                tipHash = tip.hash
            } else {
                logger.debug("tip header parsed only partially; keeping the previous tip")
            }
        } catch {
            logger.debug("tip header unavailable: \(error.localizedDescription, privacy: .public)")
        }

        do {
            let readDuring = activation
            let json = try await runner.nodeInfo()
            if let info = Self.decode(json),
               let connections = (info["connections"] as? String).flatMap(Hex.parse) {
                peerCount = connections
                // A background catch-up's reads are not about what the user
                // is looking at, and neither is a read from before the return.
                if !isBackgrounded, readDuring == activation {
                    outage.record(peerCount: connections)
                    publishConnection()
                }
            }
        } catch {
            logger.debug("node info unavailable: \(error.localizedDescription, privacy: .public)")
        }
    }

    /// Refreshes every ``peerPollInterval`` until cancelled. Home and Send run
    /// it while they are visible.
    func pollPeers() async {
        while !Task.isCancelled {
            await refresh()
            do {
                try await Task.sleep(for: Self.peerPollInterval)
            } catch {
                return
            }
        }
    }

    func enteredBackground() {
        isBackgrounded = true
        activation += 1
    }

    /// The app is active. Only a return from the background (or the first
    /// activation of this launch) restarts the peer grace: `.inactive` on its
    /// own never suspends the app. A stopped node stays offline: it cannot
    /// find a peer before the app is relaunched.
    func becameActive() {
        guard isBackgrounded || !hasBeenActive else { return }
        isBackgrounded = false
        hasBeenActive = true
        activation += 1
        guard status != .stopped else { return }
        outage.restartGrace()
        publishConnection()
    }

    /// iOS reports a lost network at once, long before the peer count drops.
    private func watchNetwork() {
        pathMonitor.pathUpdateHandler = { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                // The newest path, so two quick changes cannot land in the wrong order.
                self.networkChanged(isAvailable: self.pathMonitor.currentPath.status != .unsatisfied)
            }
        }
        // i18n-allow: a dispatch queue label
        pathMonitor.start(queue: DispatchQueue(label: "com.rjnr.pocketnode.network"))
    }

    func networkChanged(isAvailable: Bool) {
        outage.record(hasNetwork: isAvailable)
        if status == .stopped { outage.recordStopped() }
        publishConnection()
    }

    private func publishConnection() {
        if connection != outage.connection { connection = outage.connection }
    }

    private func apply(rawStatus: UInt8) {
        status = NodeStatus(rawValue: rawStatus) ?? .initializing
    }

    private func report(_ error: Error) {
        let message = Self.describe(error)
        lastError = message
        logger.error("\(message, privacy: .public)")
    }

    // MARK: - Helpers

    /// Turns a `LightClientError` into something worth showing a user.
    static func describe(_ error: Error) -> String {
        guard let error = error as? LightClientError else {
            let detail = error.localizedDescription
            return String(localized: "node.error.unexpected", defaultValue: "Unexpected error: \(detail)", comment: "Light client error with no known cause. The argument is a technical reason in English")
        }
        switch error {
        case .NotInitialized: return String(localized: "node.error.not_initialized", defaultValue: "The node is not initialized yet.", comment: "Light client error")
        case .AlreadyInitialized: return String(localized: "node.error.already_initialized", defaultValue: "The node is already initialized.", comment: "Light client error")
        case .Stopped: return String(localized: "node.error.stopped", defaultValue: "The node was stopped. Relaunch the app to start it again.", comment: "Light client error")
        case let .Config(reason): return String(localized: "node.error.config", defaultValue: "Configuration error: \(reason)", comment: "Light client error. The argument is a technical reason in English")
        case let .Storage(reason): return String(localized: "node.error.storage", defaultValue: "Storage error: \(reason)", comment: "Light client error. The argument is a technical reason in English")
        case let .Network(reason): return String(localized: "node.error.network", defaultValue: "Network error: \(reason)", comment: "Light client error. The argument is a technical reason in English")
        case let .NotFound(reason): return String(localized: "node.error.not_found", defaultValue: "Not found: \(reason)", comment: "Light client error. The argument is a technical reason in English")
        case let .Internal(reason): return String(localized: "node.error.internal", defaultValue: "Internal error: \(reason)", comment: "Light client error. The argument is a technical reason in English")
        }
    }

    private nonisolated static func decode(_ json: String) -> [String: Any]? {
        guard let data = json.data(using: .utf8) else { return nil }
        return (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    }

    /// A tip height paired with the hash of that same block. `refresh()` and
    /// the restore-hint export both go through `parseTip` so the two fields
    /// can never come from two different `getTipHeader` reads (#567).
    struct TipReading: Equatable {
        let number: Int
        let hash: String
    }

    /// Parses `number` and `hash` out of one `getTipHeader` response. Returns
    /// `nil` unless both parse, rather than handing back one freshly parsed
    /// field next to whatever the caller already had for the other.
    nonisolated static func parseTip(_ json: String) -> TipReading? {
        guard let header = decode(json),
              let number = (header["number"] as? String).flatMap(Hex.parse),
              let hash = header["hash"] as? String else { return nil }
        return TipReading(number: number, hash: hash)
    }

    /// `Application Support/PocketNode/<network>`, beside the wallet's
    /// `wallet.json`. The folder name is `AppDirectories`' to own: this used to
    /// spell it `pocketnode`, which collides with the wallet store's spelling on
    /// the simulator's case-insensitive volume and kept the node from starting
    /// at all.
    private static func prepareDataDirectory(network: String) throws -> URL {
        try AppDirectories.dataDirectory(network: network)
    }

    /// Rewrites the on-disk config from the bundle on every init, so an app
    /// update that changes bootnodes actually takes effect. The config is not
    /// user-editable, and `store.db`/`network/` alongside it are left untouched.
    /// Android does the same in `GatewayRepository.initializeNode`.
    private static func installConfig(named network: String, into dataDir: URL) throws -> URL {
        guard let source = Bundle.main.url(forResource: network, withExtension: "toml") else {
            // i18n-allow: a technical reason, shown only inside node.error.config
            throw LightClientError.Config(reason: "\(network).toml missing from the app bundle")
        }
        let destination = dataDir.appendingPathComponent("\(network).toml")
        var config = try Data(contentsOf: source)
        #if DEBUG
        if AppDirectories.isOfflineForTesting {
            config = Data(
                String(decoding: config, as: UTF8.self)
                    .replacing(/bootnodes = \[[^\]]*\]/, with: "bootnodes = []")
                    .utf8
            )
        }
        #endif
        try config.write(to: destination, options: .atomic)
        return destination
    }
}

extension ProcessInfo {
    var isRunningTests: Bool {
        environment["XCTestConfigurationFilePath"] != nil
    }
}

private extension NetworkType {
    /// Matches the bundled `<name>.toml` resource and the `data/<name>/`
    /// directory layout (Android's `GatewayRepository` uses the same
    /// lowercased-name convention for its `data/mainnet` / `data/testnet`).
    var configName: String { name.lowercased() }
}
