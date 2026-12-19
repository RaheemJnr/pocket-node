import Foundation
@preconcurrency import UserNotifications

/// One notification, as the system is asked to show it.
struct PostedNotification: Equatable, Sendable {
    let identifier: String
    let title: String
    let body: String
    let walletId: String
    let categoryIdentifier: String
}

/// One notification the system is still showing.
struct DeliveredNotification: Equatable, Sendable {
    let identifier: String
    let walletId: String?
}

/// The slice of `UNUserNotificationCenter` the poster uses, so a test can see
/// what would be shown without asking the system for anything.
protocol NotificationDelivering: Sendable {
    func authorizationStatus() async -> UNAuthorizationStatus
    func add(_ notification: PostedNotification) async throws
    func delivered() async -> [DeliveredNotification]
    func removeDelivered(identifiers: [String])
    /// Every shown and every pending notification of this app.
    func removeEverything()
}

/// What the app shows for a wallet event, as a protocol for the pass runner's
/// tests. ``NotificationPoster`` is the real one.
@MainActor
protocol EventPosting: AnyObject {
    /// Shows the notification for `event`. False when nothing was shown
    /// because the system would not display it.
    func post(_ event: WalletEvent) async throws -> Bool

    /// Removes the notifications still shown for a wallet that was removed.
    func removeDelivered(forWallet walletId: String) async

    /// Removes every shown and pending wallet notification (the Forgot PIN erase).
    func removeAll()
}

/// Posts the wallet event notifications: CKB received and Nervos DAO unlock
/// ready.
///
/// The text is fixed. It never carries an amount or a wallet name (either
/// would show on a lock screen). The notification identifier is the event's
/// claim key, so a repost of the same event replaces the earlier notification
/// instead of adding one, and `userInfo["walletId"]` lets a removed wallet's
/// notifications be found and cleared.
///
/// It posts nothing when the user has not allowed notifications.
@MainActor
final class NotificationPoster: EventPosting {
    /// The category every wallet event carries. Registered once at launch with
    /// ``category()``; its `hiddenPreviewsBodyPlaceholder` is what a locked
    /// screen shows when previews are hidden.
    nonisolated static let categoryIdentifier = "wallet.event"
    nonisolated static let hiddenPreviewsPlaceholder = "Pocket Node"
    nonisolated static let walletIdKey = "walletId"

    private let delivery: any NotificationDelivering

    init(delivery: any NotificationDelivering = SystemNotificationDelivery()) {
        self.delivery = delivery
    }

    /// The category to register with `setNotificationCategories`.
    nonisolated static func category() -> UNNotificationCategory {
        UNNotificationCategory(
            identifier: categoryIdentifier,
            actions: [],
            intentIdentifiers: [],
            hiddenPreviewsBodyPlaceholder: hiddenPreviewsPlaceholder,
            options: []
        )
    }

    /// Title and body for an event. Fixed text; see the type's note.
    nonisolated static func text(for kind: WalletEvent.Kind) -> (title: String, body: String) {
        switch kind {
        case .received(let count):
            return (
                NotificationsCopy.receivedTitle,
                count > 1
                    ? NotificationsCopy.receivedBodyMany
                    : NotificationsCopy.receivedBody
            )
        case .daoUnlockReady:
            return (
                NotificationsCopy.daoUnlockTitle,
                NotificationsCopy.daoUnlockBody
            )
        }
    }

    func post(_ event: WalletEvent) async throws -> Bool {
        switch await delivery.authorizationStatus() {
        case .authorized, .provisional, .ephemeral:
            break
        default:
            return false
        }
        let text = Self.text(for: event.kind)
        try await delivery.add(PostedNotification(
            identifier: event.claimKey,
            title: text.title,
            body: text.body,
            walletId: event.walletId,
            categoryIdentifier: Self.categoryIdentifier
        ))
        return true
    }

    func removeAll() {
        delivery.removeEverything()
    }

    func removeDelivered(forWallet walletId: String) async {
        let identifiers = await delivery.delivered()
            .filter { $0.walletId == walletId }
            .map(\.identifier)
        guard !identifiers.isEmpty else { return }
        delivery.removeDelivered(identifiers: identifiers)
    }
}

/// `UNUserNotificationCenter`, for real.
struct SystemNotificationDelivery: NotificationDelivering {
    func authorizationStatus() async -> UNAuthorizationStatus {
        await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    func add(_ notification: PostedNotification) async throws {
        let content = UNMutableNotificationContent()
        content.title = notification.title
        content.body = notification.body
        content.sound = .default
        content.categoryIdentifier = notification.categoryIdentifier
        content.userInfo = [NotificationPoster.walletIdKey: notification.walletId]
        // No trigger: shown now. The identifier is the claim key.
        let request = UNNotificationRequest(identifier: notification.identifier, content: content, trigger: nil)
        try await UNUserNotificationCenter.current().add(request)
    }

    func delivered() async -> [DeliveredNotification] {
        await UNUserNotificationCenter.current().deliveredNotifications().map {
            DeliveredNotification(
                identifier: $0.request.identifier,
                walletId: $0.request.content.userInfo[NotificationPoster.walletIdKey] as? String
            )
        }
    }

    func removeDelivered(identifiers: [String]) {
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: identifiers)
    }

    func removeEverything() {
        let center = UNUserNotificationCenter.current()
        center.removeAllDeliveredNotifications()
        center.removeAllPendingNotificationRequests()
    }
}
