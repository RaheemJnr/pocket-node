@preconcurrency import PocketNodeCore
import SwiftUI

/// The settings list, in Android's order (`SettingsLayout`): Security (reach
/// the backup flow from somewhere permanent, and turn biometric unlock on or
/// off), Wallet (wallets, address book, "Export restore hint" #559), Sync &
/// network (the Home sync sheet and Node Status), Notifications, and Help &
/// about (the FAQ, version, source code and privacy policy, opened in-app).
///
/// The backup row leads to the same `BackupView` as the Home banner, and that
/// screen runs its own re-auth gate (`isOnboarding: false`), so nothing here
/// has to guard it.
struct SettingsView: View {
    let auth: AuthService
    /// The restore hint export (#559). Owned by `AppContainer`, not by this
    /// view, so a sealed file waiting for the save sheet survives the screen
    /// being torn down and rebuilt (a lock replaces the wallet stack).
    let restoreHint: RestoreHintExportViewModel
    let onBackUp: () -> Void
    /// Opens Security Setup. Nil hides the row.
    var onSecurityChecklist: (() -> Void)?
    /// Opens Change PIN. Nil hides the row.
    var onChangePin: (() -> Void)?
    /// False for an account, whose recovery phrase is its parent's: the
    /// SettingsCopy.backUpWallet row is hidden.
    var showsBackUp = true
    /// Opens the Wallets screen. Nil hides the row.
    var onWallets: (() -> Void)?
    /// Opens the address book. Nil hides the row.
    var onAddressBook: (() -> Void)?
    /// The Notifications section's model. Nil hides the section.
    var notifications: SettingsNotificationsModel?
    /// The fiat price switch's model. Nil hides the Privacy & services section.
    var fiatPrice: FiatPriceModel?

    #if DEBUG
    /// The debug-only "Add test wallet" row's action, set only when
    /// `POCKETNODE_ALLOW_ADD_WALLET=1`. Nil hides the row. There is no
    /// release entry point for adding a wallet yet.
    var debugAddWallet: (@MainActor () async -> String)?
    @State private var debugAddWalletResult: String?
    @State private var isAddingDebugWallet = false
    /// The debug "Store unlisted keys" row's action: puts a key envelope on
    /// the phone with no record, so the Wallets screen has a found row.
    var debugStoreUnlistedKeys: (@MainActor () async -> String)?
    @State private var debugUnlistedResult: String?
    @State private var showsBackgroundSpikeLog = false
    #endif

    @Environment(\.scenePhase) private var scenePhase

    /// What the biometric switch shows. A copy of the stored setting rather
    /// than a read of it on every draw: a refused change (a wrong PIN, a
    /// cancel) must leave the switch where it was, and a change needs a PIN
    /// prompt before it is made.
    @State private var biometricsOn = false

    /// Opens the Home sync mode sheet. Nil hides the row.
    var onSyncOptions: (() -> Void)?
    /// The chosen sync mode's name, shown as the Sync options row's value.
    var syncModeLabel: String?
    /// The network switch's model. Nil hides the Network row.
    var networkSwitch: NetworkSwitchModel?
    /// The network switch's confirmation or refusal, while it is up.
    @State private var networkAlert: NetworkSwitchAlert?
    /// A refusal that came after the confirmation. Its own alert: one set on
    /// ``networkAlert`` while that dialog is going away is lost with it.
    @State private var networkRefusal: NetworkSwitchAlert?
    /// Opens Node Status. Nil hides the row.
    var onNodeStatus: (() -> Void)?
    /// Opens the FAQ. Nil hides the row.
    var onFaq: (() -> Void)?

    /// The page the in-app Safari view is showing, if any.
    @State private var openPage: ExternalPage?

    private var layout: SettingsLayout {
        SettingsLayout(SettingsLayout.Input(
            hasSecurityChecklist: onSecurityChecklist != nil,
            hasChangePin: onChangePin != nil && auth.pin.pinPresence == .present,
            showsBackUp: showsBackUp,
            canPromptBiometrics: auth.biometricAvailability.canPrompt,
            hasWallets: onWallets != nil,
            hasAddressBook: onAddressBook != nil,
            hasSyncOptions: onSyncOptions != nil,
            hasNetworkSwitch: networkSwitch != nil,
            hasNodeStatus: onNodeStatus != nil,
            hasFiatPrice: fiatPrice != nil,
            hasNotifications: notifications != nil,
            hasFaq: onFaq != nil
        ))
    }

    var body: some View {
        List {
            ForEach(layout.sections) { entry in
                section(entry.section, rows: entry.rows)
            }

            #if DEBUG
            Section {
                Button {
                    showsBackgroundSpikeLog = true
                } label: {
                    Label { Text(verbatim: "Background spike log") } icon: { Image(systemName: "doc.text.magnifyingglass") }
                }
                .accessibilityIdentifier("settings.debugBgSpikeLog")
            } header: {
                Text(verbatim: "Debug: background")
            }

            if let debugAddWallet {
                Section {
                    Button {
                        isAddingDebugWallet = true
                        Task {
                            debugAddWalletResult = await debugAddWallet()
                            isAddingDebugWallet = false
                        }
                    } label: {
                        Label { Text(verbatim: "Add test wallet") } icon: { Image(systemName: "plus.circle") }
                    }
                    .disabled(isAddingDebugWallet)
                    .accessibilityIdentifier("settings.debugAddWallet")

                    if let debugAddWalletResult {
                        Text(debugAddWalletResult)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                            .accessibilityIdentifier("settings.debugAddWalletResult")
                    }

                    if let debugStoreUnlistedKeys {
                        Button {
                            Task { debugUnlistedResult = await debugStoreUnlistedKeys() }
                        } label: {
                            Label { Text(verbatim: "Store unlisted keys") } icon: { Image(systemName: "key") }
                        }
                        .accessibilityIdentifier("settings.debugStoreUnlistedKeys")

                        if let debugUnlistedResult {
                            Text(debugUnlistedResult)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                                .accessibilityIdentifier("settings.debugStoreUnlistedKeysResult")
                        }
                    }
                } header: {
                    Text(verbatim: "Debug")
                }
            }
            #endif
        }
        .navigationTitle(SettingsCopy.title)
        .navigationBarTitleDisplayMode(.inline)
        // See `HomeView`: without this the identifier would be pushed down
        // onto every row, replacing `settings.backup` / `settings.biometrics`.
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("settings.root")
        // The iOS 17 overload with `onCancellation`: cancelling the document
        // picker does not call `onCompletion` at all, it calls this, and
        // without it the sealed file would stay pending for the launch.
        .fileExporter(
            isPresented: saverBinding,
            document: restoreHint.pendingDocument,
            contentTypes: [.json],
            defaultFilename: restoreHint.pendingDocument?.fileName,
            onCompletion: { result in
                switch result {
                case .success: restoreHint.saveSucceeded()
                case .failure: restoreHint.saveDidNotComplete()
                }
            },
            onCancellation: {
                restoreHint.saveDidNotComplete()
            }
        )
        // Drops a file sealed for a wallet that is no longer this device's,
        // and a "saved" line left over from an earlier visit.
        .onAppear { restoreHint.screenAppeared() }
        .task { await notifications?.refresh() }
        .onAppear { biometricsOn = auth.isBiometricEnabled }
        .alert(
            networkAlert?.title ?? "",
            isPresented: Binding(get: { networkAlert != nil }, set: { if !$0 { networkAlert = nil } }),
            presenting: networkAlert
        ) { alert in
            switch alert {
            case .confirm:
                Button(NetworkSwitchCopy.confirmButton) {
                    Task {
                        guard let networkSwitch, let refusal = await networkSwitch.confirm() else { return }
                        networkRefusal = .refused(refusal, running: networkSwitch.running)
                    }
                }
                .accessibilityIdentifier("networkSwitch.confirm")
                Button(CommonCopy.cancel, role: .cancel) {}
            case .refused:
                Button(CommonCopy.ok, role: .cancel) {}
            }
        } message: { alert in
            Text(alert.message)
        }
        .background {
            Color.clear.alert(
                networkRefusal?.title ?? "",
                isPresented: Binding(get: { networkRefusal != nil }, set: { if !$0 { networkRefusal = nil } }),
                presenting: networkRefusal
            ) { _ in
                Button(CommonCopy.ok, role: .cancel) {}
            } message: { alert in
                Text(alert.message)
            }
        }
        .sheet(item: $openPage) { page in
            SafariView(url: page.url)
                .ignoresSafeArea()
                .accessibilityIdentifier("settings.safari")
        }
        #if DEBUG
        .sheet(isPresented: $showsBackgroundSpikeLog) { BackgroundSpikeLogView() }
        #endif
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { restoreHint.onBackgrounded() }
            if phase == .active { Task { await notifications?.refresh() } }
        }
    }

    /// Wallet notifications: the toggle as saved, why they may not arrive, and
    /// a short explainer.
    private func notificationsSection(_ model: SettingsNotificationsModel) -> some View {
        Section {
            Toggle(NotificationsCopy.toggleTitle, isOn: Binding(
                get: { model.isOn },
                set: { on in Task { await model.setOn(on) } }
            ))
            .disabled(model.isWorking)
            .accessibilityIdentifier("settings.notifications")

            ForEach(model.lines, id: \.self) { line in
                Text(line.text)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("settings.notifications.status")
            }

            if model.systemIsOff {
                Button(NotificationsCopy.openSettings) { model.openSystemSettings() }
                    .accessibilityIdentifier("settings.notifications.openSettings")
            }

            if model.isOn {
                Text(NotificationsCopy.coverage)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("settings.notifications.coverage")
            }

            DisclosureGroup(NotificationsCopy.helpTitle) {
                VStack(alignment: .leading, spacing: 8) {
                    Text(NotificationsCopy.helpBody)
                    Text(NotificationsCopy.helpLate)
                    Text(NotificationsCopy.helpOlderCoin)
                }
                .font(.footnote)
                .foregroundStyle(.secondary)
            }
            .accessibilityIdentifier("settings.notifications.help")
        } header: {
            Text(NotificationsCopy.sectionTitle)
        } footer: {
            Text(NotificationsCopy.footer)
        }
    }

    @ViewBuilder
    private func section(_ section: SettingsLayout.Section, rows: [SettingsLayout.Row]) -> some View {
        switch section {
        case .security:
            Section {
                ForEach(rows, id: \.self) { row($0) }
            } header: {
                Text(SettingsCopy.sectionSecurity)
            } footer: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(SettingsCopy.securityFooter)
                    Text(SettingsCopy.securityPinFooter)
                    Text(SettingsCopy.passcodeRemovalWarning)
                        .accessibilityIdentifier("settings.passcodeWarning")
                }
            }
        case .wallet:
            // Android's Settings > Wallet "Export restore hint" row and its
            // explainer sit under the wallet and address book rows.
            Section {
                ForEach(rows, id: \.self) { row($0) }
                if let message = restoreHint.message {
                    Text(message)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("settings.restoreHintMessage")
                }
            } header: {
                Text(SettingsCopy.sectionWallet)
            } footer: {
                Text(RestoreHintCopy.exportExplainer)
            }
        case .syncNetwork:
            Section {
                ForEach(rows, id: \.self) { row($0) }
            } header: {
                Text(SettingsCopy.sectionSyncNetwork)
            }
        case .privacyServices:
            Section {
                ForEach(rows, id: \.self) { row($0) }
            } header: {
                Text(SettingsCopy.sectionPrivacyServices)
            } footer: {
                VStack(alignment: .leading, spacing: 4) {
                    Text(SettingsCopy.fiatPriceFooter)
                    Text(SettingsCopy.networkServicesNote)
                }
            }
        case .notifications:
            if let notifications {
                notificationsSection(notifications)
            }
        case .helpAbout:
            Section {
                ForEach(rows, id: \.self) { row($0) }
            } header: {
                Text(SettingsCopy.sectionHelpAbout)
            }
        }
    }

    @ViewBuilder
    private func row(_ row: SettingsLayout.Row) -> some View {
        switch row {
        case .securityChecklist:
            if let onSecurityChecklist {
                navigationRow(SecurityCopy.title, systemImage: "checklist", action: onSecurityChecklist)
                    .accessibilityIdentifier("settings.securityChecklist")
            }
        case .changePin:
            if let onChangePin {
                navigationRow(SettingsCopy.changePin, systemImage: "lock.rotation", action: onChangePin)
                    .accessibilityIdentifier("settings.changePin")
            }
        case .backUp:
            navigationRow(SettingsCopy.backUpWallet, systemImage: "doc.text", action: onBackUp)
                .accessibilityIdentifier("settings.backup")
        case .biometrics:
            // Only when the sensor can actually be prompted: an unenrolled
            // or locked-out device would fail every attempt, and a toggle
            // that cannot do anything is worse than no toggle.
            VStack(alignment: .leading, spacing: 4) {
                Toggle(isOn: biometricBinding) {
                    Label(
                        SettingsCopy.unlockAppWith(auth.biometricAvailability.displayName),
                        systemImage: auth.biometricAvailability.symbolName
                    )
                }
                .accessibilityIdentifier("settings.biometrics")
                Text(SettingsCopy.biometricKeyFooter(auth.biometricAvailability.displayName))
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .accessibilityIdentifier("settings.biometrics.footer")
                if let message = auth.biometricSwitchMessage {
                    Text(message)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("settings.biometrics.message")
                }
            }
        case .wallets:
            if let onWallets {
                navigationRow(
                    WalletsCopy.settingsRowTitle,
                    subtitle: WalletsCopy.settingsRowSubtitle,
                    systemImage: "wallet.bifold",
                    action: onWallets
                )
                .accessibilityIdentifier("settings.wallets")
            }
        case .addressBook:
            if let onAddressBook {
                navigationRow(
                    ContactsCopy.settingsRowTitle,
                    subtitle: ContactsCopy.settingsRowSubtitle,
                    systemImage: "person.2",
                    action: onAddressBook
                )
                .accessibilityIdentifier("settings.addressBook")
            }
        case .restoreHint:
            Button {
                Task { await restoreHint.export() }
            } label: {
                HStack {
                    Label(RestoreHintCopy.exportTitle, systemImage: "square.and.arrow.up")
                    Spacer(minLength: 0)
                    if restoreHint.isExporting {
                        ProgressView()
                    }
                }
            }
            .disabled(restoreHint.isExporting)
            .accessibilityIdentifier("settings.restoreHint")
        case .syncOptions:
            if let onSyncOptions {
                navigationRow(
                    SettingsCopy.syncOptions,
                    value: syncModeLabel,
                    systemImage: "arrow.triangle.2.circlepath",
                    action: onSyncOptions
                )
                .accessibilityIdentifier("settings.syncOptions")
            }
        case .network:
            if let networkSwitch {
                navigationRow(
                    NodeStatusCopy.rowNetwork,
                    value: NetworkNames.title(networkSwitch.running.name),
                    systemImage: "network"
                ) {
                    Task {
                        if let alert = await networkSwitch.tapped() { networkAlert = alert }
                    }
                }
                .accessibilityIdentifier("settings.network")
            }
        case .nodeStatus:
            if let onNodeStatus {
                navigationRow(NodeStatusCopy.title, systemImage: "antenna.radiowaves.left.and.right", action: onNodeStatus)
                    .accessibilityIdentifier("settings.nodeStatus")
            }
        case .fiatPrice:
            if let fiatPrice {
                Toggle(isOn: Binding(
                    get: { fiatPrice.isEnabled },
                    set: { fiatPrice.setEnabled($0) }
                )) {
                    Label(SettingsCopy.fiatPrice, systemImage: "dollarsign.circle")
                }
                .accessibilityIdentifier("settings.fiatPrice")
            }
        case .notifications:
            // Drawn by `notificationsSection`, which owns its whole section.
            EmptyView()
        case .helpFaq:
            if let onFaq {
                navigationRow(FaqCopy.settingsRow, systemImage: "questionmark.circle", action: onFaq)
                    .accessibilityIdentifier("settings.faq")
            }
        case .language:
            SettingsLanguageRow()
        case .version:
            LabeledContent {
                Text(AppVersion.current)
                    .font(.body.monospacedDigit())
                    .machineText()
            } label: {
                Label(SettingsCopy.version, systemImage: "info.circle")
            }
            .accessibilityIdentifier("settings.version")
        case .openSource:
            linkRow(SettingsCopy.openSource, badge: SettingsCopy.sourceHost, systemImage: "chevron.left.forwardslash.chevron.right", row: row)
                .accessibilityIdentifier("settings.openSource")
        case .privacyPolicy:
            linkRow(SettingsCopy.privacyPolicy, systemImage: "hand.raised", row: row)
                .accessibilityIdentifier("settings.privacyPolicy")
        }
    }

    /// A row that pushes a screen or opens a sheet: a title, an optional
    /// subtitle or value, and a chevron.
    private func navigationRow(
        _ title: String,
        subtitle: String? = nil,
        value: String? = nil,
        systemImage: String,
        action: @escaping () -> Void
    ) -> some View {
        Button(action: action) {
            HStack {
                VStack(alignment: .leading, spacing: 2) {
                    Label(title, systemImage: systemImage)
                    if let subtitle {
                        Text(subtitle)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
                Spacer(minLength: 0)
                if let value {
                    // Wraps rather than truncates: a long translation of
                    // the title and the value (Russian) share the line.
                    Text(value)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.trailing)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Image(systemName: "chevron.right")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
    }

    /// A row that opens a web page in the in-app Safari view.
    private func linkRow(_ title: String, badge: String? = nil, systemImage: String, row: SettingsLayout.Row) -> some View {
        Button {
            if let url = SettingsLayout.url(for: row) { openPage = ExternalPage(url: url) }
        } label: {
            HStack {
                Label(title, systemImage: systemImage)
                Spacer(minLength: 0)
                if let badge {
                    Text(badge)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                Image(systemName: "arrow.up.right")
                    .font(.footnote)
                    .foregroundStyle(.secondary)
            }
        }
    }

    /// Up while a sealed file is waiting. The setter does nothing on purpose:
    /// the completion and cancellation callbacks above are what end a save,
    /// and a sheet torn down with the screen (a lock) calls neither, which
    /// must leave the file waiting so the sheet comes back with the screen.
    private var saverBinding: Binding<Bool> {
        Binding(
            get: { restoreHint.isPresentingSaver },
            set: { _ in }
        )
    }

    /// Turning it on or off asks for the PIN (or the face, when it is already
    /// on) first, through `AuthService`, and the switch follows whatever the
    /// stored setting is afterwards. So a refusal leaves it where it was, and
    /// the session's view of biometrics and the stored setting cannot drift.
    private var biometricBinding: Binding<Bool> {
        Binding(
            get: { biometricsOn },
            set: { wanted in
                Task {
                    await auth.setBiometricsEnabled(wanted)
                    biometricsOn = auth.isBiometricEnabled
                }
            }
        )
    }
}
