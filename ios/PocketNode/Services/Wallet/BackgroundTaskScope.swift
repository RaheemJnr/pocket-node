import UIKit

/// Runs a body inside a UIKit background task, so a removal the user started
/// finishes (record, sync move, keys, rows) if the app is backgrounded while
/// it runs. The task is ended on every exit, including the expiry handler.
@MainActor
enum BackgroundTaskScope {
    static func run<T>(name: String, _ body: @MainActor () async -> T) async -> T {
        var identifier = UIBackgroundTaskIdentifier.invalid
        identifier = UIApplication.shared.beginBackgroundTask(withName: name) {
            // Expired: end it rather than be terminated. The tombstone is
            // already on disk, so the next launch finishes the cleanup.
            if identifier != .invalid {
                UIApplication.shared.endBackgroundTask(identifier)
                identifier = .invalid
            }
        }
        defer {
            if identifier != .invalid {
                UIApplication.shared.endBackgroundTask(identifier)
                identifier = .invalid
            }
        }
        return await body()
    }
}
