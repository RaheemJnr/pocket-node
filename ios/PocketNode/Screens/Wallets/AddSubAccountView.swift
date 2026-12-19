import SwiftUI

/// Derive another account from a wallet's recovery phrase. The form picks the
/// wallet (only when more than one can have accounts), takes an optional name,
/// and asks the add flow to do the rest; unlocking the wallet's keys is the
/// system prompt, not a screen of ours.
///
/// Driven by an `OnboardingViewModel` whose purpose is
/// ``OnboardingViewModel/Purpose/add``: the same flow as the create and import
/// forms, so the new account is opened (or left listed with a notice) by the
/// root exactly as they are.
struct AddSubAccountView: View {
    let model: OnboardingViewModel
    /// The wallets an account can be derived from, in list order.
    let parents: [WalletEntry]
    /// The wallet to start with (the detail screen's "Add account"); the
    /// first of `parents` when nil.
    let preselected: String?

    @State private var parentId: String
    @State private var name = ""
    @FocusState private var isNaming: Bool

    init(model: OnboardingViewModel, parents: [WalletEntry], preselected: String?) {
        self.model = model
        self.parents = parents
        self.preselected = preselected
        let start = parents.first { $0.id == preselected }?.id ?? parents.first?.id ?? ""
        self._parentId = State(initialValue: start)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                Text(WalletsCopy.subAccountExplainer)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)

                if parents.count > 1 {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(WalletsCopy.subAccountParent)
                            .font(.headline)
                        Picker(WalletsCopy.subAccountParent, selection: $parentId) {
                            ForEach(parents) { parent in
                                Text(WalletDisplayName.name(parent.record.name)).tag(parent.id)
                            }
                        }
                        .pickerStyle(.menu)
                        .accessibilityIdentifier("addSubAccount.parent")
                    }
                } else if let only = parents.first {
                    Text(WalletsCopy.subAccountFrom(WalletDisplayName.name(only.record.name)))
                        .font(.headline)
                        .accessibilityIdentifier("addSubAccount.parentName")
                }

                VStack(alignment: .leading, spacing: 8) {
                    Text(WalletsCopy.subAccountName)
                        .font(.headline)
                    TextField(WalletsCopy.subAccountNamePlaceholder, text: $name)
                        .textFieldStyle(.roundedBorder)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.words)
                        .submitLabel(.done)
                        .focused($isNaming)
                        .accessibilityIdentifier("addSubAccount.name")
                    Text(WalletsCopy.subAccountNameHint)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                if let message = model.errorMessage {
                    OnboardingErrorBanner(message: message)
                }

                Button {
                    isNaming = false
                    Task { await model.addSubAccount(parentId: parentId, name: name) }
                } label: {
                    if model.isBusy {
                        ProgressView().frame(maxWidth: .infinity)
                    } else {
                        Text(WalletsCopy.subAccountSubmit).frame(maxWidth: .infinity)
                    }
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(model.isBusy || parentId.isEmpty)
                .accessibilityIdentifier("addSubAccount.submit")
            }
            .padding(24)
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(WalletsCopy.subAccountTitle)
        .navigationBarTitleDisplayMode(.inline)
        // An add that is running cannot be walked away from: it would land
        // on a screen the user has left.
        .navigationBarBackButtonHidden(model.isBusy)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("addSubAccount.root")
    }
}
