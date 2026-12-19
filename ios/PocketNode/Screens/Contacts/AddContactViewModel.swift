import Foundation

/// Drives the add form. The only write it makes is `ContactBook.add`, which
/// validates in the shared core; this type maps every refusal to copy.
@MainActor
@Observable
final class AddContactViewModel {

    private(set) var name = ""
    private(set) var address = ""
    private(set) var notes = ""
    private(set) var isSaving = false

    /// Set once the contact is stored, so the screen can pop.
    private(set) var savedContact: Contact?

    /// The line under the form for the last refusal.
    private(set) var errorMessage: String?

    /// Set with ``errorMessage`` when the refusal was a duplicate: the id of
    /// the contact that already holds the address, which the screen offers to
    /// open.
    private(set) var duplicateContactId: String?

    private let book: any ContactBook

    init(book: any ContactBook, prefilledAddress: String = "") {
        self.book = book
        self.address = prefilledAddress.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    var canSave: Bool { !isSaving }

    func updateName(_ text: String) {
        name = text
        clearError()
    }

    func updateAddress(_ text: String) {
        address = text.trimmingCharacters(in: .whitespacesAndNewlines)
        clearError()
    }

    func updateNotes(_ text: String) {
        notes = text
        clearError()
    }

    func clearError() {
        errorMessage = nil
        duplicateContactId = nil
    }

    func save() async {
        guard !isSaving else { return }
        guard !name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, !address.isEmpty else {
            errorMessage = ContactsCopy.requiredError
            duplicateContactId = nil
            return
        }
        isSaving = true
        clearError()
        defer { isSaving = false }
        let trimmedNotes = notes.trimmingCharacters(in: .whitespacesAndNewlines)
        do {
            let outcome = try await book.add(
                name: name,
                address: address,
                notes: trimmedNotes.isEmpty ? nil : trimmedNotes
            )
            switch outcome {
            case .saved(let contact):
                savedContact = contact
            case .failed(let failure):
                errorMessage = ContactsCopy.message(for: failure)
                if case .duplicate(let existingId) = failure {
                    duplicateContactId = existingId
                }
            }
        } catch {
            errorMessage = ContactsCopy.genericSave
        }
    }
}
