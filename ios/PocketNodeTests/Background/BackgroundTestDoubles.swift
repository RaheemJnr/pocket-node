import Foundation
@preconcurrency import PocketNodeCore
import UserNotifications

@testable import PocketNode

/// One ordered log the doubles of a test share, so a test can say "this ran
/// before that".
@MainActor
final class OrderLog {
    private(set) var entries: [String] = []
    func add(_ entry: String) { entries.append(entry) }
    func index(of entry: String) -> Int? { entries.firstIndex(of: entry) }
}

/// A system task that records how often, and how, it was completed.
@MainActor
final class RecordingTaskHandle: BackgroundTaskHandle {
    private(set) var completions: [Bool] = []
    private var expiration: (@Sendable () -> Void)?

    func setExpirationHandler(_ handler: @escaping @Sendable () -> Void) { expiration = handler }
    func setTaskCompleted(success: Bool) { completions.append(success) }
    var hasExpirationHandler: Bool { expiration != nil }
    func fireExpiration() { expiration?() }
}

/// The node, as a background handler sees it. `stop` is deliberately not part
/// of `BackgroundNode`: a handler that learns to take the node down has to add
/// it to the protocol, and this counter then catches the call.
@MainActor
final class FakeBackgroundNode: BackgroundNode {
    var isRunning = false
    var readyResult = true
    var readyDelay: Duration = .zero
    private(set) var readyCalls = 0
    private(set) var startCalls = 0
    private(set) var stopCalls = 0
    private(set) var reconciled: [[String]] = []
    private let log: OrderLog

    init(log: OrderLog) { self.log = log }

    func ensureReady() async -> Bool {
        readyCalls += 1
        log.add("ensureReady")
        // A running node is reused: nothing is started.
        if !isRunning {
            startCalls += 1
            isRunning = readyResult
        }
        if readyDelay != .zero { try? await Task.sleep(for: readyDelay) }
        return readyResult
    }

    func reconcilePending(walletIds: [String], deadlineEpochMs: Int64) async {
        log.add("reconcile")
        reconciled.append(walletIds)
    }

    /// Never reachable through `BackgroundNode`; see the type's note.
    func stop() async { stopCalls += 1 }
}

@MainActor
final class FakeCatchUp: CatchUpRunning {
    var report = CatchUpReport(tipFresh: true, caughtUp: true)
    var delay: Duration = .zero
    private(set) var deadlines: [Int64] = []
    private let log: OrderLog

    init(log: OrderLog) { self.log = log }

    func run(deadlineEpochMs: Int64) async -> CatchUpReport {
        log.add("catchUp")
        deadlines.append(deadlineEpochMs)
        if delay != .zero { try? await Task.sleep(for: delay) }
        return report
    }
}

@MainActor
final class FakeEventDetector: EventDetecting {
    struct PassCall: Equatable {
        let appInForeground: Bool
        let listFilter: Set<String>?
    }

    var events: [WalletEvent] = []
    var activeIds: Set<String> = []
    var onPass: (@MainActor () -> Void)?
    /// Runs inside `activeWatchIds`, so a test can change something while the caller is suspended.
    var onActiveWatchIds: (@MainActor () -> Void)?
    var passDelay: Duration = .zero
    /// A watch table that cannot be read: `activeWatchIds` answers nil.
    var activeIdsUnreadable = false
    private(set) var maxConcurrent = 0
    private var concurrent = 0
    private(set) var watched: [[WatchedLock]] = []
    private(set) var retired: [String] = []
    private(set) var passes: [PassCall] = []
    private(set) var activeIdReads = 0
    private let log: OrderLog

    init(log: OrderLog) { self.log = log }

    /// Every call of any kind.
    var totalCalls: Int { watched.count + retired.count + passes.count + activeIdReads }

    func watch(_ wallets: [WatchedLock], network: NetworkType) async {
        log.add("watch")
        watched.append(wallets)
    }

    func retire(walletId: String) async {
        log.add("retire:\(walletId)")
        retired.append(walletId)
        activeIds.remove(walletId)
    }

    func activeWatchIds(network: NetworkType) async -> Set<String>? {
        activeIdReads += 1
        onActiveWatchIds?()
        return activeIdsUnreadable ? nil : activeIds
    }

    func pass(
        network: NetworkType,
        deadlineEpochMs: Int64,
        appInForeground: Bool,
        listFilter: Set<String>?
    ) async -> [WalletEvent] {
        log.add("pass")
        passes.append(PassCall(appInForeground: appInForeground, listFilter: listFilter))
        concurrent += 1
        maxConcurrent = max(maxConcurrent, concurrent)
        onPass?()
        if passDelay != .zero { try? await Task.sleep(for: passDelay) }
        concurrent -= 1
        return appInForeground ? [] : events
    }
}

@MainActor
final class FakePoster: EventPosting {
    private(set) var posted: [WalletEvent] = []
    private(set) var cleared: [String] = []
    var failing: Set<String> = []
    var cancelOn: String?
    private let log: OrderLog

    init(log: OrderLog) { self.log = log }

    func post(_ event: WalletEvent) async throws -> Bool {
        log.add("post:\(event.claimKey)")
        if cancelOn == event.claimKey { throw CancellationError() }
        if failing.contains(event.claimKey) { throw NSError(domain: "FakePoster", code: 1) }
        posted.append(event)
        return true
    }

    func removeDelivered(forWallet walletId: String) async { cleared.append(walletId) }
    private(set) var removedAll = 0
    func removeAll() { removedAll += 1 }
}

final class FakeSettings: EventNotificationSettings {
    var eventNotificationsEnabled = true
    var backgroundNetworkMarker: NetworkType? = .testnet
    private(set) var recorded = 0
    func recordBackgroundNetwork() { recorded += 1 }
}

@MainActor
final class FakeSubmitter: BackgroundTaskSubmitting {
    private(set) var refreshes: [Date] = []
    private(set) var processings: [Date] = []
    private(set) var cancels = 0
    private let log: OrderLog

    init(log: OrderLog) { self.log = log }

    func submitRefresh(earliestBeginDate: Date) throws {
        log.add("submitRefresh")
        refreshes.append(earliestBeginDate)
    }

    func submitProcessing(earliestBeginDate: Date) throws {
        log.add("submitProcessing")
        processings.append(earliestBeginDate)
    }

    func cancelAll() {
        log.add("cancelAll")
        cancels += 1
    }
}

/// A delivery that records what the poster asks the system to do.
final class FakeDelivery: NotificationDelivering, @unchecked Sendable {
    private let lock = NSLock()
    private var _status: UNAuthorizationStatus = .authorized
    private var _added: [PostedNotification] = []
    private var _delivered: [DeliveredNotification] = []
    private var _removed: [String] = []

    var status: UNAuthorizationStatus {
        get { lock.withLock { _status } }
        set { lock.withLock { _status = newValue } }
    }
    var added: [PostedNotification] { lock.withLock { _added } }
    var removed: [String] { lock.withLock { _removed } }
    func setDelivered(_ items: [DeliveredNotification]) { lock.withLock { _delivered = items } }

    func authorizationStatus() async -> UNAuthorizationStatus { status }
    func add(_ notification: PostedNotification) async throws { lock.withLock { _added.append(notification) } }
    func delivered() async -> [DeliveredNotification] { lock.withLock { _delivered } }
    func removeDelivered(identifiers: [String]) { lock.withLock { _removed.append(contentsOf: identifiers) } }
    func removeEverything() { lock.withLock { _removed.append("*") } }
}

/// Testnet addresses the pass runner decodes into lock args.
@MainActor
enum BackgroundFixtures {
    static let addressA = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn"
    static let addressB = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgcexzrj"

    static func record(_ id: String) -> WalletRecord {
        WalletRecord(
            id: id, name: "Wallet \(id)", type: WalletCreator.typeMnemonic,
            derivationPath: WalletCreator.derivationPath,
            mainnetAddress: "", testnetAddress: id == "B" ? addressB : addressA, createdAt: 0
        )
    }

    static func list(_ ids: [String], active: String? = nil) -> WalletList {
        WalletList(records: ids.map(record), activeWalletId: active ?? ids[0])
    }

    static func received(_ walletId: String, key: String? = nil, count: Int = 1) -> WalletEvent {
        WalletEvent(claimKey: key ?? "rx:TESTNET:\(walletId):0x1", walletId: walletId, kind: .received(count: count))
    }
}
