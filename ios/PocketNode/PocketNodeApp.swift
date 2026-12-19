import SwiftUI

@main
struct PocketNodeApp: App {
    /// The delegate owns the one `AppContainer` for the process; this struct
    /// only reads it.
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate

    var body: some Scene {
        WindowGroup {
            RootView()
                .environment(delegate.container)
        }
    }
}
