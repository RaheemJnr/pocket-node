import SwiftUI

/// The three ways to add a wallet, then the create or import form the choice
/// opens. The forms are the onboarding ones (`CreateWalletView`,
/// `ImportWalletView`) driven by an `OnboardingViewModel` whose purpose is
/// ``OnboardingViewModel/Purpose/add``: no PIN step, no restore hint, a typed
/// name that is required and unique.
///
/// "Sub-account" derives another account from a wallet that has a recovery
/// phrase of its own, and is offered only when there is one.
struct AddWalletView: View {
    /// Which form a choice opens.
    enum Choice: String, Hashable, Identifiable {
        case create
        case phrase
        case key
        case subAccount

        var id: String { rawValue }
    }

    /// Pushes the form for the choice. The root owns the navigation path, so
    /// a finished add can pop the choices and the form together.
    let onChoose: (Choice) -> Void
    /// Whether any listed wallet can have accounts derived from it.
    var offersSubAccount = false

    var body: some View {
        List {
            Section {
                option(
                    WalletsCopy.optionNewTitle,
                    WalletsCopy.optionNewBody,
                    symbol: "plus.circle",
                    id: "addWallet.new",
                    choice: .create
                )
                option(
                    WalletsCopy.optionPhraseTitle,
                    WalletsCopy.optionPhraseBody,
                    symbol: "text.word.spacing",
                    id: "addWallet.phrase",
                    choice: .phrase
                )
                option(
                    WalletsCopy.optionKeyTitle,
                    WalletsCopy.optionKeyBody,
                    symbol: "key.horizontal",
                    id: "addWallet.key",
                    choice: .key
                )
                if offersSubAccount {
                    option(
                        WalletsCopy.optionSubAccountTitle,
                        WalletsCopy.optionSubAccountBody,
                        symbol: "arrow.triangle.branch",
                        id: "addWallet.subAccount",
                        choice: .subAccount
                    )
                }
            }
        }
        .navigationTitle(WalletsCopy.addTitle)
        .navigationBarTitleDisplayMode(.inline)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("addWallet.root")
    }

    private func option(_ title: String, _ body: String, symbol: String, id: String, choice: Choice) -> some View {
        Button {
            onChoose(choice)
        } label: {
            HStack(spacing: 16) {
                Image(systemName: symbol)
                    .font(.title2)
                    .frame(width: 32)
                VStack(alignment: .leading, spacing: 4) {
                    Text(title)
                        .font(.headline)
                        .foregroundStyle(.primary)
                    Text(body)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.leading)
                }
                Spacer(minLength: 0)
                Image(systemName: "chevron.right")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            .padding(.vertical, 4)
        }
        .accessibilityIdentifier(id)
    }
}
