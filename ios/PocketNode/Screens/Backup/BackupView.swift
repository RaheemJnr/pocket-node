import SwiftUI
import UIKit

/// The recovery-phrase backup flow: reveal gate, a numbered word grid, a
/// 3-question verify quiz, and a success step (plus an explanatory step for a
/// raw-key wallet, which has no phrase to back up).
///
/// Self-contained: every dependency comes through `viewModel`, and `onFinished`
/// is the only way this view reaches back out, called once from the success
/// step's "Done" and once from the no-phrase step's "Done". A parent screen
/// wires navigation there without this view knowing `RootView` or
/// `AppContainer` exist.
struct BackupView: View {
    let viewModel: BackupViewModel
    var onFinished: () -> Void
    /// Opens the recovery phrase of the wallet an account comes from. Nil
    /// hides the link.
    var onOpenParent: ((String) -> Void)?

    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        Group {
            switch viewModel.step {
            case .gate:
                gateStep
            case .noPhrase:
                noPhraseStep
            case .display:
                displayStep
            case .verify:
                verifyStep
            case .success:
                successStep
            }
        }
        .padding(.horizontal, 24)
        .padding(.top, 24)
        .padding(.bottom, 16)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .onChange(of: scenePhase) { _, phase in
            if phase == .background {
                viewModel.onBackgrounded()
            }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.userDidTakeScreenshotNotification)) { _ in
            viewModel.onScreenshotTaken()
        }
        // See `HomeView`: without this the identifier would be pushed down
        // onto the reveal, verify and done buttons, replacing theirs.
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("backup.root")
    }

    // MARK: - Gate

    private var gateStep: some View {
        VStack(alignment: .leading, spacing: 20) {
            Text(BackupCopy.title)
                .font(.title2.weight(.semibold))

            Text(BackupCopy.intro)
                .font(.subheadline)
                .foregroundStyle(.secondary)

            Text(SettingsCopy.passcodeRemovalWarning)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("backup.passcodeWarning")

            if let error = viewModel.errorMessage {
                Text(error)
                    .font(.footnote)
                    .foregroundStyle(.red)
                    .accessibilityIdentifier("backup.gate.error")
            }

            Spacer(minLength: 0)

            Button {
                Task { await viewModel.reveal() }
            } label: {
                Group {
                    if viewModel.isRevealing {
                        ProgressView()
                    } else {
                        Text(BackupCopy.reveal)
                    }
                }
                .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(viewModel.isRevealing)
            .accessibilityIdentifier("backup.reveal")
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("backup.gate")
    }

    // MARK: - No phrase (raw-key wallet)

    private var noPhraseStep: some View {
        VStack(spacing: 20) {
            Spacer(minLength: 0)

            Image(systemName: "key.fill")
                .font(.system(size: 40))
                .foregroundStyle(.secondary)

            switch viewModel.noPhraseReason {
            case .rawKey:
                Text(BackupCopy.noPhraseTitle)
                    .font(.title2.weight(.semibold))

                Text(BackupCopy.noPhraseBody)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            case .account(let parentId, let parentName):
                Text(WalletsCopy.backedUpByParent(parentName))
                    .font(.title2.weight(.semibold))
                    .multilineTextAlignment(.center)
                    .accessibilityIdentifier("backup.noPhrase.parent")

                if let onOpenParent {
                    Button(WalletsCopy.openParentBackup) { onOpenParent(parentId) }
                        .accessibilityIdentifier("backup.noPhrase.openParent")
                }
            case .orphanAccount:
                Text(WalletsCopy.orphanAccount)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .accessibilityIdentifier("backup.noPhrase.orphan")
            }

            Spacer(minLength: 0)

            Button(action: onFinished) {
                Text(CommonCopy.done)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .accessibilityIdentifier("backup.noPhrase.done")
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("backup.noPhrase")
    }

    // MARK: - Display

    private var displayStep: some View {
        VStack(spacing: 16) {
            Label(
                BackupCopy.writeDown(viewModel.words.count),
                systemImage: "exclamationmark.triangle.fill"
            )
            .font(.subheadline)
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.red.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))

            ScrollView {
                wordGrid
            }

            Button {
                viewModel.advanceToVerify()
            } label: {
                Text(BackupCopy.writtenDown)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .accessibilityIdentifier("backup.wroteItDown")
        }
        .privacyShield()
        .privacySensitive(BackupView.exposeWordsForUITests == false)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("backup.display")
    }

    private var wordGrid: some View {
        LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], spacing: 10) {
            ForEach(Array(viewModel.words.enumerated()), id: \.offset) { index, word in
                HStack(spacing: 6) {
                    Text(verbatim: "\(index + 1).")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .frame(width: 22, alignment: .trailing)
                    Text(word)
                        .font(.body.weight(.medium))
                    Spacer(minLength: 0)
                }
                .padding(.horizontal, 10)
                .padding(.vertical, 10)
                .background(Color.gray.opacity(0.12), in: RoundedRectangle(cornerRadius: 8))
                .accessibilityIdentifier("backup.word.\(index)")
            }
        }
    }

    // MARK: - Verify

    private var verifyStep: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(BackupCopy.verifyIntro)
                .font(.subheadline)
                .foregroundStyle(.secondary)

            ScrollView {
                VStack(alignment: .leading, spacing: 20) {
                    ForEach(viewModel.quiz, id: \.position) { prompt in
                        verifyPrompt(prompt)
                    }
                }
            }

            if let error = viewModel.errorMessage {
                Text(error)
                    .font(.footnote)
                    .foregroundStyle(.red)
                    .accessibilityIdentifier("backup.verify.error")
            }

            Button {
                viewModel.submitVerify()
            } label: {
                Text(BackupCopy.verify)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(!viewModel.canSubmitVerify)
            .accessibilityIdentifier("backup.verifyButton")
        }
        .privacyShield()
        .privacySensitive(BackupView.exposeWordsForUITests == false)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("backup.verify")
    }

    private func verifyPrompt(_ prompt: BackupQuiz.Prompt) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(BackupCopy.wordNumber(prompt.position + 1))
                .font(.headline)

            LazyVGrid(columns: [GridItem(.flexible()), GridItem(.flexible())], spacing: 8) {
                ForEach(prompt.choices, id: \.self) { choice in
                    let isSelected = viewModel.selections[prompt.position] == choice
                    Button(choice) {
                        viewModel.select(position: prompt.position, word: choice)
                    }
                    .buttonStyle(.bordered)
                    .background(
                        isSelected ? Color.accentColor.opacity(0.18) : Color.clear,
                        in: RoundedRectangle(cornerRadius: 10)
                    )
                    .accessibilityIdentifier("backup.verify.\(prompt.position).\(choice)")
                }
            }
        }
    }

    // MARK: - Success

    private var successStep: some View {
        VStack(spacing: 20) {
            Spacer(minLength: 0)

            Image(systemName: "checkmark.circle.fill")
                .font(.system(size: 64))
                .foregroundStyle(.green)

            Text(BackupCopy.verifiedTitle)
                .font(.title2.weight(.semibold))

            Text(BackupCopy.verifiedBody)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)

            Spacer(minLength: 0)

            Button(action: onFinished) {
                Text(CommonCopy.done)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .accessibilityIdentifier("backup.done")
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("backup.success")
    }
}

extension BackupView {
    /// Debug-only escape hatch for the automated acceptance test: on iOS 26
    /// hardware `.privacySensitive()` redacts the words in the accessibility
    /// tree, so XCUITest cannot read them to answer the quiz. Never compiled
    /// into release builds, where the words stay redacted.
    static var exposeWordsForUITests: Bool {
        #if DEBUG
        return ProcessInfo.processInfo.environment["POCKETNODE_UITEST_EXPOSE_WORDS"] == "1"
        #else
        return false
        #endif
    }
}
