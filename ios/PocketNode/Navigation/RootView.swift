@preconcurrency import PocketNodeCore
import SwiftUI

/// Routes mirror the Android `NavGraph.kt` names so the two apps stay readable
/// side by side. DAO and multi-wallet arrive with M4.
enum Route: Hashable {
    case nodeStatus
    case receive
    /// The send form, its review sheet and its status sheet.
    case send
    /// The wallet's transaction history.
    case activity
    /// The recovery-phrase backup flow outside onboarding, so behind the
    /// re-auth gate. Onboarding shows the same screen inside its own flow.
    case backup
    case settings
    /// Change PIN: current, new, confirm.
    case changePin
    /// The security checklist: the app PIN and the active wallet's phrase.
    case securityChecklist
    /// The FAQ, with the entry to open (the list is collapsed when nil).
    case faq(String?)
    /// The Nervos DAO screen.
    case dao
    /// The wallets on this iPhone.
    case wallets
    /// One wallet's name, backup and details.
    case walletDetail(String)
    /// The ways to add a wallet.
    case addWallet
    /// The create or import form an add choice opened.
    case addForm(AddWalletView.Choice)
    /// The form for deriving an account, starting on this wallet (the first
    /// that can have accounts when nil).
    case addSubAccount(parentId: String?)
    /// The recovery phrase backup for one listed wallet, active or not.
    case backupWallet(String)
    /// The confirmation for removing one wallet.
    case removeWallet(String)
    /// The address book.
    case contacts
    /// One contact.
    case contactDetail(String)
    /// The form for a new contact.
    case addContact
    /// The form for one contact's name and notes.
    case editContact(String)
    /// The send form with this recipient already filled in.
    case sendTo(String)
}

struct RootView: View {
    @Environment(AppContainer.self) private var container
    @Environment(\.colorScheme) private var colorScheme
    @Environment(\.scenePhase) private var scenePhase

    @State private var path = NavigationPath()

    /// What the root is showing. ``Phase/undecided`` lasts for one actor hop,
    /// the time it takes to ask the Keychain whether a wallet is there. It is a
    /// state rather than an assumption on purpose: guessing "no wallet" would
    /// flash onboarding at every returning user, and guessing "wallet" would
    /// flash the lock screen at every new one.
    private enum Phase: Equatable {
        case undecided
        case onboarding
        case wallet
    }

    @State private var phase: Phase = .undecided
    @State private var onboarding: OnboardingViewModel?
    @State private var home: HomeViewModel?
    /// The Wallets screen's model, shared by the Home chip's switcher, the
    /// list and the detail so one reload serves all three.
    @State private var walletsModel: WalletManagerModel?
    /// The Home chip's switcher sheet is up.
    @State private var isShowingSwitcher = false
    /// The wallet shell's width, which bounds the Home toolbar chip.
    @State private var shellWidth: CGFloat = 390
    /// The restore for one wallet, run in a sheet without switching to it.
    @State private var restoreSession: RestoreSession?
    /// An imported wallet became active: Home opens the sync choice.
    @State private var requestSyncChoice = false
    /// A recovery waiting while a PIN stands in front of the wallet: the
    /// restore flows name the wallet and show its address, and rebuilding the
    /// metadata decrypts the keys, so they wait for the unlock
    /// (``LaunchGate/RestoreRoute/hold(_:)``). Also set while a metadata
    /// rebuild runs, so the stand-in covers it.
    @State private var pendingRecovery: LaunchGate.Recovery?
    /// How many times the stand-in has asked again about the held recovery.
    @State private var heldRestoreRetries = 0
    /// A metadata rebuild is running.
    @State private var isRebuilding = false
    /// The last metadata rebuild failed in a way worth retrying (a dismissed
    /// prompt, say). The next one waits for the user's tap rather than the
    /// retry timer, which would put the system prompt up every two seconds.
    @State private var rebuildNeedsRetry = false
    /// Rebuild attempts that failed in this session (a dismissed prompt not
    /// counted), for the reinstall hint after three.
    @State private var failedRebuilds = 0
    /// Shown instead of the generic rebuild failure when the secure storage
    /// was simply not ready (``LaunchGate/RebuildOutcome/storageNotReady``).
    @State private var rebuildFailureMessage: String?
    /// The Forgot PIN sheet, while it is up.
    @State private var forgotPin: ForgotPinViewModel?

    /// True while Forgot PIN erases. Derived, never stored, so it cannot
    /// outlive the run: no reroute and no sync activation while it is true.
    private var isErasing: Bool { forgotPin?.isErasing == true }

    private var auth: AuthService { container.auth }
    private var gate: LaunchGate { container.launchGate }

    var body: some View {
        Group {
            if let target = Self.restartScreenTarget(
                container.networkSwitch.restartTarget,
                isUndecided: phase == .undecided,
                isGated: auth.isGated
            ) {
                // In place of everything else, so no payment, DAO step,
                // address or wallet change is reachable. The node runs on.
                NetworkRestartView(
                    target: target,
                    running: container.networkSwitch.running,
                    onStay: container.networkSwitch.restart?.canStay == true
                        ? { container.networkSwitch.stay() }
                        : nil
                )
            } else {
                switch phase {
                case .undecided:
                    Color(uiColor: .systemBackground)
                        .ignoresSafeArea()
                case .onboarding:
                    if let onboarding {
                        // A restore can run for a wallet whose PIN survived, after
                        // the user unlocked with it. Going to the background locks
                        // that session like any other, and the restore screen
                        // (which names the wallet and shows its address) must go
                        // behind the lock with it.
                        if onboarding.isRestoring && auth.isGated {
                            LockView(auth: auth, onForgotPin: presentForgotPin)
                        } else {
                            OnboardingView(
                                model: onboarding,
                                auth: auth,
                                makeBackupViewModel: { container.makeBackupViewModel(isOnboarding: true) }
                            ) {
                                phase = .wallet
                                // Asked again at once rather than on the next
                                // trigger: a recovery that stored the keys but not
                                // the metadata (a failed save) is a wallet with no
                                // record, which the gate sends to the rebuild
                                // instead of an empty shell. The wallet exists only
                                // now, so this is also the first moment the sync
                                // layer can be pointed at it: a reroute that stays
                                // in the wallet phase ends in activateSyncIfAllowed.
                                Task { await reroute() }
                            }
                        }
                    }
                case .wallet:
                    // Only a confirmed absence of a PIN opens the gate: a PIN store
                    // that cannot be read stays locked (`AuthService.isGated`,
                    // #513). A wallet with no PIN at all is an onboarding that was
                    // cut short, and a wallet waiting to be restored has no keys:
                    // neither is a wallet to open, so nothing is drawn for them
                    // here, and `reroute()` sends them where they belong.
                    if auth.isGated {
                        LockView(auth: auth, onForgotPin: presentForgotPin)
                    } else if gate.needsSecuritySetup || pendingRecovery != nil {
                        // Nothing else is guaranteed to change the session from
                        // here, so this re-reads it and routes on, rather than
                        // waiting on an `onChange` that may never fire. Keyed on
                        // the pending restore: the stand-in can already be up when
                        // a reroute starts holding one, and a task that has run
                        // once would leave it blank until the next backgrounding.
                        // A held restore whose key lookup keeps failing has
                        // nothing else to move it on, so it is asked again every
                        // two seconds while it is held.
                        // After about ten seconds of that the user is told what
                        // to do, rather than left watching a spinner.
                        ZStack {
                            Color(uiColor: .systemBackground)
                                .ignoresSafeArea()
                            VStack(spacing: 16) {
                                ProgressView()
                                    .accessibilityLabel(CommonCopy.loading)
                                if rebuildNeedsRetry {
                                    Text(rebuildFailureMessage ?? RootCopy.rebuildFailed)
                                        .font(.subheadline)
                                        .foregroundStyle(.secondary)
                                        .multilineTextAlignment(.center)
                                        .padding(.horizontal, 32)
                                        .accessibilityIdentifier("root.rebuildFailed")
                                    Button(OnboardingViewModel.retryUnlockTitle) {
                                        rebuildNeedsRetry = false
                                        Task { await rebuildMetadata() }
                                    }
                                    .accessibilityIdentifier("root.rebuildRetry")
                                    if OnboardingViewModel.showsReinstallHint(failedAttempts: failedRebuilds) {
                                        Text(OnboardingViewModel.reinstallHint(hasPin: container.pinService.pinPresence != .absent))
                                            .font(.subheadline)
                                            .foregroundStyle(.secondary)
                                            .multilineTextAlignment(.center)
                                            .padding(.horizontal, 32)
                                            .accessibilityIdentifier("root.reinstallHint")
                                    }
                                } else if pendingRecovery != nil && heldRestoreRetries >= 5 {
                                    Text(RootCopy.keysUnreadable)
                                        .font(.subheadline)
                                        .foregroundStyle(.secondary)
                                        .multilineTextAlignment(.center)
                                        .padding(.horizontal, 32)
                                        .accessibilityIdentifier("root.keysUnreadable")
                                }
                            }
                        }
                        .task(id: pendingRecovery?.id) {
                            heldRestoreRetries = 0
                            await reroute()
                            while pendingRecovery != nil, !Task.isCancelled {
                                try? await Task.sleep(for: .seconds(2))
                                guard !Task.isCancelled else { return }
                                heldRestoreRetries += 1
                                await reroute()
                            }
                        }
                    } else {
                        wallet
                    }
                }
            }
        }
        // Decided once per launch, from what is stored rather than from how
        // the last run ended, so a process killed after the wallet was stored
        // but before the PIN was set resumes at the backup or PIN step instead
        // of opening the wallet (`OnboardingViewModel.launchDestination`), and
        // a wallet whose keys did not come across with a device backup goes to
        // the restore flow (`LaunchGate.restoreRoute`). The restore
        // check comes first: a key-less wallet has no phrase to back up and no
        // keys for a PIN to protect. Onboarding stays on screen for the whole
        // flow after that, so finishing one step does not evict the user into
        // the wallet before they have set a PIN.
        .task {
            guard phase == .undecided else { return }
            // Built before the phase is decided, so the wallet shell has it on
            // its first frame whichever way this goes. It reads an empty
            // wallet as empty state and re-reads on every appearance, so
            // building it ahead of onboarding costs nothing.
            home = container.makeHomeViewModel()
            walletsModel = makeWalletsModel()
            guard apply(await gate.restoreRoute()) else { return }
            route(to: await gate.launchDestination)
        }
        // Re-asked whenever the session changes and whenever the app comes
        // back to the front, while the wallet phase is up: a PIN store that
        // could not be read at launch may turn out to hold no PIN, a Keychain
        // that could not be read may turn out to have no keys, and an unlock
        // is what lets a restore held behind the lock screen go ahead.
        .onChange(of: auth.state) { _, _ in
            Task { await reroute() }
        }
        .onChange(of: scenePhase) { _, newScenePhase in
            guard newScenePhase == .active else { return }
            Task { await reroute() }
        }
        // A decrypt that proved the keys unusable (the phrase reveal) sends
        // the wallet to the restore for invalidated keys.
        .onChange(of: container.keysUnusableSignal) { _, _ in
            Task { await reroute() }
        }
        .onChange(of: colorScheme, initial: true) {
            container.theme = Theme.forScheme(colorScheme)
        }
        // The lock-on-background rule. `.background` only: `.inactive` also
        // fires for a notification banner or a control centre pull, and the app
        // switcher preview itself, none of which should throw the user out.
        // `initial: true` because a cold launch begins in `.active` and never
        // changes phase: without it the watchdog would not start until the
        // user backgrounded the app and came back.
        .onChange(of: scenePhase, initial: true) { _, newScenePhase in
            auth.handleScenePhase(newScenePhase)
            // The broadcast watchdog is foreground-only: its fallback timer
            // would be suspended in the background anyway, and Android gates
            // its own on `ProcessLifecycleOwner` for the same reason.
            if newScenePhase == .active {
                // Protected data availability as of now, and the install
                // marker finished if it was waiting on it.
                container.appBecameActive()
                container.lightClient.becameActive()
                container.sync.startWatchdog()
            } else if newScenePhase == .background {
                container.lightClient.enteredBackground()
                container.sync.stopWatchdog()
                // Queue the next background catch-up for wallet event
                // notifications. Queues nothing while they are off.
                let background = container.backgroundRefresh
                Task { await background.schedule() }
            }
        }
        // Step-up auth for a single action (`AuthService.requireAuth`), used by
        // the recovery phrase reveal and later by send confirmation. Dismissing
        // the sheet answers the request with a refusal rather than leaving the
        // caller suspended.
        .sheet(item: Binding(get: { auth.challenge }, set: { if $0 == nil { auth.resolveChallenge(granted: false) } })) { challenge in
            AuthChallengeSheet(auth: auth, challenge: challenge)
        }
        // The Home chip's switcher.
        .sheet(isPresented: $isShowingSwitcher, onDismiss: switcherDismissed) {
            if let walletsModel {
                WalletSwitcherSheet(
                    model: walletsModel,
                    isBlocked: container.activityGuard.blocksWalletChange,
                    onSelect: { id in
                        Task {
                            await walletsModel.open(id, surface: .switcher)
                            // Stays up on a refusal, so its words are seen.
                            if walletsModel.message(for: .switcher) == nil { isShowingSwitcher = false }
                        }
                    },
                    onManage: {
                        isShowingSwitcher = false
                        path.append(Route.wallets)
                    },
                    onClose: { isShowingSwitcher = false }
                )
            }
        }
        // The restore for one wallet, without switching to it.
        .sheet(item: $restoreSession) { session in
            RestoreInPlaceView(
                model: session.model,
                onDone: {
                    restoreSession = nil
                    Task {
                        await walletsModel?.reload()
                        await reroute()
                    }
                },
                onClose: { restoreSession = nil }
            )
        }
        // Forgot PIN, raised from the lock screen. On the root rather than
        // on `LockView`, so a run that stops part way keeps its message up
        // while the routing behind it is decided again.
        .sheet(item: $forgotPin) { model in
            ForgotPinView(model: model) {
                guard !model.isErasing else { return }
                forgotPin = nil
            }
        }
        // A sheet is presented over the root, so one that is up when the
        // restart screen appears (the switcher left open across a lock, say),
        // or that arrives later, would sit above it and stay usable.
        .onChange(of: sheetsOverRestartScreen, initial: true) { _, sheets in
            if !sheets.isEmpty { dismissSheetsForRestart(sheets) }
        }
        // Last, so it covers everything drawn inside the root. A sheet is
        // presented outside the root's own hierarchy and so is not covered;
        // the only one today is the PIN challenge above, which shows dots.
        .privacyShield()
        // Outermost, so the root shield and any nested one (the recovery
        // phrase screens) both stand down for the app's own Face ID prompt.
        .environment(\.shieldStandsDownForOwnPrompt, auth.isEvaluatingBiometrics)
    }

    private var sheetsOverRestartScreen: Set<RootSheet> {
        let target = Self.restartScreenTarget(
            container.networkSwitch.restartTarget, isUndecided: phase == .undecided, isGated: auth.isGated
        )
        return Self.sheetsToCloseForRestart(
            isRestartScreenShown: target != nil,
            isPinChallengeShown: auth.challenge != nil,
            isWalletSwitcherShown: isShowingSwitcher,
            isRestoreShown: restoreSession != nil,
            isForgotPinShown: forgotPin != nil,
            isErasing: isErasing
        )
    }

    /// The sheets the root presents itself.
    enum RootSheet: Hashable {
        case pinChallenge, walletSwitcher, restore, forgotPin
    }

    /// The root sheets to close because the restart screen is up. A running
    /// erase is never closed.
    static func sheetsToCloseForRestart(
        isRestartScreenShown: Bool,
        isPinChallengeShown: Bool,
        isWalletSwitcherShown: Bool,
        isRestoreShown: Bool,
        isForgotPinShown: Bool,
        isErasing: Bool
    ) -> Set<RootSheet> {
        guard isRestartScreenShown else { return [] }
        var sheets: Set<RootSheet> = []
        if isPinChallengeShown { sheets.insert(.pinChallenge) }
        if isWalletSwitcherShown { sheets.insert(.walletSwitcher) }
        if isRestoreShown { sheets.insert(.restore) }
        if isForgotPinShown && !isErasing { sheets.insert(.forgotPin) }
        return sheets
    }

    /// Closes `sheets`. A PIN prompt is answered no, so its caller is not left
    /// waiting.
    private func dismissSheetsForRestart(_ sheets: Set<RootSheet>) {
        if sheets.contains(.pinChallenge) { auth.resolveChallenge(granted: false) }
        walletsModel?.deferredRestore = nil
        if sheets.contains(.walletSwitcher) { isShowingSwitcher = false }
        if sheets.contains(.restore) { restoreSession = nil }
        if sheets.contains(.forgotPin) { forgotPin = nil }
    }

    /// The network the restart screen names, or nil when it is not shown: not
    /// before the launch is routed, and never in front of the lock screen.
    static func restartScreenTarget(_ target: NetworkType?, isUndecided: Bool, isGated: Bool) -> NetworkType? {
        isUndecided || isGated ? nil : target
    }

    /// Carries out a ``LaunchGate/RestoreRoute``. Returns true when there is
    /// no restore to deal with and the PIN routing should go on.
    private func apply(_ restoreRoute: LaunchGate.RestoreRoute) -> Bool {
        switch restoreRoute {
        case .restore(let recovery):
            start(recovery)
            return false
        case .hold(let recovery):
            // The wallet phase shows the lock screen first, and the recovery
            // starts once the session is unlocked.
            pendingRecovery = recovery
            phase = .wallet
            return false
        case .none:
            pendingRecovery = nil
            rebuildNeedsRetry = false
            return true
        }
    }

    private func start(_ recovery: LaunchGate.Recovery) {
        let pinService = container.pinService
        let hasPin = { pinService.pinPresence != .absent }
        switch recovery {
        case .keysMissing(let record):
            let model = OnboardingViewModel(creator: container.walletCreator, restoring: record, hasPin: hasPin)
            startOnboarding(model)
            offerSwitch(on: model, awayFrom: record)
        case .keysInvalidated(let record):
            let model = OnboardingViewModel(
                creator: container.walletCreator,
                restoring: record,
                keysInvalidated: true,
                hasPin: hasPin
            )
            startOnboarding(model)
            offerSwitch(on: model, awayFrom: record)
        case .keysSuspended(let record):
            let creator = container.walletCreator
            let model = OnboardingViewModel(
                creator: creator,
                restoring: record,
                hasPin: hasPin,
                retryUnlock: { try await creator.retryUnlock(reason: String(localized: "onboarding.retry_unlock_reason", defaultValue: "Unlock your wallet keys", comment: "Face ID prompt reason when retrying a wallet whose keys did not unlock"), matching: record) }
            )
            startOnboarding(model)
            offerSwitch(on: model, awayFrom: record)
        case .replaceKeys:
            startOnboarding(
                .replacingUnusableKeys(
                    creator: container.walletCreator,
                    hasPin: hasPin,
                    restoreHint: container.restoreHintSupport()
                )
            )
        case .unmatchedKeys:
            startOnboarding(
                .restoringUnmatchedKeys(
                    creator: container.walletCreator,
                    hasPin: hasPin,
                    restoreHint: container.restoreHintSupport()
                )
            )
        case .rebuildMetadata:
            // Behind the stand-in while it runs. A failure worth retrying
            // waits for the user's tap instead of the stand-in's timer.
            pendingRecovery = .rebuildMetadata
            phase = .wallet
            guard !isRebuilding, !rebuildNeedsRetry else { return }
            Task { await rebuildMetadata() }
        }
    }

    /// Fills the restore screen's "Use a different wallet" with the other
    /// listed wallets whose key health is known. A switch that lands routes
    /// the app again from the top, as a launch would.
    private func offerSwitch(on model: OnboardingViewModel, awayFrom record: WalletRecord) {
        let gate = gate
        let walletStore = container.walletStore
        Task {
            let targets = await gate.switchTargets(from: record)
            var count = 1
            if case .loaded(let list, _) = walletStore.loadState() { count = list.records.count }
            model.offerSwitch(
                to: targets.map { OnboardingViewModel.SwitchTarget(id: $0.record.id, name: WalletDisplayName.name($0.record.name)) },
                listedWalletCount: count
            ) { target in
                let result = await gate.switchAwayResult(from: record.id, to: target)
                if result == .switched { await relaunchRouting() }
                return result
            }
        }
    }

    // MARK: - Forgot PIN

    private func presentForgotPin() {
        guard forgotPin == nil else { return }
        forgotPin = container.makeForgotPinViewModel { completed in
            await finishForgotPin(completed: completed)
        }
    }

    /// Both outcomes route again from the top. A completed erase closes the
    /// sheet and lands on Welcome; one that stopped keeps the sheet up with
    /// its message, over whatever the stored state now calls for (a record
    /// with no keys behind the surviving PIN, say).
    private func finishForgotPin(completed: Bool) async {
        if completed { forgotPin = nil }
        await relaunchRouting()
    }

    /// Runs the launch routing again in this process, as a cold launch
    /// would: every recovery, retry and onboarding state is dropped, the
    /// navigation is reset and Home is rebuilt, then the restore route and
    /// the launch destination are asked. Works from the onboarding phase as
    /// well as the wallet phase, and only one routing runs, because
    /// ``reroute()`` only acts in the wallet phase and this starts undecided.
    private func relaunchRouting() async {
        pendingRecovery = nil
        rebuildNeedsRetry = false
        rebuildFailureMessage = nil
        failedRebuilds = 0
        heldRestoreRetries = 0
        onboarding = nil
        path = NavigationPath()
        // Whatever was typed into Send belonged to a wallet this may have
        // just erased; nothing of it outlives the routing it resets.
        container.sendDrafts.clear()
        home = container.makeHomeViewModel()
        walletsModel = makeWalletsModel()
        container.addFlow.end()
        phase = .undecided
        guard apply(await gate.restoreRoute()) else { return }
        route(to: await gate.launchDestination)
    }

    // MARK: - Wallet change

    /// The one path after any change of the active wallet (see
    /// ``WalletChangeRoutine``).
    private func afterWalletChange(activeId: String, resetsPath: Bool = true) async {
        let container = container
        let routine = WalletChangeRoutine(
            resetPath: { path = NavigationPath() },
            dismissSendStatus: { container.send.dismissStatusIfNot($0) },
            clearDaoDraft: { container.dao.clearDraft() },
            clearSendDraft: { container.sendDrafts.clear() },
            rebuildHome: { home = container.makeHomeViewModel() },
            reroute: { await reroute() }
        )
        await routine.run(activeId: activeId, resetsPath: resetsPath)
    }

    /// The Wallets screen's model, wired to this root: a switch runs the
    /// after-change routine, a restore opens its sheet.
    private func makeWalletsModel() -> WalletManagerModel {
        container.makeWalletManagerModel(
            switchTo: { id, expecting in await switchWallet(to: id, expectingActive: expecting) },
            restore: { record, health in startRestoreInPlace(record, health: health) },
            afterActiveRemoved: { activeId, removedId in
                // The one swap path, then the wait for the new wallet's
                // registration, so the removed wallet's rows are purged only
                // after the sync layer moved off it.
                await afterWalletChange(activeId: activeId)
                // Moved only when the sync layer is no longer on the removed
                // wallet: a reroute that did not start sync for the new one
                // (maySync false) leaves it there, and it has no deactivate.
                let finished = await container.sync.awaitActivation(timeout: .seconds(30))
                return container.sync.hasMovedOff(removedId, activationFinished: finished)
            }
        )
    }

    /// Switches to `target` and, when it lands, runs the after-change
    /// routine. Answers the line to show when it did not land. A target
    /// whose keys need restoring opens its restore instead and changes
    /// nothing.
    private func switchWallet(to target: String, expectingActive: String) async -> String? {
        guard case .loaded = container.walletStore.loadState() else {
            return WalletsCopy.listUnreadable
        }
        let outcome = await container.walletSwitcher.switchActive(to: target, expectingActive: expectingActive)
        switch outcome {
        case .switched:
            await afterWalletChange(activeId: target)
        case .needsRestore(let id):
            await openRestore(forWallet: id)
        case .unchanged, .busy, .stale, .refused:
            break
        }
        return WalletsCopy.switchMessage(for: outcome)
    }

    /// Opens the restore for a listed wallet whose keys the switch found
    /// broken.
    private func openRestore(forWallet id: String) async {
        guard let record = container.walletStore.record(id: id),
              let health = await gate.health(ofWallet: id)
        else { return }
        // A sheet cannot open over the switcher: close it, and the restore
        // opens from the switcher's own dismissal.
        if isShowingSwitcher {
            walletsModel?.deferredRestore = (record, health)
            isShowingSwitcher = false
            return
        }
        startRestoreInPlace(record, health: health)
    }

    /// The switcher sheet finished closing: its lines are dropped, and a
    /// restore it asked for opens now.
    private func switcherDismissed() {
        walletsModel?.clearMessage(for: .switcher)
        guard let deferred = walletsModel?.deferredRestore else { return }
        walletsModel?.deferredRestore = nil
        startRestoreInPlace(deferred.record, health: deferred.health)
    }

    private func startRestoreInPlace(_ record: WalletRecord, health: KeyHealth) {
        restoreSession = RestoreSession(
            record: record,
            model: container.makeRestoreInPlaceViewModel(record: record, health: health)
        )
    }

    /// Starts the add flow: its view model, then its first screen.
    private func beginAddWallet() {
        let expecting = container.walletStore.load()?.id ?? ""
        _ = container.addFlow.begin(
            expectingActive: expecting,
            basePathCount: path.count,
            opener: AddedWalletOpener(switcher: container.walletSwitcher),
            makeModel: { onAdded in container.makeAddWalletViewModel(onAdded: onAdded) },
            onCompletion: { completion in await finishAdd(completion) }
        )
        path.append(Route.addWallet)
    }

    /// Starts the add flow straight on the account form for `parentId`
    /// (the detail screen's "Add account").
    private func beginAddSubAccount(parentId: String) {
        let expecting = container.walletStore.load()?.id ?? ""
        _ = container.addFlow.begin(
            expectingActive: expecting,
            basePathCount: path.count,
            opener: AddedWalletOpener(switcher: container.walletSwitcher),
            makeModel: { onAdded in container.makeAddWalletViewModel(onAdded: onAdded) },
            onCompletion: { completion in await finishAdd(completion) }
        )
        path.append(Route.addSubAccount(parentId: parentId))
    }

    /// A wallet was added. It becomes active unless a payment, a DAO
    /// operation or another wallet change is running (or the active wallet
    /// moved on), in which case it stays listed and the Wallets screen says
    /// why. A created wallet then goes to its recovery phrase backup; an
    /// imported one opens the sync choice.
    ///
    /// A result from a flow that is no longer the current one touches
    /// nothing, and the path is popped only back to where the flow began.
    private func finishAdd(_ completion: AddFlowCoordinator.Completion) async {
        switch completion {
        case .ignored:
            // The wallet is stored and listed; this flow was replaced before
            // it landed. Say so once, on the Wallets list.
            walletsModel?.setMessage(AddFlowCoordinator.notice(for: completion), for: .list)
            await walletsModel?.reload()
            return
        case .opened(let added, let isCurrent):
            // A late add (another began meanwhile) leaves the newer flow's
            // screens on the path alone.
            await afterWalletChange(activeId: added.record.id, resetsPath: isCurrent)
            guard isCurrent else { return }
            if added.wasCreated {
                path.append(Route.backup)
            } else if !added.isSubAccount {
                // An account copied its parent's sync choice: nothing to ask.
                requestSyncChoice = true
            }
        case .listedOnly(_, let notice, let isCurrent):
            guard isCurrent else { return }
            // Back to the Wallets screen: pop exactly what the flow pushed.
            let base = container.addFlow.basePathCount
            if path.count > base { path.removeLast(path.count - base) }
            walletsModel?.setMessage(notice, for: .list)
            await walletsModel?.reload()
        }
    }

    private func startOnboarding(_ model: OnboardingViewModel) {
        path = NavigationPath()
        pendingRecovery = nil
        rebuildNeedsRetry = false
        model.notificationOptIn = container.notificationOptIn
        onboarding = model
        phase = .onboarding
    }

    /// Writes `wallet.json` again from usable keys, then routes on: to the
    /// PIN routing when it is back, to the import over unusable keys when
    /// the keys turn out not to decrypt, or to a "Try again" button.
    private func rebuildMetadata() async {
        guard !isRebuilding else { return }
        isRebuilding = true
        var failure: Error?
        do {
            try await container.walletCreator.rebuildMetadata(reason: String(localized: "onboarding.rebuild_metadata_reason", defaultValue: "Unlock your wallet keys to restore its details", comment: "Face ID prompt reason when the wallet list is rebuilt from the keys"))
        } catch {
            failure = error
        }
        isRebuilding = false
        let outcome = await gate.rebuildOutcome(error: failure)
        switch outcome {
        case .rebuilt:
            pendingRecovery = nil
            if phase == .wallet {
                await reroute()
            }
        case .keysUnusable:
            start(.replaceKeys)
        case .retryOnRequest:
            let retry = OnboardingViewModel.rebuildRetryResult(failure: failure)
            if retry.counts { failedRebuilds += 1 }
            rebuildFailureMessage = retry.message
            rebuildNeedsRetry = true
        case .storageNotReady:
            // Not a failed attempt: never counted toward the reinstall hint,
            // which would be the wrong advice for keys that are fine.
            rebuildFailureMessage = failure.flatMap { OnboardingViewModel.message(for: $0) }
            rebuildNeedsRetry = true
        }
    }

    /// Asks where the wallet phase should go instead, if anywhere: the
    /// restore flow first, as at launch, then ``LaunchGate/reroute()``. The
    /// phase is checked again after each await: another trigger may have
    /// routed already, and a second route would build a second onboarding
    /// view model over the first.
    ///
    /// Async so the stand-in's retry loop waits for each attempt instead of
    /// piling them up; the `onChange` callers wrap it in a `Task`.
    private func reroute() async {
        guard phase == .wallet, !isErasing else { return }
        let restoreRoute = await gate.restoreRoute(pending: pendingRecovery)
        guard phase == .wallet, apply(restoreRoute) else { return }
        if let destination = await gate.reroute() {
            guard phase == .wallet else { return }
            route(to: destination)
            return
        }
        // Staying in the wallet phase. A held recovery that has just cleared
        // (a restore, a rebuilt `wallet.json`, "Try unlocking again"), a
        // finished onboarding, or a wallet that could not be read when the
        // phase was first entered, has not started sync yet, and nothing else
        // would start it before the next launch.
        await activateSyncIfAllowed()
    }

    /// Points the sync layer at the wallet if ``LaunchGate/maySync(pendingRestore:)``
    /// allows it. Called whenever the root lands in, or stays in, the wallet
    /// phase. `activateSync` ignores a repeat for the same wallet, so every
    /// one of those can call it.
    ///
    /// Sync starts behind the lock screen on purpose: catching the chain up
    /// does not read key material, and making the user unlock before the
    /// node starts would waste the first minute of every launch. Android
    /// starts its poll from the repository for the same reason.
    ///
    /// Once started it is not stopped if a later reroute leaves the wallet
    /// phase: `SyncService` has no deactivate short of `shutdown()`, which
    /// closes its database for good, and a running sync reads no keys.
    private func activateSyncIfAllowed() async {
        guard phase == .wallet, !isErasing else { return }
        #if DEBUG
        // The background spike's cold-node case: initialised, never started.
        if CommandLine.arguments.contains("-bgSpikeSkipActivation") { return }
        #endif
        let allowed = await gate.maySync(pendingRestore: pendingRecovery != nil)
        guard allowed, phase == .wallet, pendingRecovery == nil else { return }
        container.activateSync()
    }

    private func route(to destination: OnboardingViewModel.LaunchDestination) {
        switch destination {
        case .recoverUnmatchedKeys:
            start(.unmatchedKeys)
        case .wallet:
            phase = .wallet
            // A launch whose PIN or key lookup could not answer lands here
            // too, on its way to the lock screen, so this asks rather than
            // starting sync outright.
            Task { await activateSyncIfAllowed() }
        case .onboarding(let step):
            let gate = gate
            // A reroute can come from a pushed screen. Onboarding replaces the
            // whole stack, and finishing it must land on Home, not on a stale
            // screen the old path would bring back.
            path = NavigationPath()
            let resumed = OnboardingViewModel(
                creator: container.walletCreator,
                resumingAt: step,
                prepareNewWallet: { await gate.prepareNewWallet() },
                restoreHint: container.restoreHintSupport()
            )
            resumed.notificationOptIn = container.notificationOptIn
            onboarding = resumed
            phase = .onboarding
        }
    }

    private var wallet: some View {
        NavigationStack(path: $path) {
            walletHome
                // i18n-allow: the app's name is a brand
                .navigationTitle(Text(verbatim: "Pocket Node"))
                .toolbar {
                    ToolbarItem(placement: .topBarLeading) {
                        walletChip
                    }
                    ToolbarItem(placement: .topBarTrailing) {
                        Button {
                            path.append(Route.settings)
                        } label: {
                            Label(SettingsCopy.title, systemImage: "gearshape")
                        }
                        .accessibilityIdentifier("root.settings")
                    }
                    // Kept on the toolbar rather than folded into Settings:
                    // `NodeStatusUITests` taps this identifier from Home, and
                    // two items is still a plain toolbar.
                    ToolbarItem(placement: .topBarTrailing) {
                        Button {
                            path.append(Route.nodeStatus)
                        } label: {
                            Label(RootCopy.nodeStatus, systemImage: "antenna.radiowaves.left.and.right")
                        }
                        .accessibilityIdentifier("root.nodeStatus")
                    }
                }
                .navigationDestination(for: Route.self) { route in
                    destination(for: route)
                }
                .onAppear(perform: pushStartRouteForTestingIfRequested)
        }
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { shellWidth = $0 }
    }

    /// The widest the chip's name may be so that the chip and both toolbar
    /// buttons fit. A chip that takes more makes iOS 26 fold the buttons into
    /// a "More" menu, which hides Settings and node status behind an extra tap.
    static func chipNameMaxWidth(shellWidth: CGFloat, upTo limit: CGFloat) -> CGFloat {
        min(limit, max(96, shellWidth - 250))
    }

    /// Pushes the screen named by `POCKETNODE_START_ROUTE` on the first
    /// appearance of the wallet shell.
    ///
    /// Debug-only, and a no-op on every other launch. It exists because a
    /// screenshot or acceptance run on a simulator cannot tap: driving the UI
    /// from outside the app needs assistive access, which a CI machine and a
    /// headless local run do not have. The same reason
    /// `POCKETNODE_SKIP_ONBOARDING` exists in `AppContainer`.
    private func pushStartRouteForTestingIfRequested() {
        #if DEBUG
        guard path.isEmpty,
              let name = ProcessInfo.processInfo.environment["POCKETNODE_START_ROUTE"]
        else { return }
        switch name {
        case "activity": path.append(Route.activity)
        case "receive": path.append(Route.receive)
        case "send": path.append(Route.send)
        case "nodeStatus": path.append(Route.nodeStatus)
        case "settings": path.append(Route.settings)
        case "faq": path.append(Route.faq(nil))
        case "dao": path.append(Route.dao)
        case "wallets": path.append(Route.wallets)
        case "contacts": path.append(Route.contacts)
        default: break
        }
        #endif
    }

    @ViewBuilder
    private var walletHome: some View {
        if let home {
            HomeView(
                model: home,
                theme: container.theme,
                onReceive: { path.append(Route.receive) },
                onSend: { path.append(Route.send) },
                onActivity: { path.append(Route.activity) },
                onBackUp: {
                    // More than the phrase missing opens the checklist, which
                    // lists both; the phrase alone goes straight to the backup.
                    switch homeBannerRoute {
                    case .backup: path.append(Route.backup)
                    case .checklist: path.append(Route.securityChecklist)
                    }
                },
                securityBannerRoute: homeBannerRoute,
                onDao: { path.append(Route.dao) },
                onOpenFaq: { path.append(Route.faq($0)) },
                syncChoiceRequest: $requestSyncChoice
            )
        } else {
            // One frame at most: the root's `task` builds it before the phase
            // that shows this is ever reached.
            Color(uiColor: .systemBackground).ignoresSafeArea()
        }
    }

    /// Where the Home banner leads, from what is stored now.
    private var homeBannerRoute: SecurityBannerRoute {
        SecurityBannerRoute.target(pinPresence: auth.pin.pinPresence, needsBackup: home?.needsBackup ?? false)
    }

    /// Settings, with the debug "Add test wallet" row when
    /// `POCKETNODE_ALLOW_ADD_WALLET=1` (debug builds only).
    private var settings: SettingsView {
        var view = SettingsView(
            auth: auth,
            restoreHint: container.restoreHintExportViewModel(),
            onBackUp: { path.append(Route.backup) },
            onWallets: { path.append(Route.wallets) },
            onAddressBook: { path.append(Route.contacts) }
        )
        view.onSecurityChecklist = { path.append(Route.securityChecklist) }
        view.onChangePin = { path.append(Route.changePin) }
        view.notifications = container.settingsNotificationsModel()
        view.fiatPrice = container.fiatPrice
        // An account has no phrase of its own: its backup lives on the parent.
        view.showsBackUp = container.walletStore.load()?.parentWalletId == nil
        // The same sheet Home's sync card opens: back to Home, which opens
        // it. Hidden while Home has no sync layer to apply a choice to, and
        // while a restore hint's start is being applied (Home disables its
        // own choices then too).
        if let home, SettingsLayout.offersSyncOptions(
            showsSync: home.showsSync,
            isApplyingRestoreHint: home.isApplyingRestoreHint
        ) {
            view.onSyncOptions = {
                // Checked again at the tap: an apply may have begun since
                // this screen was drawn.
                guard !home.isApplyingRestoreHint else { return }
                path = NavigationPath()
                requestSyncChoice = true
            }
            view.syncModeLabel = home.syncMode.map(SyncCopy.title(for:))
        }
        view.networkSwitch = container.networkSwitch
        view.onNodeStatus = { path.append(Route.nodeStatus) }
        view.onFaq = { path.append(Route.faq(nil)) }
        #if DEBUG
        if container.allowsDebugAddWallet {
            let container = container
            view.debugAddWallet = { await container.debugAddTestWallet() }
            view.debugStoreUnlistedKeys = { await container.debugStoreUnlistedKeys() }
        }
        #endif
        return view
    }

    @ViewBuilder
    private func destination(for route: Route) -> some View {
        switch route {
        case .nodeStatus:
            NodeStatusView()
        case .receive:
            ReceiveRoute(onBackUp: { path.append(Route.backup) })
        case .send:
            SendRoute(prefill: nil, onFinished: { path.removeLast(path.count) })
        case .sendTo(let address):
            SendRoute(prefill: address, onFinished: { path.removeLast(path.count) })
        case .contacts:
            ContactsRoute(
                onAdd: { path.append(Route.addContact) },
                onDetail: { path.append(Route.contactDetail($0)) },
                onSend: { path.append(Route.sendTo($0)) }
            )
        case .contactDetail(let id):
            ContactDetailRoute(
                contactId: id,
                onSend: { path.append(Route.sendTo($0)) },
                onEdit: { path.append(Route.editContact($0)) },
                onDeleted: { if !path.isEmpty { path.removeLast() } }
            )
        case .addContact:
            AddContactRoute(
                onSaved: { if !path.isEmpty { path.removeLast() } },
                onOpenExisting: { id in
                    if !path.isEmpty { path.removeLast() }
                    path.append(Route.contactDetail(id))
                }
            )
        case .editContact(let id):
            EditContactRoute(contactId: id, onSaved: { if !path.isEmpty { path.removeLast() } })
        case .activity:
            ActivityRoute(onOpenFaq: { path.append(Route.faq($0)) })
        case .faq(let anchor):
            FaqView(theme: container.theme, initialAnchor: anchor)
        case .backup:
            BackupRoute(walletId: nil, onOpenParent: openParentBackup)
        case .backupWallet(let id):
            BackupRoute(walletId: id, onOpenParent: openParentBackup)
        case .dao:
            DaoRoute()
        case .settings:
            settings
        case .changePin:
            PinChangeView(auth: auth, onFinished: { if !path.isEmpty { path.removeLast() } })
        case .securityChecklist:
            SecurityChecklistView(
                auth: auth,
                walletStore: container.walletStore,
                onBackUp: { path.append(Route.backup) }
            )
        case .wallets:
            if let walletsModel {
                WalletsView(
                    model: walletsModel,
                    isBlocked: container.activityGuard.blocksWalletChange,
                    onDetail: { path.append(Route.walletDetail($0)) },
                    onBackUp: { path.append(Route.backupWallet($0)) },
                    onAdd: beginAddWallet
                )
            }
        case .walletDetail(let id):
            if let walletsModel {
                WalletDetailView(
                    model: walletsModel,
                    walletId: id,
                    isBlocked: container.activityGuard.blocksWalletChange,
                    onBackUp: { path.append(Route.backupWallet($0)) },
                    onDetail: { path.append(Route.walletDetail($0)) },
                    onRemove: { path.append(Route.removeWallet($0)) },
                    onAddAccount: { beginAddSubAccount(parentId: $0) }
                )
            }
        case .removeWallet(let id):
            if let walletsModel {
                RemoveWalletSheet(
                    model: walletsModel,
                    walletId: id,
                    network: container.preferences.getSelectedNetwork().name.lowercased(),
                    amountLocale: container.amountLocale,
                    onBackUp: {
                        path.removeLast()
                        path.append(Route.backupWallet(id))
                    },
                    onRemoved: { notice, activeChanged in
                        // An active removal already reset the path to Home, and
                        // whatever the user opened since is theirs: pop nothing.
                        // A non-active one pops exactly the remove and detail
                        // screens (back is hidden while it runs, so nothing else
                        // can have been pushed above them).
                        if !activeChanged { path.removeLast(min(2, path.count)) }
                        walletsModel.setMessage(notice, for: .list)
                    },
                    onClose: { path.removeLast() }
                )
            }
        case .addWallet:
            AddWalletView(
                onChoose: { choice in
                    if choice == .subAccount {
                        path.append(Route.addSubAccount(parentId: nil))
                    } else {
                        path.append(Route.addForm(choice))
                    }
                },
                offersSubAccount: !(walletsModel?.subAccountParents.isEmpty ?? true)
            )
        case .addSubAccount(let parentId):
            if let addModel = container.addFlow.current, let walletsModel {
                AddSubAccountView(model: addModel, parents: walletsModel.subAccountParents, preselected: parentId)
            }
        case .addForm(let choice):
            if let addModel = container.addFlow.current {
                switch choice {
                case .create:
                    CreateWalletView(model: addModel)
                case .phrase:
                    ImportWalletView(model: addModel, initialMode: .phrase)
                case .key:
                    ImportWalletView(model: addModel, initialMode: .privateKey)
                case .subAccount:
                    // Reached through `Route.addSubAccount`, never pushed as a form.
                    EmptyView()
                }
            }
        }
    }

    /// An account's backup screen links to its parent's: the account's screen
    /// is replaced, so back goes to where the user came from.
    private func openParentBackup(_ parentId: String) {
        if !path.isEmpty { path.removeLast() }
        path.append(Route.backupWallet(parentId))
    }

    /// The Home toolbar chip: the active wallet's avatar and name, opening
    /// the switcher. Disabled while a payment, a DAO operation or a wallet
    /// change is running.
    private var walletChip: some View {
        let title = home?.walletTitle ?? ""
        return Button {
            isShowingSwitcher = true
        } label: {
            HStack(spacing: 6) {
                WalletAvatar(name: home?.walletName ?? "", colorIndex: home?.colorIndex ?? 0, size: 24)
                if let parent = home?.walletParentName {
                    // An account: the parent shortens first, so the account's
                    // own name, the part that tells it apart, stays visible.
                    HStack(spacing: 4) {
                        Text(parent)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                            .layoutPriority(0)
                        Text(verbatim: "\u{203A}")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                        Text(home?.walletName ?? "")
                            .font(.subheadline.weight(.semibold))
                            .lineLimit(1)
                            .layoutPriority(1)
                    }
                    .frame(maxWidth: Self.chipNameMaxWidth(shellWidth: shellWidth, upTo: 200), alignment: .leading)
                } else {
                    Text(title.isEmpty ? HomeCopy.walletFallbackName : title)
                        .font(.subheadline.weight(.semibold))
                        .lineLimit(1)
                        .frame(maxWidth: Self.chipNameMaxWidth(shellWidth: shellWidth, upTo: 160), alignment: .leading)
                }
                Image(systemName: "chevron.down")
                    .font(.caption2)
            }
        }
        .disabled(container.activityGuard.blocksWalletChange)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(title.isEmpty ? HomeCopy.walletFallbackName : title)
        .accessibilityIdentifier("root.walletChip")
    }
}

/// A restore opened for one wallet from the Wallets screen or the switcher.
struct RestoreSession: Identifiable {
    let record: WalletRecord
    let model: OnboardingViewModel
    var id: String { record.id }
}

/// Holds the Receive screen's view model for as long as the screen is pushed.
///
/// A `navigationDestination` closure runs again on every re-render, so
/// building the view model inline would hand `ReceiveView` a new one each
/// time. The `@State` here is what keeps it to one.
private struct ReceiveRoute: View {
    @Environment(AppContainer.self) private var container

    /// Navigation to the backup flow, for the "Back up now" prompt.
    let onBackUp: () -> Void

    @State private var viewModel: ReceiveViewModel?

    var body: some View {
        Group {
            if let viewModel {
                ReceiveView(viewModel: viewModel)
            } else {
                Color(uiColor: .systemBackground)
            }
        }
        .navigationTitle(HomeCopy.receive)
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            guard viewModel == nil else { return }
            viewModel = container.makeReceiveViewModel(onBackUp: onBackUp)
        }
    }
}

/// Holds the Send screen's view model for as long as the screen is pushed.
///
/// The same `@State` arrangement `ReceiveRoute` uses, and for a sharper
/// reason here: a `navigationDestination` closure runs again on every
/// re-render, and a view model rebuilt mid-send would throw away the typed
/// amount and the review the user was looking at.
private struct SendRoute: View {
    @Environment(AppContainer.self) private var container

    /// A recipient to fill in on arrival, from the address book. Applied once,
    /// when the view model is built, so the user's later edits are never
    /// overwritten by a re-render.
    let prefill: String?

    /// Pops back to Home once a confirmed send has been dismissed.
    let onFinished: () -> Void

    @State private var viewModel: SendViewModel?

    var body: some View {
        Group {
            if let viewModel {
                SendView(
                    model: viewModel,
                    theme: container.theme,
                    makeScanner: { onScanned in
                        container.makeQrScannerViewModel(onScanned: onScanned)
                    },
                    onFinished: onFinished,
                    isSeededTestWallet: container.isSeededTestWallet
                )
            } else {
                Color(uiColor: .systemBackground)
            }
        }
        .onAppear {
            guard viewModel == nil else { return }
            let model = container.makeSendViewModel()
            // A rebuild after a lock of this same route restored what the user
            // typed (recipient edits included), and applying the prefill again
            // would revert the payee and empty the amount. Any other prefill
            // is a new send: it replaces whatever draft was restored.
            if let prefill, model.shouldApplyPrefill(prefill) { model.applyPrefill(prefill) }
            viewModel = model
        }
        // Not `onDisappear` alone: locking tears this screen down too, and the
        // form has to be there when it comes back. Every other way off the
        // screen (back, close, a finished send, a wallet change) is an exit.
        .onDisappear {
            container.sendDrafts.screenDisappeared(sessionGated: container.auth.isGated)
        }
    }
}

/// Holds the Nervos DAO screen's view model for as long as the screen is
/// pushed, the same `@State` arrangement as `SendRoute`. The operations
/// themselves live on `AppContainer.dao`, so popping or locking only drops
/// this model, never a confirmed operation.
private struct DaoRoute: View {
    @Environment(AppContainer.self) private var container

    @State private var viewModel: DaoViewModel?

    var body: some View {
        Group {
            if let viewModel {
                DaoView(model: viewModel, theme: container.theme)
            } else {
                Color(uiColor: .systemBackground)
            }
        }
        .onAppear {
            guard viewModel == nil else { return }
            viewModel = container.makeDaoViewModel()
        }
    }
}

/// Holds the activity list's view model for as long as the screen is pushed,
/// for the same reason `ReceiveRoute` does: a `navigationDestination` closure
/// runs again on every re-render, and a view model rebuilt each time would
/// throw the list back to page 0 and lose the scroll position.
private struct ActivityRoute: View {
    @Environment(AppContainer.self) private var container

    /// Opens the FAQ at an anchor, from the help sheet.
    var onOpenFaq: (String) -> Void = { _ in }

    @State private var viewModel: ActivityViewModel?

    var body: some View {
        Group {
            if let viewModel {
                ActivityView(model: viewModel, theme: container.theme, onOpenFaq: onOpenFaq)
            } else {
                // Nil only when no wallet is loaded, which the wallet shell
                // cannot be reached without.
                Color(uiColor: .systemBackground)
            }
        }
        .onAppear {
            guard viewModel == nil else { return }
            viewModel = container.makeActivityViewModel()
        }
    }
}

/// The backup flow outside onboarding: `isOnboarding: false`, so
/// `BackupViewModel` runs the re-auth gate before it decrypts anything.
///
/// Reached from the Home banner, the Receive prompt and Settings. "Done" pops
/// back to whichever of those pushed it.
private struct BackupRoute: View {
    @Environment(AppContainer.self) private var container
    @Environment(\.dismiss) private var dismiss

    /// The wallet whose phrase to back up; the active one when nil.
    let walletId: String?
    /// Replaces this screen with the backup of the wallet an account comes
    /// from.
    var onOpenParent: ((String) -> Void)?

    @State private var viewModel: BackupViewModel?

    var body: some View {
        Group {
            if let viewModel {
                BackupView(viewModel: viewModel, onFinished: { dismiss() }, onOpenParent: onOpenParent)
            } else {
                Color(uiColor: .systemBackground)
            }
        }
        .navigationTitle(OnboardingCopy.backupTitle)
        .navigationBarTitleDisplayMode(.inline)
        .onAppear {
            guard viewModel == nil else { return }
            viewModel = container.makeBackupViewModel(isOnboarding: false, walletId: walletId)
        }
    }
}

/// The PIN prompt raised by ``AuthService/requireAuth(reason:)``.
///
/// Separate from ``LockView`` because it guards one action rather than the
/// session: a correct PIN here resolves the caller's request and does not
/// unlock the app, and cancelling returns the user to what they were doing
/// instead of leaving them on a lock screen.
private struct AuthChallengeSheet: View {
    let auth: AuthService
    let challenge: AuthChallenge

    @State private var digits = ""
    @State private var errorMessage: String?
    @State private var errorToken = 0
    @State private var isVerifying = false
    @State private var ticker: Task<Void, Never>?
    /// Set once the first refresh has been attempted (see ``PinGateContent``).
    @State private var didAttemptLoad = false

    private var pin: PinService { auth.pin }

    var body: some View {
        NavigationStack {
            Group {
                // As on `LockView`: no pad before the first refresh, or a
                // permanently locked PIN would show one on the first frame.
                switch PinGateContent.resolve(
                    hasLoadedState: pin.hasLoadedState,
                    didAttemptLoad: didAttemptLoad,
                    isPermanentlyLocked: pin.isPermanentlyLocked
                ) {
                case .loading:
                    ProgressView()
                        .padding(.top, 24)
                        .accessibilityLabel(CommonCopy.loading)
                        .accessibilityIdentifier("authChallenge.loading")
                case .permanentLock:
                    permanentLock
                case .pad:
                    PinEntryView(
                        title: AuthCopy.enterPin,
                        subtitle: challenge.reason,
                        footnote: pin.isLockedOut ? AuthCopy.countdown(pin.lockoutRemainingSeconds) : nil,
                        error: errorMessage,
                        errorToken: errorToken,
                        isBusy: isVerifying,
                        isEnabled: !pin.isLockedOut,
                        digits: $digits,
                        onComplete: { entered in Task { await submit(entered) } }
                    )
                }
            }
            .padding(.horizontal, 32)
            .padding(.top, 24)
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(CommonCopy.cancel) { auth.resolveChallenge(granted: false) }
                        .accessibilityIdentifier("authChallenge.cancel")
                }
            }
        }
        // See `HomeView`: without this the identifier would be pushed down
        // onto every key of the pin pad, replacing `pin.key.*`.
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("authChallenge.root")
        .task {
            await pin.refresh()
            didAttemptLoad = true
            startTickerIfNeeded()
        }
        .onDisappear { stopTicker() }
    }

    private var permanentLock: some View {
        Text(AuthCopy.permanentLockBody)
            .font(.subheadline)
            .foregroundStyle(.secondary)
            .multilineTextAlignment(.center)
            .padding(.top, 24)
            .accessibilityIdentifier("authChallenge.permanent")
    }

    private func submit(_ entered: String) async {
        guard !isVerifying else { return }
        isVerifying = true
        let granted = await auth.answerChallenge(pin: entered)
        isVerifying = false
        digits = ""
        guard !granted else { return }
        errorToken += 1
        errorMessage = AuthCopy.pinFailure(auth: auth)
        startTickerIfNeeded()
    }

    /// The same one-second refresh `LockView` runs, so a lockout counts down
    /// and the pad comes back without the user cancelling out of the sheet.
    private func startTickerIfNeeded() {
        guard pin.isLockedOut, ticker == nil else { return }
        ticker = Task {
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(1))
                if Task.isCancelled { return }
                await pin.refresh()
                if !pin.isLockedOut {
                    errorMessage = nil
                    stopTicker()
                    return
                }
            }
        }
    }

    private func stopTicker() {
        ticker?.cancel()
        ticker = nil
    }
}
