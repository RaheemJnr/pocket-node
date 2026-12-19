import XCTest

@testable import PocketNode

final class ContactsCopyTests: XCTestCase {

    private let everyFailure: [ContactFailure] = [
        .invalidAddress,
        .wrongNetwork(expected: "testnet", actual: "mainnet"),
        .duplicate(existingId: "x"),
        .invalidName,
        .notesTooLong,
        .noActiveWallet,
        .notFound(id: "x"),
        .generic,
    ]

    func testNoCopyCarriesADashOrArrowGlyph() {
        var lines = everyFailure.map { ContactsCopy.message(for: $0) }
        lines += [
            ContactsCopy.settingsRowTitle, ContactsCopy.settingsRowSubtitle, ContactsCopy.emptyBody,
            ContactsCopy.noMatch("q"), ContactsCopy.sendTo("A"), ContactsCopy.deleteBody,
            ContactsCopy.pickerEmptyNoContacts, ContactsCopy.pickerEmptyNoMatch("q"),
            ContactsCopy.savePromptBody, ContactsCopy.savePromptTitle, ContactsCopy.viewExisting,
            ContactsCopy.network("testnet"), ContactsCopy.useCount(1), ContactsCopy.useCount(3),
            ContactsCopy.genericDelete, ContactsCopy.genericLoad,
        ]
        for line in lines {
            XCTAssertFalse(line.contains("\u{2014}"), line)
            XCTAssertFalse(line.contains("\u{2013}"), line)
            XCTAssertFalse(line.contains("\u{2192}"), line)
        }
    }

    func testEveryFailureHasACopyLine() {
        let lines = everyFailure.map { ContactsCopy.message(for: $0) }
        XCTAssertTrue(lines.allSatisfy { !$0.isEmpty })
        // notFound and generic may share a style of line; the rest are distinct.
        XCTAssertGreaterThanOrEqual(Set(lines).count, 7)
    }

    func testTheNetworkLineIsCapitalised() {
        XCTAssertEqual(ContactsCopy.network("testnet"), "Testnet network")
    }

    /// Network names inside these sentences come from the catalog, never the
    /// English identifier they are stored or passed as.
    func testNetworkNamesInSentencesComeFromTheCatalog() {
        XCTAssertEqual(NetworkNames.inSentence("MAINNET"), ScannerCopy.mainnet)
        XCTAssertEqual(NetworkNames.inSentence("testnet"), ScannerCopy.testnet)
        XCTAssertEqual(NetworkNames.title("mainnet"), DaoCopy.networkMainnet)
        XCTAssertEqual(NetworkNames.title("TESTNET"), DaoCopy.networkTestnet)
        XCTAssertEqual(NetworkNames.title("devnet"), "devnet", "an unknown identifier reads as given")
        XCTAssertEqual(
            ContactsCopy.wrongNetwork(actual: "mainnet"),
            "This address is for \(ScannerCopy.mainnet); switch networks or pick a different address"
        )
        XCTAssertEqual(ContactsCopy.network("mainnet"), "\(DaoCopy.networkMainnet) network")
        XCTAssertTrue(WalletsCopy.removeDao(ckb: "1", network: "testnet").contains("on \(DaoCopy.networkTestnet)."))
    }

    func testTheShortAddressKeepsTheEnds() {
        let contact = ContactFixtures.alice
        XCTAssertTrue(contact.shortAddress.hasPrefix(String(contact.address.prefix(10))))
        XCTAssertTrue(contact.shortAddress.hasSuffix(String(contact.address.suffix(6))))
        XCTAssertEqual(Contact.abbreviate("short"), "short")
    }
}
