import SwiftUI

// Each route below holds its screen's view model in `@State`, for the reason
// `SendRoute` does: a `navigationDestination` closure runs again on every
// re-render, and a view model rebuilt with it would drop what the user typed.

/// The address book list.
struct ContactsRoute: View {
    @Environment(AppContainer.self) private var container
    let onAdd: () -> Void
    let onDetail: (String) -> Void
    let onSend: (String) -> Void

    @State private var model: ContactsViewModel?

    var body: some View {
        Group {
            if let model {
                ContactsView(model: model, theme: container.theme, onAdd: onAdd, onDetail: onDetail, onSend: onSend)
            } else {
                Color(uiColor: .systemBackground)
            }
        }
        .onAppear {
            guard model == nil else { return }
            model = ContactsViewModel(book: container.contacts)
        }
    }
}

/// One contact.
struct ContactDetailRoute: View {
    @Environment(AppContainer.self) private var container
    let contactId: String
    let onSend: (String) -> Void
    let onEdit: (String) -> Void
    let onDeleted: () -> Void

    @State private var model: ContactDetailViewModel?

    var body: some View {
        Group {
            if let model {
                ContactDetailView(
                    model: model,
                    theme: container.theme,
                    onSend: onSend,
                    onEdit: onEdit,
                    onDeleted: onDeleted
                )
            } else {
                Color(uiColor: .systemBackground)
            }
        }
        .onAppear {
            guard model == nil else { return }
            model = ContactDetailViewModel(book: container.contacts, contactId: contactId)
        }
    }
}

/// The add form.
struct AddContactRoute: View {
    @Environment(AppContainer.self) private var container
    let onSaved: () -> Void
    let onOpenExisting: (String) -> Void

    @State private var model: AddContactViewModel?

    var body: some View {
        Group {
            if let model {
                AddContactView(
                    model: model,
                    theme: container.theme,
                    makeScanner: { onScanned in container.makeQrScannerViewModel(onScanned: onScanned) },
                    onSaved: onSaved,
                    onOpenExisting: onOpenExisting
                )
            } else {
                Color(uiColor: .systemBackground)
            }
        }
        .onAppear {
            guard model == nil else { return }
            model = AddContactViewModel(book: container.contacts)
        }
    }
}

/// The edit form.
struct EditContactRoute: View {
    @Environment(AppContainer.self) private var container
    let contactId: String
    let onSaved: () -> Void

    @State private var model: EditContactViewModel?

    var body: some View {
        Group {
            if let model {
                EditContactView(model: model, theme: container.theme, onSaved: onSaved)
            } else {
                Color(uiColor: .systemBackground)
            }
        }
        .onAppear {
            guard model == nil else { return }
            model = EditContactViewModel(book: container.contacts, contactId: contactId)
        }
    }
}
