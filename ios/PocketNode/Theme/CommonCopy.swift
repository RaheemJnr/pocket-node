import Foundation

/// The few words every screen shares: dismiss and confirm buttons and the
/// loading label. One key each, so a translator answers them once.
enum CommonCopy {
    static var cancel: String {
        String(localized: "common.cancel", defaultValue: "Cancel", comment: "Button that dismisses a sheet, alert or prompt without acting")
    }
    static var ok: String {
        String(localized: "common.ok", defaultValue: "OK", comment: "Button that acknowledges an alert")
    }
    static var close: String {
        String(localized: "common.close", defaultValue: "Close", comment: "Button that closes a sheet")
    }
    static var done: String {
        String(localized: "common.done", defaultValue: "Done", comment: "Button that finishes a flow and closes it")
    }
    static var retry: String {
        String(localized: "common.retry", defaultValue: "Retry", comment: "Button that tries a failed action again")
    }
    static var continueButton: String {
        String(localized: "common.continue", defaultValue: "Continue", comment: "Button that moves to the next step")
    }
    static var loading: String {
        String(localized: "common.loading", defaultValue: "Loading", comment: "Accessibility label of a spinner")
    }
    static var loadingEllipsis: String {
        String(localized: "common.loading_ellipsis", defaultValue: "Loading...", comment: "Placeholder text while something loads")
    }
    static var notNow: String {
        String(localized: "common.not_now", defaultValue: "Not now", comment: "Button that postpones an offer or a prompt")
    }
}
