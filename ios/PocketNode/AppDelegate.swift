import SwiftUI
import UIKit
import UserNotifications

/// Owns the process's one `AppContainer`.
///
/// `PocketNodeApp` reads `delegate.container` and never builds its own: a
/// second container would be a second light client service, and the node can
/// only be initialised once per process. A background launch reaches the same
/// container through this object.
@MainActor
final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    let container: AppContainer

    override init() {
        container = AppContainer()
        super.init()
    }

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        // The background handlers must be registered before this returns.
        BackgroundRegistration.register(container: container)

        let center = UNUserNotificationCenter.current()
        center.setNotificationCategories([NotificationPoster.category()])
        center.delegate = self

        #if DEBUG
        BackgroundSpikeRegistration.register(container: container)
        NotificationCenter.default.addObserver(
            forName: UIApplication.didEnterBackgroundNotification,
            object: nil,
            queue: .main
        ) { _ in
            MainActor.assumeIsolated { BackgroundSpikeRegistration.scheduleNext() }
        }
        #endif
        return true
    }

    // MARK: - UNUserNotificationCenterDelegate

    /// A wallet notification that arrives with the app open is not shown: the
    /// foreground pass claims silently anyway, and the Activity list has it.
    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification,
        withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void
    ) {
        completionHandler(NotificationPresentation.foreground)
    }

    /// A tap opens the app at its normal launch route. There is nothing to do:
    /// no wallet switch and no deep link.
    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse,
        withCompletionHandler completionHandler: @escaping () -> Void
    ) {
        completionHandler()
    }
}
