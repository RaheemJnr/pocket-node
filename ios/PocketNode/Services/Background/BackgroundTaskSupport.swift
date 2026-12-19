import BackgroundTasks
import Foundation

/// The identifiers the system hands to the background handlers. They are the
/// strings `project.yml` permits, and the only place Swift spells them.
enum BackgroundRefreshIdentifier {
    /// The short app-refresh launch: a few seconds of work.
    static let refresh = "com.rjnr.pocketnode.refresh"
    /// The longer processing launch: minutes, network required, no power
    /// requirement. Same handler body as the refresh, a longer deadline.
    static let catchup = "com.rjnr.pocketnode.catchup"
    /// The Debug measuring harness has an identifier of its own, so it never
    /// competes with the real handlers for `refresh`. Registered in Debug
    /// builds only; Release permits it in the plist and never uses it.
    static let spike = "com.rjnr.pocketnode.refresh.spike"
}

/// What a background handler needs from a system background task: the
/// expiration hook and the one completion call. A protocol so the tests can
/// drive both paths with a fake; `BGTaskHandle` is the real one.
@MainActor
protocol BackgroundTaskHandle: AnyObject, Sendable {
    func setExpirationHandler(_ handler: @escaping @Sendable () -> Void)
    func setTaskCompleted(success: Bool)
}

/// Wraps a `BGTask`.
@MainActor
final class BGTaskHandle: BackgroundTaskHandle {
    private let task: BGTask

    init(_ task: BGTask) {
        self.task = task
    }

    func setExpirationHandler(_ handler: @escaping @Sendable () -> Void) {
        task.expirationHandler = handler
    }

    func setTaskCompleted(success: Bool) {
        task.setTaskCompleted(success: success)
    }
}

/// Runs a closure once, however many times it is called and from whichever
/// path (the finished work, the expiration handler, an early exit). The system
/// requires exactly one `setTaskCompleted`; a second is a crash-grade bug.
@MainActor
final class Once {
    private var action: ((Bool) -> Void)?
    private(set) var fired = false

    init(_ action: @escaping (Bool) -> Void) {
        self.action = action
    }

    /// Runs the action with `success` the first time; later calls do nothing.
    func callAsFunction(_ success: Bool) {
        guard !fired else { return }
        fired = true
        let run = action
        action = nil
        run?(success)
    }
}
