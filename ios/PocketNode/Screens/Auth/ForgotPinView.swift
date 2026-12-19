import SwiftUI

/// The Forgot PIN sheet: what erasing does, the iPhone's owner check, then a
/// confirmation that says how many wallets go and how many were never backed
/// up. Raised from ``LockView``.
///
/// Cancel and the swipe down are disabled while the erase runs.
struct ForgotPinView: View {
    let model: ForgotPinViewModel
    let onClose: () -> Void

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Image(systemName: "exclamationmark.triangle.fill")
                        .font(.system(size: 36))
                        .foregroundStyle(.orange)
                        .accessibilityHidden(true)

                    Text(AuthCopy.forgotPinTitle)
                        .font(.title2.weight(.semibold))

                    Text(AuthCopy.forgotPinBody)
                        .font(.body)

                    Text(AuthCopy.forgotPinWarning)
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(.red)

                    Text(AuthCopy.forgotPinReassurance)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)

                    if let message = model.authMessage {
                        Text(message)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .accessibilityIdentifier("forgotPin.authMessage")
                    }

                    if case .failed(let message) = model.step {
                        Text(message)
                            .font(.footnote)
                            .foregroundStyle(.red)
                            .accessibilityIdentifier("forgotPin.failure")
                    }

                    if model.isErasing {
                        HStack(spacing: 8) {
                            ProgressView()
                            Text(AuthCopy.forgotPinErasing)
                        }
                        .frame(maxWidth: .infinity)
                        .accessibilityIdentifier("forgotPin.erasing")
                    } else {
                        Button(role: .destructive) {
                            Task { await model.requestErase() }
                        } label: {
                            Text(AuthCopy.forgotPinEraseButton).frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)
                        .tint(.red)
                        .controlSize(.large)
                        .accessibilityIdentifier("forgotPin.erase")
                    }
                }
                .padding(24)
            }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(AuthCopy.forgotPinCancel, action: onClose)
                        .disabled(model.isErasing)
                        .accessibilityIdentifier("forgotPin.cancel")
                }
            }
            .alert(
                confirmTitle,
                isPresented: confirmBinding,
                actions: {
                    Button(AuthCopy.forgotPinConfirmErase, role: .destructive) { model.confirmErase() }
                        .accessibilityIdentifier("forgotPin.confirm")
                    Button(AuthCopy.forgotPinCancel, role: .cancel) { model.cancel() }
                },
                message: { Text(confirmMessage) }
            )
        }
        .interactiveDismissDisabled(model.isErasing)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("forgotPin.root")
    }

    private var summary: LocalWalletReset.Summary? {
        guard case .confirming(let summary) = model.step else { return nil }
        return summary
    }

    private var confirmTitle: String {
        guard let summary else { return AuthCopy.forgotPinConfirmEveryWallet }
        return AuthCopy.forgotPinConfirmTitle(summary)
    }

    private var confirmMessage: String {
        guard let summary else { return "" }
        return AuthCopy.forgotPinConfirmMessage(summary)
    }

    /// Up exactly while the confirmation is the step. The setter does
    /// nothing: the alert's two buttons are what leave that step, and a
    /// setter that cancelled could run before "Erase" and undo it.
    private var confirmBinding: Binding<Bool> {
        Binding(
            get: { summary != nil },
            set: { _ in }
        )
    }
}
