import Foundation
@preconcurrency import PocketNodeCore

/// One address book entry, as the screens see it.
///
/// A Swift value over the shared `ContactRow`, so the views and their tests
/// never touch a Kotlin object and a fake book can build one directly.
struct Contact: Identifiable, Equatable, Sendable {
    let id: String
    /// Nil for a contact visible from every wallet.
    let walletId: String?
    let name: String
    let address: String
    /// "mainnet" or "testnet", lowercase, as the row stores it.
    let network: String
    let notes: String?
    let lastUsedAt: Int64?
    let useCount: Int

    init(
        id: String,
        walletId: String? = nil,
        name: String,
        address: String,
        network: String = "testnet",
        notes: String? = nil,
        lastUsedAt: Int64? = nil,
        useCount: Int = 0
    ) {
        self.id = id
        self.walletId = walletId
        self.name = name
        self.address = address
        self.network = network
        self.notes = notes
        self.lastUsedAt = lastUsedAt
        self.useCount = useCount
    }

    init(_ row: ContactRow) {
        self.init(
            id: row.id,
            walletId: row.walletId,
            name: row.name,
            address: row.address,
            network: row.network,
            notes: row.notes,
            lastUsedAt: row.lastUsedAt?.int64Value,
            useCount: Int(row.useCount)
        )
    }

    /// "ckt1qzda0c...rfqenl", the way both lists abbreviate an address.
    var shortAddress: String {
        Self.abbreviate(address)
    }

    static func abbreviate(_ address: String) -> String {
        guard address.count > 18 else { return address }
        return String(address.prefix(10)) + "\u{2026}" + String(address.suffix(6))
    }

    /// The avatar's letter: the name's first character, uppercased.
    var initial: String {
        name.first.map { String($0).uppercased() } ?? "?"
    }
}

/// Why a write was refused. One case per shared `ContactError`, so the copy
/// is chosen in one place and every case is covered by a test.
enum ContactFailure: Equatable, Sendable {
    case invalidAddress
    /// The address belongs to `actual` while the app is on `expected`.
    case wrongNetwork(expected: String, actual: String)
    /// A contact already holds this address.
    case duplicate(existingId: String)
    case invalidName
    case notesTooLong
    case noActiveWallet
    case notFound(id: String)
    /// Anything the shared core did not name, or a storage failure.
    case generic

    var isNotFound: Bool {
        if case .notFound = self { return true }
        return false
    }

    var isDuplicate: Bool {
        if case .duplicate = self { return true }
        return false
    }

    /// Reads the shared core's error class hierarchy. SKIE's sealed interop is
    /// off, so this is a chain of casts, not a `switch`.
    init(_ error: ContactRepository.ContactError) {
        if error is ContactRepository.ContactErrorInvalidAddress {
            self = .invalidAddress
        } else if let wrong = error as? ContactRepository.ContactErrorWrongNetwork {
            self = .wrongNetwork(
                expected: wrong.expected.name.lowercased(),
                actual: wrong.actual.name.lowercased()
            )
        } else if let duplicate = error as? ContactRepository.ContactErrorDuplicateAddress {
            self = .duplicate(existingId: duplicate.existingId)
        } else if error is ContactRepository.ContactErrorInvalidName {
            self = .invalidName
        } else if error is ContactRepository.ContactErrorNotesTooLong {
            self = .notesTooLong
        } else if error is ContactRepository.ContactErrorNoActiveWallet {
            self = .noActiveWallet
        } else if let missing = error as? ContactRepository.ContactErrorNotFound {
            self = .notFound(id: missing.id)
        } else {
            self = .generic
        }
    }
}

/// The result of an add, update or delete.
enum ContactOutcome: Equatable, Sendable {
    case saved(Contact)
    case failed(ContactFailure)
}

/// What the address book screens and the Send screen need from the contact
/// layer.
///
/// The concrete ``ContactBookService`` owns a Kotlin repository over a live
/// database, so every view model is tested against a fake of this instead,
/// the arrangement `ActivityPaging` and `SendServicing` already have.
@MainActor
protocol ContactBook: AnyObject {
    /// The network this book is bound to. It is the network every add is
    /// validated against: a switch relaunches the process, so it cannot change
    /// under a screen.
    var network: NetworkType { get }

    /// The active wallet's contacts, sorted by name, re-emitted whenever a row
    /// changes. Ends when the consumer stops iterating.
    func contacts() -> AsyncStream<[Contact]>

    /// Substring match over name and address. An empty query returns nothing.
    func search(_ query: String) async throws -> [Contact]

    /// What the Send picker lists: for an empty query the most used contacts
    /// first and then the rest; otherwise the search result.
    func pickerContacts(matching query: String) async throws -> [Contact]

    func contact(id: String) async throws -> Contact?
    func contact(address: String) async throws -> Contact?

    func add(name: String, address: String, notes: String?) async throws -> ContactOutcome
    func update(id: String, name: String, notes: String?) async throws -> ContactOutcome
    func delete(id: String) async throws -> ContactOutcome

    /// Bumps the use count of the contact at `address`. A no-op for an address
    /// that is not saved, and it never throws: a failed bump must not turn a
    /// sent payment into an error.
    func markUsed(address: String) async
}

/// The Send picker's order, apart from the database read so a test can pin it:
/// the recently used contacts as the shared core ranked them, then everyone
/// else in the order given, each contact once.
func contactsRecentFirst(recent: [Contact], all: [Contact]) -> [Contact] {
    guard !recent.isEmpty else { return all }
    let recentIds = Set(recent.map(\.id))
    return recent + all.filter { !recentIds.contains($0.id) }
}

/// ``ContactBook`` over the shared `ContactRepository`.
///
/// The repository is bound to this process's per-network database (see
/// `SyncService.makeContactRepository`) and reads the active wallet id at call
/// time, so nothing here caches either.
@MainActor
final class ContactBookService: ContactBook {

    let network: NetworkType
    private let repository: ContactRepository

    init(repository: ContactRepository, network: NetworkType) {
        self.repository = repository
        self.network = network
    }

    func contacts() -> AsyncStream<[Contact]> {
        let flow = repository.observe()
        return AsyncStream { continuation in
            let task = Task { @MainActor in
                for await rows in flow {
                    continuation.yield(rows.map(Contact.init))
                }
                continuation.finish()
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    func search(_ query: String) async throws -> [Contact] {
        try await repository.search(query: query).map(Contact.init)
    }

    func pickerContacts(matching query: String) async throws -> [Contact] {
        if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return try await search(query)
        }
        let recent = try await repository.recentlyUsed().map(Contact.init)
        let all = try await repository.listAll().map(Contact.init)
        return contactsRecentFirst(recent: recent, all: all)
    }

    func contact(id: String) async throws -> Contact? {
        try await repository.get(id: id).map(Contact.init)
    }

    func contact(address: String) async throws -> Contact? {
        try await repository.getByAddress(address: address).map(Contact.init)
    }

    func add(name: String, address: String, notes: String?) async throws -> ContactOutcome {
        // Swift gets no default arguments, so every one is spelled out. A new
        // contact is scoped to the active wallet, as on Android.
        let result = try await repository.add(
            name: name,
            address: address,
            notes: notes,
            tags: nil,
            scopedToActiveWallet: true,
            activeNetwork: network
        )
        return Self.outcome(result)
    }

    func update(id: String, name: String, notes: String?) async throws -> ContactOutcome {
        let result = try await repository.update(id: id, name: name, notes: notes, tags: nil)
        return Self.outcome(result)
    }

    func delete(id: String) async throws -> ContactOutcome {
        Self.outcome(try await repository.delete(id: id))
    }

    func markUsed(address: String) async {
        // The shared call logs and swallows its own storage failures; only a
        // cancellation can still come out of it.
        try? await repository.markUsed(address: address)
    }

    static func outcome(_ result: ContactWriteResult) -> ContactOutcome {
        if let saved = result as? ContactWriteResult.Success {
            return .saved(Contact(saved.row))
        }
        if let failed = result as? ContactWriteResult.Failure {
            return .failed(ContactFailure(failed.error))
        }
        return .failed(.generic)
    }
}
