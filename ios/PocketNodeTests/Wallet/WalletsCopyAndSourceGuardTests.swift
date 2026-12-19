import XCTest

@testable import PocketNode

/// The Wallets screens' words (exact, and free of em dashes) and the source
/// guards that keep their rules from being undone by a quiet edit.
@MainActor
final class WalletsCopyAndSourceGuardTests: XCTestCase {
    // MARK: - Copy

    func testTheExactStrings() {
        XCTAssertEqual(WalletsCopy.settingsRowTitle, "Wallets")
        XCTAssertEqual(WalletsCopy.settingsRowSubtitle, "Manage wallets and accounts")
        XCTAssertEqual(WalletsCopy.manage, "Manage")
        XCTAssertEqual(WalletsCopy.notBackedUp, "Not backed up")
        XCTAssertEqual(WalletsCopy.needsRestore, "Needs restore")
        XCTAssertEqual(WalletsCopy.renameDuplicate, "A wallet with this name already exists.")
        XCTAssertEqual(WalletsCopy.renameRemoved, "That wallet was removed.")
        XCTAssertEqual(WalletsCopy.addedNotOpened, "Added. Open it from Wallets when the current action finishes.")
        XCTAssertEqual(WalletsCopy.stale, "The wallet list changed. Check it and try again.")
        XCTAssertEqual(WalletsCopy.keysUnreadable, "Could not read that wallet's keys right now. Try again.")
        XCTAssertEqual(WalletsCopy.foundHeader, "Wallets found on this iPhone")
        XCTAssertEqual(WalletsCopy.bringBack, "Bring back")
        XCTAssertEqual(
            WalletsCopy.bringBackLegacy,
            "Not available yet: this iPhone still holds keys from an older version of Pocket Node."
        )
        XCTAssertEqual(WalletsCopy.optionNewTitle, "New wallet")
        XCTAssertEqual(WalletsCopy.optionNewBody, "Create a new recovery phrase")
        XCTAssertEqual(WalletsCopy.optionPhraseTitle, "Import recovery phrase")
        XCTAssertEqual(WalletsCopy.optionPhraseBody, "Restore from a 12 or 24 word phrase")
        XCTAssertEqual(WalletsCopy.optionKeyTitle, "Import private key")
        XCTAssertEqual(WalletsCopy.optionKeyBody, "Import a raw private key (hex)")
        XCTAssertEqual(WalletsCopy.backedUpByParent("Main"), "Backed up by Main's recovery phrase")
        XCTAssertEqual(WalletsCopy.orphanAccount, "Restore with the recovery phrase this account came from.")
        XCTAssertEqual(WalletsCopy.sourceDerived(from: "Main"), "Derived from Main's recovery phrase")
        XCTAssertEqual(WalletsCopy.sourceDerivedFromRemoved, "Derived from a removed wallet's recovery phrase")
        XCTAssertEqual(WalletsCopy.addedOpenFromWallets, "Added. Open it from Wallets.")
        XCTAssertEqual(OnboardingViewModel.nameRequiredMessage, "Enter a wallet name")
        XCTAssertEqual(OnboardingViewModel.duplicateNameMessage, "A wallet with this name already exists.")
    }

    func testNoCopyHasAnEmDash() {
        for text in WalletsCopy.all + [
            OnboardingViewModel.nameRequiredMessage, OnboardingViewModel.nameTooLongMessage,
            OnboardingViewModel.duplicateNameMessage,
        ] {
            XCTAssertFalse(text.contains("\u{2014}"), "an em dash in: \(text)")
        }
    }

    func testNoNewSourceFileHasAnEmDash() throws {
        let paths = [
            "Screens/Wallets/WalletsView.swift", "Screens/Wallets/WalletDetailView.swift",
            "Screens/Wallets/AddWalletView.swift", "Screens/Wallets/WalletAvatar.swift",
            "Screens/Wallets/WalletSwitcherSheet.swift", "Screens/Wallets/WalletManagerModel.swift",
            "Screens/Wallets/WalletsCopy.swift", "Services/Wallet/WalletManager.swift",
            "Services/Wallet/WalletNames.swift", "Services/Wallet/AddedWalletOpener.swift",
            "Services/Wallet/AddFlowCoordinator.swift", "Services/Wallet/WalletRemover.swift",
            "Services/Wallet/RemovedWalletPlanner.swift", "Screens/Wallets/RemoveWalletSheet.swift",
        ]
        for path in paths {
            let text = try String(contentsOf: SourceFiles.app(path), encoding: .utf8)
            XCTAssertFalse(text.contains("\u{2014}"), "\(path) has an em dash")
        }
    }

    // MARK: - hasOwnPhrase

    /// Every "does this wallet have a phrase" decision reads `hasOwnPhrase`.
    /// Mutation probe (e): one of these sites back on `type == mnemonic`
    /// fails this.
    func testEveryPhraseDecisionReadsHasOwnPhrase() throws {
        let sites = [
            "Screens/Home/HomeViewModel.swift", "Screens/Receive/ReceiveViewModel.swift",
            "Screens/Onboarding/OnboardingViewModel.swift", "Services/Auth/LocalWalletReset.swift",
            "Screens/Backup/BackupViewModel.swift", "Screens/Wallets/WalletDetailView.swift",
            "Services/Wallet/WalletManager.swift", "Screens/Settings/RestoreHintExportViewModel.swift",
        ]
        let typeCheck = try NSRegularExpression(
            pattern: #"\btype\s*==\s*(WalletCreator\.typeMnemonic|"mnemonic"|Self\.typeMnemonic)"#
        )
        for path in sites {
            let text = try String(contentsOf: SourceFiles.app(path), encoding: .utf8)
            XCTAssertTrue(text.contains("hasOwnPhrase"), "\(path) does not read hasOwnPhrase")
            let range = NSRange(text.startIndex..., in: text)
            XCTAssertNil(typeCheck.firstMatch(in: text, range: range), "\(path) checks type == mnemonic itself")
        }
    }

    func testTheOneDefinitionIsATopLevelPhraseWallet() throws {
        let text = try String(contentsOf: SourceFiles.app("Services/Wallet/WalletStore.swift"), encoding: .utf8)
        XCTAssertTrue(text.contains(#"type == "mnemonic" && parentWalletId == nil"#))
    }

    // MARK: - PR1 leftovers

    func testTheSwitchAwayTimeoutIsOnlySettableInDebugBuilds() throws {
        let text = try String(contentsOf: SourceFiles.app("Services/Wallet/LaunchGate.swift"), encoding: .utf8)
        let debug = try XCTUnwrap(text.range(of: "var switchAwayLockTimeout: Duration = .seconds(3)"))
        let release = try XCTUnwrap(text.range(of: "let switchAwayLockTimeout: Duration = .seconds(3)"))
        let ifDebug = try XCTUnwrap(text.range(of: "#if DEBUG", options: .backwards, range: text.startIndex..<debug.lowerBound))
        let otherwise = try XCTUnwrap(text.range(of: "#else", range: debug.upperBound..<text.endIndex))
        XCTAssertLessThan(ifDebug.upperBound, debug.lowerBound)
        XCTAssertLessThan(debug.upperBound, otherwise.lowerBound)
        XCTAssertLessThan(otherwise.upperBound, release.lowerBound)
    }

    func testTheSwitchAwayBodyHasNoRedundantDoBlock() throws {
        let text = try String(contentsOf: SourceFiles.app("Services/Wallet/LaunchGate.swift"), encoding: .utf8)
        let start = try XCTUnwrap(text.range(of: "private func switchAwayLocked(from broken: String, to target: String) async -> SwitchAwayResult {"))
        let after = text[start.upperBound...].drop { $0.isWhitespace }
        XCTAssertFalse(after.hasPrefix("do {"), "the body is wrapped in a do block that catches nothing")
    }

    // MARK: - The debug rows

    func testTheDebugRowsAreDebugOnly() throws {
        let settings = try String(contentsOf: SourceFiles.app("Screens/Settings/SettingsView.swift"), encoding: .utf8)
        for marker in ["settings.debugAddWallet", "settings.debugStoreUnlistedKeys"] {
            let range = try XCTUnwrap(settings.range(of: marker))
            let before = settings[settings.startIndex..<range.lowerBound]
            let lastIf = try XCTUnwrap(before.range(of: "#if DEBUG", options: .backwards))
            XCTAssertNil(before[lastIf.upperBound...].range(of: "#endif"), "\(marker) is outside #if DEBUG")
        }
        let container = try String(contentsOf: SourceFiles.app("AppContainer.swift"), encoding: .utf8)
        let store = try XCTUnwrap(container.range(of: "func debugStoreUnlistedKeys()"))
        let beforeStore = container[container.startIndex..<store.lowerBound]
        let ifDebug = try XCTUnwrap(beforeStore.range(of: "#if DEBUG", options: .backwards))
        XCTAssertNil(beforeStore[ifDebug.upperBound...].range(of: "#endif"))
    }
}
