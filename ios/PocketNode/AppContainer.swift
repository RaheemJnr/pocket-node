@preconcurrency import PocketNodeCore
import SwiftUI

/// Manual dependency injection (design D0): one object graph created at launch
/// and handed down through the SwiftUI environment. No DI framework on iOS.
@MainActor
@Observable
final class AppContainer {
    let lightClient: LightClientService

    /// The wallet's key material at rest, protected by the Secure Enclave.
    let walletKeyStore: WalletKeyStore

    /// `UserDefaults`-backed implementation of the shared `core.prefs`
    /// interfaces (network selection, sync settings, UI state, app-state
    /// bookkeeping). See `Services/Preferences/UserDefaultsPreferences.swift`.
    let preferences: UserDefaultsPreferences

    /// Single active wallet's metadata (M2; M3 brings multi-wallet).
    let walletStore: WalletStore

    /// Creates and imports that one wallet. Onboarding (#515) is its only
    /// caller today.
    let walletCreator: WalletCreator

    /// Face ID / Touch ID availability and prompting.
    let biometrics: any BiometricAuthenticating

    /// The app PIN, over the shared `PinPolicy`.
    let pinService: PinService

    /// Session state and the lock gate. `RootView` reads it.
    let auth: AuthService

    /// The shared `LightClientApi` seam, bound to the UniFFI bridge.
    /// ``SyncService`` takes it as a constructor parameter and hands it to the
    /// shared sync engine, and ``SendService`` reaches it through the sync
    /// stack, the way `di/SharedModule.kt` hands them the Android binding.
    ///
    /// This container is `@MainActor`, so the property is main-actor isolated
    /// even though the object it holds is not. Every call on it blocks, some
    /// for seconds, and none of them may run on the main actor: read the
    /// property once on the main actor and hand the reference to whatever
    /// background context will use it. That is safe because
    /// `UniffiLightClientApi` is `@unchecked Sendable` - it owns nothing but a
    /// logger, and the Rust side is internally synchronised.
    let lightClientApi: UniffiLightClientApi

    /// Chain sync for the one wallet: the shared `SingleWalletSyncService`, the
    /// Room KMP database behind its checkpoints, and the state Home draws.
    /// `RootView` activates it when it lands in the wallet phase and
    /// ``LaunchGate/maySync(pendingRestore:)`` allows it, which can be behind
    /// the lock screen: sync reads no key material.
    let sync: SyncService

    /// The address book, bound to the active network's database and to the
    /// active wallet at call time. Forgot PIN and wallet removal keep it.
    let contacts: ContactBookService

    /// The send path: the shared `SendPipeline`, the Face ID step-up in front
    /// of it and the status poll behind it. Built last, because it needs
    /// the sync stack, the key store and the auth gate.
    let send: SendService

    /// The network switch: the Settings row and the restart screen.
    let networkSwitch: NetworkSwitchModel

    /// The typed Send form, kept in memory across an app lock. Never persisted.
    let sendDrafts = SendDraftStore()

    /// The Nervos DAO operations: the shared `DaoFeed` over the sync stack's
    /// database and the send path's pipeline, with the app gate and the key
    /// step-up in front. Owned here so an operation outlives the screen.
    let dao: DaoService

    /// App failures Node Status shows and copies. Redacted by the shared
    /// journal, kept in a file that survives a relaunch.
    let errorJournal = ErrorJournal(
        storage: FileJournalStorage().journalStorage,
        clock: SystemClock.shared,
        logger: NSLogLogger(),
        timeZone: DeviceTimeZoneOffset()
    )

    /// The device's number symbols, which every amount field parses with.
    /// One for the app, so a change of region reaches every open draft.
    let amountLocale = AmountLocaleStore.followingDevice()

    /// The CKB/USD price behind Home's fiat line and its Settings switch.
    let fiatPrice: FiatPriceModel

    /// The launch decisions about the wallet and its PIN (see ``LaunchGate``).
    let launchGate: LaunchGate

    /// The lock every wallet write flow holds (``WalletWriteLock``): the
    /// creator, the launch gate's settle and switch, and Forgot PIN.
    let walletWriteLock: WalletWriteLock

    /// Which wallet-bound activity (a payment, a DAO operation, a wallet
    /// change) is running, so none starts under another.
    let activityGuard = WalletActivityGuard()

    /// Changes the active wallet, guarded. Built after the launch gate.
    let walletSwitcher: WalletSwitcher

    /// The Wallets screen's reads and its rename and bring-back writes.
    let walletManager: WalletManager

    /// Removes a wallet: record first, keys and rows afterwards.
    let walletRemover: WalletRemover

    /// Wallet event notifications (off until the user turns them on): the
    /// poster, the pass runner every trigger goes through, and the background
    /// refresh and processing handlers. See `Services/Background`.
    let notificationPoster: NotificationPoster
    let eventPasses: EventPassRunner
    let backgroundRefresh: BackgroundRefresh

    /// The one place wallet notifications are turned on or off (onboarding
    /// step, Settings toggle, Home card).
    let notificationOptIn: NotificationOptIn

    /// The add flow on screen, and what a landed add may do. Held here, a
    /// shared reference, rather than in the root's view state, so a pushed
    /// screen never reads a stale copy of it.
    let addFlow = AddFlowCoordinator()

    /// The two Keychain services Forgot PIN erases and checks.
    @ObservationIgnored private let keyKeychain: KeychainStore
    @ObservationIgnored private let pinKeychain: KeychainStore

    /// Kept in sync with the system color scheme by `RootView`.
    var theme: Theme = .light

    /// Carries a restore hint's outcome from the import screen to Home's
    /// first sync choice (#559). Memory only; holds no secret.
    let restoreHintHandoff = RestoreHintHandoff()

    /// The restore hint export, built once and kept for the launch so a
    /// sealed file waiting for the save sheet survives Settings being torn
    /// down (see ``restoreHintExportViewModel()``).
    @ObservationIgnored private var restoreHintExport: RestoreHintExportViewModel?
    @ObservationIgnored private var settingsNotifications: SettingsNotificationsModel?

    /// Bumped whenever a decrypt in the wallet phase proves the keys unusable
    /// (today: the recovery phrase reveal and a send's key read). `RootView`
    /// reroutes on it, which lands on the restore for invalidated keys.
    private(set) var keysUnusableSignal = 0

    /// Called whenever the app comes to the front. Re-reads protected data
    /// availability, then lets the install check finish what it may have
    /// had to leave until it was available (the defaults marker is only
    /// written then). Prompt-free; a no-op once the marker is recorded.
    func appBecameActive() {
        ProtectedDataMonitor.shared.refresh()
        let keyStore = walletKeyStore
        Task { _ = await keyStore.isInstallCleared }
        // A launch that could not read the defaults missed a pending choice.
        networkSwitch.refresh()
    }

    init() {
        Self.resetStateForTestingIfRequested()

        self.preferences = UserDefaultsPreferences()
        self.walletStore = WalletStore()
        // Installs that saved `wallet.json` before it was excluded from
        // backups get the flag on their next launch (`WalletStore.save` sets
        // it on every write from now on).
        walletStore.excludeFromBackup()
        let api = UniffiLightClientApi()
        self.lightClientApi = api
        (self.lightClient, self.sync) = Self.makeNodeStack(preferences: self.preferences, api: api)
        // The network the node runs on, not the saved one, which can differ
        // until the restart screen's close and reopen.
        let runningNetwork = self.sync.network
        self.fiatPrice = Self.makeFiatPriceModel(
            preferences: self.preferences,
            network: { runningNetwork }
        )
        self.contacts = Self.makeContactBook(sync: self.sync, walletStore: self.walletStore)
        Self.resetContactsForTestingIfRequested(sync: self.sync)
        // Wallet event notifications. Built here, started by nothing: every
        // piece stays idle while the preference is off (the default).
        let poster = NotificationPoster()
        self.notificationPoster = poster
        let listStore = self.walletStore
        let readableList: @MainActor () -> WalletList? = {
            guard case .loaded(let list, _) = listStore.loadState() else { return nil }
            return list
        }
        let passes = EventPassRunner(
            detector: self.sync.eventDetector,
            poster: poster,
            settings: self.preferences,
            network: self.sync.network,
            readableList: readableList,
            isAppInForeground: { UIApplication.shared.applicationState == .active }
        )
        self.eventPasses = passes
        let backgroundRefresh = BackgroundRefresh(
            node: self.sync,
            catchUp: KotlinCatchUp(catchUp: self.sync.readyCatchUp),
            runner: passes,
            detector: self.sync.eventDetector,
            settings: self.preferences,
            submitter: SystemTaskSubmitter(),
            network: self.sync.network,
            readableList: readableList
        )
        self.backgroundRefresh = backgroundRefresh
        self.notificationOptIn = NotificationOptIn(
            preferences: self.preferences,
            system: SystemNotificationSystem(),
            lifecycle: BackgroundNotificationLifecycle(refresh: backgroundRefresh, poster: poster)
        )
        self.sync.onEventTick = { Task { await passes.onSyncTick() } }

        let keychain = KeychainStore()
        let wrappers = SecureEnclaveKeyWrapperProvider()
        // Keychain items survive app deletion; a fresh install must not inherit
        // the previous one's wallet (see `InstallMarker`: three signals in the
        // app container decide "fresh", never the defaults alone). A signal or
        // a Keychain that cannot be read yet leaves the marker unrecorded; the
        // key store then retries the same check itself before anything that
        // needs it (creating, restoring, adopting), and refuses until it has
        // run. A previous install's PIN left by an in-process wipe is cleared
        // by `OrphanedPin` once no wallet is left in front of it.
        // Before any marker check: until it has read the state, the marker
        // writes nothing to `UserDefaults`.
        ProtectedDataMonitor.shared.start()
        let marker = InstallMarker()
        let installCheck = marker.check(keychain: keychain, wrappers: wrappers)
        // The legacy envelope only routes beside a list of at most one
        // wallet, read from the real `wallet.json` on every route.
        let walletFileURL = walletStore.fileURL
        self.walletKeyStore = WalletKeyStore(
            keychain: keychain,
            wrappers: wrappers,
            installClearance: { InstallMarker().ensureCleared(keychain: keychain, wrappers: wrappers) },
            listedWallets: { WalletStore.listedWallets(at: walletFileURL) }
        )
        self.keyKeychain = keychain

        // The PIN lives in its own Keychain service, which `InstallMarker` does
        // not know about, so it needs the same reinstall wipe or a fresh install
        // would inherit the previous owner's PIN and their lockout counter.
        // Only on a confirmed fresh install whose wipe completed: a marker
        // recorded because the container shows a wallet (``Check/notFresh``)
        // must never clear the lock in front of it, and a wipe still pending
        // leaves the PIN for its retry.
        let pinKeychain = KeychainStore(service: KeychainPinStore.defaultService)
        if case .fresh = installCheck {
            try? pinKeychain.deleteAll()
        }
        self.pinKeychain = pinKeychain

        // That delete is not retried if it fails (the marker is already
        // recorded). `LaunchGate` clears any PIN left with no wallet, and sets
        // aside an undecodable `wallet.json` with no keys, before the session
        // reads the PIN store.
        let biometrics = BiometricService()
        self.biometrics = biometrics
        let writeLock = WalletWriteLock()
        self.walletWriteLock = writeLock
        let launchGate = LaunchGate(
            walletStore: walletStore,
            walletKeyStore: walletKeyStore,
            keyKeychain: keychain,
            pinKeychain: pinKeychain,
            preferences: preferences,
            biometrics: biometrics,
            skipsOnboarding: Self.skipsOnboardingForTesting,
            writeLock: writeLock,
            activityGuard: activityGuard
        )
        self.launchGate = launchGate
        self.pinService = launchGate.pinService
        self.auth = launchGate.auth
        // Key-using actions skip the app PIN only when the target wallet's key
        // raises iOS's own prompt (a Secure Enclave key), so they stay at one
        // prompt and never at none.
        launchGate.auth.keyRaisesOwnPrompt = AuthService.keyPromptProbe(keyStore: self.walletKeyStore)
        let syncForTip = self.sync
        let prefsForPin = self.preferences
        let creator = WalletCreator(
            keyStore: self.walletKeyStore,
            walletStore: self.walletStore,
            writeLock: writeLock,
            mayAdd: { await launchGate.mayAddWallet() },
            syncStart: SyncStartPinning(
                preferences: prefsForPin,
                network: { prefsForPin.getSelectedNetwork() },
                tipHeight: { await syncForTip.restoreHintTip()?.height }
            ),
            subAccounts: SubAccountSupport(
                preferences: prefsForPin,
                copyProgress: { parent, child, index in
                    await syncForTip.copyProgress(from: parent, to: child, accountIndex: index)
                },
                markScanNotNeeded: { parent in syncForTip.markScanNotNeeded(parent) },
                markCandidateRestored: { parent, index in
                    await syncForTip.markCandidateRestored(parentId: parent, accountIndex: index)
                },
                recordCandidates: { parent, candidates in
                    await syncForTip.recordCandidates(parentId: parent, candidates: candidates)
                },
                foundIndices: { parent in
                    await syncForTip.foundCandidates().filter { $0.parentId == parent }.map(\.accountIndex)
                },
                hasCandidates: { parent in await syncForTip.hasCandidates(parentId: parent) }
            )
        )
        self.walletCreator = creator
        self.walletManager = WalletManager(
            walletStore: self.walletStore,
            writeLock: writeLock,
            health: { await launchGate.walletHealth() },
            unlisted: { await launchGate.unlistedKeyIDs() },
            adopt: { id in
                try await creator.adoptUnlistedKeys(id: id, reason: String(localized: "wallets.bring_back_reason", defaultValue: "Unlock to bring this wallet back", comment: "Face ID prompt reason when bringing back a wallet found on the iPhone"))
            }
        )
        self.send = SendService(
            sync: self.sync,
            walletStore: self.walletStore,
            walletKeyStore: self.walletKeyStore,
            auth: self.auth,
            preferences: self.preferences,
            activityGuard: activityGuard
        )
        Self.seedWalletForTestingIfRequested(walletStore: self.walletStore)
        Self.seedSecondWalletForTestingIfRequested(walletStore: self.walletStore)
        Self.switchActiveWalletForTestingIfRequested(walletStore: self.walletStore)

        // After the debug seeding, which the DAO fixture switch reads.
        self.dao = Self.makeDaoService(
            sync: sync,
            send: send,
            walletStore: walletStore,
            walletKeyStore: walletKeyStore,
            auth: auth,
            preferences: preferences,
            activityGuard: activityGuard
        )
        let daoService = self.dao
        daoService.messageLocale = { [amountLocale] in amountLocale.current }
        daoService.journal = errorJournal
        let sendService = self.send
        self.networkSwitch = Self.makeNetworkSwitchModel(
            sync: self.sync,
            preferences: self.preferences,
            walletStore: self.walletStore,
            activityGuard: activityGuard,
            isSendBusy: { sendService.isBusy },
            isDaoBusy: { daoService.isBusy }
        )
        self.walletSwitcher = WalletSwitcher(
            walletStore: walletStore,
            writeLock: writeLock,
            activityGuard: activityGuard,
            isDaoBusy: { [daoService] in daoService.isBusy },
            health: { [launchGate] id in await launchGate.health(ofWallet: id) },
            refresh: { [launchGate] in await launchGate.refreshForWalletChange() },
            mayChange: { [launchGate] in launchGate.mayChangeWalletsNow }
        )

        // A send whose key read proves the keys unusable reroutes the same way
        // a phrase reveal does (see `makeBackupViewModel`). Set here, once
        // every stored property is, because the closure captures `self`. A
        // DAO operation's key read is the same read.
        let syncForRemoval = self.sync
        let inFlight = RemovalsInFlight()
        launchGate.removalsInFlight = inFlight
        let keyStoreForRemoval = self.walletKeyStore
        let prefsForRemoval = self.preferences
        self.walletRemover = WalletRemover(
            walletStore: walletStore,
            writeLock: writeLock,
            activityGuard: activityGuard,
            auth: self.auth,
            isDaoBusy: { [daoService] in daoService.isBusy },
            health: { [launchGate] id in await launchGate.health(ofWallet: id) },
            legacyPresence: { await keyStoreForRemoval.legacyEnvelopePresence },
            refresh: { [launchGate] in await launchGate.refreshForWalletChange() },
            mayChange: { [launchGate] in launchGate.mayChangeWalletsNow },
            inFlight: inFlight,
            // Never starts sync (W9): with no active wallet in the sync layer
            // it returns at once; otherwise the node stops watching the
            // removed wallet before its rows go.
            applyMembership: { list in
                await syncForRemoval.applyMembershipChange(list, timeout: .seconds(30))
            },
            settle: { [launchGate] purging in await launchGate.settleRemovedWallets(purging: purging) },
            daoShannons: { id in
                let network = prefsForRemoval.getSelectedNetwork().name
                let rows = (try? await syncForRemoval.daoCells.getActiveByWalletAndNetwork(walletId: id, network: network)) ?? []
                return rows.reduce(Int64(0)) { $0 + $1.capacity }
            },
            confirmingCount: { id in
                let network = prefsForRemoval.getSelectedNetwork().name
                return ((try? await syncForRemoval.pendingBroadcasts.getActive(walletId: id, network: network)) ?? []).count
            },
            otherNetworkHoldings: { id in
                await syncForRemoval.otherNetworkHoldings(id)
            },
            // A removed account can be found again by discovery.
            resetParentCandidate: { parent, index in
                await syncForRemoval.resetCandidate(parentId: parent, accountIndex: index)
            },
            // The wallet never notifies again, and its shown notifications go.
            retireEventWatch: { [backgroundRefresh] id in
                await syncForRemoval.retireEventWatch(id)
                await backgroundRefresh.cancelIfNothingWatched()
            },
            clearDeliveredNotifications: { [poster] id in
                await poster.removeDelivered(forWallet: id)
            }
        )
        // What a removed wallet leaves outside its key slot and its rows.
        launchGate.purgeRemovedWalletData = { id in await syncForRemoval.purgeWallet(id) }
        launchGate.clearRemovedWalletState = { [weak self] id in
            prefsForRemoval.clearWalletSettings(walletId: id)
            self?.dao.clearClaims(forWallet: id)
            if self?.restoreHintHandoff.pending?.walletId == id { self?.restoreHintHandoff.clear() }
            if self?.restoreHintExport?.sealedFileWalletId == id { self?.dropRestoreHintExport() }
        }
        launchGate.afterSwitchAway = { [weak self] id in self?.hideWalletScopedState(activeId: id) }
        self.send.onKeysUnusable = { [weak self] in self?.keysUnusableSignal += 1 }
        self.dao.onKeysUnusable = { [weak self] in self?.keysUnusableSignal += 1 }
    }

    /// The steps of a wallet change that hide what belonged to the wallet
    /// left behind: a payment status and the typed DAO amount. Shared by the
    /// after-change routine and the restore screen's switch.
    func hideWalletScopedState(activeId: String) {
        send.dismissStatusIfNot(activeId)
        dao.clearDraft()
    }

    // MARK: - Screen graphs

    /// The only place `BackupViewModel` is built. Kept to one call site on
    /// purpose: its dependencies are the wallet's most sensitive ones, and a
    /// second construction elsewhere is how a gate quietly stops matching.
    ///
    /// - Parameter isOnboarding: true only on the first-run hop straight out
    ///   of wallet creation. `hasPin` is re-read on every reveal, so that flag
    ///   cannot skip the gate once a PIN exists.
    /// - Parameter walletId: the wallet whose phrase to back up; the active
    ///   one when nil. Resolved once, here: the flow stays on that wallet
    ///   whichever becomes active meanwhile.
    func makeBackupViewModel(isOnboarding: Bool, walletId: String? = nil) -> BackupViewModel {
        let record = walletId.flatMap { walletStore.record(id: $0) } ?? (walletId == nil ? walletStore.load() : nil)
        return BackupViewModel(
            walletKeyStore: walletKeyStore,
            walletID: record?.keyID,
            recordId: record?.id,
            walletStore: walletStore,
            auth: auth,
            isOnboarding: isOnboarding,
            hasPin: { [pinService] in pinService.pinPresence == .present },
            onKeysUnusable: { [weak self] in self?.keysUnusableSignal += 1 }
        )
    }

    /// The only place `ReceiveViewModel` is built, for the same reason.
    ///
    /// - Parameter onBackUp: navigation to `BackupView`, supplied by whatever
    ///   owns the navigation stack.
    func makeReceiveViewModel(onBackUp: @escaping () -> Void) -> ReceiveViewModel {
        ReceiveViewModel(
            walletStore: walletStore,
            preferences: preferences,
            hasPin: { [pinService] in pinService.pinPresence == .present },
            onBackUp: onBackUp
        )
    }

    /// Backs the wallet shell's first screen.
    func makeHomeViewModel() -> HomeViewModel {
        HomeViewModel(
            walletStore: walletStore,
            preferences: preferences,
            amountLocale: amountLocale,
            sync: sync,
            restoreHint: restoreHintHandoff,
            notifications: notificationOptIn,
            refreshHistory: { [self] in
                // Failures are Activity's to show; a pull on Home just tries.
                try? await makeActivityService()?.refreshHistory()
            },
            lightClient: lightClient,
            fiatPrice: fiatPrice
        )
    }

    /// The one place the shared `PriceService` is wired. Building it makes no
    /// request. A test launch gets a made-up price (``TestLaunchPrice``), so
    /// no test ever asks a provider.
    static func makeFiatPriceModel(
        preferences: UserDefaultsPreferences,
        http: any PriceHttp = AppContainer.priceHttp(),
        cache: any PriceCache = AppContainer.priceCache(),
        network: @escaping @MainActor () -> NetworkType,
        nowMs: @escaping @MainActor () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
    ) -> FiatPriceModel {
        let service = PriceService(
            http: http,
            cache: cache,
            preferences: preferences,
            clock: SystemClock.shared,
            json: SharedRuntime.shared.json,
            logger: NSLogLogger(),
            // `get` blocks its thread until the provider answers, up to 10 s
            // each, so it runs on the I/O context, not on the shared default
            // one that Room and coroutine resumption need.
            httpContext: IosRuntime.shared.ioContext
        )
        return FiatPriceModel(service: service, preferences: preferences, network: network, nowMs: nowMs)
    }

    static func priceHttp(
        environment: [String: String] = ProcessInfo.processInfo.environment
    ) -> any PriceHttp {
        #if DEBUG
        if TestLaunchPrice.applies(to: environment) { return TestLaunchPrice.Http() }
        #endif
        return URLSessionPriceHttp()
    }

    static func priceCache(
        environment: [String: String] = ProcessInfo.processInfo.environment
    ) -> any PriceCache {
        #if DEBUG
        if TestLaunchPrice.applies(to: environment) { return TestLaunchPrice.Cache() }
        #endif
        return UserDefaultsPriceCache()
    }

    /// The Settings Notifications section's model, one per launch so the
    /// section keeps its state while the screen is rebuilt.
    func settingsNotificationsModel() -> SettingsNotificationsModel {
        if let settingsNotifications { return settingsNotifications }
        let model = SettingsNotificationsModel(optIn: notificationOptIn)
        settingsNotifications = model
        return model
    }

    /// The Settings "Export restore hint" model (#559). One per launch, held
    /// here rather than by the screen: the save sheet can outlive the screen
    /// (a lock replaces the wallet stack), and a file the screen held would
    /// be lost with it. Same key-reading dependencies as the phrase reveal
    /// (``makeBackupViewModel(isOnboarding:)``), and the same re-auth gate.
    func restoreHintExportViewModel() -> RestoreHintExportViewModel {
        if let restoreHintExport { return restoreHintExport }
        let model = RestoreHintExportViewModel(
            walletKeyStore: walletKeyStore,
            walletStore: walletStore,
            auth: auth,
            preferences: preferences,
            sources: sync,
            onKeysUnusable: { [weak self] in self?.keysUnusableSignal += 1 }
        )
        restoreHintExport = model
        return model
    }

    /// Forgets the restore hint export held for the launch, with any sealed
    /// file it was holding. Forgot PIN calls it: the file belonged to a
    /// wallet that is gone.
    func dropRestoreHintExport() {
        restoreHintExport = nil
    }

    /// Backs the Forgot PIN sheet. `onFinished` is told whether the erase
    /// completed, once per run.
    func makeForgotPinViewModel(onFinished: @escaping @MainActor (Bool) async -> Void) -> ForgotPinViewModel {
        let reset = LocalWalletReset(
            walletStore: walletStore,
            walletKeyStore: walletKeyStore,
            keyKeychain: keyKeychain,
            pinKeychain: pinKeychain,
            preferences: preferences,
            auth: auth,
            data: sync,
            writeLock: walletWriteLock,
            clearMemory: { [weak self] in
                self?.restoreHintHandoff.clear()
                self?.dropRestoreHintExport()
                self?.networkSwitch.refresh()
            },
            // Queued launches and every shown or pending wallet notification.
            cancelBackground: { [weak self] in
                self?.backgroundRefresh.cancel()
                self?.notificationPoster.removeAll()
            },
            clearJournal: { [errorJournal] in errorJournal.clear() }
        )
        #if DEBUG
        // UI tests only: the iOS 27 simulator fails the owner check at once
        // instead of showing a passcode sheet, so `ForgotPinUITests` answers
        // it here. Debug builds only; a Release build always asks the iPhone.
        if ProcessInfo.processInfo.environment["POCKETNODE_UITEST_OWNER_CHECK"] == "pass" {
            return ForgotPinViewModel(reset: reset, authenticateOwner: { _ in .passed }, onFinished: onFinished)
        }
        #endif
        return ForgotPinViewModel(reset: reset, onFinished: onFinished)
    }

    #if DEBUG
    /// Whether Settings shows the debug "Add test wallet" row
    /// (`POCKETNODE_ALLOW_ADD_WALLET=1`), the device drill's way to put a
    /// second wallet on a phone before the wallet manager exists. Never in a
    /// release build.
    var allowsDebugAddWallet: Bool {
        ProcessInfo.processInfo.environment["POCKETNODE_ALLOW_ADD_WALLET"] == "1"
    }

    /// Stores a throwaway key envelope under a fresh id with no record, so the
    /// Wallets screen has a "found on this iPhone" row to show. Debug only.
    func debugStoreUnlistedKeys() async -> String {
        guard case .loaded(let list, _) = walletStore.loadState() else { return "No wallet list" }
        let id = WalletKeyID.random()
        // A fresh random key each time, never a well-known one that could be
        // funded somewhere.
        var hex: String
        repeat {
            hex = (0..<32).map { _ in String(format: "%02x", UInt8.random(in: 0...255)) }.joined()
        } while WalletCreator.decodePrivateKey(hex) == nil
        let bundle = WalletKeyBundle(privateKeyHex: hex, mnemonic: nil)
        do {
            try await walletKeyStore.storeAdditional(bundle, for: id, listed: Set(list.records.compactMap(\.keyID)))
            return "Stored keys \(id.rawValue.prefix(8))"
        } catch {
            return "Not stored: \(error)"
        }
    }

    /// The public BIP-39 test vector the debug row adds. Testnet drills only.
    static let debugSecondWalletPhrase =
        "legal winner thank year wave sausage worth useful legal winner thank yellow"

    /// Adds the test vector as a second, non-active wallet and says what
    /// happened (the error case name on a refusal).
    func debugAddTestWallet() async -> String {
        do {
            let created = try await walletCreator.addImportedWallet(
                words: Self.debugSecondWalletPhrase.split(separator: " ").map(String.init),
                name: "Test wallet 2"
            )
            return "Added \(created.record.name) (not active)"
        } catch {
            return "Not added: \(error)"
        }
    }
    #endif

    /// What a phrase or key import needs to use a restore hint file (#559):
    /// the network the wallet will sync on, the lock generation that discards
    /// a check a lock interrupted, and where the outcome goes.
    func restoreHintSupport() -> OnboardingViewModel.RestoreHintSupport {
        OnboardingViewModel.RestoreHintSupport(
            network: { [preferences] in preferences.getSelectedNetwork() },
            lockGeneration: { [auth] in auth.lockGeneration },
            deliver: { [restoreHintHandoff] in restoreHintHandoff.deliver($0) }
        )
    }

    // MARK: - Wallets

    /// Backs the Wallets screen, its detail and the Home chip's switcher.
    /// `switchTo` changes the active wallet and runs the after-change routine
    /// (the root owns both); `restore` opens the restore for one wallet.
    func makeWalletManagerModel(
        switchTo: @escaping @MainActor (String, String) async -> String?,
        restore: @escaping @MainActor (WalletRecord, KeyHealth) -> Void,
        afterActiveRemoved: @escaping @MainActor (_ newActiveId: String, _ removedId: String) async -> Bool = { _, _ in true }
    ) -> WalletManagerModel {
        let sync = sync
        return WalletManagerModel(
            manager: walletManager,
            switchTo: switchTo,
            restore: restore,
            remover: walletRemover,
            afterActiveRemoved: afterActiveRemoved,
            discovery: AccountDiscovery(
                walletStore: walletStore,
                creator: walletCreator,
                found: {
                    #if DEBUG
                    await sync.promoteCandidatesForTestingIfRequested()
                    #endif
                    return await sync.foundCandidates()
                },
                hasCandidates: { id in
                    // Nothing on record is no reason to offer a scan for a
                    // wallet that was created here: it has no history.
                    if sync.isScanNotNeeded(id) { return true }
                    return await sync.hasCandidates(parentId: id)
                }
            )
        )
    }

    /// The add flow's view model: the onboarding create and import forms
    /// with the add purpose. `onAdded` hears what landed.
    func makeAddWalletViewModel(
        onAdded: @escaping @MainActor (OnboardingViewModel.AddedWallet) async -> Void
    ) -> OnboardingViewModel {
        OnboardingViewModel(creator: walletCreator, adding: onAdded)
    }

    /// The restore for one listed wallet whose keys are absent, unusable or
    /// suspended, run without switching to it.
    func makeRestoreInPlaceViewModel(record: WalletRecord, health: KeyHealth) -> OnboardingViewModel {
        let pinService = pinService
        let creator = walletCreator
        let hasPin = { pinService.pinPresence != .absent }
        if health == .suspended {
            return OnboardingViewModel(
                creator: creator,
                restoring: record,
                hasPin: hasPin,
                retryUnlock: { try await creator.retryUnlock(reason: String(localized: "onboarding.retry_unlock_reason", defaultValue: "Unlock your wallet keys", comment: "Face ID prompt reason when retrying a wallet whose keys did not unlock"), matching: record) }
            )
        }
        return OnboardingViewModel(
            creator: creator,
            restoring: record,
            keysInvalidated: health == .invalidated,
            hasPin: hasPin
        )
    }

    /// Backs the Send screen.
    func makeSendViewModel() -> SendViewModel {
        SendViewModel(
            service: send, amountLocale: amountLocale, contacts: contacts, drafts: sendDrafts,
            lightClient: lightClient, journal: errorJournal
        )
    }

    /// The light client and the sync layer, on the network this launch runs.
    /// A pending choice is applied first, before anything reads the network:
    /// both, and every database, are fixed to it for the life of the process.
    static func makeNodeStack(
        preferences: UserDefaultsPreferences,
        api: UniffiLightClientApi,
        databaseDirectory: URL? = nil
    ) -> (LightClientService, SyncService) {
        preferences.promotePendingNetwork()
        applyNetworkOverrideForTestingIfPresent(preferences: preferences)
        let lightClient = LightClientService(network: preferences.getSelectedNetwork())
        let sync = SyncService(
            lightClient: lightClient,
            api: api,
            preferences: preferences,
            databaseDirectory: databaseDirectory
        )
        return (lightClient, sync)
    }

    /// The one place the network switch is wired. Unfinished work is read
    /// from the running network's database, for every listed wallet.
    static func makeNetworkSwitchModel(
        sync: SyncService,
        preferences: UserDefaultsPreferences,
        walletStore: WalletStore,
        activityGuard: WalletActivityGuard,
        isSendBusy: @escaping @MainActor () -> Bool,
        isDaoBusy: @escaping @MainActor () -> Bool
    ) -> NetworkSwitchModel {
        var walletIds: @MainActor () -> [String]? = {
            guard case .loaded(let list, _) = walletStore.loadState() else { return nil }
            return list.records.map(\.id)
        }
        #if DEBUG
        // `POCKETNODE_NETWORK_SWITCH_REFUSE_ON_CONFIRM=1` makes every read of
        // the list after the first one fail, so a screen test can see the
        // refusal that follows the confirmation.
        if ProcessInfo.processInfo.environment["POCKETNODE_NETWORK_SWITCH_REFUSE_ON_CONFIRM"] == "1" {
            let real = walletIds
            var reads = 0
            walletIds = {
                reads += 1
                return reads == 1 ? real() : nil
            }
        }
        #endif
        return NetworkSwitchModel(
            running: sync.network,
            preferences: preferences,
            activityGuard: activityGuard,
            isSendBusy: isSendBusy,
            isDaoBusy: isDaoBusy,
            walletIds: walletIds,
            hasUnfinishedWork: { id, network in
                let name = network.name
                if try await !sync.pendingBroadcasts.getActive(walletId: id, network: name).isEmpty { return true }
                if try await !sync.pendingDaoWithdraws.getByWalletAndNetwork(walletId: id, network: name).isEmpty { return true }
                return try await !sync.pendingDaoUnlocks.getByWalletAndNetwork(walletId: id, network: name).isEmpty
            }
        )
    }

    /// Backs Node Status's App errors section.
    func makeAppErrorsModel() -> AppErrorsModel {
        AppErrorsModel(journal: errorJournal)
    }

    /// The one place the address book is wired: the sync stack's database for
    /// this network, and the wallet registry read at call time for the scope.
    static func makeContactBook(sync: SyncService, walletStore: WalletStore) -> ContactBookService {
        ContactBookService(
            repository: sync.makeContactRepository(
                activeWalletId: ContactWiring.activeWalletIdReader(walletStore)
            ),
            network: sync.network
        )
    }

    /// Backs the Nervos DAO screen. The service is the container's, so the
    /// claim on an operation in flight survives the screen.
    func makeDaoViewModel() -> DaoViewModel {
        DaoViewModel(service: dao, amountLocale: amountLocale)
    }

    /// The DAO stack's pieces that must be shared with the sync and send
    /// stacks, recorded as they were handed to the gateway so the wiring test
    /// can check them by identity.
    struct DaoStack {
        let service: DaoService
        let feed: KotlinDaoFeed
        let pipeline: SendPipeline
        let transactionStore: RoomKmpTransactionStore
    }

    /// The one place the DAO stack is built.
    ///
    /// Every collaborator is one the sync and send stacks already own: the
    /// same database connection, the same `SendPipeline` (its mutex is what
    /// keeps a deposit and a transfer off the same cells), the same scope, and
    /// the same `transactions` store the broadcast watchdog scores.
    static func makeDaoStack(
        sync: SyncService,
        send: SendService,
        keys: any WalletKeyLoading,
        auth: any AuthGating,
        wallet: @escaping @MainActor () -> DaoWalletSnapshot?,
        network: @escaping @MainActor () -> NetworkType,
        activityGuard: WalletActivityGuard = WalletActivityGuard()
    ) -> DaoStack {
        let runtime = SharedRuntime.shared
        let log = NSLogLogger()
        let pipeline = send.pipeline
        let transactions = sync.transactions
        let manager = DaoSyncManager(
            daoCells: sync.daoCells,
            headerCache: sync.headerCache,
            pendingDaoUnlocks: sync.pendingDaoUnlocks,
            pendingDaoWithdraws: sync.pendingDaoWithdraws,
            logger: log,
            verificationCacheGate: sync.chainCacheGate,
            clock: SystemClock.shared
        )
        let resolver = DaoHeaderResolver(json: runtime.json, daoSyncManager: manager, lightClient: sync.api, logger: log)
        let reader = DaoDepositReader(
            json: runtime.json,
            daoHeaderResolver: resolver,
            lightClient: sync.api,
            logger: log,
            // DAO recovery receipts are Android-only for now: no guards exist here.
            recovery: NoDaoRecovery.shared,
            ledgerReader: sync.ledger,
            clock: SystemClock.shared,
            maxPages: DaoDepositReader.companion.MAX_PAGES
        )
        let gateway = DaoGateway(
            pendingDaoWithdraws: sync.pendingDaoWithdraws,
            pendingDaoUnlocks: sync.pendingDaoUnlocks,
            transactionStore: transactions,
            daoSyncManager: manager,
            daoDepositReader: reader,
            daoHeaderResolver: resolver,
            lightClient: LightClientReadOnly(
                lightClient: sync.api,
                json: runtime.json,
                logger: log,
                queryContext: runtime.defaultContext
            ),
            lightClientApi: sync.api,
            transactionBuilder: send.builder,
            sendPipeline: pipeline,
            logger: log,
            daoCells: sync.daoCells,
            headerCache: sync.headerCache,
            verificationCacheGate: sync.chainCacheGate,
            recovery: NoDaoRecovery.shared,
            pendingBroadcasts: sync.pendingBroadcasts,
            clock: SystemClock.shared
        )
        let feed = DaoFeed(
            gateway: gateway,
            daoCells: sync.daoCells,
            pendingDaoWithdraws: sync.pendingDaoWithdraws,
            pendingDaoUnlocks: sync.pendingDaoUnlocks,
            pendingBroadcasts: sync.pendingBroadcasts,
            transactionStore: transactions,
            ledger: sync.ledger,
            coordinator: sync.coordinator,
            transactionBuilder: send.builder,
            json: runtime.json,
            chainCacheGate: sync.chainCacheGate,
            clock: SystemClock.shared,
            queryContext: runtime.defaultContext
        )
        let kotlinFeed = KotlinDaoFeed(feed: feed, syncingFlag: sync.syncingFlag, scope: send.scope)
        let service = DaoService(
            feed: kotlinFeed,
            keys: keys,
            auth: auth,
            wallet: wallet,
            network: network,
            sync: sync,
            activityGuard: activityGuard
        )
        return DaoStack(service: service, feed: kotlinFeed, pipeline: pipeline, transactionStore: transactions)
    }

    /// The active wallet as one DAO call is pinned to.
    static func daoWalletSnapshot(walletStore: WalletStore, preferences: UserDefaultsPreferences) -> DaoWalletSnapshot? {
        guard let record = walletStore.load(), let keyID = record.keyID else { return nil }
        let network = preferences.getSelectedNetwork()
        let address = network == .mainnet ? record.mainnetAddress : record.testnetAddress
        return DaoWalletSnapshot(walletId: record.id, keyID: keyID, network: network, address: address)
    }

    private static func makeDaoService(
        sync: SyncService,
        send: SendService,
        walletStore: WalletStore,
        walletKeyStore: WalletKeyStore,
        auth: AuthService,
        preferences: UserDefaultsPreferences,
        activityGuard: WalletActivityGuard
    ) -> DaoService {
        let wallet: @MainActor () -> DaoWalletSnapshot? = { [walletStore, preferences] in
            daoWalletSnapshot(walletStore: walletStore, preferences: preferences)
        }
        let network: @MainActor () -> NetworkType = { [preferences] in preferences.getSelectedNetwork() }
        #if DEBUG
        // `POCKETNODE_DAO_FIXTURE=1` swaps in canned positions, honoured only
        // beside the throwaway seeded wallet, which has no keys.
        if ProcessInfo.processInfo.environment["POCKETNODE_DAO_FIXTURE"] == "1",
           walletStore.load()?.id == seededTestWalletId {
            return DaoService(
                feed: FixtureDaoFeed(),
                keys: FixtureKeyLoader(),
                auth: auth,
                wallet: wallet,
                network: network,
                sync: FixtureDaoSyncState(walletId: seededTestWalletId),
                activityGuard: activityGuard
            )
        }
        #endif
        return makeDaoStack(
            sync: sync,
            send: send,
            keys: walletKeyStore,
            auth: auth,
            wallet: wallet,
            network: network,
            activityGuard: activityGuard
        ).service
    }

    /// The QR scanner, wherever it is presented from. `onScanned` is what
    /// decides where the address goes; the scanner itself knows nothing about
    /// the screen that raised it.
    func makeQrScannerViewModel(onScanned: @escaping (String) -> Void) -> QrScannerViewModel {
        QrScannerViewModel(
            scanner: AVFoundationQrScanner(),
            preferences: preferences,
            onScanned: onScanned
        )
    }

    /// The history feed for the stored wallet on the selected network, shared
    /// by the Activity list and Home's pull to refresh.
    private func makeActivityService() -> ActivityService? {
        guard let record = walletStore.load() else { return nil }
        let network = preferences.getSelectedNetwork()
        let address = network == .mainnet ? record.mainnetAddress : record.testnetAddress
        return ActivityService(
            feed: sync.activity,
            walletId: record.id,
            script: AddressUtils.shared.parseAddress(address: address),
            network: network,
            historyRecovery: sync.historyRecovery,
            ensureVerified: { [sync] in try await sync.ensureVerifiedCache() }
        )
    }

    /// Backs the activity list.
    ///
    /// Nil with no wallet stored, which the wallet shell cannot be reached
    /// without. The feed comes off `SyncService` rather than being built here:
    /// it shares that object's database, coordinator and sync engine, and a
    /// second one would open a second connection to the same file.
    ///
    /// `onRetry` re-broadcasts the failed transaction's ORIGINAL signed bytes
    /// through `SendPipeline.retryBroadcast`. It deliberately does not
    /// prefill a fresh send: a FAILED state is a heuristic, the original could
    /// still be alive in a remote mempool, and a retry that selected different
    /// inputs could pay the recipient twice.
    func makeActivityViewModel() -> ActivityViewModel? {
        guard let record = walletStore.load(), let service = makeActivityService() else { return nil }
        let walletId = record.id
        return ActivityViewModel(source: service, amountLocale: amountLocale, onRetry: { [send, errorJournal] hash in
            // The outcome goes back to the list, which raises an alert for a
            // retry that did not go out. A dismissed auth prompt is an answer,
            // not a failure, and stays silent as it does on the Send screen.
            await Self.retryOutcome(await send.retry(txHash: hash, walletId: walletId), journal: errorJournal)
        })
    }

    /// What a retry from Activity tells the list: nil when it went out or the
    /// user dismissed the prompt, else the message for the alert. A real
    /// failure is also journaled, as a retry from the Send screen is, so Node
    /// Status shows it whichever screen the retry came from.
    static func retryOutcome(_ result: Result<String, SendError>, journal: ErrorJournal?) -> String? {
        switch result {
        case .success:
            return nil
        case .failure(let error):
            if error.isCancellation { return nil }
            journal?.record(tag: "send", message: error.journalReason)
            return error.message
        }
    }

    /// Hands the sync layer this device's wallet list, if there is one.
    ///
    /// Called by `RootView` whenever it lands in, or stays in, the wallet
    /// phase (launch, onboarding finished, every reroute) and
    /// ``LaunchGate/maySync(pendingRestore:)`` says the wallet is really
    /// there. `SyncService.activate` ignores a repeat of the same list, so
    /// every one of those calls can fire freely. A list that cannot be read
    /// yet returns early here, and the next reroute asks again: nothing is
    /// cached, so a launch while the device is locked heals on the first
    /// reroute after unlock. A different active wallet in the list is a
    /// switch, and this is the one path that applies it.
    func activateSync() {
        guard case .loaded(let list, _) = walletStore.loadState() else { return }
        sync.activate(list: list)
        // Idempotent, and the second of the two call sites the watchdog's own
        // doc names. The scene-phase handler is the first; this one covers the
        // wallet arriving after the phase did, which is what onboarding does.
        sync.startWatchdog()
    }

    /// True only when the wallet on this device is the throwaway one
    /// ``seedWalletForTestingIfRequested(walletStore:)`` writes.
    ///
    /// The Send screen's debug drive hooks require it. `POCKETNODE_SKIP_ONBOARDING`
    /// on its own is not enough: the seed is a no-op when a wallet already
    /// exists, so the flag says nothing about whose wallet is open.
    var isSeededTestWallet: Bool {
        walletStore.load()?.id == Self.seededTestWalletId
    }

    /// The id ``seedWalletForTestingIfRequested(walletStore:)`` writes.
    static let seededTestWalletId = "ui-test-wallet"

    /// `POCKETNODE_SKIP_ONBOARDING` (below) seeds a metadata-only wallet with
    /// no PIN and no keys for the UI tests that drive the wallet shell. Those
    /// tests need the shell, not the PIN step onboarding would otherwise
    /// resume at, nor the restore flow a key-less wallet would get. The one
    /// place that hook is read; always false in release builds, which always
    /// enforce the PIN and the restore.
    private static var skipsOnboardingForTesting: Bool {
        #if DEBUG
        return ProcessInfo.processInfo.environment["POCKETNODE_SKIP_ONBOARDING"] == "1"
        #else
        return false
        #endif
    }

    /// `PocketNodeNetwork`'s `NodeStatusUITests` exercises the light client,
    /// not onboarding, and #515 put an onboarding gate in front of the wallet
    /// shell it drives. Rather than have that test type a wallet in, it sets
    /// `POCKETNODE_SKIP_ONBOARDING=1` and this writes a throwaway metadata
    /// record so the gate opens. No key material is created: nothing on the
    /// Node Status path reads a key, and minting one here would put a real
    /// Secure Enclave wallet on the simulator for a test that has no use for
    /// it. The addresses are the pinned pair from `WalletCreatorTests`, so
    /// what the shell renders is a real, well-formed address on both networks.
    /// Debug-only, and a no-op on every other launch.
    private static func seedWalletForTestingIfRequested(walletStore: WalletStore) {
        #if DEBUG
        guard Self.skipsOnboardingForTesting,
              !walletStore.hasWallet else { return }
        try? walletStore.save(
            WalletRecord(
                id: Self.seededTestWalletId,
                name: "UI Test Wallet",
                type: WalletCreator.typeMnemonic,
                derivationPath: WalletCreator.derivationPath,
                mainnetAddress: "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqhp5jft",
                testnetAddress: "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqgedakp7g0hm0cdlq298xuyqpvl4ja0cfqenlarn",
                mnemonicBackedUp: false,
                createdAt: 0
            )
        )
        #endif
    }

    /// The id ``seedSecondWalletForTestingIfRequested(walletStore:)`` adds.
    static let seededSecondTestWalletId = "ui-test-wallet-2"

    /// `POCKETNODE_SEED_SECOND_WALLET=1` adds a second metadata-only wallet
    /// beside the seeded one, so a simulator run can watch two wallets
    /// registered with the light client and the poll's progress fan-out. The
    /// addresses are a pinned pair for a real testnet lock (the one the shared
    /// light-client fixtures use), different from the seeded wallet's.
    ///
    /// Debug-only, and only beside the throwaway seeded wallet: it does
    /// nothing unless the list is exactly ``seededTestWalletId``, so it can
    /// never sit beside a wallet with real keys. Written through
    /// `WalletStore.mutate` (a save of a new id would replace the seeded
    /// wallet). It stays on the simulator until a reset deletes `wallet.json`.
    private static func seedSecondWalletForTestingIfRequested(walletStore: WalletStore) {
        #if DEBUG
        guard ProcessInfo.processInfo.environment["POCKETNODE_SEED_SECOND_WALLET"] == "1",
              case .loaded(let list, isReadOnly: false) = walletStore.loadState(),
              list.records.map(\.id) == [Self.seededTestWalletId] else { return }
        try? walletStore.mutate { list in
            list.records.append(
                WalletRecord(
                    id: Self.seededSecondTestWalletId,
                    name: "UI Test Wallet 2",
                    type: WalletCreator.typeMnemonic,
                    derivationPath: WalletCreator.derivationPath,
                    mainnetAddress: "ckb1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgktddf2",
                    testnetAddress: "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgcexzrj",
                    mnemonicBackedUp: false,
                    createdAt: 0
                )
            )
        }
        #endif
    }

    /// `POCKETNODE_ACTIVE_WALLET=<id>` makes that wallet active before
    /// anything reads the list, the debug stand-in for a wallet switch until
    /// there is a screen for it. The launch's activation then takes the one
    /// swap path in `SyncService.activate(list:)`. Debug-only, and only over
    /// the two seeded wallets: it does nothing when any other wallet is in the
    /// list.
    private static func switchActiveWalletForTestingIfRequested(walletStore: WalletStore) {
        #if DEBUG
        guard let id = ProcessInfo.processInfo.environment["POCKETNODE_ACTIVE_WALLET"],
              case .loaded(let list, isReadOnly: false) = walletStore.loadState(),
              list.activeWalletId != id,
              Set(list.records.map(\.id)).isSubset(of: [Self.seededTestWalletId, Self.seededSecondTestWalletId])
        else { return }
        try? walletStore.setActive(id, now: Int64(Date().timeIntervalSince1970 * 1000))
        #endif
    }

    /// `NetworkPreferences.getSelectedNetwork()` defaults to
    /// `BetaDefaults.defaultNetwork` (testnet for the community beta), but the `PocketNodeNetwork`
    /// acceptance test (`NodeStatusUITests`) needs testnet, which is what it
    /// exercised back when the network was hardcoded in `LightClientService`.
    /// Rather than special-case the production default, that UI test passes
    /// `POCKETNODE_NETWORK=testnet` in `app.launchEnvironment`; this reads it
    /// and seeds the preference before anything else touches it. A no-op on
    /// every other launch, since the variable is never set outside that test.
    private static func applyNetworkOverrideForTestingIfPresent(preferences: NetworkPreferences) {
        #if DEBUG
        switch ProcessInfo.processInfo.environment["POCKETNODE_NETWORK"] {
        case "testnet": preferences.setSelectedNetwork(network: .testnet)
        case "mainnet": preferences.setSelectedNetwork(network: .mainnet)
        default: break
        }
        #endif
    }

    /// Empties the address book, every wallet's contacts included, before a UI
    /// run. Contacts outlive a wallet reset on purpose (see ``contacts``), and
    /// a test that imports the same key again would otherwise meet the contact
    /// the last run added. Debug-only and a no-op without
    /// `POCKETNODE_RESET_CONTACTS`.
    private static func resetContactsForTestingIfRequested(sync: SyncService) {
        #if DEBUG
        guard ProcessInfo.processInfo.environment["POCKETNODE_RESET_CONTACTS"] == "1" else { return }
        Task { await sync.removeAllContactsForTesting() }
        #endif
    }

    /// `OnboardingUITests` drives the real onboarding flow, which
    /// `POCKETNODE_SKIP_ONBOARDING` cannot help with, that flag only opens the
    /// gate in front of an already-seeded wallet. Onboarding itself needs a
    /// device with no wallet, no PIN and no install marker, on every launch, not
    /// only the first one a simulator ever sees. This is the reset: it runs
    /// before anything else in `init()` touches the Keychain or `UserDefaults`,
    /// so `InstallMarker`'s own reinstall wipe (below) finds nothing left to do.
    ///
    /// Debug-only, and a no-op on every other launch since the variable is
    /// never set outside this one UI test target.
    private static func resetStateForTestingIfRequested() {
        #if DEBUG
        guard ProcessInfo.processInfo.environment["POCKETNODE_RESET_STATE"] == "1" else { return }
        try? KeychainStore().deleteAll()
        let wrappers = SecureEnclaveKeyWrapperProvider()
        try? wrappers.wrapper(forTag: wrappers.namespace.legacyTag).deleteKey()
        for tag in (try? wrappers.storedTags()) ?? [] where wrappers.namespace.owns(tag) {
            try? wrappers.wrapper(forTag: tag).deleteKey()
        }
        try? KeychainStore(service: KeychainPinStore.defaultService).deleteAll()
        try? WalletStore().delete()
        InstallMarker().clearForTesting()
        resetPreferencesForTesting(UserDefaultsPreferences())
        AppDirectories.removeOfflineDataForTesting()
        #endif
    }

    #if DEBUG
    /// The saved settings a fresh device would not have.
    static func resetPreferencesForTesting(_ preferences: UserDefaultsPreferences) {
        // A fresh device has not been asked about wallet notifications.
        preferences.resetEventNotifications()
        preferences.clearPendingNetwork()
        // Each wallet's sync mode and flags, on both networks: the seeded
        // wallet's id is the same in every run.
        preferences.clearAllWalletSettings()
    }
    #endif
}
