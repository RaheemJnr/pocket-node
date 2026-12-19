#if DEBUG
import BackgroundTasks
import Foundation
@preconcurrency import PocketNodeCore
import UIKit

/// One reading of the node, taken by the sampler.
struct SpikeNodeSample: Equatable {
    var isInitialized = false
    var isRunning = false
    var peers = 0
    var tipNumber: Int?
    /// Tip header timestamp, milliseconds since the epoch.
    var tipTimestampMs: Int?
    /// The lowest block any registered script has synced to; nil with none.
    var minScriptBlock: Int?
}

/// What the machine looked like when the handler started.
struct SpikeEnvironment: Equatable {
    var lowPower = false
    var thermal = "nominal"
    var protectedData = false
    var defaultsReadable = false
    var walletJson = "unknown"
    var network = "unknown"
}

/// The node, as the spike sees it. Deliberately has no stop or shutdown: the
/// spike measures, and a node taken down in the background stays down for the
/// rest of the process (the bridge cannot restart it).
@MainActor
protocol SpikeNodeProbe: AnyObject {
    func sample() async -> SpikeNodeSample
    /// True when the node can be started right now.
    var canStart: Bool { get }
    /// Starts the node through the app's own start path.
    func start() async
    /// The node's last reported error, read at the end of a run. A start that
    /// raced the foreground's own start can leave the spurious "not
    /// initialized yet" here; the run records it instead of hiding it.
    var lastError: String? { get }
    func environment() -> SpikeEnvironment
}

/// Measures how far the light client gets inside one background refresh
/// window, and appends one JSON line per run to `bg-spike.jsonl`.
///
/// Debug builds only. It may start the node (the same way the app does) but it
/// never takes it down, and it completes the system task exactly once on every
/// path: normal end, expiry, or an early exit.
@MainActor
final class BackgroundSpike {
    private let probe: any SpikeNodeProbe
    private let logURL: URL
    private let interval: Duration
    private let maxDuration: Duration
    private let processStart: Date?
    private let now: () -> Date

    /// Fresh means the tip header is at most this old.
    nonisolated static let freshTipSeconds = 600
    /// A script this close to the tip counts as caught up (SyncEngine's tolerance).
    nonisolated static let caughtUpTolerance = 10

    private var finished = false
    private var completionCount = 0
    private var live = Measurement(env: SpikeEnvironment())
    private var entry = ContinuousClock.now

    init(
        probe: any SpikeNodeProbe,
        logURL: URL,
        interval: Duration = .milliseconds(500),
        maxDuration: Duration = .seconds(25),
        processStart: Date? = BackgroundSpike.processStartTime(),
        now: @escaping () -> Date = { Date() }
    ) {
        self.probe = probe
        self.logURL = logURL
        self.interval = interval
        self.maxDuration = maxDuration
        self.processStart = processStart
        self.now = now
    }

    /// How many times the system task was completed. Tests read it.
    var completions: Int { completionCount }

    // MARK: - Run

    /// Samples the node until the window ends or the task expires, then logs
    /// and completes.
    func run(task: any BackgroundTaskHandle) async {
        entry = ContinuousClock.now
        let entryWall = now()
        live = Measurement(env: probe.environment())
        live.tLaunchMs = processStart.map { Int(entryWall.timeIntervalSince($0) * 1000) }

        task.setExpirationHandler { [weak self] in
            Task { @MainActor in self?.expire(task: task) }
        }

        var startRequested = false
        var first = true

        while !finished, ContinuousClock.now - entry < maxDuration {
            let sample = await probe.sample()
            if finished { break }
            if first {
                live.cold = !sample.isRunning
                first = false
            }
            live.absorb(sample, atMs: Self.ms(ContinuousClock.now - entry), wallNow: now())

            if !sample.isRunning, probe.canStart, !startRequested {
                startRequested = true
                let probe = self.probe
                Task { @MainActor in await probe.start() }
            }
            try? await Task.sleep(for: interval)
        }
        finish(task: task, expired: false)
    }

    // MARK: - Expiry and completion

    private func expire(task: any BackgroundTaskHandle) {
        finish(task: task, expired: true)
    }

    /// Writes the log line and completes the system task, once. Every path
    /// ends here, so a late second caller (expiry then the loop, or the other
    /// way round) finds `finished` set and does nothing.
    private func finish(task: any BackgroundTaskHandle, expired: Bool) {
        guard !finished else { return }
        finished = true
        live.expired = expired
        live.startError = probe.lastError
        live.tEndMs = Self.ms(ContinuousClock.now - entry)
        Self.append(line: live.jsonLine(), to: logURL)
        completionCount += 1
        task.setTaskCompleted(success: !expired)
    }

    // MARK: - Measurement

    struct Measurement {
        var env: SpikeEnvironment
        var tLaunchMs: Int?
        var tInitMs: Int?
        var tRunningMs: Int?
        var tFirstPeerMs: Int?
        var tTipFreshMs: Int?
        var peersMax = 0
        var tipStart: Int?
        var tipEnd: Int?
        var minScriptStart: Int?
        var minScriptEnd: Int?
        var cold = false
        var expired = false
        var startError: String?
        var tEndMs: Int?

        mutating func absorb(_ s: SpikeNodeSample, atMs t: Int, wallNow: Date) {
            if s.isInitialized, tInitMs == nil { tInitMs = t }
            if s.isRunning, tRunningMs == nil { tRunningMs = t }
            if s.peers > 0, tFirstPeerMs == nil { tFirstPeerMs = t }
            peersMax = max(peersMax, s.peers)
            if let tip = s.tipNumber, tip > 0 {
                if tipStart == nil { tipStart = tip }
                tipEnd = tip
            }
            if let ts = s.tipTimestampMs, tTipFreshMs == nil {
                let ageSeconds = Int(wallNow.timeIntervalSince1970) - ts / 1000
                if ageSeconds <= BackgroundSpike.freshTipSeconds { tTipFreshMs = t }
            }
            if let block = s.minScriptBlock {
                if minScriptStart == nil { minScriptStart = block }
                minScriptEnd = block
            }
        }

        var behindStart: Int? {
            guard let tip = tipStart, let block = minScriptStart else { return nil }
            return tip - block
        }

        var behindEnd: Int? {
            guard let tip = tipEnd, let block = minScriptEnd else { return nil }
            return tip - block
        }

        var caughtUp: Bool {
            guard let behind = behindEnd else { return false }
            return behind <= BackgroundSpike.caughtUpTolerance
        }

        /// Blocks the slowest script advanced per second, from the moment the
        /// tip was fresh to the end of the run.
        var blocksPerSecond: Double? {
            guard let fresh = tTipFreshMs, let end = tEndMs, end > fresh,
                  let a = minScriptStart, let b = minScriptEnd else { return nil }
            return Double(b - a) / (Double(end - fresh) / 1000)
        }

        func jsonLine() -> String {
            func v(_ x: Int?) -> Any { x ?? NSNull() }
            let object: [String: Any] = [
                "ts": ISO8601DateFormatter().string(from: Date()),
                "t_launch_ms": v(tLaunchMs),
                "t_init_ms": v(tInitMs),
                "t_running_ms": v(tRunningMs),
                "t_first_peer_ms": v(tFirstPeerMs),
                "peers_max": peersMax,
                "t_tip_fresh_ms": v(tTipFreshMs),
                "tip_start": v(tipStart),
                "tip_end": v(tipEnd),
                "min_script_start": v(minScriptStart),
                "min_script_end": v(minScriptEnd),
                "blocks_per_s": blocksPerSecond ?? NSNull(),
                "behind_start": v(behindStart),
                "behind_end": v(behindEnd),
                "caught_up": caughtUp,
                "expired": expired,
                "cold": cold,
                "low_power": env.lowPower,
                "thermal": env.thermal,
                "protected_data": env.protectedData,
                "defaults_readable": env.defaultsReadable,
                "wallet_json": env.walletJson,
                "network": env.network,
                "t_end_ms": v(tEndMs),
                "start_error": startError ?? NSNull(),
            ]
            let data = (try? JSONSerialization.data(withJSONObject: object, options: [.sortedKeys])) ?? Data("{}".utf8)
            return String(decoding: data, as: UTF8.self)
        }
    }

    // MARK: - Helpers

    private static func ms(_ d: Duration) -> Int {
        let c = d.components
        return Int(c.seconds) * 1000 + Int(c.attoseconds / 1_000_000_000_000_000)
    }

    /// Appends one line, creating the file and its folder on first use.
    static func append(line: String, to url: URL) {
        try? FileManager.default.createDirectory(
            at: url.deletingLastPathComponent(), withIntermediateDirectories: true
        )
        let data = Data((line + "\n").utf8)
        if let handle = try? FileHandle(forWritingTo: url) {
            defer { try? handle.close() }
            _ = try? handle.seekToEnd()
            try? handle.write(contentsOf: data)
        } else {
            try? data.write(to: url, options: .atomic)
        }
    }

    /// The file the spike appends to.
    static var defaultLogURL: URL {
        AppDirectories.url().appendingPathComponent("bg-spike.jsonl")
    }

    /// The last `count` lines of the log, oldest first.
    static func lastLines(_ count: Int = 20, at url: URL = BackgroundSpike.defaultLogURL) -> [String] {
        guard let text = try? String(contentsOf: url, encoding: .utf8) else { return [] }
        return Array(text.split(separator: "\n").suffix(count).map(String.init))
    }

    /// When this process started, from the kernel's process table.
    nonisolated static func processStartTime() -> Date? {
        var info = kinfo_proc()
        var size = MemoryLayout<kinfo_proc>.stride
        var mib: [Int32] = [CTL_KERN, KERN_PROC, KERN_PROC_PID, getpid()]
        guard sysctl(&mib, UInt32(mib.count), &info, &size, nil, 0) == 0 else { return nil }
        let t = info.kp_proc.p_un.__p_starttime
        return Date(timeIntervalSince1970: TimeInterval(t.tv_sec) + TimeInterval(t.tv_usec) / 1_000_000)
    }
}

// MARK: - The real probe

/// Reads the real node through the app's own services.
@MainActor
final class LiveSpikeNodeProbe: SpikeNodeProbe {
    private let container: AppContainer

    init(container: AppContainer) {
        self.container = container
    }

    var canStart: Bool { container.lightClient.controls.canStart }
    var lastError: String? { container.lightClient.lastError }

    func start() async {
        await container.lightClient.start()
    }

    func sample() async -> SpikeNodeSample {
        let service = container.lightClient
        await service.refresh()
        var s = SpikeNodeSample()
        s.isInitialized = service.isInitialized
        s.isRunning = service.status == .running
        s.peers = service.peerCount
        guard s.isRunning else { return s }
        // The same two blocking reads `SyncEngine.readChainSyncState` makes
        // (tip header, registered scripts), taken off the main actor.
        let box = ApiBox(api: container.sync.api)
        let (tipJson, scriptsJson) = await Task.detached {
            (box.api.getTipHeader(), box.api.getScripts())
        }.value
        if let object = Self.object(tipJson) as? [String: Any] {
            s.tipNumber = (object["number"] as? String).flatMap(Hex.parse)
            s.tipTimestampMs = (object["timestamp"] as? String).flatMap(Hex.parse)
        }
        if let scripts = Self.object(scriptsJson) as? [[String: Any]] {
            s.minScriptBlock = scripts
                .compactMap { ($0["block_number"] as? String).flatMap(Hex.parse) }
                .min()
        }
        return s
    }

    /// `UniffiLightClientApi` is `@unchecked Sendable` (every call blocks and
    /// is safe from any thread); this carries it across the detached read.
    private struct ApiBox: @unchecked Sendable {
        let api: any LightClientApi
    }

    private static func object(_ json: String?) -> Any? {
        guard let data = json?.data(using: .utf8) else { return nil }
        return try? JSONSerialization.jsonObject(with: data)
    }

    func environment() -> SpikeEnvironment {
        let info = ProcessInfo.processInfo
        let thermal: String
        switch info.thermalState {
        case .nominal: thermal = "nominal"
        case .fair: thermal = "fair"
        case .serious: thermal = "serious"
        case .critical: thermal = "critical"
        @unknown default: thermal = "unknown"
        }
        let wallet: String
        switch container.walletStore.loadState() {
        case .missing: wallet = "missing"
        case .unreadable: wallet = "unreadable"
        case .undecodable: wallet = "undecodable"
        case .loaded: wallet = "loaded"
        }
        return SpikeEnvironment(
            lowPower: info.isLowPowerModeEnabled,
            thermal: thermal,
            protectedData: ProtectedDataMonitor.shared.isAvailable,
            defaultsReadable: UserDefaults.standard.string(forKey: "selected_network") != nil,
            walletJson: wallet,
            network: container.preferences.getSelectedNetwork().name.lowercased()
        )
    }
}

// MARK: - Registration

/// Wires the spike to the system scheduler. Debug only.
@MainActor
enum BackgroundSpikeRegistration {
    static func register(container: AppContainer) {
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: BackgroundRefreshIdentifier.spike,
            using: .main
        ) { task in
            // `.main` delivers on the main queue; the handle is main-actor.
            MainActor.assumeIsolated {
                let handle = BGTaskHandle(task)
                let spike = BackgroundSpike(
                    probe: LiveSpikeNodeProbe(container: container),
                    logURL: BackgroundSpike.defaultLogURL
                )
                Task { @MainActor in await spike.run(task: handle) }
            }
        }
    }

    /// Asks for the next refresh. The spike calls this on every background
    /// transition so a simulated launch always has a request to run.
    static func scheduleNext() {
        let request = BGAppRefreshTaskRequest(identifier: BackgroundRefreshIdentifier.spike)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }
}
#endif
