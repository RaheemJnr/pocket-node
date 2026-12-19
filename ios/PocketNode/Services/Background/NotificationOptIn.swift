import Foundation
@preconcurrency import PocketNodeCore
import UIKit
@preconcurrency import UserNotifications

/// What the system says about notifications, and the two things the opt-in
/// asks of it. A protocol so a test never shows a real permission prompt.
@MainActor
protocol NotificationSystem: AnyObject {
    func authorizationStatus() async -> UNAuthorizationStatus
    /// Shows the system prompt (`[.alert, .sound]`, no badge). False when the
    /// user declined or the request failed.
    func requestAuthorization() async -> Bool
    var backgroundRefreshAvailable: Bool { get }
    var isLowPowerMode: Bool { get }
    /// Opens this app's notification settings in the Settings app.
    func openNotificationSettings()
}

/// `UNUserNotificationCenter` and `UIApplication`, for real.
@MainActor
final class SystemNotificationSystem: NotificationSystem {
    func authorizationStatus() async -> UNAuthorizationStatus {
        await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    func requestAuthorization() async -> Bool {
        (try? await UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound])) ?? false
    }

    var backgroundRefreshAvailable: Bool { UIApplication.shared.backgroundRefreshStatus == .available }
    var isLowPowerMode: Bool { ProcessInfo.processInfo.isLowPowerModeEnabled }

    func openNotificationSettings() {
        guard let url = URL(string: UIApplication.openNotificationSettingsURLString) else { return }
        UIApplication.shared.open(url)
    }
}

/// What turning notifications on or off sets in motion (the background
/// refresh: network marker, watch rows, scheduling; or cancelling it and
/// clearing what is shown).
@MainActor
protocol NotificationLifecycle: AnyObject {
    func turnedOn() async
    func turnedOff()
}

/// The real lifecycle: ``BackgroundRefresh`` plus the poster's cleanup.
@MainActor
final class BackgroundNotificationLifecycle: NotificationLifecycle {
    private let refresh: BackgroundRefresh
    private let poster: any EventPosting

    init(refresh: BackgroundRefresh, poster: any EventPosting) {
        self.refresh = refresh
        self.poster = poster
    }

    func turnedOn() async { await refresh.eventNotificationsTurnedOn() }

    func turnedOff() {
        refresh.eventNotificationsTurnedOff()
        poster.removeAll()
    }
}

/// How the permission request ended.
enum NotificationOptInOutcome: Equatable {
    /// Allowed, saved as on, and the background checks queued.
    case enabled
    /// The user said no just now. Nothing was switched on.
    case denied
    /// The system was already set to deny, so no prompt was shown. Only iPhone
    /// Settings can change that.
    case blockedBySystem
    /// The request failed and the system has not answered. Nothing was saved and
    /// the question is not counted as asked.
    case undetermined
    /// Another request is pending: this call did nothing.
    case busy
}

/// A line under the Settings toggle explaining why notifications may not
/// arrive. The toggle itself always shows what the user saved.
enum NotificationStatusLine: Equatable {
    case systemOff
    case refreshOff
    case lowPower

    var text: String {
        switch self {
        case .systemOff: return NotificationsCopy.systemOff
        case .refreshOff: return NotificationsCopy.refreshOff
        case .lowPower: return NotificationsCopy.lowPower
        }
    }

    /// The lines for a state. A system denial always shows (turning the toggle
    /// on would only open Settings). The other two matter only once the user
    /// has turned notifications on.
    static func lines(
        enabled: Bool,
        authorization: UNAuthorizationStatus,
        refreshAvailable: Bool,
        lowPower: Bool
    ) -> [NotificationStatusLine] {
        var lines: [NotificationStatusLine] = []
        if authorization == .denied { lines.append(.systemOff) }
        if enabled {
            if !refreshAvailable { lines.append(.refreshOff) }
            if lowPower { lines.append(.lowPower) }
        }
        return lines
    }
}

/// The one place wallet notifications are switched on or off. Onboarding, the
/// Settings toggle and the Home card all go through it.
///
/// "On" is saved only after the system has allowed notifications. A denial
/// writes nothing but "asked", and a dismissed prompt is not a permanent
/// denial: the status is read again and only `.denied` counts as one.
@MainActor
final class NotificationOptIn {
    private let preferences: any NotificationPreferences
    private let system: any NotificationSystem
    private let lifecycle: any NotificationLifecycle

    init(
        preferences: any NotificationPreferences,
        system: any NotificationSystem,
        lifecycle: any NotificationLifecycle
    ) {
        self.preferences = preferences
        self.system = system
        self.lifecycle = lifecycle
    }

    var isEnabled: Bool { preferences.isEventNotificationsEnabled() }
    var hasAsked: Bool { preferences.hasAskedEventNotifications() }

    /// The onboarding step skips itself when this is true.
    var isDecided: Bool { isEnabled || hasAsked }

    /// Whether the one-time Home card may be offered (before the screen's own
    /// reasons to hold it back).
    var cardMayShow: Bool { !isEnabled && !hasAsked && !preferences.isEventNotificationsCardDismissed() }

    var backgroundRefreshAvailable: Bool { system.backgroundRefreshAvailable }
    var isLowPowerMode: Bool { system.isLowPowerMode }
    func authorizationStatus() async -> UNAuthorizationStatus { await system.authorizationStatus() }
    func openNotificationSettings() { system.openNotificationSettings() }

    /// True while a request is pending. A second call meanwhile is ignored, so
    /// one tap sequence means one system prompt and one start.
    private(set) var isRequesting = false

    /// Asks for permission when it has not been asked, and turns notifications
    /// on once it is allowed. Marks the question as asked once the system has
    /// answered it.
    func requestAndEnable() async -> NotificationOptInOutcome {
        guard !isRequesting else { return .busy }
        isRequesting = true
        defer { isRequesting = false }

        var status = await system.authorizationStatus()
        let wasDenied = status == .denied
        if status == .notDetermined {
            let granted = await system.requestAuthorization()
            // The answer decides, not a flag set beforehand. A request that failed leaves the
            // status as it was: that is not an answer.
            status = granted ? .authorized : await system.authorizationStatus()
            if status == .notDetermined { return .undetermined }
        }
        preferences.markEventNotificationsAsked()
        switch status {
        case .authorized, .provisional, .ephemeral:
            preferences.setEventNotificationsEnabled(enabled: true)
            await lifecycle.turnedOn()
            return .enabled
        default:
            return wasDenied ? .blockedBySystem : .denied
        }
    }

    /// "Not now": the question was asked and answered, nothing changes.
    func notNow() {
        preferences.markEventNotificationsAsked()
    }

    /// Turns notifications off. Always writes off, cancels queued launches and
    /// removes what is on screen, whatever the system state.
    func turnOff() {
        preferences.setEventNotificationsEnabled(enabled: false)
        lifecycle.turnedOff()
    }

    func dismissCard() {
        preferences.dismissEventNotificationsCard()
    }
}
