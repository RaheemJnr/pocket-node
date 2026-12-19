@preconcurrency import PocketNodeCore
import SwiftUI

/// The Nervos DAO screen: the overview, the inline state of the read, the
/// pending deposits, and the active and completed positions.
///
/// Every decision is the view model's; this only draws it and routes taps.
struct DaoView: View {
    @Bindable var model: DaoViewModel
    let theme: Theme

    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 16) {
                overviewCard
                    .opacity(model.phase == .checking ? 0.45 : 1)
                banners
                Picker(DaoCopy.tabsLabel, selection: $model.tab) {
                    Text(DaoCopy.tab(DaoCopy.activeTab, count: model.active.count)).tag(DaoViewModel.Tab.active)
                    Text(DaoCopy.tab(DaoCopy.completedTab, count: model.completed.count)).tag(DaoViewModel.Tab.completed)
                }
                .pickerStyle(.segmented)
                .accessibilityIdentifier("dao.tabs")
                list
                #if DEBUG
                fixtureProbe
                #endif
            }
            .padding()
        }
        .background(theme.background)
        .refreshable { await model.refresh() }
        .navigationTitle(DaoCopy.title)
        .navigationBarTitleDisplayMode(.inline)
        .task(id: model.service.activeWalletId) { await model.pollLoop() }
        .onChange(of: scenePhase, initial: true) { _, phase in
            model.isSceneActive = phase == .active
        }
        .sheet(isPresented: $model.isDepositSheetPresented) {
            DaoDepositSheet(model: model, theme: theme)
        }
        .sheet(item: $model.depositReview) { review in
            DaoReviewSheet.deposit(
                review,
                locale: model.displayLocale,
                theme: theme,
                onConfirm: model.confirmDeposit,
                onCancel: { model.depositReview = nil }
            )
        }
        .sheet(item: withdrawBinding) { position in
            DaoReviewSheet.withdraw(
                position,
                fee: model.withdrawFee,
                locale: model.displayLocale,
                theme: theme,
                onConfirm: model.confirmWithdraw,
                onCancel: { model.withdrawKey = nil }
            )
        }
        .sheet(item: unlockBinding) { position in
            DaoReviewSheet.unlock(
                position,
                fee: model.unlockFee,
                receives: model.unlockReceives(position),
                locale: model.displayLocale,
                theme: theme,
                onConfirm: model.confirmUnlock,
                onCancel: { model.unlockKey = nil }
            )
        }
        .alert(DaoCopy.deepRescanTitle, isPresented: $model.isDeepRescanConfirming) {
            Button(DaoCopy.deepRescanConfirm) { model.confirmDeepRescan() }
            Button(DaoCopy.cancel, role: .cancel) {}
        } message: {
            Text(DaoCopy.deepRescanMessage)
        }
        .alert(
            DaoCopy.failureTitle,
            isPresented: Binding(
                get: { model.visibleAlert != nil },
                set: { if !$0 { model.dismissAlert() } }
            ),
            presenting: model.visibleAlert
        ) { _ in
            Button(CommonCopy.ok, role: .cancel) { model.dismissAlert() }
        } message: { alert in
            Text(model.alertMessage(alert))
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dao.root")
    }

    private var withdrawBinding: Binding<DaoPosition?> {
        Binding(get: { model.withdrawTarget }, set: { if $0 == nil { model.withdrawKey = nil } })
    }

    private var unlockBinding: Binding<DaoPosition?> {
        Binding(get: { model.unlockTarget }, set: { if $0 == nil { model.unlockKey = nil } })
    }

    // MARK: - Overview

    private var overviewCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text(DaoCopy.title)
                    .font(.headline)
                Spacer()
                networkChip
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(DaoCopy.totalLocked)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                // i18n-allow: an amount and the CKB ticker
                Text(verbatim: "\(DaoDepositCard.ckb(model.overview.totalLocked, model.displayLocale)) CKB")
                    .font(.title.weight(.bold).monospacedDigit())
                    .accessibilityIdentifier("dao.totalLocked")
                // i18n-allow: an amount and the CKB ticker
                Text(verbatim: "+\(DaoDepositCard.ckbFine(model.overview.totalCompensation, model.displayLocale)) CKB")
                    .font(.subheadline.monospacedDigit())
                    .foregroundStyle(Theme.daoGreen)
                    .accessibilityIdentifier("dao.totalEarned")
            }
            ApcLabel(apc: model.overview.apc, locale: model.displayLocale)
            Divider()
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Text(DaoCopy.availableBalance)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    // i18n-allow: an amount and the CKB ticker
                    Text(verbatim: "\(DaoDepositCard.ckb(model.service.availableShannons, model.displayLocale)) CKB")
                        .font(.subheadline.monospacedDigit())
                        .accessibilityIdentifier("dao.availableBalance")
                    if model.service.availableIsCached {
                        Text(HomeCopy.lastKnownBalance)
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                            .accessibilityIdentifier("dao.availableCached")
                    }
                }
                Spacer()
                Button(DaoCopy.depositButton, action: model.openDepositSheet)
                    .buttonStyle(.borderedProminent)
                    .disabled(!model.canOpenDeposit)
                    .accessibilityIdentifier("dao.deposit")
            }
        }
        .padding()
        .background(theme.surface, in: RoundedRectangle(cornerRadius: 16))
        .overlay(RoundedRectangle(cornerRadius: 16).stroke(Theme.daoGreen.opacity(0.35), lineWidth: 1))
    }

    private var networkChip: some View {
        let isTestnet = model.service.network == NetworkType.testnet
        return Text(isTestnet ? DaoCopy.networkTestnet : DaoCopy.networkMainnet)
            .font(.caption.weight(.semibold))
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .foregroundStyle(isTestnet ? Theme.testnetOrange : Theme.daoGreen)
            .background((isTestnet ? Theme.testnetOrange : Theme.daoGreen).opacity(0.14), in: Capsule())
            .accessibilityIdentifier("dao.network")
    }

    // MARK: - Banners

    @ViewBuilder
    private var banners: some View {
        switch model.phase {
        case .needsSyncMode:
            banner(DaoCopy.needsSyncMode, identifier: "dao.banner.syncMode")
        case .local(let reason):
            banner(reason, identifier: "dao.banner.local")
        case .checking:
            banner(DaoCopy.checkingWithNetwork, identifier: "dao.banner.checking")
        case .live where !model.scanComplete:
            banner(DaoCopy.scanIncomplete, identifier: "dao.banner.incomplete")
        default:
            EmptyView()
        }

        if model.outsideWindowCount > 0 {
            VStack(alignment: .leading, spacing: 8) {
                Text(DaoCopy.outsideWindowBanner(count: model.outsideWindowCount))
                    .font(.footnote)
                Button(model.isDeepRescanning ? DaoCopy.deepRescanRunning : DaoCopy.deepRescanButton, action: model.requestDeepRescan)
                    .buttonStyle(.bordered)
                    .disabled(model.isDeepRescanning || model.phase != .live)
                    .accessibilityIdentifier("dao.deepRescan")
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Theme.pendingAmber.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("dao.banner.outsideWindow")
        }

        if model.isPreparingDeposit {
            HStack(spacing: 8) {
                ProgressView().controlSize(.small)
                Text(DaoCopy.preparingDeposit)
                    .font(.footnote)
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Theme.daoGreen.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
            .accessibilityElement(children: .combine)
            .accessibilityIdentifier("dao.banner.preparingDeposit")
        }

        ForEach(model.pendingDeposits) { pending in
            HStack(spacing: 8) {
                ProgressView().controlSize(.small)
                Text(DaoCopy.pendingDeposit(amount: DaoDepositCard.ckb(pending.amountShannons, model.displayLocale)))
                    .font(.footnote)
            }
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(Theme.daoGreen.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
            .accessibilityElement(children: .combine)
            // A short form of the hash: enough to find it on an explorer
            // without reading out 64 hex digits.
            .accessibilityValue(DaoCopy.shortHash(pending.txHash))
            .accessibilityIdentifier("dao.banner.pendingDeposit")
        }

        if let notice = model.displayedNotice {
            banner(notice, identifier: "dao.notice")
        }
    }

    private func banner(_ text: String, identifier: String) -> some View {
        Text(text)
            .font(.footnote)
            .padding(12)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(theme.primary.opacity(0.10), in: RoundedRectangle(cornerRadius: 12))
            .accessibilityIdentifier(identifier)
    }

    // MARK: - List

    @ViewBuilder
    private var list: some View {
        let rows = model.tab == .active ? model.active : model.completed
        if model.phase == .loading {
            ProgressView()
                .frame(maxWidth: .infinity)
                .padding(.top, 32)
        } else if rows.isEmpty {
            emptyState
        } else {
            LazyVStack(spacing: 12) {
                ForEach(rows) { position in
                    DaoDepositCard(
                        position: position,
                        locale: model.displayLocale,
                        theme: theme,
                        statusLine: model.statusLine(position),
                        isConfirming: model.isConfirming(position),
                        canWithdraw: model.canWithdraw(position),
                        canUnlock: model.canUnlock(position),
                        onWithdraw: { model.requestWithdraw(position) },
                        onUnlock: { model.requestUnlock(position) }
                    )
                    // Saved, not yet verified: greyed and not tappable.
                    .opacity(position.savedUnverified ? 0.45 : 1)
                    .allowsHitTesting(!position.savedUnverified)
                }
            }
        }
    }

    @ViewBuilder
    private var emptyState: some View {
        VStack(spacing: 10) {
            Image(systemName: model.tab == .active ? "lock" : "checkmark.seal")
                .font(.largeTitle)
                .foregroundStyle(Theme.daoGreen)
                .accessibilityHidden(true)
            Text(model.tab == .active ? DaoCopy.emptyActiveTitle : DaoCopy.emptyCompletedTitle)
                .font(.headline)
            Text(model.tab == .active ? DaoCopy.emptyActiveBody : DaoCopy.emptyCompletedBody)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
            if model.tab == .active {
                Button(DaoCopy.emptyActiveAction, action: model.openDepositSheet)
                    .buttonStyle(.borderedProminent)
                    .disabled(!model.canOpenDeposit)
                    .accessibilityIdentifier("dao.firstDeposit")
            }
        }
        .frame(maxWidth: .infinity)
        .padding(.vertical, 24)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dao.empty")
    }

    #if DEBUG
    /// For `DaoUITests` under the fixture only: how many operations reached the
    /// feed, so a test can prove Cancel sent nothing.
    @ViewBuilder
    private var fixtureProbe: some View {
        if ProcessInfo.processInfo.environment["POCKETNODE_DAO_FIXTURE"] == "1" {
            Text(verbatim: "\(FixtureDaoFeed.operationCalls)")
                .font(.system(size: 2))
                .foregroundStyle(theme.background)
                .accessibilityIdentifier("dao.fixtureCalls")
        }
    }
    #endif
}
