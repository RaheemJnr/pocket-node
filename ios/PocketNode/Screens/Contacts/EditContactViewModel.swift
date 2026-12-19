import Foundation

/// Drives the edit form: name and notes. The address is fixed once a contact
/// exists, as on Android, so the use history stays pegged to it.
@MainActor
@Observable
final class EditContactViewModel {

    private(set) var name = ""
    private(set) var address = ""
    private(set) var notes = ""
    private(set) var isLoading = true
    private(set) var isSaving = false
    private(set) var saved = false
    private(set) var errorMessage: String?

    private let book: any ContactBook
    let contactId: String

    init(book: any ContactBook, contactId: String) {
        self.book = book
        self.contactId = contactId
    }

    func load() async {
        defer { isLoading = false }
        do {
            guard let contact = try await book.contact(id: contactId) else {
                errorMessage = ContactsCopy.notFound
                return
            }
            name = contact.name
            address = contact.address
            notes = contact.notes ?? ""
        } catch {
            errorMessage = ContactsCopy.genericLoad
        }
    }

    func updateName(_ text: String) {
        name = text
        errorMessage = nil
    }

    func updateNotes(_ text: String) {
        notes = text
        errorMessage = nil
    }

    func save() async {
        guard !isSaving, !isLoading else { return }
        isSaving = true
        errorMessage = nil
        defer { isSaving = false }
        let trimmedNotes = notes.trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            let outcome = try await book.update(
                id: contactId,
                name: name,
                notes: trimmedNotes
            )
            switch outcome {
            case .saved:
                saved = true
            case .failed(let failure):
                errorMessage = ContactsCopy.message(for: failure)
            }
        } catch {
            errorMessage = ContactsCopy.genericSave
        }
    }
}
