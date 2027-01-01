import Foundation
import Observation
@preconcurrency import PocketNodeCore
import UIKit

/// Backs Node Status's "App errors" section over the shared `ErrorJournal`.
@MainActor
@Observable
final class AppErrorsModel {

    /// How many entries the screen draws. Copy all takes every one.
    static let shownCount = 5

    /// Newest first.
    private(set) var entries: [ErrorJournal.Entry] = []

    @ObservationIgnored private let journal: ErrorJournal
    @ObservationIgnored private let copy: @MainActor (String) -> Void

    init(journal: ErrorJournal, copy: @escaping @MainActor (String) -> Void = { UIPasteboard.general.string = $0 }) {
        self.journal = journal
        self.copy = copy
    }

    func reload() {
        entries = Array(journal.entries().reversed().prefix(Self.shownCount))
    }

    /// The shared export format, the same text Android copies.
    func copyAll() {
        copy(journal.dump())
    }

    func clear() {
        journal.clear()
        reload()
    }

    /// "MM-dd HH:mm [tag] message", as Android's card writes it.
    static func line(_ entry: ErrorJournal.Entry) -> String {
        let format = DateFormatter()
        format.locale = Locale(identifier: "en_US_POSIX")
        format.dateFormat = "MM-dd HH:mm"
        let time = format.string(from: Date(timeIntervalSince1970: TimeInterval(entry.atMs) / 1000))
        return "\(time) [\(entry.tag)] \(entry.message)"
    }
}
