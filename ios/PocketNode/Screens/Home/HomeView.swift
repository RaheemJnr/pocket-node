import SwiftUI

/// The wallet shell's first screen: which wallet is open, where to receive
/// into, and the nag to back up a phrase that has never been written down.
///
/// Self-contained like `BackupView` and `ReceiveView`: state comes through
/// `model`, and the two closures are the only way out. `RootView` is what
/// knows those lead to `Route.receive` and `Route.backup`.
struct HomeView: View {
    let model: HomeViewModel
    let theme: Theme
    let onReceive: () -> Void
    let onSend: () -> Void
    let onActivity: () -> Void
    let onBackUp: () -> Void
    /// Where the banner leads, which decides its title: the backup flow, or
    /// the security checklist when more than the backup is missing.
    var securityBannerRoute: SecurityBannerRoute = .backup
    /// The Nervos DAO screen. Defaulted so the screenshot tests that predate
    /// it still build.
    var onDao: () -> Void = {}
    /// Opens the FAQ at an anchor, from an education sheet's "Open FAQ".
    /// Defaulted for the same reason as `onDao`.
    var onOpenFaq: (String) -> Void = { _ in }

    /// Set by the add flow after an imported wallet became active: the sync
    /// choice is the next thing it needs, so the sheet opens at once. Cleared
    /// when taken.
    var syncChoiceRequest: Binding<Bool>?

    @Environment(\.scenePhase) private var scenePhase

    /// Whether the sync-mode sheet is up. Both the "choose" button on a wallet
    /// that has never synced and the "Change" link on one that has present it.
    @State private var isChoosingSyncMode = false

    /// The help topic the sync card's `?` opened.
    @State private var education: EducationTopic?

    var body: some View {
        // A scroll view only so the screen can be pulled down to refresh. The
        // content is given at least the screen's height and kept at the top,
        // so a short Home looks exactly as it did and nothing jumps.
        GeometryReader { proxy in
            ScrollView {
                content
                    .frame(maxWidth: .infinity, minHeight: proxy.size.height, alignment: .top)
            }
            .scrollBounceBehavior(.always)
            .refreshable { await model.pullToRefresh() }
        }
        .background(theme.background)
        // Covers both the first draw and returning from a pushed screen, so a
        // backup finished on `BackupView` clears the banner on the way back.
        .onAppear { model.refresh() }
        // Cancelled when the screen is left, and not run in the background.
        .task(id: scenePhase == .background) {
            guard scenePhase != .background else { return }
            await model.pollPeers()
        }
        // The price: on appear, every five minutes while Home is visible, and
        // on becoming active again.
        .task(id: scenePhase == .active) {
            guard scenePhase == .active else { return }
            await model.watchFiatPrice()
        }
        .onChange(of: syncChoiceRequest?.wrappedValue ?? false, initial: true) { _, requested in
            guard requested else { return }
            isChoosingSyncMode = true
            syncChoiceRequest?.wrappedValue = false
        }
        .sheet(isPresented: $isChoosingSyncMode) {
            SyncModeSheet(
                theme: theme,
                selected: model.syncMode,
                errorMessage: model.syncError,
                onOpenFaq: { anchor in
                    isChoosingSyncMode = false
                    onOpenFaq(anchor)
                }
            ) { mode, height in
                await model.chooseSyncMode(mode, customBlockHeight: height)
            }
        }
        // `children: .contain` first: an identifier on a plain container is
        // pushed down onto every element inside it, which would rename the
        // buttons and labels below to "home.root" and leave nothing
        // addressable. Making it a container element keeps both.
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("home.root")
    }

    private var content: some View {
        VStack(spacing: 16) {
            walletCard

            if let notice = model.storeResetNotice {
                Text(notice)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .accessibilityIdentifier("home.storeResetNotice")
            }

            if let recovery = model.recovery, recovery.isVisible {
                HistoryRecoveryView(model: recovery, theme: theme)
            }

            if model.showsSync {
                syncCard
            }

            if model.needsBackup {
                backupBanner
            }

            if model.showsNotificationsCard {
                notificationsCard
            }

            actionButtons

            Spacer(minLength: 0)
        }
        .padding()
        #if DEBUG
        // How many pull-to-refresh gestures the screen has taken, for the UI
        // tests. An overlay, so it takes no room, and only present when a UI
        // test launched the app.
        .overlay(alignment: .bottomTrailing) {
            if ProcessInfo.processInfo.environment["POCKETNODE_UITEST_ALLOW_CAPTURE"] == "1" {
                Text(verbatim: "\(model.pullRefreshCount)")
                    .font(.system(size: 1))
                    .opacity(0.02)
                    .allowsHitTesting(false)
                    .accessibilityIdentifier("home.pullRefreshCount")
            }
        }
        #endif
    }

    // MARK: - Wallet

    private var walletCard: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(model.walletName.isEmpty ? HomeCopy.walletFallbackName : model.walletName)
                .font(.headline)
                .accessibilityIdentifier("home.walletName")

            Text(model.address.isEmpty ? HomeCopy.noAddressYet : model.shortAddress)
                .font(.footnote.monospaced())
                .machineText()
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("home.address")

            balance
                .padding(.top, 8)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding()
        .background(theme.surface, in: RoundedRectangle(cornerRadius: 16))
        .overlay(
            RoundedRectangle(cornerRadius: 16)
                .stroke(theme.primary.opacity(0.35), lineWidth: 1)
        )
    }

    /// The spendable balance, or a placeholder until the first read lands.
    ///
    /// The cached hint is deliberately quiet. A cached balance is a real
    /// balance that is at most a few blocks old, so it is the number to show;
    /// what the line adds is that a fresher one is on its way, which matters
    /// right after a transaction confirms.
    @ViewBuilder
    private var balance: some View {
        VStack(alignment: .leading, spacing: 2) {
            if model.hasBalance {
                Text(model.balanceText)
                    .font(.largeTitle.weight(.bold).monospacedDigit())
                    .accessibilityIdentifier("home.balance")
            } else {
                Text(HomeCopy.readingBalance)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("home.balance")
            }

            if let fiat = model.fiatLine {
                Text(fiat)
                    .font(.subheadline.monospacedDigit())
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("home.fiat")
            }

            if let caption = model.balanceCaption {
                Text(caption)
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("home.balanceCached")
            }
        }
    }

    // MARK: - Sync

    /// Android's Home sync section, narrowed to one wallet: either an invitation
    /// to choose how far back to look, or the progress of the choice already
    /// made. The numbers and the wording are the same ones `HomeScreen.kt`
    /// shows, so a user moving between the two apps reads the same thing.
    private var syncCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 0) {
                Text(HomeCopy.syncTitle)
                    .font(.headline)

                HelpButton(identifier: "home.syncHelp") { education = .sync }

                Spacer(minLength: 0)

                if !model.needsSyncMode {
                    Button(HomeCopy.change) { isChoosingSyncMode = true }
                        .font(.footnote)
                        .accessibilityIdentifier("home.syncChangeButton")
                }
            }

            if model.needsSyncMode {
                chooseSyncPrompt
            } else if !model.hasSyncReading && !(model.isOffline && model.isRegistered) {
                waitingForFirstReading
            } else if model.syncStatus.isSyncing {
                // The progress is where the scan stopped; nothing moves offline.
                if model.isOffline { connectionChip }
                syncProgress
            } else {
                connectionChip
            }

            if let error = model.syncError {
                syncError(error)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding()
        .background(theme.surface, in: RoundedRectangle(cornerRadius: 16))
        .overlay(
            RoundedRectangle(cornerRadius: 16)
                .stroke(theme.primary.opacity(0.35), lineWidth: 1)
        )
        .sheet(item: $education) { topic in
            EducationSheet(topic: topic, theme: theme) { anchor in
                education = nil
                onOpenFaq(anchor)
            }
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("home.syncCard")
    }

    @ViewBuilder
    private var chooseSyncPrompt: some View {
        if let start = model.restoreHintStart {
            restoreHintPrompt(start)
        } else {
            VStack(alignment: .leading, spacing: 10) {
                if let rejection = model.restoreHintRejection {
                    Text(rejection)
                        .font(.footnote)
                        .foregroundStyle(theme.error)
                        .accessibilityIdentifier("home.restoreHintRejected")
                }

                Text(HomeCopy.syncExplainer)
                    .font(.footnote)
                    .fixedSize(horizontal: false, vertical: true)
                    .foregroundStyle(.secondary)

                Button {
                    isChoosingSyncMode = true
                } label: {
                    Text(HomeCopy.chooseSyncDepth)
                        .frame(maxWidth: .infinity)
                        .multilineTextAlignment(.center)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .buttonStyle(.borderedProminent)
                .accessibilityIdentifier("home.syncChooseButton")
            }
        }
    }

    /// A verified restore hint (#559): where the restore will start, with the
    /// normal choices one tap away.
    private func restoreHintPrompt(_ start: RestoreHintStart) -> some View {
        VStack(alignment: .leading, spacing: 10) {
            Text(RestoreHintCopy.readyTitle)
                .font(.subheadline.weight(.semibold))
            Text(start.message)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("home.restoreHintReady")

            Button {
                Task { _ = await model.applyRestoreHint() }
            } label: {
                Text(model.isApplyingRestoreHint ? HomeCopy.starting : RestoreHintCopy.startRestore)
                    .frame(maxWidth: .infinity)
            }
            .buttonStyle(.borderedProminent)
            .disabled(model.isApplyingRestoreHint)
            .accessibilityIdentifier("home.restoreHintStart")

            // The hint stays until a choice is applied, so cancelling the
            // sheet brings it back.
            Button {
                isChoosingSyncMode = true
            } label: {
                Text(HomeCopy.chooseSyncDepth)
                    .frame(maxWidth: .infinity)
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .buttonStyle(.bordered)
            .disabled(model.isApplyingRestoreHint)
            .accessibilityIdentifier("home.syncChooseButton")
        }
    }

    /// Between choosing a mode and the first poll landing.
    ///
    /// Two different states wear this face and they are worth telling apart. A
    /// registered wallet is waiting on peers, which resolves itself. An
    /// unregistered one means activation did not get as far as handing the
    /// light client the script, and something went wrong; the error row below
    /// carries the Retry.
    @ViewBuilder
    private var waitingForFirstReading: some View {
        if model.isRegistered {
            HStack(spacing: 8) {
                ProgressView()
                    .controlSize(.small)
                Text(HomeCopy.startingUp)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            .accessibilityIdentifier("home.syncStarting")
        } else {
            Text(HomeCopy.notRegistered)
                .font(.footnote)
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("home.syncNotRegistered")
        }
    }

    private func syncError(_ message: String) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(message)
                .font(.footnote)
                .foregroundStyle(theme.error)
                .accessibilityIdentifier("home.syncError")

            Button(HomeCopy.retry) { model.retrySync() }
                .font(.footnote)
                .accessibilityIdentifier("home.syncRetryButton")
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.top, 4)
    }

    private var syncProgress: some View {
        let status = model.syncStatus
        return VStack(alignment: .leading, spacing: 8) {
            Text(HomeCopy.catchingUp(from: status.syncedToBlock.formatted(), to: status.tipBlockNumber.formatted()))
                .font(.footnote)
                .accessibilityIdentifier("home.syncCatchingUp")

            ProgressView(value: status.fraction)
                .tint(theme.primary)

            HStack {
                Text(HomeCopy.percent(Int(status.percentage.rounded())))
                    .font(.footnote.monospacedDigit())
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("home.syncPercentage")

                Spacer(minLength: 0)

                if let eta = HomeCopy.eta(status) {
                    Text(eta)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("home.syncEta")
                }
            }
        }
    }

    /// "Synced" is only true with peers to be synced with (#657).
    @ViewBuilder
    private var connectionChip: some View {
        switch model.connection {
        case .offline:
            Label(HomeCopy.offline, systemImage: "wifi.slash")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .accessibilityIdentifier("home.syncOffline")
        case .findingPeers, .unknown:
            HStack(spacing: 8) {
                ProgressView()
                    .controlSize(.small)
                Text(HomeCopy.startingUp)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            .accessibilityIdentifier("home.syncFindingPeers")
        case .connected:
            syncedChip
        }
    }

    private var syncedChip: some View {
        HStack(spacing: 6) {
            Image(systemName: "checkmark.circle.fill")
                .foregroundStyle(theme.primary)
            Text(HomeCopy.synced)
                .font(.subheadline)
        }
        .accessibilityIdentifier("home.syncSynced")
    }

    // MARK: - Backup nag

    /// Android shows the same standing reminder on Home until the phrase has
    /// been verified (`HomeScreen.kt`), because a wallet that can receive but
    /// cannot be restored is the one state a user cannot undo later.
    private var backupBanner: some View {
        Button(action: onBackUp) {
            HStack(spacing: 12) {
                Image(systemName: "exclamationmark.triangle.fill")
                    .font(.title3)
                    .foregroundStyle(.orange)

                VStack(alignment: .leading, spacing: 4) {
                    Text(securityBannerRoute.bannerTitle)
                        .font(.headline)
                    Text(securityBannerRoute.bannerBody)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.leading)
                }

                Spacer(minLength: 0)

                Image(systemName: "chevron.right")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(16)
        }
        .buttonStyle(.plain)
        .background(Color.orange.opacity(0.14), in: RoundedRectangle(cornerRadius: 16))
        .accessibilityIdentifier("home.backupBanner")
    }

    // MARK: - Notifications card

    /// The one-time offer of wallet notifications. The permission request is
    /// owned by the view model, not by this card, which disappears as soon as
    /// it is answered.
    private var notificationsCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(alignment: .top, spacing: 12) {
                Image(systemName: "bell.badge")
                    .font(.title3)
                    .foregroundStyle(Color.accentColor)
                VStack(alignment: .leading, spacing: 4) {
                    Text(NotificationsCopy.cardTitle)
                        .font(.headline)
                    Text(NotificationsCopy.cardBody)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.leading)
                }
            }
            HStack(spacing: 12) {
                Button(NotificationsCopy.cardTurnOn) {
                    Task { await model.acceptNotificationsCard() }
                }
                .buttonStyle(.borderedProminent)
                .disabled(model.isRequestingNotifications)
                .accessibilityIdentifier("home.notificationsCard.turnOn")
                Button(NotificationsCopy.cardNoThanks) { model.declineNotificationsCard() }
                    .buttonStyle(.bordered)
                    .disabled(model.isRequestingNotifications)
                    .accessibilityIdentifier("home.notificationsCard.noThanks")
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(16)
        .background(Color.accentColor.opacity(0.10), in: RoundedRectangle(cornerRadius: 16))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("home.notificationsCard")
    }

    // MARK: - Actions

    /// Receive and Activity side by side. Android reaches both from its home
    /// screen too; send and DAO join them in M4.
    private var actionButtons: some View {
        VStack(spacing: 12) {
            HStack(spacing: 12) {
                Button(action: onSend) {
                    Label(HomeCopy.send, systemImage: "arrow.up.right")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .accessibilityIdentifier("home.send")

                Button(action: onReceive) {
                    Label(HomeCopy.receive, systemImage: "qrcode")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.borderedProminent)
                .accessibilityIdentifier("home.receive")
            }

            HStack(spacing: 12) {
                Button(action: onActivity) {
                    Label(HomeCopy.activity, systemImage: "list.bullet")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                .accessibilityIdentifier("home.activity")

                // Android's quick action is "Stake" with a lock; the screen it
                // opens is titled "Nervos DAO".
                Button(action: onDao) {
                    Label(DaoCopy.homeEntry, systemImage: "lock")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.bordered)
                .accessibilityIdentifier("home.stake")
            }
        }
    }
}
