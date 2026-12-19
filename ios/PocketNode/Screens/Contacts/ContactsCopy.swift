import Foundation

/// Every word the address book screens, the Send contact picker and the
/// save-after-send prompt show that is not a name or an address, in one place
/// so a test can pin the exact strings and the no-em-dash rule.
///
/// The wording is Android's (`strings.xml`, the contacts region), except where
/// Android's string carries a dash or an arrow: those are reworded.
enum ContactsCopy {
    // MARK: Entry point and list

    static var settingsRowTitle: String {
        String(localized: "contacts.settings_row_title", defaultValue: "Address Book", comment: "Address book: settings row title")
    }
    static var settingsRowSubtitle: String {
        String(localized: "contacts.settings_row_subtitle", defaultValue: "Save addresses you send to often", comment: "Address book: settings row subtitle")
    }
    static var title: String {
        String(localized: "contacts.title", defaultValue: "Address Book", comment: "Address book: title")
    }
    static var searchPlaceholder: String {
        String(localized: "contacts.search_placeholder", defaultValue: "Search name or address", comment: "Address book: search placeholder")
    }
    static var addContact: String {
        String(localized: "contacts.add_contact", defaultValue: "Add contact", comment: "Address book: add contact")
    }
    static var emptyTitle: String {
        String(localized: "contacts.empty_title", defaultValue: "No contacts yet", comment: "Address book: empty title")
    }
    static var emptyBody: String {
        String(localized: "contacts.empty_body", defaultValue: "Save addresses you send to often. Tap the + button to add your first contact.", comment: "Address book: empty body")
    }
    static func noMatch(_ query: String) -> String {
        String(localized: "contacts.no_match", defaultValue: "No contacts match \"\(query)\"", comment: "Address book search with no results. The argument is what the user typed")
    }
    static func sendTo(_ name: String) -> String {
        String(localized: "contacts.send_to", defaultValue: "Send to \(name)", comment: "Address book: button that starts a send to a contact. The argument is the contact's name")
    }

    // MARK: Add and edit

    static var addTitle: String {
        String(localized: "contacts.add_title", defaultValue: "Add contact", comment: "Address book: add title")
    }
    static var addSave: String {
        String(localized: "contacts.add_save", defaultValue: "Save contact", comment: "Address book: add save")
    }
    static var scanQr: String {
        String(localized: "contacts.scan_qr", defaultValue: "Scan QR", comment: "Address book form: accessibility label of the scan button")
    }
    static var paste: String {
        String(localized: "contacts.paste", defaultValue: "Paste address from clipboard", comment: "Address book: paste")
    }
    static var fieldName: String {
        String(localized: "contacts.field_name", defaultValue: "Name", comment: "Address book: field name")
    }
    static var fieldAddress: String {
        String(localized: "contacts.field_address", defaultValue: "CKB address", comment: "Address book: field address")
    }
    static var fieldAddressPlaceholder: String {
        String(localized: "contacts.field_address_placeholder", defaultValue: "ckb1... or ckt1...", comment: "Address book: field address placeholder")
    }
    static var fieldNotes: String {
        String(localized: "contacts.field_notes", defaultValue: "Notes (optional)", comment: "Address book: field notes")
    }
    static var requiredError: String {
        String(localized: "contacts.required_error", defaultValue: "Name and address are required", comment: "Address book: required error")
    }
    static var editTitle: String {
        String(localized: "contacts.edit_title", defaultValue: "Edit contact", comment: "Address book: edit title")
    }
    static var editSave: String {
        String(localized: "contacts.edit_save", defaultValue: "Save changes", comment: "Address book: edit save")
    }

    // MARK: Detail

    static var detailTitle: String {
        String(localized: "contacts.detail_title", defaultValue: "Contact", comment: "Address book: detail title")
    }
    /// `name` is the stored English identifier ("mainnet"); it is worded from the catalog.
    static func network(_ name: String) -> String {
        let network = NetworkNames.title(name)
        return String(localized: "contacts.network", defaultValue: "\(network) network", comment: "Contact detail: the network an address belongs to. The argument is Mainnet or Testnet")
    }
    static var notesLabel: String {
        String(localized: "contacts.notes_label", defaultValue: "Notes", comment: "Address book: notes label")
    }
    static var copyAddress: String {
        String(localized: "contacts.copy_address", defaultValue: "Copy address", comment: "Address book: copy address")
    }
    static var copied: String {
        String(localized: "contacts.copied", defaultValue: "Address copied", comment: "Address book: copied")
    }
    static var edit: String {
        String(localized: "contacts.edit", defaultValue: "Edit", comment: "Address book: edit")
    }
    static var delete: String {
        String(localized: "contacts.delete", defaultValue: "Delete", comment: "Address book: delete")
    }
    static var loading: String {
        String(localized: "contacts.loading", defaultValue: "Loading...", comment: "Address book: loading")
    }
    static var notFound: String {
        String(localized: "contacts.not_found", defaultValue: "Contact not found", comment: "Address book: not found")
    }
    static func useCount(_ count: Int) -> String {
        String(localized: "contacts.use_count", defaultValue: "Sent to \(count) times", comment: "Contact detail: how many sends went to this contact. The argument is the count")
    }

    // MARK: Delete confirmation

    static var deleteTitle: String {
        String(localized: "contacts.delete_title", defaultValue: "Delete contact?", comment: "Address book: delete title")
    }
    static var deleteBody: String {
        String(localized: "contacts.delete_body", defaultValue: "This removes the address book entry. Your sent transactions are unaffected.", comment: "Address book: delete body")
    }
    static var deleteConfirm: String {
        String(localized: "contacts.delete_confirm", defaultValue: "Delete", comment: "Address book: delete confirm")
    }
    static var deleteCancel: String {
        String(localized: "contacts.delete_cancel", defaultValue: "Cancel", comment: "Address book: delete cancel")
    }

    // MARK: Errors

    static var invalidAddress: String {
        String(localized: "contacts.invalid_address", defaultValue: "Address could not be decoded. Check the format.", comment: "Address book: invalid address")
    }
    /// `actual` is the English identifier ("mainnet"); it is worded from the catalog.
    static func wrongNetwork(actual identifier: String) -> String {
        let actual = NetworkNames.inSentence(identifier)
        return String(localized: "contacts.wrong_network", defaultValue: "This address is for \(actual); switch networks or pick a different address", comment: "Contact form error. The argument is the network the address belongs to")
    }
    static var duplicate: String {
        String(localized: "contacts.duplicate", defaultValue: "An existing contact already uses this address", comment: "Address book: duplicate")
    }
    static var viewExisting: String {
        String(localized: "contacts.view_existing", defaultValue: "View existing contact", comment: "Address book: view existing")
    }
    static var invalidName: String {
        String(localized: "contacts.invalid_name", defaultValue: "Name must be 1-64 characters", comment: "Address book: invalid name")
    }
    static var notesTooLong: String {
        String(localized: "contacts.notes_too_long", defaultValue: "Notes must be 256 characters or fewer", comment: "Address book: notes too long")
    }
    static var noActiveWallet: String {
        String(localized: "contacts.no_active_wallet", defaultValue: "No active wallet to scope this contact to", comment: "Address book: no active wallet")
    }
    static var genericSave: String {
        String(localized: "contacts.generic_save", defaultValue: "Could not save contact", comment: "Address book: generic save")
    }
    static var genericDelete: String {
        String(localized: "contacts.generic_delete", defaultValue: "Could not delete contact", comment: "Address book: generic delete")
    }
    static var genericLoad: String {
        String(localized: "contacts.generic_load", defaultValue: "Could not read your contacts", comment: "Address book: generic load")
    }

    /// The line shown for a refused write.
    static func message(for failure: ContactFailure) -> String {
        switch failure {
        case .invalidAddress: return invalidAddress
        case .wrongNetwork(_, let actual): return wrongNetwork(actual: actual)
        case .duplicate: return duplicate
        case .invalidName: return invalidName
        case .notesTooLong: return notesTooLong
        case .noActiveWallet: return noActiveWallet
        case .notFound: return notFound
        case .generic: return genericSave
        }
    }

    // MARK: Send picker

    static var pickerTitle: String {
        String(localized: "contacts.picker_title", defaultValue: "Send to contact", comment: "Address book: picker title")
    }
    static var pickerEmptyNoContacts: String {
        String(localized: "contacts.picker_empty_no_contacts", defaultValue: "No saved contacts yet. Add one from Settings, then Address Book.", comment: "Address book: picker empty no contacts")
    }
    static func pickerEmptyNoMatch(_ query: String) -> String {
        String(localized: "contacts.picker_empty_no_match", defaultValue: "No matches for \"\(query)\"", comment: "Send contact picker search with no results. The argument is what the user typed")
    }
    static var pickerButton: String {
        String(localized: "contacts.picker_button", defaultValue: "Pick from contacts", comment: "Address book: picker button")
    }
    static var pickerClose: String {
        String(localized: "contacts.picker_close", defaultValue: "Close", comment: "Address book: picker close")
    }

    // MARK: Save after send

    static var savePromptTitle: String {
        String(localized: "contacts.save_prompt_title", defaultValue: "Save to contacts?", comment: "Address book: save prompt title")
    }
    static var savePromptBody: String {
        String(localized: "contacts.save_prompt_body", defaultValue: "Add this recipient to your address book to send to them faster next time.", comment: "Address book: save prompt body")
    }
    static var savePromptNamePlaceholder: String {
        String(localized: "contacts.save_prompt_name_placeholder", defaultValue: "e.g. Alice", comment: "Address book: save prompt name placeholder")
    }
    static var savePromptSave: String {
        String(localized: "contacts.save_prompt_save", defaultValue: "Save", comment: "Address book: save prompt save")
    }
    static var savePromptDismiss: String {
        String(localized: "contacts.save_prompt_dismiss", defaultValue: "Not now", comment: "Address book: save prompt dismiss")
    }
    static var savePromptSaved: String {
        String(localized: "contacts.save_prompt_saved", defaultValue: "Saved to your address book", comment: "Address book: save prompt saved")
    }
}
