import UIKit
import XCTest

@testable import PocketNode

/// The protected-data flag the install marker reads before writing
/// `UserDefaults`.
@MainActor
final class ProtectedDataMonitorTests: XCTestCase {
    override func tearDown() async throws {
        // Fake notifications below reach the shared monitor too.
        ProtectedDataMonitor.shared.refresh()
    }

    private func settle() async throws {
        try await Task.sleep(nanoseconds: 50_000_000)
    }

    /// The host app started the shared monitor in `AppContainer.init`, before
    /// launch finished. Once the app is active it must agree with the system
    /// (review round 5: it used to stay false for the whole process, so the
    /// defaults marker was never written).
    func testTheSharedMonitorMatchesTheSystemOnceTheAppIsActive() async throws {
        for _ in 0..<100 where UIApplication.shared.applicationState != .active {
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        XCTAssertEqual(UIApplication.shared.applicationState, .active, "the host app should be active")
        XCTAssertEqual(ProtectedDataMonitor.shared.isAvailable, UIApplication.shared.isProtectedDataAvailable)
    }

    func testANewMonitorAnswersFalseUntilStarted() {
        XCTAssertFalse(ProtectedDataMonitor().isAvailable)
    }

    func testItFollowsTheProtectedDataNotifications() async throws {
        let monitor = ProtectedDataMonitor()
        monitor.start()
        monitor.start()
        XCTAssertEqual(monitor.isAvailable, UIApplication.shared.isProtectedDataAvailable)

        NotificationCenter.default.post(name: UIApplication.protectedDataWillBecomeUnavailableNotification, object: nil)
        try await settle()
        XCTAssertFalse(monitor.isAvailable)

        NotificationCenter.default.post(name: UIApplication.protectedDataDidBecomeAvailableNotification, object: nil)
        try await settle()
        XCTAssertTrue(monitor.isAvailable)
    }

    /// A stale false (read too early, with no became-available notification
    /// to follow) is corrected when the app becomes active, or by a refresh.
    func testBecomingActiveOrARefreshReReadsTheSystem() async throws {
        let monitor = ProtectedDataMonitor()
        monitor.start()
        NotificationCenter.default.post(name: UIApplication.protectedDataWillBecomeUnavailableNotification, object: nil)
        try await settle()
        XCTAssertFalse(monitor.isAvailable)

        NotificationCenter.default.post(name: UIApplication.didBecomeActiveNotification, object: nil)
        try await settle()
        XCTAssertEqual(monitor.isAvailable, UIApplication.shared.isProtectedDataAvailable)

        NotificationCenter.default.post(name: UIApplication.protectedDataWillBecomeUnavailableNotification, object: nil)
        try await settle()
        monitor.refresh()
        XCTAssertEqual(monitor.isAvailable, UIApplication.shared.isProtectedDataAvailable)
    }
}
