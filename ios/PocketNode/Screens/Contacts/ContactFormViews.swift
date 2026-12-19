import SwiftUI
import UIKit

/// The add form. The address can be typed, pasted or scanned; the shared
/// core decides whether it is valid and on this network, and a refusal comes
/// back as one line under the fields.
struct AddContactView: View {
    @Bindable var model: AddContactViewModel
    let theme: Theme
    let makeScanner: (@escaping (String) -> Void) -> QrScannerViewModel
    /// Pops the form once the contact is stored.
    let onSaved: () -> Void
    /// Replaces the form with the contact that already holds the address.
    let onOpenExisting: (String) -> Void

    @State private var isScanning = false

    var body: some View {
        Form {
            Section {
                TextField(ContactsCopy.fieldName, text: Binding(get: { model.name }, set: { model.updateName($0) }))
                    .accessibilityIdentifier("contacts.add.name")
                HStack(spacing: 8) {
                    TextField(
                        ContactsCopy.fieldAddressPlaceholder,
                        text: Binding(get: { model.address }, set: { model.updateAddress($0) }),
                        axis: .vertical
                    )
                    .lineLimit(1...3)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .accessibilityIdentifier("contacts.add.address")
                    Button {
                        isScanning = true
                    } label: {
                        Image(systemName: "qrcode.viewfinder").imageScale(.large)
                    }
                    .buttonStyle(.borderless)
                    .accessibilityLabel(ContactsCopy.scanQr)
                    .accessibilityIdentifier("contacts.add.scan")
                }
                Button(ContactsCopy.paste) {
                    if let text = UIPasteboard.general.string { model.updateAddress(text) }
                }
                .accessibilityIdentifier("contacts.add.paste")
                TextField(
                    ContactsCopy.fieldNotes,
                    text: Binding(get: { model.notes }, set: { model.updateNotes($0) }),
                    axis: .vertical
                )
                .lineLimit(2...4)
                .accessibilityIdentifier("contacts.add.notes")
            }

            if let message = model.errorMessage {
                Section {
                    Text(message)
                        .font(.footnote)
                        .foregroundStyle(theme.error)
                        .accessibilityIdentifier("contacts.add.error")
                    if let existing = model.duplicateContactId {
                        Button(ContactsCopy.viewExisting) { onOpenExisting(existing) }
                            .accessibilityIdentifier("contacts.add.viewExisting")
                    }
                }
            }

            Section {
                Button {
                    Task { await model.save() }
                } label: {
                    HStack {
                        Spacer()
                        if model.isSaving { ProgressView() }
                        Text(ContactsCopy.addSave).fontWeight(.semibold)
                        Spacer()
                    }
                }
                .disabled(!model.canSave)
                .accessibilityIdentifier("contacts.add.save")
            }
        }
        .scrollContentBackground(.hidden)
        .background(theme.background)
        .navigationTitle(ContactsCopy.addTitle)
        .navigationBarTitleDisplayMode(.inline)
        .sheet(isPresented: $isScanning) {
            NavigationStack {
                QrScannerView(viewModel: makeScanner { scanned in
                    model.updateAddress(scanned)
                    isScanning = false
                })
                .navigationTitle(SendCopy.scanTitle)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(CommonCopy.cancel) { isScanning = false }
                    }
                }
            }
        }
        .onChange(of: model.savedContact) { _, saved in
            if saved != nil { onSaved() }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("contacts.add.root")
    }
}

/// The edit form: name and notes. The address is shown and cannot change.
struct EditContactView: View {
    @Bindable var model: EditContactViewModel
    let theme: Theme
    let onSaved: () -> Void

    var body: some View {
        Form {
            Section {
                TextField(ContactsCopy.fieldName, text: Binding(get: { model.name }, set: { model.updateName($0) }))
                    .accessibilityIdentifier("contacts.edit.name")
                Text(model.address)
                    .font(.footnote.monospaced())
                    .machineText()
                    .foregroundStyle(.secondary)
                    .textSelection(.enabled)
                    .accessibilityIdentifier("contacts.edit.address")
                TextField(
                    ContactsCopy.fieldNotes,
                    text: Binding(get: { model.notes }, set: { model.updateNotes($0) }),
                    axis: .vertical
                )
                .lineLimit(2...4)
                .accessibilityIdentifier("contacts.edit.notes")
            }

            if let message = model.errorMessage {
                Section {
                    Text(message)
                        .font(.footnote)
                        .foregroundStyle(theme.error)
                        .accessibilityIdentifier("contacts.edit.error")
                }
            }

            Section {
                Button {
                    Task { await model.save() }
                } label: {
                    HStack {
                        Spacer()
                        if model.isSaving { ProgressView() }
                        Text(ContactsCopy.editSave).fontWeight(.semibold)
                        Spacer()
                    }
                }
                .disabled(model.isSaving || model.isLoading)
                .accessibilityIdentifier("contacts.edit.save")
            }
        }
        .scrollContentBackground(.hidden)
        .background(theme.background)
        .navigationTitle(ContactsCopy.editTitle)
        .navigationBarTitleDisplayMode(.inline)
        .task { await model.load() }
        .onChange(of: model.saved) { _, saved in
            if saved { onSaved() }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("contacts.edit.root")
    }
}
