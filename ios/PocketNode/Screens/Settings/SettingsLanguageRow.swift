import SwiftUI
import UIKit

/// The Language row in Settings: the language the app is showing, and a tap
/// that opens Pocket Node's page in the Settings app, where iOS offers the
/// app's languages. iOS owns the choice and restarts the app when it changes,
/// so there is nothing to store here and the node is not touched.
///
/// iOS offers a per-app language only when the phone has two or more
/// preferred languages. With one, the app's page in the Settings app has no
/// Language entry, so the row says what to do first.
///
/// The row sets no colours or background of its own, so the list it sits in
/// styles it.
struct SettingsLanguageRow: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            button
            if SettingsLanguage.needsSecondLanguage() {
                Text(SettingsLanguage.hint)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("settings.language.hint")
            }
        }
    }

    private var button: some View {
        Button(action: Self.openAppSettings) {
            HStack {
                Label(SettingsLanguage.title, systemImage: "globe")
                Spacer(minLength: 0)
                // Wraps rather than truncates, like the other value rows.
                Text(SettingsLanguage.currentName())
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.trailing)
                    .fixedSize(horizontal: false, vertical: true)
                Image(systemName: "arrow.up.right")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
        .accessibilityIdentifier("settings.language")
    }

    private static func openAppSettings() {
        guard let url = URL(string: UIApplication.openSettingsURLString) else { return }
        UIApplication.shared.open(url)
    }
}

/// The words and the language name the Language row shows.
enum SettingsLanguage {
    static var title: String {
        String(localized: "settings.language", defaultValue: "Language", comment: "Settings row that opens the app's page in the iOS Settings app, where the app language is chosen. Its value is the language in use, written in that language")
    }

    static var hint: String {
        String(localized: "settings.language.hint", defaultValue: "To choose a language for Pocket Node, first add a second language in the Settings app, under General, Language & Region.", comment: "Shown under the Language row in Settings when the phone has only one preferred language, because iOS then offers no per-app language choice")
    }

    /// True when the phone has fewer than two preferred languages, which is
    /// when iOS shows no Language entry on the app's page in the Settings app.
    /// A language picked there keeps the phone's other languages in the list,
    /// so the hint stays away once a choice exists.
    static func needsSecondLanguage(preferredLanguages: [String] = Locale.preferredLanguages) -> Bool {
        Set(preferredLanguages).count < 2
    }

    /// The language the app is showing, written in that language.
    static func currentName(bundle: Bundle = .main) -> String {
        ownName(for: bundle.preferredLocalizations.first ?? "en")
    }

    /// A language's name written in that language: "English", "Español",
    /// "Русский", "简体中文". Falls back to the identifier itself.
    static func ownName(for identifier: String) -> String {
        let locale = Locale(identifier: identifier)
        guard let name = locale.localizedString(forIdentifier: identifier), !name.isEmpty else {
            return identifier
        }
        return name.prefix(1).uppercased(with: locale) + name.dropFirst()
    }
}
