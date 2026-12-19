import Foundation

/// Drives the address book list: the active wallet's contacts sorted by name,
/// a search field, and delete with a confirmation.
///
/// The list follows the book's stream, so a delete, an add from another
/// screen or the `markUsed` bump after a send shows up without a refresh.
/// Search asks the book per keystroke, like Android's debounced
/// `flatMapLatest`: a stale answer is dropped by generation.
@MainActor
@Observable
final class ContactsViewModel {

    private(set) var observed: [Contact] = []
    private(set) var searchResults: [Contact] = []
    private(set) var isLoading = true
    private(set) var error: String?

    /// The contact a swipe or a menu asked to delete; the screen shows the
    /// confirmation while this is set.
    var pendingDelete: Contact?

    private(set) var query = ""
    @ObservationIgnored private var searchGeneration = 0

    private let book: any ContactBook

    init(book: any ContactBook) {
        self.book = book
    }

    /// What the list shows: everything with an empty query, the matches
    /// otherwise.
    var contacts: [Contact] {
        isSearching ? searchResults : observed
    }

    var isSearching: Bool {
        !query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// The empty state with nothing typed, as opposed to no matches.
    var isEmptyBook: Bool {
        !isLoading && !isSearching && observed.isEmpty
    }

    /// Follows the book until the screen goes away. Runs from `.task`, so the
    /// stream ends with the view.
    func observe() async {
        for await list in book.contacts() {
            observed = list
            isLoading = false
            if isSearching { await runSearch() }
        }
    }

    func updateQuery(_ text: String) {
        query = text
        Task { await runSearch() }
    }

    private func runSearch() async {
        searchGeneration += 1
        let generation = searchGeneration
        guard isSearching else {
            searchResults = []
            return
        }
        let asked = query
        do {
            let found = try await book.search(asked)
            guard generation == searchGeneration else { return }
            searchResults = found
        } catch {
            guard generation == searchGeneration else { return }
            searchResults = []
            self.error = ContactsCopy.genericLoad
        }
    }

    func requestDelete(_ contact: Contact) {
        pendingDelete = contact
    }

    func cancelDelete() {
        pendingDelete = nil
    }

    func confirmDelete() async {
        guard let contact = pendingDelete else { return }
        pendingDelete = nil
        do {
            let outcome = try await book.delete(id: contact.id)
            switch outcome {
            case .saved:
                // The stream re-emits; a search needs its own refresh.
                if isSearching { await runSearch() }
            case .failed(let failure):
                // Already gone is the outcome the user asked for.
                if failure.isNotFound { return }
                error = ContactsCopy.genericDelete
            }
        } catch {
            self.error = ContactsCopy.genericDelete
        }
    }

    func dismissError() {
        error = nil
    }
}
