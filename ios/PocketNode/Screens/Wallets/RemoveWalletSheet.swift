@preconcurrency import PocketNodeCore
import SwiftUI

/// The confirmation for removing one wallet from this iPhone.
///
/// A pushed screen rather than a sheet: the PIN or Face ID prompt after the
/// tap is a sheet of the root, and a sheet cannot open over another sheet.
///
/// Shows what the removal does, the warnings that apply (not backed up,
/// Nervos DAO, transactions still confirming, which wallet becomes active),
/// or the reason it cannot be done. The button asks for PIN or Face ID after
/// the tap (the same gate as Send), inside the removal itself.
struct RemoveWalletSheet: View {
    let model: WalletManagerModel
    let walletId: String
    let network: String
    /// The device's number symbols, for the Nervos DAO warning's amount. The
    /// store, not a snapshot: the sheet reads `current` in its own body, so
    /// SwiftUI's observation redraws the warning when the locale changes while
    /// this screen is open.
    let amountLocale: AmountLocaleStore
    /// "Back up first": the host opens the backup for this wallet.
    let onBackUp: () -> Void
    /// The wallet is gone (cleanly or with cleanup pending). The host closes
    /// the sheet and leaves the detail screen; the line, when there is one,
    /// is for the Wallets list. `activeChanged`: the root already reset the
    /// path to Home, so there is nothing of this flow left to pop.
    let onRemoved: (_ notice: String?, _ activeChanged: Bool) -> Void
    let onClose: () -> Void

    @State private var preview: RemovalPreview?
    @State private var didLoad = false
    @State private var isRemoving = false
    @State private var message: String?

    /// The Nervos DAO warning in the store's current symbols. Reads
    /// `amountLocale.current`, so a body that calls it is redrawn on a locale
    /// change.
    static func daoWarning(_ daoShannons: Int64, network: String, amountLocale: AmountLocaleStore) -> String {
        WalletsCopy.removeDao(ckb: DaoDepositCard.ckb(daoShannons, amountLocale.current), network: network)
    }

    /// The network the app is not running, lowercased like ``network``.
    private var otherNetwork: String { network == "mainnet" ? "testnet" : "mainnet" }

    var body: some View {
        Group {
            if let preview {
                content(preview)
            } else if didLoad {
                Text(WalletsCopy.renameRemoved)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("removeWallet.gone")
            } else {
                ProgressView()
            }
        }
        .padding(20)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .navigationBarTitleDisplayMode(.inline)
        .navigationBarBackButtonHidden(isRemoving)
        .task {
            preview = await model.removalPreview(id: walletId)
            didLoad = true
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("removeWallet.root")
    }

    @ViewBuilder
    private func content(_ preview: RemovalPreview) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text(WalletsCopy.removeTitle(WalletDisplayName.name(preview.name)))
                    .font(.title3.weight(.semibold))
                    .accessibilityIdentifier("removeWallet.title")
                if let blocker = preview.blocker {
                    Text(WalletsCopy.blockedMessage(for: blocker))
                        .accessibilityIdentifier("removeWallet.blocked")
                    Button(WalletsCopy.removeBlockedClose, action: onClose)
                        .buttonStyle(.bordered)
                        .accessibilityIdentifier("removeWallet.close")
                } else {
                    Text(WalletsCopy.removeBody)
                        .accessibilityIdentifier("removeWallet.body")
                    if preview.notBackedUp {
                        Text(WalletsCopy.removeNotBackedUp)
                            .foregroundStyle(Color.red)
                            .accessibilityIdentifier("removeWallet.notBackedUp")
                        Button(WalletsCopy.backUpFirst, action: onBackUp)
                            .buttonStyle(.bordered)
                            .accessibilityIdentifier("removeWallet.backUpFirst")
                    }
                    if preview.daoShannons > 0 {
                        Text(Self.daoWarning(preview.daoShannons, network: network, amountLocale: amountLocale))
                            .accessibilityIdentifier("removeWallet.dao")
                    }
                    if !preview.runningNetworkChecked {
                        Text(WalletsCopy.removeOtherUnchecked(network: network))
                            .accessibilityIdentifier("removeWallet.unchecked")
                    }
                    if preview.otherDaoShannons > 0 {
                        Text(Self.daoWarning(preview.otherDaoShannons, network: otherNetwork, amountLocale: amountLocale))
                            .accessibilityIdentifier("removeWallet.daoOtherNetwork")
                    }
                    if !preview.otherNetworkChecked {
                        Text(WalletsCopy.removeOtherUnchecked(network: otherNetwork))
                            .accessibilityIdentifier("removeWallet.otherUnchecked")
                    }
                    if preview.confirmingTxCount > 0 {
                        Text(WalletsCopy.removeConfirming(preview.confirmingTxCount))
                            .accessibilityIdentifier("removeWallet.confirming")
                    }
                    if preview.isActive, let next = preview.nextActiveName {
                        Text(WalletsCopy.removeActive(next: next))
                            .accessibilityIdentifier("removeWallet.active")
                    }
                    if let message {
                        Text(message)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .accessibilityIdentifier("removeWallet.message")
                    }
                    Button(role: .destructive) {
                        remove(preview)
                    } label: {
                        if isRemoving {
                            ProgressView()
                        } else {
                            Text(WalletsCopy.removeConfirm)
                        }
                    }
                    .buttonStyle(.borderedProminent)
                    .tint(.red)
                    .disabled(isRemoving)
                    .accessibilityIdentifier("removeWallet.confirm")
                    Button(WalletsCopy.removeCancel, action: onClose)
                        .disabled(isRemoving)
                        .accessibilityIdentifier("removeWallet.cancel")
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
    }

    private func remove(_ preview: RemovalPreview) {
        guard !isRemoving else { return }
        isRemoving = true
        message = nil
        Task {
            let outcome = await model.remove(preview)
            isRemoving = false
            switch outcome {
            case .removed(let activeChanged), .removedCleanupPending(let activeChanged):
                onRemoved(WalletsCopy.removalMessage(for: outcome), activeChanged)
            case .cancelled:
                break
            case .busy, .stale, .refused, .failed, .interrupted, .verificationFailed:
                message = WalletsCopy.removalMessage(for: outcome)
            }
        }
    }
}
