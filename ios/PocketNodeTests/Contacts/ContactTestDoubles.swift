import Foundation
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// A ``ContactBook`` whose every answer the test decides, with the calls it
/// received recorded. The real one owns a Kotlin repository over a database.
@MainActor
final class FakeContactBook: ContactBook {

    var network: NetworkType = NetworkType.testnet

    /// The rows the book holds. Changing it through the book's own writes
    /// re-emits the stream, like the real flow.
    private(set) var stored: [Contact]

    /// What an add answers instead of storing, when set.
    var addOutcome: ContactOutcome?
    var addError: Error?
    var updateOutcome: ContactOutcome?
    var deleteOutcome: ContactOutcome?
    var deleteError: Error?
    var lookupError: Error?
    var searchError: Error?

    /// Run while ``add(name:address:notes:)`` is suspended.
    var onAdd: (@MainActor () async -> Void)?

    private(set) var addCalls: [(name: String, address: String, notes: String?)] = []
    private(set) var updateCalls: [(id: String, name: String, notes: String?)] = []
    private(set) var deleteCalls: [String] = []
    private(set) var searchCalls: [String] = []
    private(set) var pickerCalls: [String] = []
    private(set) var markedUsed: [String] = []

    private var continuations: [UUID: AsyncStream<[Contact]>.Continuation] = [:]

    init(_ contacts: [Contact] = []) {
        self.stored = contacts
    }

    func setStored(_ contacts: [Contact]) {
        stored = contacts
        emit()
    }

    private func emit() {
        for continuation in continuations.values { continuation.yield(sorted(stored)) }
    }

    private func sorted(_ list: [Contact]) -> [Contact] {
        list.sorted { $0.name.localizedCaseInsensitiveCompare($1.name) == .orderedAscending }
    }

    func contacts() -> AsyncStream<[Contact]> {
        let id = UUID()
        let (stream, continuation) = AsyncStream<[Contact]>.makeStream()
        continuations[id] = continuation
        continuation.yield(sorted(stored))
        continuation.onTermination = { [weak self] _ in
            Task { @MainActor in self?.continuations[id] = nil }
        }
        return stream
    }

    var activeStreams: Int { continuations.count }

    func search(_ query: String) async throws -> [Contact] {
        searchCalls.append(query)
        if let searchError { throw searchError }
        let needle = query.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard !needle.isEmpty else { return [] }
        return sorted(stored).filter {
            $0.name.lowercased().contains(needle) || $0.address.lowercased().contains(needle)
        }
    }

    /// A stand-in for the real ranking: the contacts with a use count, most
    /// used first, then everyone else by name.
    func pickerContacts(matching query: String) async throws -> [Contact] {
        pickerCalls.append(query)
        if !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return try await search(query)
        }
        let recent = stored.filter { $0.useCount > 0 }.sorted { $0.useCount > $1.useCount }
        return contactsRecentFirst(recent: recent, all: sorted(stored))
    }

    func contact(id: String) async throws -> Contact? {
        if let lookupError { throw lookupError }
        return stored.first { $0.id == id }
    }

    func contact(address: String) async throws -> Contact? {
        if let lookupError { throw lookupError }
        return stored.first { $0.address == address }
    }

    func add(name: String, address: String, notes: String?) async throws -> ContactOutcome {
        addCalls.append((name, address, notes))
        await onAdd?()
        if let addError { throw addError }
        if let addOutcome { return addOutcome }
        let contact = Contact(
            id: "id-\(stored.count + 1)",
            name: name.trimmingCharacters(in: .whitespacesAndNewlines),
            address: address,
            notes: notes
        )
        stored.append(contact)
        emit()
        return .saved(contact)
    }

    func update(id: String, name: String, notes: String?) async throws -> ContactOutcome {
        updateCalls.append((id, name, notes))
        if let updateOutcome { return updateOutcome }
        guard let index = stored.firstIndex(where: { $0.id == id }) else {
            return .failed(.notFound(id: id))
        }
        let old = stored[index]
        let newNotes: String? = notes.map {
            let trimmed = $0.trimmingCharacters(in: .whitespacesAndNewlines)
            return trimmed.isEmpty ? nil : trimmed
        } ?? old.notes
        let updated = Contact(
            id: old.id, walletId: old.walletId, name: name, address: old.address,
            network: old.network, notes: newNotes,
            lastUsedAt: old.lastUsedAt, useCount: old.useCount
        )
        stored[index] = updated
        emit()
        return .saved(updated)
    }

    func delete(id: String) async throws -> ContactOutcome {
        deleteCalls.append(id)
        if let deleteError { throw deleteError }
        if let deleteOutcome { return deleteOutcome }
        guard let existing = stored.first(where: { $0.id == id }) else {
            return .failed(.notFound(id: id))
        }
        stored.removeAll { $0.id == id }
        emit()
        return .saved(existing)
    }

    func markUsed(address: String) async {
        markedUsed.append(address)
    }
}

enum ContactFixtures {
    static let alice = Contact(id: "a", name: "Alice", address: SendFixtures.testnetAddress, notes: "Rent")
    static let bob = Contact(
        id: "b", name: "Bob",
        address: "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqx5fkx6gslwh2lr8mhjkhhz3lc3xx6uwfs8u3dm4"
    )
    static let carol = Contact(id: "c", name: "Carol", address: "ckt1qyqcarol0000000000000000000000000000000")
}

/// Polls a condition on the main actor until it holds or a second passes.
@MainActor
func waitForCondition(_ condition: () -> Bool) async {
    for _ in 0..<200 {
        if condition() { return }
        try? await Task.sleep(for: .milliseconds(5))
    }
}

/// A value a main-actor closure can write for the test to read afterwards.
/// A plain captured `var` cannot be mutated from a main-actor (hence
/// `Sendable`) closure under Swift 6.
@MainActor
final class ValueBox<T> {
    var value: T?
}
