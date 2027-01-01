@preconcurrency import PocketNodeCore
import XCTest
@testable import PocketNode

/// Settings' sections and rows, the version label, the two web pages and the
/// Node Status network name. The view draws what `SettingsLayout` lists, so
/// these pin the screen's shape without a simulator.
@MainActor
final class SettingsLayoutTests: XCTestCase {

    private func full() -> SettingsLayout.Input {
        SettingsLayout.Input(
            hasSecurityChecklist: true,
            hasChangePin: true,
            showsBackUp: true,
            canPromptBiometrics: true,
            hasWallets: true,
            hasAddressBook: true,
            hasSyncOptions: true,
            hasNetworkSwitch: true,
            hasNodeStatus: true,
            hasFiatPrice: true,
            hasNotifications: true,
            hasFaq: true
        )
    }

    func testEverySectionInAndroidsOrder() {
        let layout = SettingsLayout(full())
        XCTAssertEqual(layout.sectionOrder, [.security, .wallet, .syncNetwork, .privacyServices, .notifications, .helpAbout])
        XCTAssertEqual(layout.rows(in: .security), [.securityChecklist, .changePin, .backUp, .biometrics])
        XCTAssertEqual(layout.rows(in: .wallet), [.wallets, .addressBook, .restoreHint])
        XCTAssertEqual(layout.rows(in: .syncNetwork), [.syncOptions, .network, .nodeStatus])
        XCTAssertEqual(layout.rows(in: .privacyServices), [.fiatPrice])
        XCTAssertEqual(layout.rows(in: .notifications), [.notifications])
        XCTAssertEqual(layout.rows(in: .helpAbout), [.helpFaq, .language, .version, .openSource, .privacyPolicy])
    }

    func testRowsFollowWhatTheScreenWasGiven() {
        var input = full()
        input.showsBackUp = false
        input.hasSyncOptions = false
        input.hasAddressBook = false
        let layout = SettingsLayout(input)
        XCTAssertEqual(layout.rows(in: .security), [.securityChecklist, .changePin, .biometrics], "an account has no phrase of its own to back up")
        XCTAssertEqual(layout.rows(in: .wallet), [.wallets, .restoreHint])
        XCTAssertEqual(layout.rows(in: .syncNetwork), [.network, .nodeStatus], "no sync layer, no sync options")
    }

    func testAnEmptySectionIsLeftOut() {
        let layout = SettingsLayout(SettingsLayout.Input(showsBackUp: false))
        XCTAssertFalse(layout.contains(.security), "no backup and no sensor leaves nothing to secure here")
        XCTAssertFalse(layout.contains(.syncNetwork))
        XCTAssertFalse(layout.contains(.privacyServices))
        XCTAssertFalse(layout.contains(.notifications))
        XCTAssertEqual(layout.sectionOrder, [.wallet, .helpAbout], "the restore hint and Help & about are always there")
    }

    func testChangePinIsOnlyOfferedWhereAScreenCanOpenIt() {
        var input = full()
        input.hasChangePin = false
        XCTAssertEqual(
            SettingsLayout(input).rows(in: .security), [.securityChecklist, .backUp, .biometrics],
            "no stored PIN, nothing to change"
        )
        input.hasSecurityChecklist = false
        XCTAssertEqual(SettingsLayout(input).rows(in: .security), [.backUp, .biometrics])
    }

    func testNoRowForWhatIOSDoesNotOffer() {
        let names = Set(SettingsLayout(full()).sections.flatMap(\.rows).map(\.rawValue))
        for absent in ["theme", "appearance", "syncStrategy", "removePin", "updateChecks", "checkForUpdates"] {
            XCTAssertFalse(names.contains(absent), absent)
        }
    }

    // MARK: - Links

    func testTheLinksAreAndroidsExactly() {
        XCTAssertEqual(SettingsLinks.openSource.absoluteString, "https://github.com/RaheemJnr/pocket-node/")
        XCTAssertEqual(SettingsLinks.privacyPolicy.absoluteString, "https://pocket-node.com/privacy")
        XCTAssertEqual(SettingsLayout.url(for: .openSource), SettingsLinks.openSource)
        XCTAssertEqual(SettingsLayout.url(for: .privacyPolicy), SettingsLinks.privacyPolicy)
        XCTAssertNil(SettingsLayout.url(for: .version))
    }

    /// Read from Android's `SettingsScreen.kt`, so a change on either side
    /// that the other did not make fails here.
    func testTheLinksMatchTheAndroidSource() throws {
        let androidRoot = SourceFiles.appRoot
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent("android", isDirectory: true)
        // Only a checkout without Android skips. With it, a moved or renamed
        // SettingsScreen.kt must fail rather than quietly skip the check.
        guard FileManager.default.fileExists(atPath: androidRoot.path) else {
            throw XCTSkip("no android/ directory beside this checkout")
        }
        let android = androidRoot
            .appendingPathComponent("app/src/main/java/com/rjnr/pocketnode/ui/screens/settings/SettingsScreen.kt")
        let text = try XCTUnwrap(
            try? String(contentsOf: android, encoding: .utf8),
            "android/ exists but SettingsScreen.kt was not found at \(android.path)"
        )
        func constant(_ name: String) -> String? {
            let pattern = try! NSRegularExpression(pattern: "const val \(name) = \"([^\"]+)\"")
            let ns = text as NSString
            guard let match = pattern.firstMatch(in: text, range: NSRange(location: 0, length: ns.length)) else { return nil }
            return ns.substring(with: match.range(at: 1))
        }
        XCTAssertEqual(constant("GITHUB_URL"), SettingsLinks.openSource.absoluteString)
        XCTAssertEqual(constant("PRIVACY_URL"), SettingsLinks.privacyPolicy.absoluteString)
    }

    // MARK: - Version

    func testTheVersionIsShortVersionThenBuild() {
        XCTAssertEqual(AppVersion.label(["CFBundleShortVersionString": "0.1.0", "CFBundleVersion": "1"]), "0.1.0 (1)")
        XCTAssertEqual(AppVersion.label(["CFBundleShortVersionString": "1.2.3"]), "1.2.3")
        XCTAssertEqual(AppVersion.label(["CFBundleShortVersionString": "", "CFBundleVersion": "7"]), "7")
        XCTAssertEqual(AppVersion.label(nil), "-")
    }

    func testTheBuiltAppHasAVersion() {
        let label = AppVersion.current
        XCTAssertNotEqual(label, "-")
        XCTAssertNotNil(label.range(of: #"^\d+(\.\d+)* \(\d+\)$"#, options: .regularExpression), label)
    }

    // MARK: - Node Status (the network row used to say Testnet on every network)

    /// English, as the test host runs.
    func testNodeStatusNamesTheNodesNetwork() {
        XCTAssertEqual(NodeStatusCopy.network(.mainnet), "CKB Mainnet")
        XCTAssertEqual(NodeStatusCopy.network(.testnet), "CKB Testnet")
    }

    // MARK: - Sync options

    func testSyncOptionsNeedASyncLayerAndNoRestoreApplyInFlight() {
        XCTAssertTrue(SettingsLayout.offersSyncOptions(showsSync: true, isApplyingRestoreHint: false))
        XCTAssertFalse(SettingsLayout.offersSyncOptions(showsSync: true, isApplyingRestoreHint: true), "Home disables its choices mid-apply")
        XCTAssertFalse(SettingsLayout.offersSyncOptions(showsSync: false, isApplyingRestoreHint: false))
        XCTAssertFalse(SettingsLayout.offersSyncOptions(showsSync: false, isApplyingRestoreHint: true))
    }

    /// RootView decides the row through `offersSyncOptions` and checks the
    /// flag again at the tap.
    func testRootViewGuardsSyncOptionsWithTheApplyFlag() throws {
        let source = try String(contentsOf: SourceFiles.app("Navigation/RootView.swift"), encoding: .utf8)
        XCTAssertTrue(source.contains("isApplyingRestoreHint: home.isApplyingRestoreHint"))
        XCTAssertTrue(source.contains("guard !home.isApplyingRestoreHint else { return }"))
    }

    /// The row reads the network the node was opened on, never a fixed one.
    /// `SettingsUITests` checks the same on a mainnet launch.
    func testNodeStatusReadsTheRunningNetwork() throws {
        let source = try String(contentsOf: SourceFiles.app("Screens/NodeStatus/NodeStatusView.swift"), encoding: .utf8)
        XCTAssertTrue(source.contains("NodeStatusCopy.network(container.sync.network)"))
        XCTAssertNil(source.range(of: #"NodeStatusCopy\.network\(\.(mainnet|testnet)\)"#, options: .regularExpression))
    }
}
