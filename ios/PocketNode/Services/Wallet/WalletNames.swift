import Foundation
@preconcurrency import PocketNodeCore

/// The rules for a wallet's name, in one place so rename, add and adopt can
/// never disagree.
///
/// A name is trimmed, 1 to ``maxLength`` characters, and unique among the
/// OTHER listed wallets ignoring case. Existing duplicates (an older build
/// allowed them) are tolerated: only the name being typed is checked.
enum WalletNames {
    /// The longest name a rename accepts.
    static let maxLength = 40

    /// What checking a typed name found.
    enum Check: Equatable {
        /// The trimmed name, free to use.
        case ok(String)
        /// Empty after trimming.
        case empty
        /// Longer than ``maxLength`` after trimming.
        case tooLong
        /// Another listed wallet already has it, ignoring case.
        case duplicate
    }

    /// Trims `raw` and checks it against `records`, ignoring `excluding`
    /// (the wallet being renamed, which may keep its own name).
    static func check(_ raw: String, among records: [WalletRecord], excluding id: String? = nil) -> Check {
        let name = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if name.isEmpty { return .empty }
        if name.count > maxLength { return .tooLong }
        if isTaken(name, among: records, excluding: id) { return .duplicate }
        return .ok(name)
    }

    /// Whether another listed wallet already has `name`, ignoring case.
    static func isTaken(_ name: String, among records: [WalletRecord], excluding id: String? = nil) -> Bool {
        let wanted = name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        return records.contains { $0.id != id && $0.name.lowercased() == wanted }
    }

    /// `base` when it is free, otherwise `base 2`, `base 3` and so on. For
    /// the names the app chooses itself (an adopted wallet's default), which
    /// must never fail on a clash.
    static func uniqueDefault(_ base: String, among records: [WalletRecord]) -> String {
        guard isTaken(base, among: records) else { return base }
        var suffix = 2
        while isTaken("\(base) \(suffix)", among: records) { suffix += 1 }
        return "\(base) \(suffix)"
    }
}

extension WalletNames {
    /// The name an account gets when none is typed: "Sub-account N". When
    /// another wallet's account already has it, "<Parent> account N", and
    /// only then a counter in brackets, so no name reads like a different
    /// account number ("Sub-account 1 2" would look like account 12).
    static func accountDefault(index: Int, parentName: String, among records: [WalletRecord]) -> String {
        let plain = SubAccountNames.shared.auto(index: Int32(index))
        if !isTaken(plain, among: records) { return plain }
        let tail = " account \(index)"
        let room = max(1, maxLength - tail.count - 5)
        let parent = String(parentName.trimmingCharacters(in: .whitespacesAndNewlines).prefix(room))
        let named = parent + tail
        if !isTaken(named, among: records) { return named }
        var counter = 2
        while isTaken("\(named) (\(counter))", among: records) { counter += 1 }
        return "\(named) (\(counter))"
    }
}

/// How a wallet is named where its parent matters: the Home chip, the
/// switcher, the list and the detail. A sub-account reads
/// "Parent › <its own name>": the record's own name, so renaming it shows.
enum WalletDisplayName {
    static func text(for record: WalletRecord, in records: [WalletRecord]) -> String {
        guard let parentId = record.parentWalletId,
              let parent = records.first(where: { $0.id == parentId })
        else { return name(record.name) }
        return "\(name(parent.name)) \u{203A} \(name(record.name))"
    }

    /// A stored name as a screen shows it. The app stores the name of an
    /// account nobody named in English, "Sub-account N" (shared
    /// `SubAccountNames`), so it does not change with the language; when the
    /// stored name is exactly that, it reads from the catalog. Anything typed,
    /// and the uniqueness forms ("<Parent> account N"), read as stored. The
    /// rename field shows the stored value, not this.
    static func name(_ stored: String) -> String {
        guard let index = SubAccountNames.shared.autoIndex(name: stored)?.intValue else { return stored }
        return String(localized: "wallets.sub_account_default_name", defaultValue: "Sub-account \(index)", comment: "A sub-account's name when nobody named it. The argument is the account number")
    }
}
