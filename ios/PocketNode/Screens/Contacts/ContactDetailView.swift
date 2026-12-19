import SwiftUI
import UIKit

/// One contact: the full address with a copy button, its notes and use
/// count, and the actions. Mirrors Android's `ContactDetailScreen`.
struct ContactDetailView: View {
    @Bindable var model: ContactDetailViewModel
    let theme: Theme
    let onSend: (String) -> Void
    let onEdit: (String) -> Void
    /// Pops the screen once the contact is deleted.
    let onDeleted: () -> Void

    @State private var showsCopied = false

    var body: some View {
        ScrollView {
            if let contact = model.contact {
                VStack(spacing: 16) {
                    ContactAvatar(initial: contact.initial, theme: theme, size: 72)
                    Text(contact.name)
                        .font(.title2.weight(.semibold))
                        .multilineTextAlignment(.center)
                        .accessibilityIdentifier("contacts.detail.name")
                    Text(ContactsCopy.network(contact.network))
                        .font(.footnote)
                        .foregroundStyle(.secondary)

                    HStack(alignment: .top, spacing: 8) {
                        Text(contact.address)
                            .font(.footnote.monospaced())
                            .machineText()
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .accessibilityIdentifier("contacts.detail.address")
                        Button {
                            UIPasteboard.general.string = contact.address
                            showsCopied = true
                        } label: {
                            Image(systemName: "doc.on.doc")
                        }
                        .accessibilityLabel(ContactsCopy.copyAddress)
                        .accessibilityIdentifier("contacts.detail.copy")
                    }
                    .padding(12)
                    .background(theme.surface, in: RoundedRectangle(cornerRadius: 10))

                    if showsCopied {
                        Text(ContactsCopy.copied)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .accessibilityIdentifier("contacts.detail.copied")
                    }

                    if let notes = contact.notes, !notes.isEmpty {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(ContactsCopy.notesLabel)
                                .font(.footnote.weight(.medium))
                                .foregroundStyle(.secondary)
                            Text(notes)
                                .font(.body)
                                .accessibilityIdentifier("contacts.detail.notes")
                        }
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }

                    if contact.useCount > 0 {
                        Text(ContactsCopy.useCount(contact.useCount))
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .accessibilityIdentifier("contacts.detail.useCount")
                    }

                    Button {
                        onSend(contact.address)
                    } label: {
                        Text(ContactsCopy.sendTo(contact.name))
                            .frame(maxWidth: .infinity, minHeight: 28)
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                    .accessibilityIdentifier("contacts.detail.send")
                }
                .padding()
            } else if model.isLoading {
                ProgressView(ContactsCopy.loading)
                    .padding(.top, 48)
            } else {
                Text(ContactsCopy.notFound)
                    .foregroundStyle(.secondary)
                    .padding(.top, 48)
                    .accessibilityIdentifier("contacts.detail.notFound")
            }
        }
        .background(theme.background)
        .navigationTitle(ContactsCopy.detailTitle)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if let contact = model.contact {
                ToolbarItemGroup(placement: .topBarTrailing) {
                    Button {
                        onEdit(contact.id)
                    } label: {
                        Image(systemName: "pencil")
                    }
                    .accessibilityLabel(ContactsCopy.edit)
                    .accessibilityIdentifier("contacts.detail.edit")
                    Button(role: .destructive) {
                        model.showsDeleteConfirm = true
                    } label: {
                        Image(systemName: "trash")
                    }
                    .accessibilityLabel(ContactsCopy.delete)
                    .accessibilityIdentifier("contacts.detail.delete")
                }
            }
        }
        .task { await model.load() }
        .alert(ContactsCopy.deleteTitle, isPresented: $model.showsDeleteConfirm) {
            Button(ContactsCopy.deleteConfirm, role: .destructive) {
                Task { await model.confirmDelete() }
            }
            .accessibilityIdentifier("contacts.detail.deleteConfirm")
            Button(ContactsCopy.deleteCancel, role: .cancel) {}
        } message: {
            Text(ContactsCopy.deleteBody)
        }
        .alert(
            ContactsCopy.detailTitle,
            isPresented: Binding(get: { model.errorMessage != nil }, set: { if !$0 { model.dismissError() } })
        ) {
            Button(CommonCopy.ok) { model.dismissError() }
        } message: {
            Text(model.errorMessage ?? "")
        }
        .onChange(of: model.deleted) { _, deleted in
            if deleted { onDeleted() }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("contacts.detail.root")
    }
}
