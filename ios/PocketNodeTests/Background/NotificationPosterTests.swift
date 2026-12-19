import UserNotifications
import XCTest

@testable import PocketNode

@MainActor
final class NotificationPosterTests: XCTestCase {
    private var delivery: FakeDelivery!
    private var poster: NotificationPoster!

    override func setUp() async throws {
        delivery = FakeDelivery()
        poster = NotificationPoster(delivery: delivery)
    }

    func testIdentifierIsClaimKey() async throws {
        let event = BackgroundFixtures.received("w1", key: "rx:TESTNET:w1:0xabc")

        let first = try await poster.post(event)
        // A repost of the same event carries the same identifier, so the system
        // replaces the earlier notification instead of adding one.
        let second = try await poster.post(event)
        XCTAssertTrue(first)
        XCTAssertTrue(second)

        XCTAssertEqual(delivery.added.map(\.identifier), ["rx:TESTNET:w1:0xabc", "rx:TESTNET:w1:0xabc"])
        XCTAssertEqual(delivery.added.first?.walletId, "w1")
        XCTAssertEqual(delivery.added.first?.categoryIdentifier, "wallet.event")

        let unlock = WalletEvent(claimKey: "dao:TESTNET:w1:0xdd:0", walletId: "w1", kind: .daoUnlockReady)
        let third = try await poster.post(unlock)
        XCTAssertTrue(third)
        XCTAssertEqual(delivery.added.last?.identifier, "dao:TESTNET:w1:0xdd:0")
    }

    func testBodyHasNoAmountOrName() {
        let kinds: [WalletEvent.Kind] = [.received(count: 1), .received(count: 4), .daoUnlockReady]
        for kind in kinds {
            let text = NotificationPoster.text(for: kind)
            for string in [text.title, text.body] {
                XCTAssertNil(string.rangeOfCharacter(from: .decimalDigits), "no amount or count in: \(string)")
                XCTAssertFalse(string.contains("Wallet"), "no wallet name in: \(string)")
                XCTAssertFalse(string.contains("\u{2014}"), "no em dash in: \(string)")
            }
        }
        XCTAssertEqual(NotificationPoster.text(for: .received(count: 1)).title, "CKB received")
        XCTAssertEqual(NotificationPoster.text(for: .received(count: 1)).body, "Open Pocket Node to see the details.")
        XCTAssertEqual(
            NotificationPoster.text(for: .received(count: 3)).body,
            "New payments arrived. Open Pocket Node to see the details."
        )
        XCTAssertEqual(NotificationPoster.text(for: .daoUnlockReady).title, "Nervos DAO unlock ready")
        XCTAssertEqual(
            NotificationPoster.text(for: .daoUnlockReady).body,
            "A withdrawal can be unlocked now. Open Pocket Node to unlock it."
        )
    }

    func testTheNamedWalletNeverReachesTheText() async throws {
        let event = WalletEvent(claimKey: "rx:TESTNET:Alex Savings:0x1", walletId: "Alex Savings", kind: .received(count: 2))
        _ = try await poster.post(event)
        let added = try XCTUnwrap(delivery.added.first)
        XCTAssertFalse(added.title.contains("Alex"))
        XCTAssertFalse(added.body.contains("Alex"))
    }

    func testCategoryHidesPreviewsBehindTheAppName() {
        let category = NotificationPoster.category()
        XCTAssertEqual(category.identifier, "wallet.event")
        XCTAssertEqual(category.hiddenPreviewsBodyPlaceholder, "Pocket Node")
    }

    func testPostsNothingWhenAuthorizationIsNotGranted() async throws {
        for status in [UNAuthorizationStatus.denied, .notDetermined] {
            delivery.status = status
            let shown = try await poster.post(BackgroundFixtures.received("w1"))
            XCTAssertFalse(shown, "\(status.rawValue)")
        }
        XCTAssertTrue(delivery.added.isEmpty)

        for status in [UNAuthorizationStatus.authorized, .provisional, .ephemeral] {
            delivery.status = status
            let shown = try await poster.post(BackgroundFixtures.received("w1"))
            XCTAssertTrue(shown, "\(status.rawValue)")
        }
    }

    func testRemovalClearsDelivered() async {
        delivery.setDelivered([
            DeliveredNotification(identifier: "rx:TESTNET:w1:0x1", walletId: "w1"),
            DeliveredNotification(identifier: "dao:TESTNET:w1:0x2:0", walletId: "w1"),
            DeliveredNotification(identifier: "rx:TESTNET:w2:0x3", walletId: "w2"),
            DeliveredNotification(identifier: "someone-else", walletId: nil),
        ])

        await poster.removeDelivered(forWallet: "w1")

        XCTAssertEqual(delivery.removed, ["rx:TESTNET:w1:0x1", "dao:TESTNET:w1:0x2:0"], "only that wallet's notifications")

        await poster.removeDelivered(forWallet: "w9")
        XCTAssertEqual(delivery.removed.count, 2, "nothing shown for the wallet, nothing removed")
    }

    func testRemoveAllClearsEveryShownAndPendingNotification() {
        poster.removeAll()
        XCTAssertEqual(delivery.removed, ["*"])
    }

    func testAForegroundNotificationIsNotShown() {
        XCTAssertEqual(NotificationPresentation.foreground, [])
    }
}
