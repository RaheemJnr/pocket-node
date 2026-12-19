import SafariServices
import SwiftUI

/// The pages Settings > Help & about opens. The same addresses Android uses
/// (`GITHUB_URL` and `PRIVACY_URL` in `ui/screens/settings/SettingsScreen.kt`),
/// so the two apps point at one source tree and one privacy policy.
enum SettingsLinks {
    static let openSource = URL(string: "https://github.com/RaheemJnr/pocket-node/")!
    static let privacyPolicy = URL(string: "https://pocket-node.com/privacy")!
}

/// The version row's value: `CFBundleShortVersionString (CFBundleVersion)`,
/// both from `ios/project.yml`. No hidden tap and no update row: the App Store
/// updates the app.
enum AppVersion {
    static func label(_ info: [String: Any]?) -> String {
        let short = (info?["CFBundleShortVersionString"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        let build = (info?["CFBundleVersion"] as? String).flatMap { $0.isEmpty ? nil : $0 }
        switch (short, build) {
        case let (short?, build?): return "\(short) (\(build))"
        case let (short?, nil): return short
        case let (nil, build?): return build
        case (nil, nil): return "-"
        }
    }

    static var current: String { label(Bundle.main.infoDictionary) }
}

/// A page to show in the in-app Safari view.
struct ExternalPage: Identifiable, Equatable {
    let url: URL
    var id: String { url.absoluteString }
}

/// `SFSafariViewController`, the iOS counterpart of the Custom Tabs Android
/// opens these pages in: the page loads inside the app, with Safari's own
/// address bar so the reader can see where they are, and Done brings them
/// back to Settings.
struct SafariView: UIViewControllerRepresentable {
    let url: URL

    func makeUIViewController(context: Context) -> SFSafariViewController {
        let controller = SFSafariViewController(url: url)
        controller.dismissButtonStyle = .done
        return controller
    }

    func updateUIViewController(_ controller: SFSafariViewController, context: Context) {}
}
