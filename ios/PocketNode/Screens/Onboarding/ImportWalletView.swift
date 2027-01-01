import SwiftUI
import UniformTypeIdentifiers

/// Restoring a wallet from a recovery phrase or from a raw private key.
///
/// Both entry modes are secret material, so autocorrect, autocapitalisation
/// and the predictive bar are off on every field. That is not cosmetic: the
/// keyboard's suggestion strip is what puts a seed word in front of whatever
/// the user types in next, and the ASCII keyboard keeps a phrase out of the
/// emoji and dictation paths. The private key goes in a `SecureField`, which
/// iOS excludes from the keyboard's learning and from screenshots of the
/// field's own text.
struct ImportWalletView: View {
    /// Which half of the screen is showing. Not private so a screenshot test
    /// can render the private-key half without driving the segmented control.
    enum Mode: Hashable {
        case phrase
        case privateKey
    }

    let model: OnboardingViewModel

    @State private var mode: Mode
    @State private var wordCount = 12
    @State private var words = [String](repeating: "", count: 24)
    @State private var privateKey = ""
    @State private var name: String
    @State private var pasteFailed = false
    @State private var isPickingRestoreHint = false
    @State private var isChoosingWallet = false
    @FocusState private var focusedWord: Int?
    @Environment(\.scenePhase) private var scenePhase

    init(model: OnboardingViewModel, initialMode: Mode? = nil) {
        self.model = model
        // A restore opens on whichever half matches the wallet being restored.
        let restoringKey = model.restoringRecord?.type == WalletCreator.typeRawKey
        // An added wallet starts with an empty name: it has to be typed.
        self._name = State(initialValue: model.purpose == .add ? "" : OnboardingCopy.defaultImportedName)
        self._mode = State(initialValue: initialMode ?? (restoringKey ? .privateKey : .phrase))
    }

    var body: some View {
        if let record = model.restoringRecord, model.isUnsupportedRestore {
            unsupportedRestore(record)
        } else {
            form
        }
    }

    private var form: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                if let record = model.restoringRecord {
                    restoreHeader(record)
                } else {
                    if model.recoveryHeaderMessage != nil {
                        replaceHeader
                    }
                    Picker(OnboardingCopy.importMode, selection: $mode) {
                        Text(OnboardingCopy.modePhrase).tag(Mode.phrase)
                        Text(OnboardingCopy.modeKey).tag(Mode.privateKey)
                    }
                    .pickerStyle(.segmented)
                    .accessibilityIdentifier("import.mode")
                }

                // Before the phrase or key on purpose: opening the system
                // picker can lock the session, and nothing secret exists yet.
                if model.offersRestoreHint {
                    restoreHintRow
                }

                switch mode {
                case .phrase: phraseSection
                case .privateKey: privateKeySection
                }

                // A restore keeps the wallet's own name. The import over
                // unusable keys has no name left to keep, so it asks.
                if model.restoringRecord == nil {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(OnboardingCopy.walletName)
                            .font(.headline)
                        TextField(model.purpose == .add ? OnboardingCopy.walletName : OnboardingCopy.defaultImportedName, text: $name)
                            .textFieldStyle(.roundedBorder)
                            .autocorrectionDisabled()
                            .textInputAutocapitalization(.words)
                            .accessibilityIdentifier("import.name")
                    }
                }

                if let message = model.errorMessage {
                    OnboardingErrorBanner(message: message)
                }

                if model.canRetryUnlock && model.showsReinstallHint {
                    Text(model.reinstallHintText)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("import.reinstallHint")
                }

                Text(SettingsCopy.passcodeRemovalWarning)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("import.passcodeWarning")

                Button(action: submit) {
                    if model.isBusy {
                        ProgressView().frame(maxWidth: .infinity)
                    } else {
                        Text(model.isRestoring ? OnboardingCopy.restoreWallet : OnboardingCopy.importWallet).frame(maxWidth: .infinity)
                    }
                }
                .buttonStyle(.borderedProminent)
                .controlSize(.large)
                .disabled(model.isBusy || !canSubmit)
                .accessibilityIdentifier("import.submit")

                if !model.otherWallets.isEmpty {
                    switchWalletButton
                }

                // Keys that are only suspended may still open: a decrypt
                // refusal does not always repeat.
                if model.canRetryUnlock {
                    Button {
                        Task { await model.retryUnlock() }
                    } label: {
                        Text(OnboardingViewModel.retryUnlockTitle).frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.large)
                    .disabled(model.isBusy)
                    .accessibilityIdentifier("import.retryUnlock")
                }
            }
            .padding(24)
        }
        .scrollDismissesKeyboard(.interactively)
        .privacySensitive()
        .navigationTitle(model.isRestoring ? OnboardingCopy.restoreWallet : OnboardingCopy.importWallet)
        .navigationBarTitleDisplayMode(.inline)
        // An add that is running cannot be walked away from: it would land
        // on a screen the user has left.
        .navigationBarBackButtonHidden(model.purpose == .add && model.isBusy)
        // The unmatched-keys restore asks again on every return to the
        // front, so a state that resolved meanwhile is never a dead end.
        .onChange(of: scenePhase) { _, phase in
            guard phase == .active, model.restoresUnmatchedKeys else { return }
            Task { await model.recheckUnmatchedKeys() }
        }
    }

    // MARK: - Another wallet

    /// "Use a different wallet": opens another listed wallet instead of this
    /// one, so a wallet whose keys cannot be restored here never blocks the
    /// others.
    private var switchWalletButton: some View {
        VStack(alignment: .leading, spacing: 8) {
            Button {
                isChoosingWallet = true
            } label: {
                Text(OnboardingViewModel.switchWalletTitle).frame(maxWidth: .infinity)
            }
            .buttonStyle(.bordered)
            .controlSize(.large)
            .disabled(model.isBusy)
            .accessibilityIdentifier("import.switchWallet")
            .confirmationDialog(
                OnboardingViewModel.switchWalletDialogTitle,
                isPresented: $isChoosingWallet,
                titleVisibility: .visible
            ) {
                ForEach(model.otherWallets) { target in
                    Button(target.name) {
                        Task { await model.switchWallet(to: target.id) }
                    }
                }
            }

            if let message = model.switchErrorMessage {
                Text(message)
                    .font(.footnote)
                    .foregroundStyle(Color.red)
                    .accessibilityIdentifier("import.switchFailed")
            }
        }
    }

    // MARK: - Restore hint (#559)

    /// "Use a restore hint file": optional, picked before the phrase or key.
    /// Only the file's text is held; it is checked once the import has the
    /// secret, and the outcome waits for the first sync choice on Home.
    private var restoreHintRow: some View {
        VStack(alignment: .leading, spacing: 8) {
            if model.restoreHintText != nil {
                HStack {
                    Label(RestoreHintCopy.fileAdded, systemImage: "doc.badge.clock")
                        .font(.subheadline)
                        .accessibilityIdentifier("import.restoreHintAdded")
                    Spacer(minLength: 0)
                    Button(RestoreHintCopy.remove) { model.removeRestoreHint() }
                        .font(.subheadline)
                        .disabled(model.isBusy)
                        .accessibilityIdentifier("import.restoreHintRemove")
                }
            } else {
                Button {
                    isPickingRestoreHint = true
                } label: {
                    Label(RestoreHintCopy.useFile, systemImage: "doc.badge.clock")
                }
                .disabled(model.isBusy)
                .accessibilityIdentifier("import.restoreHint")
            }
            Text(RestoreHintCopy.pickFirst)
                .font(.caption)
                .foregroundStyle(.secondary)
            if let error = model.restoreHintPickError {
                Text(error)
                    .font(.caption)
                    .foregroundStyle(Color.red)
                    .accessibilityIdentifier("import.restoreHintError")
            }
        }
        .fileImporter(
            isPresented: $isPickingRestoreHint,
            allowedContentTypes: [.json, .plainText]
        ) { result in
            model.pickRestoreHint(result)
        }
    }

    // MARK: - Restore

    /// Why a restore is being asked for, and which wallet it is for. The keys
    /// stay on the phone they were made on, so a backup restored onto this one
    /// brought the wallet's address across but not the means to spend from it.
    private func restoreHeader(_ record: WalletRecord) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(OnboardingCopy.restoreNamed(WalletDisplayName.name(record.name)))
                .font(.headline)
            if let line = model.restoringLine {
                Text(line)
                    .font(.subheadline.weight(.semibold))
                    .accessibilityIdentifier("import.restoringName")
            }
            Text(model.restoreExplanation ?? "")
            .font(.subheadline)
            .foregroundStyle(.secondary)
            Text(OnboardingCopy.restoreLostWarning)
                .font(.subheadline)
                .foregroundStyle(.secondary)
            Text(HomeViewModel.shortened(record.mainnetAddress))
                .font(.footnote.monospaced())
                .machineText()
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("import.restoreAddress")
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("import.restore")
    }

    /// A recovery with no wallet left to name: the import over keys this
    /// device can no longer decrypt, or the restore beside keys no record
    /// matches. Any phrase or key restores a wallet here.
    private var replaceHeader: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(OnboardingCopy.restoreAWallet)
                .font(.headline)
            Text(model.recoveryHeaderMessage ?? "")
                .font(.subheadline)
                .foregroundStyle(.secondary)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier(model.restoresUnmatchedKeys ? "import.unmatchedKeys" : "import.replaceKeys")
    }

    /// A wallet type this version cannot restore: a plain explanation and
    /// no fields. The way out is on the toolbar (`OnboardingView`).
    private func unsupportedRestore(_ record: WalletRecord) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(OnboardingCopy.restoreNamed(WalletDisplayName.name(record.name)))
                .font(.headline)
            Text(OnboardingCopy.restoreUnsupported)
                .font(.subheadline)
                .foregroundStyle(.secondary)
            if !model.otherWallets.isEmpty {
                switchWalletButton
                    .padding(.top, 16)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(24)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("import.unsupportedRestore")
        .navigationTitle(OnboardingCopy.restoreWallet)
        .navigationBarTitleDisplayMode(.inline)
    }

    // MARK: - Recovery phrase

    private var phraseSection: some View {
        VStack(alignment: .leading, spacing: 16) {
            Picker(OnboardingCopy.phraseLength, selection: $wordCount) {
                Text(OnboardingCopy.words12).tag(12)
                Text(OnboardingCopy.words24).tag(24)
            }
            .pickerStyle(.segmented)
            .accessibilityIdentifier("import.wordCount")

            // A `PasteButton` hands over the clipboard contents on the
            // user's own tap, with no system "pasted from" banner and without
            // this view ever reading `UIPasteboard` itself.
            PasteButton(payloadType: String.self) { strings in
                fill(from: strings.first ?? "")
            }
            .labelStyle(.titleAndIcon)
            .accessibilityIdentifier("import.paste")

            if pasteFailed {
                Text(OnboardingCopy.clipboardEmpty)
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }

            LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], spacing: 12) {
                ForEach(0..<wordCount, id: \.self) { index in
                    wordField(index)
                }
            }

            if let firstBadWord {
                Text(OnboardingCopy.badWord(firstBadWord + 1))
                    .font(.caption)
                    .foregroundStyle(Color.red)
                    .accessibilityIdentifier("import.wordError")
            }
        }
    }

    private func wordField(_ index: Int) -> some View {
        HStack(spacing: 6) {
            Text(verbatim: "\(index + 1)")
                .font(.caption.monospacedDigit())
                .foregroundStyle(.tertiary)
                .frame(width: 20, alignment: .trailing)
            TextField(String(), text: binding(for: index))
                .textFieldStyle(.roundedBorder)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .keyboardType(.asciiCapable)
                .submitLabel(index == wordCount - 1 ? .done : .next)
                .focused($focusedWord, equals: index)
                .onSubmit { focusedWord = index == wordCount - 1 ? nil : index + 1 }
                .overlay {
                    RoundedRectangle(cornerRadius: 5)
                        .strokeBorder(isBad(index) ? Color.red : Color.clear)
                }
                .accessibilityIdentifier("import.word.\(index)")
                .withoutWritingTools()
        }
    }

    private func binding(for index: Int) -> Binding<String> {
        Binding(
            get: { words[index] },
            set: { words[index] = $0 }
        )
    }

    /// Normalised entries, trimmed to the chosen length.
    private var enteredWords: [String] {
        WalletCreator.normalise(Array(words.prefix(wordCount)))
    }

    private func isBad(_ index: Int) -> Bool {
        // Bounds-checked rather than subscripted directly. `enteredWords`
        // tracks the word-count picker, so switching 24 to 12 shortens it
        // while SwiftUI can still evaluate the bodies of rows 12 to 23 with
        // the indices they were built with. Indexing there traps
        // (`Array._checkSubscript`), which is exactly how the activity list
        // crashed. An index that is gone is not a bad word, it is no word.
        guard enteredWords.indices.contains(index) else { return false }
        let word = enteredWords[index]
        return !word.isEmpty && !WalletCreator.isWord(word)
    }

    private var firstBadWord: Int? {
        WalletCreator.offListWordIndex(in: enteredWords)
    }

    /// Fills the grid from pasted text, splitting on any whitespace the way
    /// Android's `pasteMnemonic` does, and switching the length picker to match
    /// a 24 word phrase so the extra words are not silently dropped.
    private func fill(from text: String) {
        let parts = WalletCreator.splitPhrase(text)
        guard !parts.isEmpty else {
            pasteFailed = true
            return
        }
        pasteFailed = false
        if parts.count > 12 { wordCount = 24 }
        words = (0..<24).map { parts.indices.contains($0) ? parts[$0] : "" }
        focusedWord = nil
    }

    // MARK: - Private key

    private var privateKeySection: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(OnboardingCopy.modeKey)
                .font(.headline)
            // A plain field, like the phrase words, not a SecureField: iOS
            // treats a submitted SecureField as a password and offers
            // "Save Password?", which would put the private key in the
            // Passwords app and iCloud Keychain. Seen on the iOS 18 simulator.
            TextField(String("0x…"), text: $privateKey) // i18n-allow: a hex prefix, not words
                .textFieldStyle(.roundedBorder)
                .autocorrectionDisabled()
                .textInputAutocapitalization(.never)
                .keyboardType(.asciiCapable)
                .accessibilityIdentifier("import.privateKey")
                .withoutWritingTools()
            Text(OnboardingCopy.keyHint)
                .font(.caption)
                .foregroundStyle(.secondary)
        }
    }

    // MARK: - Submitting

    private var canSubmit: Bool {
        switch mode {
        case .phrase:
            // An off-list word is reported at the word that is wrong, so the
            // button stays disabled rather than letting the attempt come back
            // as the vaguer "invalid recovery phrase" a bad checksum earns.
            return firstBadWord == nil && enteredWords.allSatisfy { !$0.isEmpty }
        case .privateKey:
            return !privateKey.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        }
    }

    private func submit() {
        focusedWord = nil
        switch mode {
        case .phrase:
            let entered = enteredWords
            Task { await model.importMnemonic(words: entered, name: name) }
        case .privateKey:
            let key = privateKey
            Task { await model.importPrivateKey(hex: key, name: name) }
        }
    }
}

private extension View {
    /// Keeps Writing Tools away from a field that holds a recovery word or a
    /// private key: they can send the text they work on off the phone.
    @ViewBuilder
    func withoutWritingTools() -> some View {
        if #available(iOS 18, *) {
            writingToolsBehavior(.disabled)
        } else {
            self
        }
    }
}
