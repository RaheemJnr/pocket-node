import SwiftUI

/// Choosing the length of a new wallet's recovery phrase and naming it.
///
/// 12 words is the default, as on Android, and is what almost everyone should
/// take: 24 buys 256 bits of entropy over 128, which no attacker is anywhere
/// near, at the cost of twice as much to write down and check.
struct CreateWalletView: View {
    let model: OnboardingViewModel

    @State private var wordCount = 12
    @State private var name: String
    @FocusState private var isNaming: Bool

    /// An added wallet starts with an empty name: it has to be typed, and a
    /// pre-filled default could clash with a wallet already here.
    init(model: OnboardingViewModel) {
        self.model = model
        self._name = State(initialValue: model.purpose == .add ? "" : WalletCreator.defaultName)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                Text(OnboardingCopy.createIntro)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)

                VStack(alignment: .leading, spacing: 8) {
                    Text(OnboardingCopy.phraseLength)
                        .font(.headline)
                    Picker(OnboardingCopy.phraseLength, selection: $wordCount) {
                        Text(OnboardingCopy.words12).tag(12)
                        Text(OnboardingCopy.words24).tag(24)
                    }
                    .pickerStyle(.segmented)
                    .accessibilityIdentifier("create.wordCount")
                    Text(wordCount == 12
                         ? OnboardingCopy.words12Hint
                         : OnboardingCopy.words24Hint)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                VStack(alignment: .leading, spacing: 8) {
                    Text(OnboardingCopy.walletName)
                        .font(.headline)
                    TextField(model.purpose == .add ? OnboardingCopy.walletName : WalletCreator.defaultName, text: $name)
                        .textFieldStyle(.roundedBorder)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.words)
                        .submitLabel(.done)
                        .focused($isNaming)
                        .accessibilityIdentifier("create.name")
                    Text(model.purpose == .add
                         ? OnboardingCopy.nameHintAdd
                         : OnboardingCopy.nameHintFirst)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }

                if let message = model.errorMessage {
                    OnboardingErrorBanner(message: message)
                }

                Button {
                    isNaming = false
                    Task { await model.createWallet(wordCount: wordCount, name: name) }
                } label: {
                    if model.isBusy {
                        ProgressView().frame(maxWidth: .infinity)
                    } else {
                        Text(OnboardingCopy.createWallet).frame(maxWidth: .infinity)
                    }
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(model.isBusy)
                .accessibilityIdentifier("create.submit")
            }
            .padding(24)
        }
        .scrollDismissesKeyboard(.interactively)
        .navigationTitle(OnboardingCopy.createWallet)
        .navigationBarTitleDisplayMode(.inline)
        // An add that is running cannot be walked away from: it would land
        // on a screen the user has left.
        .navigationBarBackButtonHidden(model.purpose == .add && model.isBusy)
    }
}
