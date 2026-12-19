@preconcurrency import PocketNodeCore
import SwiftUI

/// Settings > Security > Security Setup, and the Home banner's destination when
/// more than the backup is missing. Android's `SecurityChecklistScreen`: a
/// progress line and one card per item, driven by the shared rules.
///
/// Read again on every appearance, so a backup finished on the screen this one
/// pushes is ticked on the way back.
struct SecurityChecklistView: View {
    let auth: AuthService
    let walletStore: WalletStore
    /// Opens the recovery phrase backup for the active wallet.
    let onBackUp: () -> Void

    @State private var checklist: SecurityChecklist?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                if let checklist {
                    let total = Int(checklist.totalCount)
                    let completed = Int(checklist.completedCount)

                    Text(SecurityCopy.progress(completed: completed, total: total))
                        .font(.headline)
                        .foregroundStyle(completed == total ? Color.accentColor : Color.secondary)
                        .accessibilityIdentifier("securityChecklist.progress")

                    ProgressView(value: Double(completed), total: Double(max(total, 1)))
                        .accessibilityHidden(true)

                    ForEach(checklist.items, id: \.check) { item in
                        card(for: item)
                    }
                }
            }
            .padding(16)
        }
        .navigationTitle(SecurityCopy.title)
        .navigationBarTitleDisplayMode(.inline)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("securityChecklist.root")
        .onAppear(perform: reload)
        .task { await auth.pin.refresh(); reload() }
    }

    private func reload() {
        checklist = SecurityChecklistState.make(pinPresence: auth.pin.pinPresence, record: walletStore.load())
    }

    @ViewBuilder
    private func card(for item: SecurityCheckItem) -> some View {
        switch item.check {
        case .appPin:
            row(
                id: "pin",
                title: SecurityCopy.pinTitle,
                description: SecurityCopy.pinDescription,
                complete: item.complete,
                action: nil
            )
        case .recoveryPhrase:
            row(
                id: "phrase",
                title: SecurityCopy.phraseTitle,
                description: SecurityCopy.phraseDescription,
                complete: item.complete,
                action: onBackUp
            )
        default:
            EmptyView()
        }
    }

    /// One item. The PIN has no button: on iOS it is chosen during onboarding
    /// and cannot be missing from a wallet that reaches this screen, and a
    /// "Set up" that went nowhere would be worse than none.
    private func row(
        id: String,
        title: String,
        description: String,
        complete: Bool,
        action: (() -> Void)?
    ) -> some View {
        HStack(alignment: .center, spacing: 12) {
            Image(systemName: complete ? "checkmark.circle.fill" : "circle")
                .font(.title3)
                .foregroundStyle(complete ? Color.accentColor : Color.secondary)
                .accessibilityLabel(complete ? SecurityCopy.complete : SecurityCopy.incomplete)

            VStack(alignment: .leading, spacing: 4) {
                Text(title)
                    .font(.body)
                Text(description)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.leading)
            }

            Spacer(minLength: 0)

            if !complete, let action {
                Button(SecurityCopy.backUp, action: action)
                    .buttonStyle(.bordered)
                    .accessibilityIdentifier("securityChecklist.\(id).action")
            }
        }
        .padding(16)
        .background(Color.primary.opacity(0.06), in: RoundedRectangle(cornerRadius: 16))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("securityChecklist.\(id)")
    }
}
