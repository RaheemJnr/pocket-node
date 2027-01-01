import Foundation

/// Which sections and rows Settings shows, in order, from what the screen was
/// given. Android's Settings hub groups (`SettingsScreen.kt`: Security, Wallet
/// manager and Address book, then Sync & network, Privacy & services, then
/// Help & about) laid out as one iOS list. A section with no rows is left out.
///
/// Language opens the app's page in the Settings app, where iOS owns the choice.
///
/// Not here on purpose: Appearance (iOS follows the system setting), Sync
/// strategy, Remove PIN (the iOS app PIN is mandatory; Change PIN is offered
/// and the lock screen's Forgot PIN is the way out), Update checks (the App
/// Store updates the app).
struct SettingsLayout {
    enum Section: String, Hashable {
        case security
        case wallet
        case syncNetwork
        case privacyServices
        case notifications
        case helpAbout
    }

    enum Row: String, Hashable {
        case securityChecklist
        case changePin
        case backUp
        case biometrics
        case wallets
        case addressBook
        case restoreHint
        case syncOptions
        case network
        case nodeStatus
        case fiatPrice
        case notifications
        case helpFaq
        case language
        case version
        case openSource
        case privacyPolicy
    }

    struct Input: Equatable {
        /// The Security Setup row. Nil-closure style of the other rows: only
        /// shown where a screen can be opened.
        var hasSecurityChecklist = false
        /// Change PIN. Shown only while a PIN is stored: with none there is
        /// nothing to change.
        var hasChangePin = false
        var showsBackUp = true
        var canPromptBiometrics = false
        var hasWallets = false
        var hasAddressBook = false
        var hasSyncOptions = false
        var hasNetworkSwitch = false
        var hasNodeStatus = false
        var hasFiatPrice = false
        var hasNotifications = false
        var hasFaq = false
    }

    struct Entry: Identifiable, Equatable {
        let section: Section
        let rows: [Row]
        var id: Section { section }
    }

    let sections: [Entry]

    init(_ input: Input) {
        var all: [(Section, [Row])] = []
        all.append((.security, [
            input.hasSecurityChecklist ? .securityChecklist : nil,
            input.hasChangePin ? .changePin : nil,
            input.showsBackUp ? .backUp : nil,
            input.canPromptBiometrics ? .biometrics : nil,
        ].compactMap { $0 }))
        all.append((.wallet, [
            input.hasWallets ? .wallets : nil,
            input.hasAddressBook ? .addressBook : nil,
            .restoreHint,
        ].compactMap { $0 }))
        all.append((.syncNetwork, [
            input.hasSyncOptions ? .syncOptions : nil,
            input.hasNetworkSwitch ? .network : nil,
            input.hasNodeStatus ? .nodeStatus : nil,
        ].compactMap { $0 }))
        all.append((.privacyServices, input.hasFiatPrice ? [.fiatPrice] : []))
        all.append((.notifications, input.hasNotifications ? [.notifications] : []))
        all.append((.helpAbout, [
            input.hasFaq ? .helpFaq : nil,
            .language,
            .version,
            .openSource,
            .privacyPolicy,
        ].compactMap { $0 }))
        sections = all.filter { !$0.1.isEmpty }.map { Entry(section: $0.0, rows: $0.1) }
    }

    var sectionOrder: [Section] { sections.map(\.section) }

    func rows(in section: Section) -> [Row] {
        sections.first { $0.section == section }?.rows ?? []
    }

    func contains(_ section: Section) -> Bool {
        sections.contains { $0.section == section }
    }

    /// Whether Sync options is offered: only with a sync layer to apply a
    /// choice to, and never while a restore hint's start is being applied,
    /// which Home guards the same way.
    static func offersSyncOptions(showsSync: Bool, isApplyingRestoreHint: Bool) -> Bool {
        showsSync && !isApplyingRestoreHint
    }

    /// The page each link row opens.
    static func url(for row: Row) -> URL? {
        switch row {
        case .openSource: return SettingsLinks.openSource
        case .privacyPolicy: return SettingsLinks.privacyPolicy
        default: return nil
        }
    }
}
