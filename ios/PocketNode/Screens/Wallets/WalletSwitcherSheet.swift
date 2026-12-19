import SwiftUI

/// What the Home chip opens: every wallet, the active one ticked, and a
/// "Manage" button for the Wallets screen. Tapping a wallet switches to it.
struct WalletSwitcherSheet: View {
    let model: WalletManagerModel
    let isBlocked: Bool
    let onSelect: (String) -> Void
    let onManage: () -> Void
    let onClose: () -> Void

    var body: some View {
        NavigationStack {
            List {
                Section {
                    ForEach(model.rows) { row in
                        Button {
                            onSelect(row.id)
                        } label: {
                            HStack(spacing: 12) {
                                WalletAvatar(name: WalletDisplayName.name(row.record.name), colorIndex: row.record.colorIndex)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(row.displayName)
                                        .foregroundStyle(.primary)
                                        .lineLimit(1)
                                    if row.needsRestore {
                                        Text(WalletsCopy.needsRestore)
                                            .font(.caption)
                                            .foregroundStyle(.red)
                                    } else if row.badges.contains(.notBackedUp) {
                                        Text(WalletsCopy.notBackedUp)
                                            .font(.caption)
                                            .foregroundStyle(.orange)
                                    }
                                }
                                Spacer(minLength: 0)
                                if row.isActive {
                                    Image(systemName: "checkmark")
                                        .foregroundStyle(.tint)
                                        .accessibilityLabel(WalletsCopy.activeBadge)
                                }
                            }
                        }
                        .disabled(isBlocked && !row.isActive)
                        .accessibilityIdentifier("switcher.row.\(row.id)")
                    }
                } footer: {
                    if let message = model.message(for: .switcher) {
                        Text(message)
                            .font(.footnote)
                            .accessibilityIdentifier("switcher.message")
                    }
                }
            }
            .navigationTitle(WalletsCopy.switcherTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button(WalletsCopy.restoreSheetClose, action: onClose)
                        .accessibilityIdentifier("switcher.close")
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button(WalletsCopy.manage, action: onManage)
                        .accessibilityIdentifier("switcher.manage")
                }
            }
            .task { await model.reload() }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("switcher.root")
    }
}

/// The restore for one listed wallet, in a sheet over whatever is showing:
/// the onboarding import screen driven by a restore view model. Done when
/// the keys are back; the wallet is not switched to.
struct RestoreInPlaceView: View {
    let model: OnboardingViewModel
    let onDone: () -> Void
    let onClose: () -> Void

    var body: some View {
        NavigationStack {
            ImportWalletView(model: model)
                .toolbar {
                    ToolbarItem(placement: .topBarLeading) {
                        Button(WalletsCopy.restoreSheetClose, action: onClose)
                            .disabled(model.isBusy)
                            .accessibilityIdentifier("restoreInPlace.close")
                    }
                }
        }
        // The PIN step never shows here: this screen is only reachable with a
        // PIN set, and a restore with none left to set is as done as one with
        // a PIN.
        .onChange(of: model.step) { _, step in
            if step == .done || step == .pinSetup { onDone() }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("restoreInPlace.root")
    }
}
