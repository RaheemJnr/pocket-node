import SwiftUI

/// Settings > Security > Change PIN: the current PIN, a new one, and the new
/// one again. The rules live in ``PinChangeModel``; this draws the pad.
struct PinChangeView: View {
    let auth: AuthService
    var onFinished: () -> Void = {}

    @State private var model: PinChangeModel?

    var body: some View {
        Group {
            if let model {
                content(model)
            } else {
                Color.clear
            }
        }
        .navigationTitle(AuthCopy.changePinTitle)
        .navigationBarTitleDisplayMode(.inline)
        // See `HomeView`: without this the identifier would be pushed down
        // onto every key of the pin pad, replacing `pin.key.*`.
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("pinChange.root")
        .onAppear {
            // Created on first appearance, not in `init`: a navigation
            // destination is rebuilt on every re-render, and the flow must
            // remember the lock generation it began in.
            if model == nil { model = PinChangeModel(auth: auth) }
        }
    }

    @ViewBuilder
    private func content(_ model: PinChangeModel) -> some View {
        @Bindable var model = model
        VStack(spacing: 32) {
            if model.step == .done {
                done
            } else {
                PinEntryView(
                    title: model.title,
                    subtitle: model.subtitle,
                    footnote: model.lockoutLine,
                    error: model.lockoutLine == nil ? model.errorMessage : nil,
                    errorToken: model.errorToken,
                    isBusy: model.isBusy,
                    isEnabled: model.padIsEnabled,
                    digits: $model.digits,
                    onComplete: { entered in Task { await model.submit(entered) } }
                )
                .id(model.step)
            }
            Spacer(minLength: 0)
        }
        .padding(.horizontal, 32)
        .padding(.top, 32)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        .task(id: auth.pin.isLockedOut) {
            // The same one-second refresh the lock screen runs, so a lockout
            // counts down and the pad comes back without leaving the screen.
            while auth.pin.isLockedOut, !Task.isCancelled {
                try? await Task.sleep(for: .seconds(1))
                if Task.isCancelled { return }
                await model.tick()
            }
        }
    }

    private var done: some View {
        VStack(spacing: 16) {
            Image(systemName: "checkmark.circle.fill")
                .font(.system(size: 44))
                .foregroundStyle(.green)
                .accessibilityHidden(true)

            Text(AuthCopy.pinChangedTitle)
                .font(.title2.weight(.semibold))
                .accessibilityIdentifier("pinChange.doneTitle")

            Text(AuthCopy.pinChangedBody)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)

            Button(action: onFinished) {
                Text(CommonCopy.done)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .accessibilityIdentifier("pinChange.done")
        }
        .padding(.top, 24)
    }
}
