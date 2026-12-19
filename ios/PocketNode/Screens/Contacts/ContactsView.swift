import SwiftUI

/// A contact's circle with its first letter, Android's `ContactAvatar`.
struct ContactAvatar: View {
    let initial: String
    let theme: Theme
    var size: CGFloat = 40

    var body: some View {
        ZStack {
            Circle().fill(theme.primary.opacity(0.18))
            Text(initial)
                .font(.system(size: size * 0.4, weight: .semibold))
                .foregroundStyle(theme.primary)
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }
}

/// The address book: search, the contacts sorted by name, and the way to add
/// one. Mirrors Android's `ContactsScreen`.
struct ContactsView: View {
    @Bindable var model: ContactsViewModel
    let theme: Theme
    let onAdd: () -> Void
    let onDetail: (String) -> Void
    /// Opens Send with this address filled in.
    let onSend: (String) -> Void

    var body: some View {
        VStack(spacing: 0) {
            searchField
            content
        }
        .background(theme.background)
        .navigationTitle(ContactsCopy.title)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button(action: onAdd) {
                    Image(systemName: "plus")
                }
                .accessibilityLabel(ContactsCopy.addContact)
                .accessibilityIdentifier("contacts.add")
            }
        }
        .task { await model.observe() }
        .alert(ContactsCopy.deleteTitle, isPresented: deleteBinding, presenting: model.pendingDelete) { _ in
            Button(ContactsCopy.deleteConfirm, role: .destructive) {
                Task { await model.confirmDelete() }
            }
            .accessibilityIdentifier("contacts.deleteConfirm")
            Button(ContactsCopy.deleteCancel, role: .cancel) { model.cancelDelete() }
                .accessibilityIdentifier("contacts.deleteCancel")
        } message: { _ in
            Text(ContactsCopy.deleteBody)
        }
        .alert(
            ContactsCopy.title,
            isPresented: Binding(get: { model.error != nil }, set: { if !$0 { model.dismissError() } })
        ) {
            Button(CommonCopy.ok) { model.dismissError() }
        } message: {
            Text(model.error ?? "")
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("contacts.root")
    }

    private var deleteBinding: Binding<Bool> {
        Binding(
            get: { model.pendingDelete != nil },
            set: { if !$0 { model.cancelDelete() } }
        )
    }

    private var searchField: some View {
        HStack(spacing: 8) {
            Image(systemName: "magnifyingglass")
                .foregroundStyle(.secondary)
            TextField(
                ContactsCopy.searchPlaceholder,
                text: Binding(get: { model.query }, set: { model.updateQuery($0) })
            )
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled()
            .accessibilityIdentifier("contacts.search")
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 10)
        .background(theme.surface, in: RoundedRectangle(cornerRadius: 10))
        .padding(.horizontal, 16)
        .padding(.vertical, 8)
    }

    @ViewBuilder
    private var content: some View {
        if model.isLoading {
            Spacer()
        } else if model.isEmptyBook {
            emptyState
        } else if model.contacts.isEmpty {
            Text(ContactsCopy.noMatch(model.query))
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
                .padding(32)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .accessibilityIdentifier("contacts.noMatch")
        } else {
            List {
                ForEach(model.contacts) { contact in
                    row(contact)
                        .swipeActions(edge: .trailing, allowsFullSwipe: false) {
                            Button(role: .destructive) {
                                model.requestDelete(contact)
                            } label: {
                                Label(ContactsCopy.delete, systemImage: "trash")
                            }
                            .accessibilityIdentifier("contacts.row.delete")
                        }
                }
            }
            .listStyle(.plain)
            .accessibilityIdentifier("contacts.list")
        }
    }

    private func row(_ contact: Contact) -> some View {
        HStack(spacing: 12) {
            ContactAvatar(initial: contact.initial, theme: theme)
            VStack(alignment: .leading, spacing: 2) {
                Text(contact.name)
                    .font(.body.weight(.medium))
                    .lineLimit(1)
                Text(contact.shortAddress)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            Spacer(minLength: 0)
            Button {
                onSend(contact.address)
            } label: {
                Image(systemName: "paperplane")
                    .foregroundStyle(theme.primary)
            }
            .buttonStyle(.borderless)
            .accessibilityLabel(ContactsCopy.sendTo(contact.name))
            .accessibilityIdentifier("contacts.row.send")
        }
        .contentShape(Rectangle())
        .onTapGesture { onDetail(contact.id) }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("contacts.row")
    }

    private var emptyState: some View {
        VStack(spacing: 12) {
            Image(systemName: "person.2")
                .font(.system(size: 56))
                .foregroundStyle(.secondary)
            Text(ContactsCopy.emptyTitle)
                .font(.headline)
            Text(ContactsCopy.emptyBody)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
        .padding(32)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("contacts.empty")
    }
}
