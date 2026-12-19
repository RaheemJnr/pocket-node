@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The security checklist's states and the Home banner's destination, held to
/// the shared `SecurityChecklist` / `SecurityBannerKind` truth tables so iOS
/// cannot drift from Android's idea of "secure".
@MainActor
final class SecurityChecklistTests: XCTestCase {

    private func record(
        type: String = "mnemonic",
        parent: String? = nil,
        backedUp: Bool
    ) -> WalletRecord {
        WalletRecord(
            id: "w1",
            name: "Wallet",
            type: type,
            mainnetAddress: "ckb1",
            testnetAddress: "ckt1",
            mnemonicBackedUp: backedUp,
            createdAt: 0,
            parentWalletId: parent
        )
    }

    private func items(_ checklist: SecurityChecklist) -> [(SecurityCheck, Bool)] {
        checklist.items.map { ($0.check, $0.complete) }
    }

    // MARK: - Checklist

    func testAPhraseWalletWithAPinAndNoBackupHasOneOfTwo() {
        let list = SecurityChecklistState.make(pinPresence: .present, record: record(backedUp: false))
        XCTAssertEqual(list.totalCount, 2)
        XCTAssertEqual(list.completedCount, 1)
        XCTAssertFalse(list.allComplete)
        XCTAssertEqual(list.items.map(\.check), [SecurityCheck.appPin, SecurityCheck.recoveryPhrase])
        XCTAssertEqual(list.items.map(\.complete), [true, false])
    }

    func testABackedUpPhraseWalletWithAPinIsComplete() {
        let list = SecurityChecklistState.make(pinPresence: .present, record: record(backedUp: true))
        XCTAssertTrue(list.allComplete)
        XCTAssertEqual(list.completedCount, 2)
    }

    func testAMissingPinIsIncompleteEvenWithABackup() {
        let list = SecurityChecklistState.make(pinPresence: .absent, record: record(backedUp: true))
        XCTAssertEqual(list.items.map(\.complete), [false, true])
        XCTAssertEqual(list.completedCount, 1)
    }

    func testAnUnreadableStoreDoesNotTickThePin() {
        let list = SecurityChecklistState.make(pinPresence: .unknown, record: record(backedUp: true))
        XCTAssertEqual(list.items.first?.complete, false, "an unreadable store proves no PIN")
    }

    func testARawKeyWalletListsOnlyThePin() {
        let list = SecurityChecklistState.make(pinPresence: .present, record: record(type: "raw_key", backedUp: false))
        XCTAssertEqual(list.items.map(\.check), [SecurityCheck.appPin])
        XCTAssertTrue(list.allComplete, "no phrase to back up")
    }

    func testASubAccountListsOnlyThePinBecauseItsPhraseIsItsParents() {
        let list = SecurityChecklistState.make(pinPresence: .present, record: record(parent: "parent", backedUp: false))
        XCTAssertEqual(list.items.map(\.check), [SecurityCheck.appPin])
    }

    /// Every input combination, against the shared type built directly: the
    /// iOS mapping from a wallet record adds nothing the shared rules do not
    /// say.
    func testTheTruthTableMatchesTheSharedRules() {
        let presences: [PinPresence] = [.present, .absent, .unknown]
        let wallets: [(String, String?, Bool)] = [
            ("mnemonic", nil, false), ("mnemonic", nil, true),
            ("raw_key", nil, false), ("mnemonic", "parent", false),
        ]
        for presence in presences {
            for (type, parent, backedUp) in wallets {
                let rec = record(type: type, parent: parent, backedUp: backedUp)
                let ours = SecurityChecklistState.make(pinPresence: presence, record: rec)
                let shared = SecurityChecklist(
                    pinPresent: presence == .present,
                    isMnemonicWallet: type == "mnemonic" && parent == nil,
                    mnemonicBackedUp: backedUp
                )
                let label = "\(presence) \(type) parent=\(parent ?? "-") backedUp=\(backedUp)"
                XCTAssertEqual(ours.totalCount, shared.totalCount, label)
                XCTAssertEqual(ours.completedCount, shared.completedCount, label)
                XCTAssertEqual(ours.items.map(\.complete), shared.items.map(\.complete), label)
            }
        }
    }

    func testNoWalletListsOnlyThePin() {
        let list = SecurityChecklistState.make(pinPresence: .present, record: nil)
        XCTAssertEqual(list.items.map(\.check), [SecurityCheck.appPin])
    }

    // MARK: - Home banner destination

    func testTheBannerGoesStraightToBackupWhenOnlyThePhraseIsMissing() {
        XCTAssertEqual(SecurityBannerRoute.target(pinPresence: .present, needsBackup: true), .backup)
    }

    func testTheBannerOpensTheChecklistWhenThePinIsMissingToo() {
        XCTAssertEqual(SecurityBannerRoute.target(pinPresence: .absent, needsBackup: true), .checklist)
    }

    func testAnUnreadableStoreIsTreatedAsAPinForTheBanner() {
        // The gates read `unknown` as present; the banner agrees, so it does
        // not send the user to a screen about a PIN that is probably there.
        XCTAssertEqual(SecurityBannerRoute.target(pinPresence: .unknown, needsBackup: true), .backup)
    }

    func testTheBannerTitleFollowsItsDestination() {
        XCTAssertEqual(SecurityBannerRoute.backup.bannerTitle, HomeCopy.backupTitle)
        XCTAssertEqual(SecurityBannerRoute.checklist.bannerTitle, SecurityCopy.secureWalletBanner)
    }
}
