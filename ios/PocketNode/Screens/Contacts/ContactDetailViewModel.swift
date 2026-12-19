import Foundation

/// Drives one contact's detail screen: the row, copy, and delete.
@MainActor
@Observable
final class ContactDetailViewModel {

    private(set) var contact: Contact?
    private(set) var isLoading = true
    private(set) var deleted = false
    private(set) var errorMessage: String?
    var showsDeleteConfirm = false

    private let book: any ContactBook
    let contactId: String

    init(book: any ContactBook, contactId: String) {
        self.book = book
        self.contactId = contactId
    }

    /// Reads the row. Run on appear, so an edit made on the pushed form shows
    /// when the user comes back.
    func load() async {
        defer { isLoading = false }
        do {
            contact = try await book.contact(id: contactId)
        } catch {
            errorMessage = ContactsCopy.genericLoad
        }
    }

    func confirmDelete() async {
        showsDeleteConfirm = false
        do {
            let outcome = try await book.delete(id: contactId)
            switch outcome {
            case .saved:
                deleted = true
            case .failed(let failure):
                if failure.isNotFound {
                    deleted = true
                } else {
                    errorMessage = ContactsCopy.genericDelete
                }
            }
        } catch {
            errorMessage = ContactsCopy.genericDelete
        }
    }

    func dismissError() {
        errorMessage = nil
    }
}
