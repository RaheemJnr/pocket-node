import SwiftUI

/// Drives the Send screen's contact picker. An empty query lists the most
/// used contacts first and then everyone else; a query searches. Each answer
/// replaces the last only if it is still the latest question, so a slow search
/// cannot overwrite a newer one.
@MainActor
@Observable
final class ContactPickerModel {

    private(set) var contacts: [Contact] = []
    private(set) var query = ""
    private(set) var isLoading = true
    private(set) var loadFailed = false

    @ObservationIgnored private var generation = 0
    private let book: any ContactBook

    init(book: any ContactBook) {
        self.book = book
    }

    func load() async {
        generation += 1
        let mine = generation
        let asked = query
        do {
            let found = try await book.pickerContacts(matching: asked)
            guard mine == generation else { return }
            contacts = found
            loadFailed = false
        } catch {
            guard mine == generation else { return }
            contacts = []
            loadFailed = true
        }
        isLoading = false
    }

    func updateQuery(_ text: String) {
        query = text
        Task { await load() }
    }

    /// The line shown when nothing is listed.
    var emptyMessage: String {
        if loadFailed { return ContactsCopy.genericLoad }
        return query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
            ? ContactsCopy.pickerEmptyNoContacts
            : ContactsCopy.pickerEmptyNoMatch(query)
    }
}

/// The sheet behind the contacts button next to the recipient field. Choosing
/// a contact hands it back and closes; nothing else on the Send screen changes.
struct ContactPickerSheet: View {
    @Bindable var model: ContactPickerModel
    let theme: Theme
    let onPick: (Contact) -> Void
    let onClose: () -> Void

    var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass")
                        .foregroundStyle(.secondary)
                    TextField(
                        ContactsCopy.searchPlaceholder,
                        text: Binding(get: { model.query }, set: { model.updateQuery($0) })
                    )
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .accessibilityIdentifier("send.contactPicker.search")
                }
                .padding(.horizontal, 12)
                .padding(.vertical, 10)
                .background(theme.surface, in: RoundedRectangle(cornerRadius: 10))
                .padding(.horizontal, 16)
                .padding(.vertical, 8)

                if model.contacts.isEmpty {
                    Text(model.isLoading ? "" : model.emptyMessage)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                        .padding(32)
                        .frame(maxWidth: .infinity, maxHeight: .infinity)
                        .accessibilityIdentifier("send.contactPicker.empty")
                } else {
                    List(model.contacts) { contact in
                        Button {
                            onPick(contact)
                        } label: {
                            HStack(spacing: 12) {
                                ContactAvatar(initial: contact.initial, theme: theme, size: 36)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(contact.name)
                                        .font(.body)
                                        .foregroundStyle(.primary)
                                        .lineLimit(1)
                                    Text(contact.shortAddress)
                                        .font(.footnote)
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                }
                                Spacer(minLength: 0)
                            }
                            .contentShape(Rectangle())
                        }
                        .buttonStyle(.plain)
                        .accessibilityIdentifier("send.contactPicker.row")
                    }
                    .listStyle(.plain)
                }
            }
            .background(theme.background)
            .navigationTitle(ContactsCopy.pickerTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(ContactsCopy.pickerClose, action: onClose)
                        .accessibilityIdentifier("send.contactPicker.close")
                }
            }
            .task { await model.load() }
        }
        .presentationDetents([.medium, .large])
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("send.contactPicker.sheet")
    }
}

/// The offer made after a send to an address that is not saved. A card rather
/// than a dialog: it sits under the transaction status and the form, never in
/// front of them, and it can be ignored.
struct SaveContactCard: View {
    let address: String
    let theme: Theme
    let onSave: (_ name: String) -> Void
    let onDismiss: () -> Void
    /// Set when saving was refused, so the card can say why and stay up.
    let errorMessage: String?

    @State private var name = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(ContactsCopy.savePromptTitle)
                .font(.subheadline.weight(.semibold))
            Text(ContactsCopy.savePromptBody)
                .font(.footnote)
                .foregroundStyle(.secondary)
            Text(Contact.abbreviate(address))
                .font(.footnote.monospaced())
                .machineText()
                .foregroundStyle(.secondary)
            TextField(ContactsCopy.savePromptNamePlaceholder, text: $name)
                .padding(10)
                .background(theme.background, in: RoundedRectangle(cornerRadius: 8))
                .accessibilityIdentifier("send.saveContact.name")
            if let errorMessage {
                Text(errorMessage)
                    .font(.footnote)
                    .foregroundStyle(theme.error)
                    .accessibilityIdentifier("send.saveContact.error")
            }
            HStack {
                Button(ContactsCopy.savePromptDismiss, action: onDismiss)
                    .accessibilityIdentifier("send.saveContact.dismiss")
                Spacer(minLength: 0)
                Button(ContactsCopy.savePromptSave) {
                    onSave(name.trimmingCharacters(in: .whitespacesAndNewlines))
                }
                .buttonStyle(.borderedProminent)
                .disabled(name.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                .accessibilityIdentifier("send.saveContact.save")
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(theme.surface, in: RoundedRectangle(cornerRadius: 8))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("send.saveContact")
    }
}
