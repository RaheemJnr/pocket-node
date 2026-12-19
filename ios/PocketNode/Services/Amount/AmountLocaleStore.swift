import Foundation
import Observation
@preconcurrency import PocketNodeCore
import os

extension AmountLocale {

    /// The number symbols `locale` types and shows amounts with.
    ///
    /// Number symbols, not currency ones: CKB is not an ISO currency, and the
    /// decimal pad's separator key follows the region's number format, which is
    /// exactly what a `.decimal` formatter reports. A locale whose symbols the
    /// shared validation refuses (a multi-character separator, a grouping mark
    /// outside the allowlist) falls back to "." and "," and is logged: the strict
    /// parser then refuses the other separator instead of guessing it.
    static func from(_ locale: Locale) -> AmountLocale {
        let formatter = NumberFormatter()
        formatter.locale = locale
        formatter.numberStyle = .decimal
        return from(
            decimal: formatter.decimalSeparator,
            grouping: formatter.groupingSeparator,
            zero: formatter.string(from: NSNumber(value: 0)),
            identifier: locale.identifier
        )
    }

    /// The validation step of ``from(_:)`` on its own, so a test can hand it
    /// symbols no shipping locale has.
    static func from(decimal: String?, grouping: String?, zero: String?, identifier: String) -> AmountLocale {
        if let built = AmountLocale.companion.of(
            decimal: decimal ?? ".",
            grouping: grouping ?? "",
            zeroDigit: zero ?? "0"
        ) {
            return built
        }
        amountLocaleLog.warning(
            "Number symbols for \(identifier, privacy: .public) refused, using the fallback"
        )
        return AmountLocale.companion.FALLBACK
    }
}

private let amountLocaleLog = Logger(subsystem: "com.rjnr.pocketnode", category: "AmountLocale")

/// The number symbols amounts are typed with right now, for every screen that
/// takes an amount.
///
/// One per app, built by `AppContainer` from `Locale.autoupdatingCurrent` and
/// rebuilt when the system posts `NSLocale.currentLocaleDidChangeNotification`
/// (a change of region or of Number Format in Settings while the app runs).
/// A test builds one for a fixed locale and moves it with ``update(to:)``.
///
/// The view models that hold a typed draft subscribe with ``onChange(owner:_:)``
/// so they can re-render the draft in the new symbols: a draft typed as "1,5"
/// under es_ES must not sit in the field as an error once the phone reads
/// "1.5" as the amount.
@MainActor
@Observable
final class AmountLocaleStore {

    private(set) var current: AmountLocale

    private struct Listener {
        weak var owner: AnyObject?
        let handler: @MainActor (_ old: AmountLocale, _ new: AmountLocale) -> Void
    }

    @ObservationIgnored private var listeners: [Listener] = []
    @ObservationIgnored private var observer: (any NSObjectProtocol)?

    /// A store fixed to `locale` until ``update(to:)`` moves it.
    init(locale: Locale) {
        current = AmountLocale.from(locale)
    }

    /// The app's store: the device's locale, kept current.
    static func followingDevice(center: NotificationCenter = .default) -> AmountLocaleStore {
        let store = AmountLocaleStore(locale: .autoupdatingCurrent)
        store.observer = center.addObserver(
            forName: NSLocale.currentLocaleDidChangeNotification,
            object: nil,
            queue: .main
        ) { [weak store] _ in
            MainActor.assumeIsolated {
                store?.update(to: .autoupdatingCurrent)
            }
        }
        return store
    }

    /// Rebuilds the symbols from `locale` and tells the subscribers, but only
    /// when they actually changed.
    func update(to locale: Locale) {
        let next = AmountLocale.from(locale)
        guard next != current else { return }
        let old = current
        current = next
        listeners.removeAll { $0.owner == nil }
        for listener in listeners where listener.owner != nil {
            listener.handler(old, next)
        }
    }

    /// Calls `handler` with the old and the new symbols after every change, for
    /// as long as `owner` is alive. The handler must not hold `owner` strongly.
    func onChange(owner: AnyObject, _ handler: @escaping @MainActor (_ old: AmountLocale, _ new: AmountLocale) -> Void) {
        listeners.removeAll { $0.owner == nil }
        listeners.append(Listener(owner: owner, handler: handler))
    }
}

/// What a typed draft becomes when the locale changes under it.
enum AmountDraft {

    /// `text`, typed and accepted under `old`, as it should read under `new`.
    ///
    /// Kept as typed when it still means the same amount under `new`; otherwise
    /// the amount it meant is written out again with `formatCkbForInput`, so
    /// "1,5" typed under es_ES becomes "1.5" under en_US rather than an error.
    /// The separator alone becomes empty. Anything else (empty, or a text
    /// `old` itself refuses, such as a draft kept from before an earlier
    /// change) is left alone. That is safe because every draft was accepted
    /// under some locale, and a text with no grouping and one decimal mark
    /// means the same amount under every locale that accepts it.
    static func rerender(_ text: String, from old: AmountLocale, to new: AmountLocale) -> String {
        let before = parseCkbAmount(text: text, locale: old)
        if before is AmountParseIncomplete { return "" }
        guard let shannons = before.shannonsOrNull()?.int64Value, shannons >= 0 else { return text }
        if parseCkbAmount(text: text, locale: new).shannonsOrNull()?.int64Value == shannons { return text }
        return formatCkbForInput(shannons: shannons, locale: new)
    }
}
