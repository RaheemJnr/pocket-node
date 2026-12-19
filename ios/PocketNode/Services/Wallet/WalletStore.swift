import Foundation
import os

/// Metadata for one wallet.
///
/// Field names mirror Android's `WalletEntity`
/// (`android/app/.../data/database/entity/WalletEntity.kt`) so the list can
/// move to a shared table one day without renaming anything; the mapping is
/// pinned on the shared `WalletRow`. `mnemonicBackedUp` lives on Android's
/// separate `key_material` table (`KeyMaterialEntity`); it is folded in here.
///
/// `parentWalletId`, `accountIndex`, `colorIndex` and `lastActiveAt` arrived
/// with the wallet list. A record written before them decodes with their
/// defaults (no parent, account 0, colour 0, last active when created), so an
/// older `wallet.json` reads unchanged.
struct WalletRecord: Codable, Equatable {
    let id: String
    let name: String
    /// "mnemonic" | "raw_key" — matches Android's `WalletEntity.type`.
    let type: String
    /// BIP44 path; `nil` for a raw-key wallet.
    let derivationPath: String?
    let mainnetAddress: String
    let testnetAddress: String
    let mnemonicBackedUp: Bool
    let createdAt: Int64
    /// The wallet this one is an HD sub-account of; `nil` for a top-level one.
    let parentWalletId: String?
    /// BIP44 account index; 0 for a top-level wallet.
    let accountIndex: Int
    /// Which of the palette's colours the wallet is drawn in.
    let colorIndex: Int
    /// Epoch ms of the last time this wallet was made active. The sync cap
    /// keeps the most recently active wallets.
    let lastActiveAt: Int64

    init(
        id: String,
        name: String,
        type: String,
        derivationPath: String? = nil,
        mainnetAddress: String,
        testnetAddress: String,
        mnemonicBackedUp: Bool = false,
        createdAt: Int64,
        parentWalletId: String? = nil,
        accountIndex: Int = 0,
        colorIndex: Int = 0,
        lastActiveAt: Int64? = nil
    ) {
        self.id = id
        self.name = name
        self.type = type
        self.derivationPath = derivationPath
        self.mainnetAddress = mainnetAddress
        self.testnetAddress = testnetAddress
        self.mnemonicBackedUp = mnemonicBackedUp
        self.createdAt = createdAt
        self.parentWalletId = parentWalletId
        self.accountIndex = accountIndex
        self.colorIndex = colorIndex
        self.lastActiveAt = lastActiveAt ?? createdAt
    }

    enum CodingKeys: String, CodingKey {
        case id, name, type, derivationPath, mainnetAddress, testnetAddress
        case mnemonicBackedUp, createdAt
        case parentWalletId, accountIndex, colorIndex, lastActiveAt
    }

    /// Every key decoded explicitly, the four list fields with their defaults
    /// when absent, so a record written before them still decodes.
    init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        id = try container.decode(String.self, forKey: .id)
        name = try container.decode(String.self, forKey: .name)
        type = try container.decode(String.self, forKey: .type)
        derivationPath = try container.decodeIfPresent(String.self, forKey: .derivationPath)
        mainnetAddress = try container.decode(String.self, forKey: .mainnetAddress)
        testnetAddress = try container.decode(String.self, forKey: .testnetAddress)
        mnemonicBackedUp = try container.decode(Bool.self, forKey: .mnemonicBackedUp)
        createdAt = try container.decode(Int64.self, forKey: .createdAt)
        parentWalletId = try container.decodeIfPresent(String.self, forKey: .parentWalletId)
        accountIndex = try container.decodeIfPresent(Int.self, forKey: .accountIndex) ?? 0
        colorIndex = try container.decodeIfPresent(Int.self, forKey: .colorIndex) ?? 0
        lastActiveAt = try container.decodeIfPresent(Int64.self, forKey: .lastActiveAt) ?? createdAt
    }

    /// True when this wallet has a recovery phrase of its own to back up and
    /// reveal: a phrase wallet that is not a sub-account. A sub-account
    /// derives from its parent's phrase, so it has none.
    ///
    /// Every "does this wallet have a phrase" decision reads this, never
    /// `type == mnemonic` alone (see `HasOwnPhraseSourceGuardTests`).
    var hasOwnPhrase: Bool {
        // The literal is `WalletCreator.typeMnemonic`, which is main-actor
        // isolated and so cannot be read from this plain value type.
        type == "mnemonic" && parentWalletId == nil
    }

    /// This record with `mnemonicBackedUp` replaced and every other field,
    /// the list fields included, carried over.
    func with(mnemonicBackedUp: Bool) -> WalletRecord {
        copy(mnemonicBackedUp: mnemonicBackedUp)
    }

    /// This record with `name` replaced and every other field carried over.
    func with(name: String) -> WalletRecord {
        copy(name: name)
    }

    /// This record with `lastActiveAt` replaced and every other field carried
    /// over.
    func with(lastActiveAt: Int64) -> WalletRecord {
        copy(lastActiveAt: lastActiveAt)
    }

    /// A full-field copy. Every field is a parameter, each defaulting to this
    /// record's own value, so a copy site cannot silently reset a field it
    /// does not name (the list fields arrived after most copy sites were
    /// written). `parentWalletId` is double optional: `.some(nil)` clears it,
    /// leaving it out keeps it.
    fileprivate func copy(
        name: String? = nil,
        mnemonicBackedUp: Bool? = nil,
        parentWalletId: String?? = nil,
        accountIndex: Int? = nil,
        colorIndex: Int? = nil,
        lastActiveAt: Int64? = nil
    ) -> WalletRecord {
        WalletRecord(
            id: id,
            name: name ?? self.name,
            type: type,
            derivationPath: derivationPath,
            mainnetAddress: mainnetAddress,
            testnetAddress: testnetAddress,
            mnemonicBackedUp: mnemonicBackedUp ?? self.mnemonicBackedUp,
            createdAt: createdAt,
            parentWalletId: parentWalletId ?? self.parentWalletId,
            accountIndex: accountIndex ?? self.accountIndex,
            colorIndex: colorIndex ?? self.colorIndex,
            lastActiveAt: lastActiveAt ?? self.lastActiveAt
        )
    }
}

/// The wallets on this device and which one is active.
///
/// `activeWalletId` is the one place the active wallet is recorded on iOS. The
/// UserDefaults `active_wallet_id` key is not used, and nothing derived from
/// this (the sync layer's copies) is ever written back.
struct WalletList: Equatable {
    var records: [WalletRecord]
    var activeWalletId: String

    /// The active record. Every list this store hands out has been validated,
    /// so it is always there.
    var active: WalletRecord { records.first { $0.id == activeWalletId }! }

    /// Non-empty, every id non-blank and unique, the active id among them.
    /// Structure only: an id that cannot name a key slot still counts, so it
    /// reaches `LaunchGate` as unreadable metadata exactly as it always has.
    var isStructurallyValid: Bool {
        let ids = records.map(\.id)
        return !ids.isEmpty
            // Blank as Kotlin's `isBlank` reads it, so every list this
            // accepts is one `SyncWalletDirectory.replace` accepts too.
            && !ids.contains(where: { $0.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty })
            && Set(ids).count == ids.count
            && ids.contains(activeWalletId)
    }
}

/// What one read of `wallet.json` found.
enum WalletListState: Equatable {
    /// No file: no wallet on this device.
    case missing
    /// The file is there but could not be read (a launch while the device is
    /// locked, or another read error), or it is a newer build's list whose
    /// active record this build cannot decode. Nothing is known about its
    /// contents, so it is never set aside, rebuilt or written.
    case unreadable
    /// Read, but not a wallet list or record this build understands.
    case undecodable
    /// A list. `isReadOnly` when it was written by a newer build (format above
    /// 2): it is read through the active record a newer build keeps at the top
    /// level, and never written over.
    case loaded(WalletList, isReadOnly: Bool)
}

enum WalletStoreError: Error, Equatable {
    /// The file could not be read, so writing it could lose what is in it.
    case unreadable
    /// The file was written by a newer build; this one must not overwrite it.
    case newerFormat
    /// The id does not match the list it was meant for.
    case walletIdMismatch
    /// There is no list to change, or the change would leave it empty.
    case emptyList
    /// ``WalletStore/beginAdd(_:)`` was given an id that is already listed
    /// or already being added. Nothing was written.
    case duplicateId
    /// ``WalletStore/remove(id:makeActive:now:)`` was asked to remove a wallet
    /// that still has accounts derived from it, listed or pending. The count
    /// is how many. Nothing was written.
    case hasSubAccounts(Int)
}

/// The record that a wallet was removed from the list, kept until its keys
/// and data are gone.
///
/// Written in the SAME atomic write that drops the wallet's record
/// (``WalletStore/remove(id:makeActive:now:)``), so a tombstone always means
/// "this id was deliberately removed and is no longer listed". That, and not
/// a read that can come back empty, is what lets the launch delete the keys
/// (``RemovedWalletPlanner``). The key id is `WalletKeyID(id)`, never stored.
struct RemovedWallet: Codable, Equatable {
    let id: String
    /// Epoch ms of the removal.
    let removedAt: Int64
    /// The wallet's envelope and Secure Enclave key are confirmed gone.
    var keysGone: Bool
    /// The networks (`"mainnet"`, `"testnet"`) whose database rows are purged.
    var purgedNetworks: [String]

    init(id: String, removedAt: Int64, keysGone: Bool = false, purgedNetworks: [String] = []) {
        self.id = id
        self.removedAt = removedAt
        self.keysGone = keysGone
        self.purgedNetworks = purgedNetworks
    }
}

/// `wallet.json` as a version 2 list document.
///
/// On disk the active record's own keys sit at the top level (the "v1
/// projection"), beside `format`, `activeWalletId` and `wallets`. A build from
/// before the list decodes the top level as its single `WalletRecord`
/// (`JSONDecoder` ignores the keys it does not know), so a downgrade still
/// opens the active wallet. This build never reads the projection of a format
/// 2 document: the list is the truth.
private struct WalletListDocument: Encodable {
    static let currentFormat = 2

    let list: WalletList
    /// Wallets whose add has started but not finished (``WalletStore/beginAdd(_:)``).
    /// Written only when there are any, so a list with none is byte for byte
    /// what it was before the journal existed.
    let pending: [WalletRecord]
    /// Wallets removed from the list whose keys or data are not yet cleaned
    /// up (``RemovedWallet``). Written only when there are any.
    let removed: [RemovedWallet]

    private enum DocumentKeys: String, CodingKey {
        case format, activeWalletId, wallets, pendingWallets, removedWallets
    }

    func encode(to encoder: Encoder) throws {
        // The projection first, then the list's own keys beside it.
        try list.active.encode(to: encoder)
        var container = encoder.container(keyedBy: DocumentKeys.self)
        try container.encode(Self.currentFormat, forKey: .format)
        try container.encode(list.activeWalletId, forKey: .activeWalletId)
        try container.encode(list.records, forKey: .wallets)
        if !pending.isEmpty {
            try container.encode(pending, forKey: .pendingWallets)
        }
        if !removed.isEmpty {
            try container.encode(removed, forKey: .removedWallets)
        }
    }

    /// The pending-add journal of a format 2 document, read leniently: an
    /// array that does not decode reads as empty, so a bad journal never
    /// makes the list itself unreadable.
    struct PendingProbe: Decodable {
        let pendingWallets: [WalletRecord]

        private enum CodingKeys: String, CodingKey {
            case pendingWallets
        }

        init(from decoder: Decoder) throws {
            let container = try decoder.container(keyedBy: CodingKeys.self)
            pendingWallets = (try? container.decodeIfPresent([WalletRecord].self, forKey: .pendingWallets)) ?? []
        }
    }

    /// The removed-wallet journal of a format 2 document, read leniently: an
    /// entry that does not decode is dropped on its own, and an array that
    /// is not an array reads as empty, so neither can make the list itself
    /// unreadable. Dropping an entry is the safe direction: the wallet's keys
    /// then read as unlisted and adoptable, and are never deleted.
    struct RemovedProbe: Decodable {
        let removedWallets: [RemovedWallet]

        private enum CodingKeys: String, CodingKey {
            case removedWallets
        }

        private struct Lossy: Decodable {
            let value: RemovedWallet?

            init(from decoder: Decoder) throws {
                value = try? RemovedWallet(from: decoder)
            }
        }

        init(from decoder: Decoder) throws {
            let container = try decoder.container(keyedBy: CodingKeys.self)
            let lossy = (try? container.decodeIfPresent([Lossy].self, forKey: .removedWallets)) ?? []
            removedWallets = lossy.compactMap(\.value)
        }
    }

    /// The list half of a format 2 document.
    struct Body: Decodable {
        let activeWalletId: String
        let wallets: [WalletRecord]
    }

    /// Only the format, to decide how to read the rest. Absent on a v1 file.
    struct FormatProbe: Decodable {
        let format: Int?
    }
}

/// Persists this device's wallet list as one JSON file in Application
/// Support. No key material lives here: that stays in
/// `Services/Keys/WalletKeyStore`, behind the Keychain and Secure Enclave.
///
/// ## Format
///
/// - Version 1 (no `format` key): one `WalletRecord`. Still read: it is a list
///   of that one wallet, active.
/// - Version 2: the list document (see ``WalletListDocument``).
/// - Above 2: a newer build's file. Read through the active record it keeps at
///   the top level, never written.
///
/// A version 1 file is rewritten as version 2 only by the first save or
/// mutate, never by a read. The write is an atomic replace, so a kill at any
/// point leaves the old file or the new one, never neither. The file exists
/// exactly when the list is non-empty: no write leaves an empty list, and only
/// ``delete()`` removes the file. That is what keeps `wallet.json` meaning "a
/// wallet lives here" to `InstallMarker`.
///
/// The file keeps its name, place, `.complete` protection and backup
/// exclusion, so it stays unreadable while the device is locked, exactly as
/// before the list.
///
/// Not actor-isolated: every writer today is a user-driven flow on the main
/// actor, and a save is a read-merge-write.
final class WalletStore {
    /// Exposed so the tests can assert it resolves to the same folder the light
    /// client uses; nothing in the app reads it.
    let fileURL: URL
    private let fileManager: FileManager
    private let readData: (URL) throws -> Data
    private static let logger = Logger(subsystem: "com.rjnr.pocketnode", category: "WalletStore")

    /// `directory` defaults to `Application Support/PocketNode`; tests pass a
    /// throwaway directory (e.g. under `NSTemporaryDirectory()`) so nothing
    /// here can touch a real wallet file on the maintainer's simulator.
    /// `readData` is the file read, replaceable so a test can stage a read
    /// that fails on a file that is there.
    init(
        directory: URL? = nil,
        fileManager: FileManager = .default,
        readData: @escaping (URL) throws -> Data = { try Data(contentsOf: $0) }
    ) {
        self.fileManager = fileManager
        self.readData = readData
        let base = directory ?? Self.applicationSupportDirectory(fileManager: fileManager)
        try? fileManager.createDirectory(at: base, withIntermediateDirectories: true)
        self.fileURL = base.appendingPathComponent(InstallMarker.walletFileName)
    }

    /// True once a wallet has been saved and not since deleted.
    var hasWallet: Bool {
        fileManager.fileExists(atPath: fileURL.path)
    }

    /// Reads and decodes the file. Never writes.
    ///
    /// Only a file confirmed absent is ``WalletListState/missing``; any other
    /// read failure is ``WalletListState/unreadable``.
    func loadState() -> WalletListState {
        loadContents().state
    }

    /// One read of the file: the list as ``loadState()`` reports it, and the
    /// pending-add journal beside it (empty unless the list is a format 2
    /// document this build may write).
    private struct Contents {
        var state: WalletListState
        var pending: [WalletRecord]
        var removed: [RemovedWallet] = []
    }

    private func loadContents() -> Contents {
        let data: Data
        do {
            data = try readData(fileURL)
        } catch {
            let state: WalletListState = InstallMarker.presence(of: fileURL, fileManager: fileManager) == .absent
                ? .missing
                : .unreadable
            return Contents(state: state, pending: [])
        }
        return Self.decodeContents(data)
    }

    /// The decode table, apart from the read.
    static func decodeState(_ data: Data) -> WalletListState {
        decodeContents(data).state
    }

    private static func decodeContents(_ data: Data) -> Contents {
        let decoder = JSONDecoder()
        guard let probe = try? decoder.decode(WalletListDocument.FormatProbe.self, from: data) else {
            return Contents(state: .undecodable, pending: [])
        }
        switch probe.format {
        case nil:
            guard let record = try? decoder.decode(WalletRecord.self, from: data) else {
                return Contents(state: .undecodable, pending: [])
            }
            return Contents(
                state: .loaded(WalletList(records: [record], activeWalletId: record.id), isReadOnly: false),
                pending: []
            )
        case WalletListDocument.currentFormat?:
            guard let body = try? decoder.decode(WalletListDocument.Body.self, from: data) else {
                return Contents(state: .undecodable, pending: [])
            }
            let list = WalletList(records: body.wallets, activeWalletId: body.activeWalletId)
            guard list.isStructurallyValid else { return Contents(state: .undecodable, pending: []) }
            let journal = (try? decoder.decode(WalletListDocument.PendingProbe.self, from: data))?.pendingWallets ?? []
            let pendingKept = Self.validPending(journal, beside: list)
            let tombstones = (try? decoder.decode(WalletListDocument.RemovedProbe.self, from: data))?.removedWallets ?? []
            return Contents(
                state: .loaded(list, isReadOnly: false),
                pending: pendingKept,
                removed: Self.validRemoved(tombstones, beside: list, pending: pendingKept)
            )
        case let format? where format > WalletListDocument.currentFormat:
            // A newer build's file whose projection this build cannot read
            // (its record shape changed) is not corrupt, it is beyond this
            // build: nothing is known, so it is never set aside, rebuilt or
            // written over.
            guard let projection = try? decoder.decode(WalletRecord.self, from: data) else {
                return Contents(state: .unreadable, pending: [])
            }
            return Contents(
                state: .loaded(WalletList(records: [projection], activeWalletId: projection.id), isReadOnly: true),
                pending: []
            )
        default:
            return Contents(state: .undecodable, pending: [])
        }
    }

    /// The journal entries worth keeping: a non-blank id, not repeated, and
    /// not already in the list (an add whose commit landed).
    private static func validPending(_ journal: [WalletRecord], beside list: WalletList) -> [WalletRecord] {
        var seen = Set(list.records.map(\.id))
        var kept: [WalletRecord] = []
        for record in journal {
            let blank = record.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            guard !blank, !seen.contains(record.id) else { continue }
            seen.insert(record.id)
            kept.append(record)
        }
        return kept
    }

    /// The tombstones worth keeping: a non-blank id, not repeated, and not
    /// listed or pending (a tombstone for a wallet that is back on the list
    /// must never survive to authorise a key delete).
    private static func validRemoved(
        _ removed: [RemovedWallet],
        beside list: WalletList,
        pending: [WalletRecord]
    ) -> [RemovedWallet] {
        var seen = Set(list.records.map(\.id)).union(pending.map(\.id))
        var kept: [RemovedWallet] = []
        for entry in removed {
            let blank = entry.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            guard !blank, !seen.contains(entry.id) else { continue }
            seen.insert(entry.id)
            kept.append(entry)
        }
        return kept
    }

    /// The active wallet's record, or nil when there is no readable list.
    /// With one wallet this is exactly the record the file always held.
    func load() -> WalletRecord? {
        guard case .loaded(let list, _) = loadState() else { return nil }
        return list.active
    }

    /// The listed record with this id, or nil when there is no readable list
    /// or the id is not in it. A pending add is not listed.
    func record(id: String) -> WalletRecord? {
        guard case .loaded(let list, _) = loadState() else { return nil }
        return list.records.first { $0.id == id }
    }

    /// The wallets whose add has started but not finished, oldest first.
    /// Empty unless the list is one this build may write.
    func pendingAdds() -> [WalletRecord] {
        let contents = loadContents()
        guard case .loaded(_, isReadOnly: false) = contents.state else { return [] }
        return contents.pending
    }

    /// The wallets removed from the list whose keys or data are not yet
    /// cleaned up, oldest first. Empty unless the list is one this build may
    /// write.
    func removedWallets() -> [RemovedWallet] {
        let contents = loadContents()
        guard case .loaded(_, isReadOnly: false) = contents.state else { return [] }
        return contents.removed
    }

    /// Saves one wallet's record into the list.
    ///
    /// - A record whose id is in the list replaces it, keeping the list's own
    ///   fields (`parentWalletId`, `accountIndex`, `colorIndex`,
    ///   `lastActiveAt`) from the stored record and the active id unchanged.
    /// - No file: the list becomes this record.
    /// - A record whose id is not in the list is refused with
    ///   ``WalletStoreError/walletIdMismatch`` and nothing is written, however
    ///   many wallets the list holds. A wallet joins a list only through
    ///   ``beginAdd(_:)`` and ``commitAdd(id:)``, so a save can never replace
    ///   one wallet with another.
    ///
    /// Throws ``WalletStoreError/unreadable`` without writing when the file
    /// could not be read or does not decode (callers set an undecodable file
    /// aside first, which leaves no file), and ``WalletStoreError/newerFormat``
    /// for a newer build's file.
    ///
    /// Written atomically with complete file protection: the file is
    /// unreadable while the device is locked, matching the sensitivity of
    /// wallet metadata (it is not secret, but it is identifying).
    func save(_ record: WalletRecord) throws {
        let contents = loadContents()
        switch contents.state {
        case .unreadable:
            throw WalletStoreError.unreadable
        case .loaded(_, isReadOnly: true):
            throw WalletStoreError.newerFormat
        case .undecodable:
            throw WalletStoreError.unreadable
        case .missing:
            try write(WalletList(records: [record], activeWalletId: record.id), pending: [], removed: [])
        case .loaded(var list, isReadOnly: false):
            guard let index = list.records.firstIndex(where: { $0.id == record.id }) else {
                throw WalletStoreError.walletIdMismatch
            }
            let stored = list.records[index]
            list.records[index] = record.copy(
                parentWalletId: .some(stored.parentWalletId),
                accountIndex: stored.accountIndex,
                colorIndex: stored.colorIndex,
                lastActiveAt: stored.lastActiveAt
            )
            try write(list, pending: contents.pending, removed: contents.removed)
        }
    }

    /// Changes the list in one read-modify-write. Needs a list this build may
    /// write: throws ``WalletStoreError/unreadable`` for a file it could not
    /// read or decode, ``WalletStoreError/newerFormat`` for a newer build's,
    /// and ``WalletStoreError/emptyList`` when there is none. The pending-add
    /// journal is carried over untouched.
    func mutate(_ body: (inout WalletList) throws -> Void) throws {
        try mutateContents { list, _, _ in try body(&list) }
    }

    /// ``mutate(_:)`` over the list, the pending-add journal and the
    /// removed-wallet journal together: one read, one write.
    private func mutateContents(
        _ body: (inout WalletList, inout [WalletRecord], inout [RemovedWallet]) throws -> Void
    ) throws {
        let contents = loadContents()
        switch contents.state {
        case .loaded(var list, isReadOnly: false):
            var pending = contents.pending
            var removed = contents.removed
            try body(&list, &pending, &removed)
            try write(list, pending: pending, removed: removed)
        case .loaded(_, isReadOnly: true):
            throw WalletStoreError.newerFormat
        case .unreadable, .undecodable:
            throw WalletStoreError.unreadable
        case .missing:
            throw WalletStoreError.emptyList
        }
    }

    /// Changes one listed record. Never creates a list
    /// (``WalletStoreError/emptyList`` with no file) and never adds a wallet
    /// (``WalletStoreError/walletIdMismatch`` for an id that is not listed,
    /// or a change that alters the id). The active id is not touched.
    func update(id: String, _ change: (WalletRecord) -> WalletRecord) throws {
        try mutate { list in
            guard let index = list.records.firstIndex(where: { $0.id == id }) else {
                throw WalletStoreError.walletIdMismatch
            }
            let changed = change(list.records[index])
            guard changed.id == id else { throw WalletStoreError.walletIdMismatch }
            list.records[index] = changed
        }
    }

    /// Makes `id` the active wallet and stamps its `lastActiveAt`, in the same
    /// write as the list. Throws ``WalletStoreError/walletIdMismatch`` for an
    /// id that is not in the list.
    func setActive(_ id: String, now: Int64) throws {
        try mutate { list in
            guard let index = list.records.firstIndex(where: { $0.id == id }) else {
                throw WalletStoreError.walletIdMismatch
            }
            list.records[index] = list.records[index].with(lastActiveAt: now)
            list.activeWalletId = id
        }
    }

    // MARK: - Adding a wallet beside the others

    /// Journals a wallet before its keys are stored, so a process killed
    /// between the key write and ``commitAdd(id:)`` leaves a record of what
    /// was being added (the launch then commits or drops it). Needs a list
    /// this build may write: ``WalletStoreError/emptyList`` with no file (the
    /// first wallet is saved, never added). Throws
    /// ``WalletStoreError/duplicateId`` when the id is listed or already
    /// pending, or was removed and not yet cleaned up (a removed wallet's id
    /// is never reused while its tombstone stands), and
    /// ``WalletStoreError/walletIdMismatch`` for a blank id.
    func beginAdd(_ record: WalletRecord) throws {
        guard !record.id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw WalletStoreError.walletIdMismatch
        }
        try mutateContents { list, pending, removed in
            guard !list.records.contains(where: { $0.id == record.id }),
                  !pending.contains(where: { $0.id == record.id }),
                  !removed.contains(where: { $0.id == record.id })
            else { throw WalletStoreError.duplicateId }
            pending.append(record)
        }
    }

    /// Moves `id` from the journal into the list in one atomic write, as a
    /// wallet that is NOT active: `activeWalletId` never changes here. The
    /// new record keeps its journalled `parentWalletId`, `accountIndex` and
    /// `derivationPath` verbatim, takes the lowest palette colour no listed
    /// wallet uses (``nextColorIndex(among:)``), and has `lastActiveAt` equal
    /// to its creation time.
    ///
    /// Idempotent: an id already listed with no journal entry left is a
    /// success with no write. An id that is neither pending nor listed is
    /// ``WalletStoreError/walletIdMismatch``.
    func commitAdd(id: String) throws {
        let contents = loadContents()
        if case .loaded(let list, isReadOnly: false) = contents.state,
           list.records.contains(where: { $0.id == id }),
           !contents.pending.contains(where: { $0.id == id }) {
            return
        }
        try mutateContents { list, pending, _ in
            guard let index = pending.firstIndex(where: { $0.id == id }) else {
                // Listed by a write that landed between the two reads.
                guard list.records.contains(where: { $0.id == id }) else {
                    throw WalletStoreError.walletIdMismatch
                }
                return
            }
            let journalled = pending.remove(at: index)
            let committed = WalletRecord(
                id: journalled.id,
                name: journalled.name,
                type: journalled.type,
                derivationPath: journalled.derivationPath,
                mainnetAddress: journalled.mainnetAddress,
                testnetAddress: journalled.testnetAddress,
                mnemonicBackedUp: journalled.mnemonicBackedUp,
                createdAt: journalled.createdAt,
                // Kept as journalled (never flattened): a sub-account stays a
                // child of its parent, at its account index.
                parentWalletId: journalled.parentWalletId,
                accountIndex: journalled.accountIndex,
                colorIndex: Self.nextColorIndex(among: list.records),
                lastActiveAt: journalled.createdAt
            )
            list.records.append(committed)
        }
    }

    /// Drops `id` from the journal. A no-op when it is not there, or when
    /// there is no file at all.
    func abandonAdd(id: String) throws {
        let contents = loadContents()
        if contents.state == .missing { return }
        if case .loaded(_, isReadOnly: false) = contents.state,
           !contents.pending.contains(where: { $0.id == id }) {
            return
        }
        try mutateContents { _, pending, _ in
            pending.removeAll { $0.id == id }
        }
    }

    // MARK: - Removing a wallet

    /// Removes `id` from the list and records its tombstone, in ONE atomic
    /// write (W4): the record is dropped and the tombstone created together,
    /// so a kill leaves either the old file or the new one. The keys are
    /// deleted only afterwards, by the launch settle, and only for a
    /// tombstoned id that is not listed or pending.
    ///
    /// When `id` is the active wallet, `next` becomes active in the same
    /// write and its `lastActiveAt` is stamped with `now`. For any other
    /// wallet `next` is ignored and the active id is untouched.
    ///
    /// Refuses, leaving the file byte for byte as it was:
    /// - an id that is not listed (``WalletStoreError/walletIdMismatch``);
    /// - a list of fewer than two wallets (``WalletStoreError/emptyList``);
    /// - an id with any listed or pending sub-account
    ///   (``WalletStoreError/hasSubAccounts(_:)``);
    /// - the active wallet with `next` nil, unlisted or equal to `id`
    ///   (``WalletStoreError/walletIdMismatch``);
    /// - a list this build may not write, or cannot read.
    func remove(id: String, makeActive next: String?, now: Int64) throws {
        try mutateContents { list, pending, removed in
            guard let index = list.records.firstIndex(where: { $0.id == id }) else {
                throw WalletStoreError.walletIdMismatch
            }
            guard list.records.count >= 2 else { throw WalletStoreError.emptyList }
            let children = list.records.filter { $0.parentWalletId == id }.count
                + pending.filter { $0.parentWalletId == id }.count
            guard children == 0 else { throw WalletStoreError.hasSubAccounts(children) }
            if list.activeWalletId == id {
                guard let next, next != id,
                      let nextIndex = list.records.firstIndex(where: { $0.id == next })
                else { throw WalletStoreError.walletIdMismatch }
                list.records[nextIndex] = list.records[nextIndex].with(lastActiveAt: now)
                list.activeWalletId = next
            }
            list.records.remove(at: index)
            removed.removeAll { $0.id == id }
            removed.append(RemovedWallet(id: id, removedAt: now))
        }
    }

    /// Records progress on a tombstone: `keysGone` is only ever turned on,
    /// and `purged` networks are added to those already purged. A no-op when
    /// `id` has no tombstone (this never creates one: only
    /// ``remove(id:makeActive:now:)`` does).
    func markRemoved(id: String, keysGone: Bool = false, purged: Set<String> = []) throws {
        guard removedWallets().contains(where: { $0.id == id }) else { return }
        try mutateContents { _, _, removed in
            guard let index = removed.firstIndex(where: { $0.id == id }) else { return }
            removed[index].keysGone = removed[index].keysGone || keysGone
            let already = Set(removed[index].purgedNetworks)
            removed[index].purgedNetworks += purged.subtracting(already).sorted()
        }
    }

    /// Drops the tombstone for `id`. A no-op when there is none.
    func dropRemoved(id: String) throws {
        guard removedWallets().contains(where: { $0.id == id }) else { return }
        try mutateContents { _, _, removed in
            removed.removeAll { $0.id == id }
        }
    }

    /// The size of Android's wallet colour palette.
    static let colorCount = 8

    /// The lowest palette index no listed record uses, so a wallet added
    /// after another was removed takes the freed colour instead of repeating
    /// one still on screen. With every colour taken it falls back to
    /// `records.count % colorCount`, the old rule.
    static func nextColorIndex(among records: [WalletRecord]) -> Int {
        let used = Set(records.map(\.colorIndex))
        if let free = (0..<colorCount).first(where: { !used.contains($0) }) { return free }
        return records.count % colorCount
    }

    // MARK: - How many wallets, for the key store

    /// How many wallets a `wallet.json` lists, as far as one read can tell.
    enum ListedWallets: Sendable, Equatable {
        /// No file, or one that does not decode (the no-metadata paths own
        /// that state and gate on the keys' sole owner).
        case none
        /// Exactly one wallet: a version 1 record or a one-record list.
        case one
        /// More than one wallet.
        case many
        /// Nothing is known: the file could not be read, or a newer build
        /// wrote it.
        case unknown
    }

    /// ``ListedWallets`` for the file at `url`. Pure, read-only and safe off
    /// the main actor: the key store asks it before routing to the legacy
    /// envelope, which only ever belonged to a device's single wallet.
    static func listedWallets(at url: URL) -> ListedWallets {
        let data: Data
        do {
            data = try Data(contentsOf: url)
        } catch {
            return InstallMarker.presence(of: url, fileManager: .default) == .absent ? .none : .unknown
        }
        switch decodeState(data) {
        case .missing, .undecodable:
            return .none
        case .unreadable, .loaded(_, isReadOnly: true):
            return .unknown
        case .loaded(let list, isReadOnly: false):
            return list.records.count > 1 ? .many : .one
        }
    }

    /// The one write. Refuses a list that is empty (``WalletStoreError/emptyList``)
    /// or that would not read back (``WalletStoreError/walletIdMismatch``), so
    /// the file never claims a wallet that is not there and never reads back
    /// as undecodable. `pending` is the journal to keep beside it; an entry
    /// whose id is listed is dropped. `removed` is the removed-wallet journal;
    /// an entry whose id is listed or pending is dropped too.
    private func write(_ list: WalletList, pending: [WalletRecord], removed: [RemovedWallet]) throws {
        guard !list.records.isEmpty else { throw WalletStoreError.emptyList }
        guard list.isStructurallyValid else { throw WalletStoreError.walletIdMismatch }
        let journal = Self.validPending(pending, beside: list)
        let tombstones = Self.validRemoved(removed, beside: list, pending: journal)
        let data = try JSONEncoder().encode(WalletListDocument(list: list, pending: journal, removed: tombstones))
        // The directory is created in init under try?, so a failure there (for
        // example a full disk) would otherwise surface here as ENOENT on the
        // atomic write. Ensuring it on every save keeps the first writer honest.
        try fileManager.createDirectory(
            at: fileURL.deletingLastPathComponent(),
            withIntermediateDirectories: true
        )
        try data.write(to: fileURL, options: [.atomic, .completeFileProtection])
        // An atomic write replaces the file, dropping the flag with the old
        // one, so it is set again after every save.
        excludeFromBackup()
    }

    /// Keeps `wallet.json` out of iCloud and Finder backups.
    ///
    /// The key material it describes is `ThisDeviceOnly` and never leaves the
    /// device, so a backup restored onto another phone would bring the address
    /// back without the keys: a wallet the app shows but cannot use. Leaving
    /// the metadata out makes a restored device start from onboarding instead.
    /// Backups taken before this existed still carry the file, which is why
    /// `LaunchGate` also detects a wallet whose keys are missing.
    ///
    /// The flag goes on the directory as well as the file, and unlike the file
    /// the directory is never replaced, so its flag survives every atomic
    /// save; the file's own flag is belt and braces. The directory is the
    /// app's own folder (`AppDirectories`), so the flag covers everything in
    /// it: the wallet metadata (`wallet.json`, and a set-aside
    /// `wallet.unreadable.json` if there ever was one) and the light client's
    /// per-network stores, which are chain data the node rebuilds and which
    /// `AppDirectories` excludes on their own as well. Called at launch too,
    /// so existing installs are covered before their next save.
    ///
    /// Best effort: a failure only means the file may be backed up, which is
    /// the state it was already in, and the key-less check covers that case.
    func excludeFromBackup() {
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        var directory = fileURL.deletingLastPathComponent()
        try? directory.setResourceValues(values)
        guard fileManager.fileExists(atPath: fileURL.path) else { return }
        var url = fileURL
        try? url.setResourceValues(values)
    }

    /// Whether `wallet.json` is currently excluded from backups. For tests.
    var isExcludedFromBackup: Bool {
        (try? fileURL.resourceValues(forKeys: [.isExcludedFromBackupKey]))?.isExcludedFromBackup ?? false
    }

    /// True when `wallet.json` can be read but is not a list or record this
    /// build understands (a list that fails its structural check included):
    /// corrupt rather than merely locked. A file the data-protection class
    /// keeps unreadable (a launch while the device is locked) does not count,
    /// since nothing is known about its contents, and neither does a newer
    /// build's list, which reads through its active record.
    var hasUndecodableRecord: Bool {
        loadState() == .undecodable
    }

    /// Moves an undecodable `wallet.json` aside as `wallet.unreadable.json`,
    /// replacing any earlier one, so the device reads as having no wallet
    /// metadata. Kept rather than deleted, for diagnosis. Callers decide when
    /// this is safe (see `LaunchGate`).
    func setAsideUndecodableRecord() throws {
        let aside = fileURL.deletingLastPathComponent().appendingPathComponent("wallet.unreadable.json")
        if fileManager.fileExists(atPath: aside.path) {
            try fileManager.removeItem(at: aside)
        }
        try fileManager.moveItem(at: fileURL, to: aside)
    }

    /// Whether the directory holding `wallet.json` is excluded. For tests.
    var isDirectoryExcludedFromBackup: Bool {
        let directory = fileURL.deletingLastPathComponent()
        return (try? directory.resourceValues(forKeys: [.isExcludedFromBackupKey]))?.isExcludedFromBackup ?? false
    }

    func delete() throws {
        guard fileManager.fileExists(atPath: fileURL.path) else { return }
        try fileManager.removeItem(at: fileURL)
    }

    /// `Application Support/PocketNode`, the folder `AppDirectories` names for
    /// the whole app; the light client's per-network stores sit inside it.
    ///
    /// `init` cannot throw, so a failure here is logged rather than raised, and
    /// the intended path is returned uncreated. It is deliberately not swapped
    /// for a writable one: this used to fall back to `temporaryDirectory`, which
    /// put `wallet.json` where the system may delete it and said nothing. The
    /// path stays right, `save()` retries the directory and throws the real
    /// error, and `hasWallet` reports false rather than pointing at a stray file.
    private static func applicationSupportDirectory(fileManager: FileManager) -> URL {
        do {
            return try AppDirectories.ensure(fileManager: fileManager)
        } catch {
            logger.error("could not create the wallet directory: \(error.localizedDescription, privacy: .public)")
            return AppDirectories.url(fileManager: fileManager)
        }
    }
}
