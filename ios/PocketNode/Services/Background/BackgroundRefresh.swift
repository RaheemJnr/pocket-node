import BackgroundTasks
import Foundation
import os
@preconcurrency import PocketNodeCore
import UIKit
@preconcurrency import UserNotifications

/// The node, as a background handler sees it. Deliberately has no way to take
/// the node down: a node stopped in the background stays stopped for the rest
/// of the process (the bridge cannot restart it), so the next foreground would
/// find it dead.
@MainActor
protocol BackgroundNode: AnyObject {
    /// Brings the node up if it is waiting to be started, through the app's one
    /// coalesced start, and waits until its chain cache is verified. False when
    /// that does not happen.
    func ensureReady() async -> Bool

    /// One bounded, read-only pass over the pending transactions of `walletIds`
    /// on the open network. Never resends anything.
    func reconcilePending(walletIds: [String], deadlineEpochMs: Int64) async
}

/// What one catch-up run found.
struct CatchUpReport: Equatable, Sendable {
    let tipFresh: Bool
    let caughtUp: Bool
}

/// The shared bounded catch-up, as the handler sees it.
@MainActor
protocol CatchUpRunning: AnyObject {
    func run(deadlineEpochMs: Int64) async -> CatchUpReport
}

/// `CatchUpRunning` over the shared `CatchUp`.
@MainActor
final class KotlinCatchUp: CatchUpRunning {
    private let catchUp: ReadyNodeCatchUp
    private let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "KotlinCatchUp")

    init(catchUp: ReadyNodeCatchUp) {
        self.catchUp = catchUp
    }

    func run(deadlineEpochMs: Int64) async -> CatchUpReport {
        do {
            let result = try await catchUp.run(deadlineEpochMs: deadlineEpochMs)
            return CatchUpReport(tipFresh: result.tipFresh, caughtUp: result.outcome == .caughtUp)
        } catch {
            logger.error("catch-up failed: \(error.localizedDescription, privacy: .public)")
            return CatchUpReport(tipFresh: false, caughtUp: false)
        }
    }
}

/// The system's task scheduler, as the handler submits and cancels requests.
/// A protocol so a test can record what would be scheduled.
@MainActor
protocol BackgroundTaskSubmitting: AnyObject {
    func submitRefresh(earliestBeginDate: Date) throws
    func submitProcessing(earliestBeginDate: Date) throws
    func cancelAll()
}

/// `BGTaskScheduler`, for real.
@MainActor
final class SystemTaskSubmitter: BackgroundTaskSubmitting {
    func submitRefresh(earliestBeginDate: Date) throws {
        let request = BGAppRefreshTaskRequest(identifier: BackgroundRefreshIdentifier.refresh)
        request.earliestBeginDate = earliestBeginDate
        try BGTaskScheduler.shared.submit(request)
    }

    func submitProcessing(earliestBeginDate: Date) throws {
        let request = BGProcessingTaskRequest(identifier: BackgroundRefreshIdentifier.catchup)
        request.earliestBeginDate = earliestBeginDate
        request.requiresNetworkConnectivity = true
        request.requiresExternalPower = false
        try BGTaskScheduler.shared.submit(request)
    }

    func cancelAll() {
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: BackgroundRefreshIdentifier.refresh)
        BGTaskScheduler.shared.cancel(taskRequestWithIdentifier: BackgroundRefreshIdentifier.catchup)
    }
}

/// The background catch-up behind wallet event notifications: the short app
/// refresh and the longer processing task. Both run the same handler body, with
/// their own deadline, and both stay off until the user turns notifications on.
///
/// What a run does, in order:
/// 1. Schedules the next run first, so an expiry or a crash still leaves one
///    queued.
/// 2. Exits (completing the system task) when notifications are off, when the
///    network the node is on is not the one recorded at opt-in, or in Low
///    Power Mode.
/// 3. Brings the node up through the app's one coalesced start, catches up
///    with the chain inside the deadline, and, on a fresh tip, runs one event
///    pass and a read-only reconcile of pending transactions.
///
/// It never signs or sends, never registers scripts, never activates the
/// wallet, and never takes the node down. The expiration handler cancels the
/// work and completes the task; it does nothing to the node.
@MainActor
final class BackgroundRefresh {
    /// Which system launch a run belongs to.
    enum Kind: Equatable, Sendable {
        case refresh
        case processing

        /// How long the work may run. The refresh gets seconds from the
        /// system; the processing task gets minutes. 4 minutes sits inside what
        /// the system grants a processing launch while leaving it room to
        /// finish, and the expiration handler still cuts it if the system
        /// takes the time back.
        var budget: TimeInterval {
            switch self {
            case .refresh: return 25
            case .processing: return 240
            }
        }
    }

    private let node: any BackgroundNode
    private let catchUp: any CatchUpRunning
    private let runner: EventPassRunner
    private let detector: any EventDetecting
    private let settings: any EventNotificationSettings
    private let submitter: any BackgroundTaskSubmitting
    private let network: NetworkType
    private let readableList: @MainActor () -> WalletList?
    private let isLowPower: @MainActor () -> Bool
    private let refreshAvailable: @MainActor () -> Bool
    private let authorization: @MainActor () async -> UNAuthorizationStatus
    private let now: @MainActor () -> Date
    private let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "BackgroundRefresh")

    /// Reconciling needs this much of the window left.
    static let reconcileMinimumRemaining: TimeInterval = 5
    /// How long after now the refresh may first run.
    static let refreshDelay: TimeInterval = 30 * 60
    /// The processing task is heavier, so it is asked for less often.
    static let processingDelay: TimeInterval = 60 * 60

    init(
        node: any BackgroundNode,
        catchUp: any CatchUpRunning,
        runner: EventPassRunner,
        detector: any EventDetecting,
        settings: any EventNotificationSettings,
        submitter: any BackgroundTaskSubmitting,
        network: NetworkType,
        readableList: @escaping @MainActor () -> WalletList?,
        isLowPower: @escaping @MainActor () -> Bool = { ProcessInfo.processInfo.isLowPowerModeEnabled },
        refreshAvailable: @escaping @MainActor () -> Bool = { UIApplication.shared.backgroundRefreshStatus == .available },
        authorization: @escaping @MainActor () async -> UNAuthorizationStatus = {
            await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
        },
        now: @escaping @MainActor () -> Date = { Date() }
    ) {
        self.node = node
        self.catchUp = catchUp
        self.runner = runner
        self.detector = detector
        self.settings = settings
        self.submitter = submitter
        self.network = network
        self.readableList = readableList
        self.isLowPower = isLowPower
        self.refreshAvailable = refreshAvailable
        self.authorization = authorization
        self.now = now
    }

    // MARK: - Scheduling

    /// Queues the next refresh and processing launches, when there is
    /// something to run them for: notifications on, Background App Refresh
    /// available, at least one watched wallet on this network, and
    /// notification authorization not denied. Otherwise it queues nothing.
    func schedule() async {
        guard settings.eventNotificationsEnabled, refreshAvailable() else { return }
        guard await authorization() != .denied else { return }
        // An unreadable watch table is "unknown", not "nothing watched": keep the chain of runs
        // alive and queue the next one.
        if let watched = await detector.activeWatchIds(network: network), watched.isEmpty { return }
        // The awaits above can span an opt-out (the toggle turned off while seeding): look again
        // right before queueing, so an off never leaves a launch behind.
        guard settings.eventNotificationsEnabled else { return }
        let current = now()
        do {
            try submitter.submitRefresh(earliestBeginDate: current.addingTimeInterval(Self.refreshDelay))
        } catch {
            logger.error("refresh not scheduled: \(error.localizedDescription, privacy: .public)")
        }
        do {
            try submitter.submitProcessing(earliestBeginDate: current.addingTimeInterval(Self.processingDelay))
        } catch {
            logger.error("processing task not scheduled: \(error.localizedDescription, privacy: .public)")
        }
    }

    /// Drops every queued launch. Called on opt-out, on the Forgot PIN erase
    /// and when the last watched wallet goes.
    func cancel() {
        submitter.cancelAll()
    }

    /// The user just turned notifications on: record the network the node is
    /// on, seed the watch rows and queue the first launches.
    func eventNotificationsTurnedOn() async {
        settings.recordBackgroundNetwork()
        await runner.seedWatchRows()
        await schedule()
    }

    /// The user just turned notifications off.
    func eventNotificationsTurnedOff() {
        cancel()
    }

    /// After a wallet is removed: queued launches are dropped when no watched
    /// wallet is left to run them for.
    func cancelIfNothingWatched() async {
        // Off means nothing was ever queued (and opting out already cancelled).
        guard settings.eventNotificationsEnabled else { return }
        // Only a read that succeeded and found nothing cancels; an error leaves what is queued.
        if let watched = await detector.activeWatchIds(network: network), watched.isEmpty { cancel() }
    }

    // MARK: - Handler

    /// Runs one background launch. Returns at once; the work runs in a task and
    /// the system task is completed exactly once on every path.
    func handle(_ task: any BackgroundTaskHandle, kind: Kind) {
        let done = Once { success in task.setTaskCompleted(success: success) }
        let work = WorkBox()
        task.setExpirationHandler {
            Task { @MainActor in
                work.task?.cancel()
                done(false)
            }
        }
        // Held strongly for the length of the run: the task is finite, and a
        // handler that vanished mid-launch would leave the system task hanging.
        work.task = Task { @MainActor [self] in
            await run(kind: kind, done: done)
            // The body returned without completing (it was cancelled before it
            // could): the expiry path has completed the task already.
            done(false)
        }
    }

    private func run(kind: Kind, done: Once) async {
        // Schedule first: an expiry or a crash below still leaves the next
        // launch queued.
        await schedule()
        guard !done.fired, !Task.isCancelled else { return }

        guard settings.eventNotificationsEnabled else { done(true); return }
        guard settings.backgroundNetworkMarker == network else {
            logger.notice("background run refused: the recorded network does not match the node's")
            done(true)
            return
        }
        guard !isLowPower() else { done(true); return }

        let deadline = now().addingTimeInterval(kind.budget)
        let ready = await DeadlineRace.run(until: deadline, now: now) { [node] in await node.ensureReady() }
        guard !done.fired, !Task.isCancelled else { return }
        guard ready == true else { done(false); return }

        let report = await catchUp.run(deadlineEpochMs: Self.epochMs(deadline))
        guard !done.fired, !Task.isCancelled else { return }

        if report.tipFresh {
            do {
                // i18n-allow: log reasons, never shown
                try await runner.runPass(deadline: deadline, reason: kind == .refresh ? "refresh" : "processing")
            } catch {
                return
            }
            guard !done.fired, !Task.isCancelled else { return }
        }

        if deadline.timeIntervalSince(now()) >= Self.reconcileMinimumRemaining {
            let ids = await reconcileIds()
            if !ids.isEmpty {
                await node.reconcilePending(walletIds: ids, deadlineEpochMs: Self.epochMs(deadline))
            }
        }
        guard !done.fired, !Task.isCancelled else { return }
        done(true)
    }

    /// The wallets to reconcile: the watched ones, narrowed to the listed ones
    /// when the list can be read.
    private func reconcileIds() async -> [String] {
        guard let watched = await detector.activeWatchIds(network: network) else { return [] }
        guard let list = readableList() else { return watched.sorted() }
        return watched.intersection(list.records.map(\.id)).sorted()
    }

    private static func epochMs(_ date: Date) -> Int64 {
        Int64((date.timeIntervalSince1970 * 1000).rounded())
    }
}

/// Holds the work task so the expiration handler, which is created before the
/// task, can cancel it. Main-actor only.
@MainActor
private final class WorkBox {
    var task: Task<Void, Never>?
}

/// Runs an operation against a wall-clock deadline without waiting for the
/// operation after the deadline: whichever finishes first decides, and the
/// loser is cancelled but not awaited.
@MainActor
enum DeadlineRace {
    /// The operation's result, or nil when `deadline` came first or the caller was cancelled.
    /// Cancelling the caller returns at once and cancels the operation, which is not awaited.
    static func run<T: Sendable>(
        until deadline: Date,
        now: @escaping @MainActor () -> Date,
        _ operation: @escaping @MainActor () async -> T
    ) async -> T? {
        let race = Race<T>()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { (continuation: CheckedContinuation<T?, Never>) in
                let worker = Task { @MainActor in
                    race.finish(await operation())
                }
                let timer = Task { @MainActor in
                    let remaining = deadline.timeIntervalSince(now())
                    if remaining > 0 { try? await Task.sleep(for: .seconds(remaining)) }
                    guard !Task.isCancelled else { return }
                    race.finish(nil)
                }
                race.attach(continuation, tasks: [worker, timer])
            }
        } onCancel: {
            Task { @MainActor in race.finish(nil) }
        }
    }

    /// Resolves once, from the worker, the timer or a cancellation. A result that lands before the
    /// continuation is attached (a cancellation that came first) is kept and delivered on attach.
    @MainActor
    private final class Race<T: Sendable> {
        private var continuation: CheckedContinuation<T?, Never>?
        private var tasks: [Task<Void, Never>] = []
        private var resolved = false

        func attach(_ continuation: CheckedContinuation<T?, Never>, tasks: [Task<Void, Never>]) {
            if resolved {
                continuation.resume(returning: nil)
                for task in tasks { task.cancel() }
                return
            }
            self.continuation = continuation
            self.tasks = tasks
        }

        func finish(_ value: T?) {
            guard !resolved else { return }
            resolved = true
            continuation?.resume(returning: value)
            continuation = nil
            for task in tasks { task.cancel() }
            tasks = []
        }
    }
}
