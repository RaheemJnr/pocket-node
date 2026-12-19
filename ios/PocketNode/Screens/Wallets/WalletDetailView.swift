import SwiftUI

/// One wallet: its name (editable), its backup, the accounts under it, and
/// where it came from, and, for a wallet with its own recovery phrase, a way
/// to add an account.
struct WalletDetailView: View {
    let model: WalletManagerModel
    let walletId: String
    let isBlocked: Bool
    let onBackUp: (String) -> Void
    let onDetail: (String) -> Void
    /// Opens the removal screen for this wallet.
    var onRemove: (String) -> Void = { _ in }
    /// Starts adding an account under this wallet.
    var onAddAccount: (String) -> Void = { _ in }

    @State private var draft = ""
    @State private var didLoadDraft = false
    @State private var renameMessage: String?
    @State private var isSaving = false
    @FocusState private var isEditing: Bool

    var body: some View {
        List {
            if let row = model.row(id: walletId) {
                nameSection(row)
                if !row.isActive {
                    Section {
                        Button(WalletsCopy.switchToWallet) {
                            Task { await model.open(row.id, surface: .detail(walletId)) }
                        }
                        .disabled(isBlocked || row.needsRestore)
                        .accessibilityIdentifier("walletDetail.switch")
                    }
                }
                backupSection(row)
                accountsSection(row)
                detailsSection(row)
                Section {
                    Button(WalletsCopy.removeEntry, role: .destructive) { onRemove(row.id) }
                        .accessibilityIdentifier("walletDetail.remove")
                }
            } else if model.hasLoaded {
                Text(WalletsCopy.renameRemoved)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("walletDetail.removed")
            }
            if let message = model.message(for: .detail(walletId)) {
                Section {
                    Text(message)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("walletDetail.message")
                }
            }
        }
        .navigationTitle(model.row(id: walletId)?.displayName ?? WalletsCopy.screenTitle)
        .navigationBarTitleDisplayMode(.inline)
        .task {
            await model.reload()
            if !didLoadDraft, let row = model.row(id: walletId) {
                draft = row.record.name
                didLoadDraft = true
            }
        }
        .onDisappear { model.clearMessage(for: .detail(walletId)) }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("walletDetail.root")
    }

    // MARK: - Name

    private func nameSection(_ row: WalletEntry) -> some View {
        Section {
            HStack {
                TextField(WalletsCopy.renameTitle, text: $draft)
                    .textInputAutocapitalization(.words)
                    .autocorrectionDisabled()
                    .submitLabel(.done)
                    .focused($isEditing)
                    .onSubmit { save(row) }
                    .onChange(of: draft) { _, _ in renameMessage = nil }
                    .accessibilityIdentifier("walletDetail.nameField")
                if isSaving {
                    ProgressView()
                } else {
                    Button(WalletsCopy.renameSave) { save(row) }
                        .buttonStyle(.borderless)
                        .disabled(draft.trimmingCharacters(in: .whitespacesAndNewlines) == row.record.name)
                        .accessibilityIdentifier("walletDetail.save")
                }
            }
            if let renameMessage {
                Text(renameMessage)
                    .font(.footnote)
                    .foregroundStyle(Color.red)
                    .accessibilityIdentifier("walletDetail.renameError")
            }
        } header: {
            Text(WalletsCopy.renameTitle)
        }
    }

    private func save(_ row: WalletEntry) {
        guard !isSaving else { return }
        isEditing = false
        isSaving = true
        let text = draft
        Task {
            let outcome = await model.rename(id: row.id, to: text)
            isSaving = false
            renameMessage = WalletsCopy.renameMessage(for: outcome)
            if case .renamed(let name) = outcome { draft = name }
        }
    }

    // MARK: - Backup

    @ViewBuilder
    private func backupSection(_ row: WalletEntry) -> some View {
        let record = row.record
        if let parent = model.parent(of: row) {
            Section {
                Text(WalletsCopy.backedUpByParent(WalletDisplayName.name(parent.record.name)))
                    .accessibilityIdentifier("walletDetail.backedUpByParent")
                Button(WalletsCopy.openParentBackup) { onBackUp(parent.id) }
                    .accessibilityIdentifier("walletDetail.parentLink")
            } header: {
                Text(WalletsCopy.backupHeader)
            }
        } else if record.parentWalletId != nil {
            Section {
                Text(WalletsCopy.orphanAccount)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("walletDetail.orphanAccount")
            } header: {
                Text(WalletsCopy.backupHeader)
            }
        } else if record.hasOwnPhrase {
            Section {
                if record.mnemonicBackedUp {
                    Label(WalletsCopy.backedUp, systemImage: "checkmark.circle.fill")
                        .foregroundStyle(.green)
                        .accessibilityIdentifier("walletDetail.backedUp")
                } else {
                    Button(WalletsCopy.backupRow) { onBackUp(row.id) }
                        .accessibilityIdentifier("walletDetail.backUp")
                }
            } header: {
                Text(WalletsCopy.backupHeader)
            }
        } else {
            Section {
                Text(WalletsCopy.noPhraseKey)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("walletDetail.noPhrase")
            } header: {
                Text(WalletsCopy.backupHeader)
            }
        }
    }

    // MARK: - Accounts

    @ViewBuilder
    private func accountsSection(_ row: WalletEntry) -> some View {
        let children = model.children(of: row)
        if !children.isEmpty || WalletManagerModel.canHaveAccounts(row) {
            Section {
                ForEach(children) { child in
                    Button { onDetail(child.id) } label: {
                        HStack(spacing: 12) {
                            WalletAvatar(name: WalletDisplayName.name(child.record.name), colorIndex: child.record.colorIndex, size: 28)
                            Text(WalletDisplayName.name(child.record.name))
                                .foregroundStyle(.primary)
                            Spacer(minLength: 0)
                            Image(systemName: "chevron.right")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .accessibilityIdentifier("walletDetail.account.\(child.id)")
                }
                if WalletManagerModel.canHaveAccounts(row) {
                    Button(WalletsCopy.addAccount) { onAddAccount(row.id) }
                        .disabled(isBlocked)
                        .accessibilityIdentifier("walletDetail.addAccount")
                }
                if model.scanNeeded.contains(row.id) {
                    HStack {
                        Button(WalletsCopy.scanAccounts) {
                            Task { await model.scanForAccounts(parentId: row.id) }
                        }
                        .disabled(isBlocked || model.scanningParentId != nil)
                        .accessibilityIdentifier("walletDetail.scanAccounts")
                        if model.scanningParentId == row.id {
                            Spacer(minLength: 0)
                            ProgressView()
                        }
                    }
                }
            } header: {
                Text(WalletsCopy.accountsHeader)
            } footer: {
                if model.scanNeeded.contains(row.id) {
                    Text(WalletsCopy.scanAccountsFooter)
                        .accessibilityIdentifier("walletDetail.scanFooter")
                }
            }
        }
    }

    // MARK: - Details

    private func detailsSection(_ row: WalletEntry) -> some View {
        let record = row.record
        return Section {
            detailRow(WalletsCopy.sourceLabel, source(for: row), id: "walletDetail.source")
            if let path = record.derivationPath {
                detailRow(WalletsCopy.derivationLabel, path, id: "walletDetail.derivationPath")
            }
        } header: {
            Text(WalletsCopy.detailsHeader)
        }
    }

    private func source(for row: WalletEntry) -> String {
        if let parent = model.parent(of: row) {
            return WalletsCopy.sourceDerived(from: WalletDisplayName.name(parent.record.name))
        }
        if row.record.parentWalletId != nil {
            return WalletsCopy.sourceDerivedFromRemoved
        }
        return row.record.type == WalletCreator.typeRawKey ? WalletsCopy.sourceKey : WalletsCopy.sourcePhrase
    }

    private func detailRow(_ label: String, _ value: String, id: String) -> some View {
        HStack {
            Text(label)
            Spacer(minLength: 12)
            Text(value)
                .font(.footnote.monospaced())
                .machineText()
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.trailing)
                .accessibilityIdentifier(id)
        }
    }
}
