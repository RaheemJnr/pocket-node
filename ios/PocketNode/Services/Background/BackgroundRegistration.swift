import BackgroundTasks
import Foundation
import UserNotifications

/// Registers the system background handlers. Must run before
/// `application(_:didFinishLaunchingWithOptions:)` returns, which is why the
/// app delegate calls it, and it registers both identifiers in every build:
/// a launch for a request the system still holds would otherwise find no
/// handler. Registering costs nothing while wallet notifications are off, and a
/// run finds them off and completes at once.
@MainActor
enum BackgroundRegistration {
    static func register(container: AppContainer) {
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: BackgroundRefreshIdentifier.refresh,
            using: .main
        ) { task in
            // `.main` delivers on the main queue; the handle is main-actor.
            MainActor.assumeIsolated {
                container.backgroundRefresh.handle(BGTaskHandle(task), kind: .refresh)
            }
        }
        BGTaskScheduler.shared.register(
            forTaskWithIdentifier: BackgroundRefreshIdentifier.catchup,
            using: .main
        ) { task in
            MainActor.assumeIsolated {
                container.backgroundRefresh.handle(BGTaskHandle(task), kind: .processing)
            }
        }
    }
}

/// What a notification does while the app is open, and when it is tapped.
///
/// While the app is in the foreground the event pass claims silently and posts
/// nothing, so the only way a notification arrives with the app open is a race
/// at the moment it comes to the front: it is not shown as a banner, and the
/// Activity list already has it. A tap opens the app at its normal launch
/// route: there is no wallet switch from a notification.
enum NotificationPresentation {
    static let foreground: UNNotificationPresentationOptions = []
}
