import Foundation
import UIKit

/// Whether the device's protected data (data protection classes, the
/// `UserDefaults` plist among them) is available right now, readable from
/// any thread.
///
/// `UIApplication.isProtectedDataAvailable` may only be read on the main
/// actor, but ``InstallMarker`` is also asked from inside `WalletKeyStore`'s
/// actor. So the answer is cached here: read on the main actor when the
/// monitor starts, then kept current by the system's became-available and
/// will-become-unavailable notifications. Until ``start()`` has run it
/// answers false, the safe side: an install check then writes nothing to
/// `UserDefaults`, the write that can replace the real defaults plist while
/// it is unreadable (a prewarm launch before the first unlock).
final class ProtectedDataMonitor: @unchecked Sendable {
    static let shared = ProtectedDataMonitor()

    private let lock = NSLock()
    private var available = false
    private var observers: [NSObjectProtocol] = []

    var isAvailable: Bool {
        lock.lock()
        defer { lock.unlock() }
        return available
    }

    private func set(_ value: Bool) {
        lock.lock()
        defer { lock.unlock() }
        available = value
    }

    /// Reads the current state and starts following it. Idempotent.
    ///
    /// Started from `AppContainer.init`, which runs before launch finishes,
    /// when the system can still report protected data as unavailable on an
    /// unlocked device; and no became-available notification follows, since
    /// it never became unavailable. So the flag is also re-read when launch
    /// finishes and whenever the app becomes active (and `RootView` calls
    /// ``refresh()`` on every return to the front).
    @MainActor
    func start() {
        refresh()
        guard observers.isEmpty else { return }
        let center = NotificationCenter.default
        observers.append(center.addObserver(
            forName: UIApplication.protectedDataDidBecomeAvailableNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in self?.set(true) })
        observers.append(center.addObserver(
            forName: UIApplication.protectedDataWillBecomeUnavailableNotification,
            object: nil,
            queue: .main
        ) { [weak self] _ in self?.set(false) })
        for name in [UIApplication.didFinishLaunchingNotification, UIApplication.didBecomeActiveNotification] {
            observers.append(center.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.refresh() }
            })
        }
    }

    /// Re-reads the system's answer. Cheap; main actor only.
    @MainActor
    func refresh() {
        set(UIApplication.shared.isProtectedDataAvailable)
    }
}
