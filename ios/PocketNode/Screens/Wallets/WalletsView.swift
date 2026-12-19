import SwiftUI

/// The wallets on this iPhone: who is active, who needs a backup or a
/// restore, wallets found on the phone with no record, and the way to add
/// one.
///
/// Rows are keyed by wallet id and listed oldest first, never active first,
/// so a row never moves under a tap. Every outcome reloads the list.
struct WalletsView: View {
    let model: WalletManagerModel
    /// True while a payment, a DAO operation or another wallet change is
    /// running: the rows that would change the wallet are disabled.
    let isBlocked: Bool
    let onDetail: (String) -> Void
    let onBackUp: (String) -> Void
    let onAdd: () -> Void

    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        List {
            ForEach(model.foundBanners) { banner in
                Section {
                    VStack(alignment: .leading, spacing: 8) {
                        Text(WalletsCopy.foundAccounts(count: banner.indices.count, parent: banner.parentName))
                            .font(.subheadline.weight(.semibold))
                            .accessibilityIdentifier("wallets.discovery.title.\(banner.parentId)")
                        Text(WalletsCopy.foundAccountsDetail)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                        HStack {
                            if model.restoringParentId == banner.parentId {
                                ProgressView()
                            }
                            Button(
                                model.restoringParentId == banner.parentId
                                    ? WalletsCopy.restoringAccounts : WalletsCopy.restoreAccounts
                            ) {
                                Task { await model.restoreFound(parentId: banner.parentId) }
                            }
                            .buttonStyle(.borderedProminent)
                            .disabled(isBlocked || model.restoringParentId != nil)
                            .accessibilityIdentifier("wallets.discovery.restore.\(banner.parentId)")
                        }
                    }
                    .accessibilityElement(children: .contain)
                    .accessibilityIdentifier("wallets.discovery.\(banner.parentId)")
                }
            }

            Section {
                ForEach(model.rows) { row in
                    WalletListRow(
                        row: row,
                        isBlocked: isBlocked,
                        onDetail: { onDetail(row.id) },
                        onOpen: { Task { await model.open(row.id, surface: .list) } },
                        onBackUp: { onBackUp(row.id) },
                        onRestore: { model.restore(row) }
                    )
                }
                if model.isEmpty {
                    Text(WalletsCopy.listUnreadable)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("wallets.empty")
                }
            } footer: {
                if let text = model.message(for: .list) {
                    Text(text)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("wallets.message")
                }
            }

            if !model.found.isEmpty {
                Section {
                    ForEach(model.found, id: \.rawValue) { id in
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text(WalletsCopy.foundRow)
                                Text(String(id.rawValue.prefix(8)))
                                    .font(.footnote.monospaced())
                                    .machineText()
                                    .foregroundStyle(.secondary)
                            }
                            Spacer(minLength: 0)
                            if model.busyId == id.rawValue {
                                ProgressView()
                            } else {
                                Button(WalletsCopy.bringBack) {
                                    Task { await model.bringBack(id) }
                                }
                                .buttonStyle(.borderless)
                                .disabled(isBlocked || model.busyId != nil)
                                .accessibilityIdentifier("wallets.bringBack.\(id.rawValue)")
                            }
                        }
                        .accessibilityElement(children: .contain)
                        .accessibilityIdentifier("wallets.found.\(id.rawValue)")
                    }
                } header: {
                    Text(WalletsCopy.foundHeader)
                } footer: {
                    Text(WalletsCopy.foundFooter)
                }
            }
        }
        .navigationTitle(WalletsCopy.screenTitle)
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button(action: onAdd) {
                    Label(WalletsCopy.addWallet, systemImage: "plus")
                }
                .disabled(isBlocked)
                .accessibilityIdentifier("wallets.add")
            }
        }
        .task { await model.reload() }
        // The banner follows the sync layer: a candidate found while this
        // screen is open shows within a few seconds (cheap local reads), and
        // coming back to the app reads again at once.
        .task {
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(4))
                await model.reloadDiscovery()
            }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { Task { await model.reload() } }
        }
        .onDisappear { model.clearMessage(for: .list) }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("wallets.root")
    }
}

/// One wallet's row.
private struct WalletListRow: View {
    let row: WalletEntry
    let isBlocked: Bool
    let onDetail: () -> Void
    let onOpen: () -> Void
    let onBackUp: () -> Void
    let onRestore: () -> Void

    var body: some View {
        HStack(spacing: 12) {
            Button(action: onDetail) {
                HStack(spacing: 12) {
                    WalletAvatar(name: WalletDisplayName.name(row.record.name), colorIndex: row.record.colorIndex)
                    VStack(alignment: .leading, spacing: 4) {
                        // The name and the active badge share a line when
                        // both fit whole; otherwise the badge drops below, so
                        // a long name or a long translation is never cut to
                        // a few letters beside it.
                        ViewThatFits(in: .horizontal) {
                            HStack(spacing: 6) {
                                name.lineLimit(1).fixedSize()
                                activeBadge
                            }
                            VStack(alignment: .leading, spacing: 4) {
                                name.lineLimit(2)
                                activeBadge
                            }
                        }
                        ForEach(row.badges, id: \.self) { badge in
                            badgeLabel(badge)
                        }
                    }
                    Spacer(minLength: 0)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityIdentifier("wallets.row.\(row.id)")

            actions
        }
    }

    /// An account sits under its parent, so its row shows only its own
    /// name: "Parent > name" would truncate to the same text on every sibling.
    private var name: some View {
        Text(WalletDisplayName.name(row.record.name))
            .font(.body)
            .foregroundStyle(.primary)
            .accessibilityIdentifier("wallets.name.\(row.id)")
    }

    @ViewBuilder
    private var activeBadge: some View {
        if row.isActive {
            Text(WalletsCopy.activeBadge)
                .font(.caption2.weight(.semibold))
                .lineLimit(1)
                .padding(.horizontal, 6)
                .padding(.vertical, 2)
                .background(Color.green.opacity(0.18), in: Capsule())
                .accessibilityIdentifier("wallets.active.\(row.id)")
        }
    }

    @ViewBuilder
    private var actions: some View {
        VStack(alignment: .trailing, spacing: 6) {
            if row.needsRestore {
                Button(WalletsCopy.restore, action: onRestore)
                    .buttonStyle(.borderless)
                    .accessibilityIdentifier("wallets.restore.\(row.id)")
            } else if !row.isActive {
                Button(WalletsCopy.open, action: onOpen)
                    .buttonStyle(.borderless)
                    .disabled(isBlocked)
                    .accessibilityIdentifier("wallets.open.\(row.id)")
            }
            if row.badges.contains(.notBackedUp) {
                Button(WalletsCopy.backUp, action: onBackUp)
                    .buttonStyle(.borderless)
                    .font(.footnote)
                    .accessibilityIdentifier("wallets.backup.\(row.id)")
            }
        }
    }

    private func badgeLabel(_ badge: WalletEntry.Badge) -> some View {
        let text = badge == .notBackedUp ? WalletsCopy.notBackedUp : WalletsCopy.needsRestore
        let color: Color = badge == .notBackedUp ? .orange : .red
        return Text(text)
            .font(.caption2.weight(.semibold))
            .lineLimit(1)
            .minimumScaleFactor(0.8)
            .foregroundStyle(color)
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .background(color.opacity(0.14), in: Capsule())
            .accessibilityIdentifier(
                (badge == .notBackedUp ? "wallets.badge.notBackedUp." : "wallets.badge.needsRestore.") + row.id
            )
    }
}
