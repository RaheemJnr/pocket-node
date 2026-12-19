import Foundation
import os
@preconcurrency import PocketNodeCore

/// What the background event code reads from the preferences. A protocol so a
/// test can flip the switch without a `UserDefaults` suite; ``UserDefaultsPreferences``
/// is the real one.
protocol EventNotificationSettings: AnyObject {
    /// True once the user has turned wallet notifications on. Default false.
    var eventNotificationsEnabled: Bool { get }

    /// The network recorded when the user selected one or opted in, or nil when
    /// it cannot be read. A background launch compares it with the network its
    /// node is on: `getSelectedNetwork()` answers the default network when the defaults are
    /// unreadable, so a user on the other network whose process started in that state would run
    /// the wrong node, and this is how the handler notices.
    var backgroundNetworkMarker: NetworkType? { get }

    /// Records the selected network as the one background runs may use.
    /// Called when the user opts in.
    func recordBackgroundNetwork()
}

/// A queue of main-actor waiters that lets one at a time through.
///
/// The pass runner serialises on this, so "is the app in front" is read inside
/// the turn, at the moment the runner acts, and not before waiting for it.
@MainActor
final class PassGate {
    private var busy = false
    private var waiters: [CheckedContinuation<Void, Never>] = []

    func acquire() async {
        if !busy {
            busy = true
            return
        }
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            waiters.append(continuation)
        }
    }

    func release() {
        if waiters.isEmpty {
            busy = false
        } else {
            // The turn passes straight to the next waiter; `busy` stays set.
            waiters.removeFirst().resume()
        }
    }
}

/// Runs one wallet event pass and posts what it finds. Every trigger goes
/// through here: the background refresh, the processing task and the
/// foreground sync tick.
///
/// While wallet notifications are off a pass does nothing at all, not even
/// seeding the watch rows, so a user who never opts in has no event rows and
/// no extra reads.
///
/// One gate covers seeding, the pass and the posting, so triggers that arrive
/// together take turns. The detector's claims are unique keys as well, so even
/// a second process could not post an event twice.
///
/// While the app is in the foreground the pass claims and advances silently
/// and nothing is posted, so going to the background later never replays what
/// the user already saw.
@MainActor
final class EventPassRunner {
    private let detector: any EventDetecting
    private let poster: any EventPosting
    private let settings: any EventNotificationSettings
    private let network: NetworkType
    private let readableList: @MainActor () -> WalletList?
    private let isAppInForeground: @MainActor () -> Bool
    private let now: @MainActor () -> Date
    private let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "EventPassRunner")

    private let gate = PassGate()
    private var lastTick: Date?

    /// At most one foreground pass a minute.
    static let tickInterval: TimeInterval = 60
    /// What a foreground pass may take.
    static let tickBudget: TimeInterval = 30

    /// - Parameters:
    ///   - network: the network the node is on (fixed for the process).
    ///   - readableList: the wallet list when `wallet.json` can be read, nil
    ///     when it cannot (a locked phone): then the watch rows stand as they are.
    ///   - isAppInForeground: read inside the gate, at the moment it matters.
    init(
        detector: any EventDetecting,
        poster: any EventPosting,
        settings: any EventNotificationSettings,
        network: NetworkType,
        readableList: @escaping @MainActor () -> WalletList?,
        isAppInForeground: @escaping @MainActor () -> Bool,
        now: @escaping @MainActor () -> Date = { Date() }
    ) {
        self.detector = detector
        self.poster = poster
        self.settings = settings
        self.network = network
        self.readableList = readableList
        self.isAppInForeground = isAppInForeground
        self.now = now
    }

    /// Seeds the watch rows, runs one pass and posts its events. Answers how
    /// many notifications were posted. A failure is logged and the next
    /// trigger tries again; only cancellation is rethrown.
    @discardableResult
    func runPass(deadline: Date, reason: String) async throws -> Int {
        guard settings.eventNotificationsEnabled else { return 0 }
        await gate.acquire()
        defer { gate.release() }
        // Re-read inside the turn: the user may have turned it off while this
        // call waited.
        guard settings.eventNotificationsEnabled else { return 0 }
        // The same guard the background handler applies, for every trigger: a process whose node is
        // on a different network than the one recorded at opt-in must not scan or post. (Low Power
        // does not matter here: it only pauses background launches.)
        guard settings.backgroundNetworkMarker == network else {
            logger.notice("pass (\(reason, privacy: .public)) refused: the recorded network does not match")
            return 0
        }
        try Task.checkCancellation()

        // The list as of now. Seeding is an upsert that never moves a baseline,
        // so doing it on every pass is safe, and it covers a wallet added since
        // the last activation. An unreadable list leaves the rows as they are.
        let list = readableList()
        if let list {
            await WatchSeeding.apply(list: list, network: network, to: detector)
        }
        let listFilter = list.map { Set($0.records.map(\.id)) }

        // Always a "background" pass as far as the detector goes: it claims either way, and whether
        // anything is shown is decided only below, at post time. Telling the detector the app is in
        // front at the start would make it withhold events from a user who leaves mid-pass, and
        // those events would already be claimed and gone.
        let events = await detector.pass(
            network: network,
            deadlineEpochMs: Self.epochMs(deadline),
            appInForeground: false,
            listFilter: listFilter
        )
        // From here on the events are claimed (at-most-once): they are posted even when this task
        // was cancelled or expired after the pass, because dropping them would lose them for good.
        // Cancellation is rethrown after the posting.

        // The user may have turned notifications off while the pass awaited reads. The events stay
        // claimed (at-most-once) but nothing is shown.
        guard settings.eventNotificationsEnabled else {
            logger.debug("pass (\(reason, privacy: .public)): notifications turned off mid-pass; nothing posted")
            return 0
        }
        // The app may be in front by now: judge it at the moment we act.
        if isAppInForeground() {
            logger.debug("pass (\(reason, privacy: .public), foreground): nothing posted")
            return 0
        }
        // A wallet removed while the pass ran has had its notifications cleared
        // already: do not announce anything for it now. An unreadable list says
        // nothing, and the events stand.
        var toPost = events
        if let current = readableList() {
            let listedNow = Set(current.records.map(\.id))
            toPost = events.filter { listedNow.contains($0.walletId) }
        }

        // An unstructured task, so a cancelled caller does not cancel the posting.
        let poster = poster
        let posted = await Task { @MainActor in
            var count = 0
            for event in toPost {
                // Turned off while an earlier post was awaiting: stop, the rest stay claimed.
                guard self.settings.eventNotificationsEnabled else { break }
                // One failing post must not drop the others, which are already claimed.
                do {
                    let shown = try await poster.post(event)
                    if shown { count += 1 }
                } catch {
                    self.logger.error("posting an event failed: \(error.localizedDescription, privacy: .public)")
                }
            }
            return count
        }.value
        logger.debug("pass (\(reason, privacy: .public)): events=\(events.count) posted=\(posted)")
        try Task.checkCancellation()
        return posted
    }

    /// The foreground sync tick: a pass at most once a minute, silent while the
    /// app is in front. Cheap to call on every poll.
    func onSyncTick() async {
        guard settings.eventNotificationsEnabled else { return }
        let current = now()
        if let last = lastTick, current.timeIntervalSince(last) < Self.tickInterval { return }
        lastTick = current
        // i18n-allow: a log reason, never shown
        _ = try? await runPass(deadline: current.addingTimeInterval(Self.tickBudget), reason: "foreground")
    }

    /// Seeds the watch rows from the readable list right now. A no-op while
    /// notifications are off or the list cannot be read.
    func seedWatchRows() async {
        guard settings.eventNotificationsEnabled, let list = readableList() else { return }
        await gate.acquire()
        defer { gate.release() }
        await WatchSeeding.apply(list: list, network: network, to: detector)
    }

    private static func epochMs(_ date: Date) -> Int64 {
        Int64((date.timeIntervalSince1970 * 1000).rounded())
    }
}
