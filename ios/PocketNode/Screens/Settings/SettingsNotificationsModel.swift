import Foundation
import Observation
import UserNotifications

/// Backs the Settings "Notifications" section.
///
/// The toggle shows what the user saved. When the system blocks notifications
/// (denied in iPhone Settings, Background App Refresh off, Low Power Mode) the
/// toggle stays as saved and a status line under it says why. Turning it off
/// always writes off and cancels the queued launches.
@MainActor
@Observable
final class SettingsNotificationsModel {
    /// The saved choice.
    private(set) var isOn = false
    /// Why notifications may not arrive, under the toggle.
    private(set) var lines: [NotificationStatusLine] = []
    /// The system's current answer.
    private(set) var authorization: UNAuthorizationStatus = .notDetermined

    @ObservationIgnored private let optIn: NotificationOptIn

    init(optIn: NotificationOptIn) {
        self.optIn = optIn
        isOn = optIn.isEnabled
    }

    /// True when the system is the blocker, so the section offers "Open Settings".
    var systemIsOff: Bool { lines.contains(.systemOff) }

    /// Re-reads the saved choice and the system state. On every appearance and
    /// whenever the app comes back to the front.
    func refresh() async {
        isOn = optIn.isEnabled
        authorization = await optIn.authorizationStatus()
        lines = NotificationStatusLine.lines(
            enabled: isOn,
            authorization: authorization,
            refreshAvailable: optIn.backgroundRefreshAvailable,
            lowPower: optIn.isLowPowerMode
        )
    }

    /// True while a toggle change is being handled. The toggle is off meanwhile,
    /// so a second tap cannot start a second request.
    private(set) var isWorking = false

    /// The toggle was flipped.
    func setOn(_ on: Bool) async {
        guard !isWorking else { return }
        isWorking = true
        defer { isWorking = false }
        if on {
            // Blocked by the system: the only way forward is iPhone Settings.
            if await optIn.authorizationStatus() == .denied {
                optIn.openNotificationSettings()
            } else {
                _ = await optIn.requestAndEnable()
            }
        } else {
            optIn.turnOff()
        }
        await refresh()
    }

    func openSystemSettings() {
        optIn.openNotificationSettings()
    }
}
