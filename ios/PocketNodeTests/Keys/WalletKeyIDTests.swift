import XCTest

@testable import PocketNode

/// The id that names a key slot, and the account and tag names built from it.
final class WalletKeyIDTests: XCTestCase {
    func testUpperAndLowercaseUUIDsAndTheDebugSeedAreValidAndDistinct() throws {
        let upper = try XCTUnwrap(WalletKeyID("0F8FAD5B-D9CB-469F-A165-70867728950E"))
        let lower = try XCTUnwrap(WalletKeyID("0f8fad5b-d9cb-469f-a165-70867728950e"))
        let seed = try XCTUnwrap(WalletKeyID("ui-test-wallet"))

        // Verbatim, never case-folded: an iOS id and an Android id for the
        // "same" UUID name different slots.
        XCTAssertNotEqual(upper, lower)
        XCTAssertEqual(upper.rawValue, "0F8FAD5B-D9CB-469F-A165-70867728950E")
        XCTAssertEqual(lower.rawValue, "0f8fad5b-d9cb-469f-a165-70867728950e")
        XCTAssertEqual(seed.description, "ui-test-wallet")
        XCTAssertNotEqual(WalletKeyAccount.envelope(for: upper), WalletKeyAccount.envelope(for: lower))
    }

    func testRandomIdsAreValidUppercaseUUIDs() {
        let id = WalletKeyID.random()
        XCTAssertNotNil(UUID(uuidString: id.rawValue))
        XCTAssertEqual(id.rawValue, id.rawValue.uppercased())
        XCTAssertNotEqual(WalletKeyID.random(), WalletKeyID.random())
    }

    func testRejectsEmptyTooLongAndForeignCharacters() {
        XCTAssertNil(WalletKeyID(""))
        XCTAssertNotNil(WalletKeyID(String(repeating: "a", count: 64)))
        XCTAssertNil(WalletKeyID(String(repeating: "a", count: 65)))
        for bad in ["a.b", "a/b", "a b", "caf\u{e9}", "\u{0661}", "a_b", "a\nb", "\u{FF21}"] {
            XCTAssertNil(WalletKeyID(bad), "\(bad.debugDescription) must be rejected")
        }
    }

    func testRecordKeyIDIsTheRecordIdVerbatim() {
        let record = WalletRecord(id: "AbC-1", name: "n", type: "mnemonic", mainnetAddress: "m", testnetAddress: "t", createdAt: 0)
        XCTAssertEqual(record.keyID?.rawValue, "AbC-1")
        let invalid = WalletRecord(id: "has.dot", name: "n", type: "mnemonic", mainnetAddress: "m", testnetAddress: "t", createdAt: 0)
        XCTAssertNil(invalid.keyID)
    }

    // MARK: - Accounts

    func testAccountNamesParseBack() throws {
        let id = try XCTUnwrap(WalletKeyID("ABC-123"))
        XCTAssertEqual(WalletKeyAccount.envelope(for: id), "wallet.envelope.ABC-123")
        XCTAssertEqual(WalletKeyAccount.adopted(for: id), "wallet.envelope.adopted.ABC-123")
        XCTAssertEqual(WalletKeyAccount.parse(WalletKeyAccount.envelope(for: id)), .perWallet(id))
        XCTAssertEqual(WalletKeyAccount.parse(WalletKeyAccount.adopted(for: id)), .adopted(id))
        XCTAssertEqual(WalletKeyAccount.parse("wallet.envelope"), .legacy)
        XCTAssertEqual(WalletKeyAccount.legacyEnvelope, "wallet.envelope")
    }

    func testMalformedAndForeignAccounts() {
        XCTAssertEqual(WalletKeyAccount.parse("wallet.envelope.a.b"), .malformed)
        XCTAssertEqual(WalletKeyAccount.parse("wallet.envelope."), .malformed)
        XCTAssertEqual(WalletKeyAccount.parse("wallet.envelope.adopted."), .malformed)
        XCTAssertEqual(WalletKeyAccount.parse("wallet.envelope.adopted.a.b"), .malformed)
        XCTAssertNil(WalletKeyAccount.parse("wallet.envelopeX"))
        XCTAssertNil(WalletKeyAccount.parse("pin.hash"))

        // A malformed account still counts as an envelope for presence.
        XCTAssertTrue(WalletKeyAccount.isEnvelope("wallet.envelope.a.b"))
        XCTAssertTrue(WalletKeyAccount.isEnvelope("wallet.envelope"))
        XCTAssertFalse(WalletKeyAccount.isEnvelope("wallet.envelopeX"))
    }

    func testInventorySortsAccountsByKind() throws {
        let a = try XCTUnwrap(WalletKeyID("a"))
        let b = try XCTUnwrap(WalletKeyID("b"))
        let inventory = EnvelopeInventory(accounts: [
            "wallet.envelope", "wallet.envelope.a", "wallet.envelope.adopted.b", "other",
        ])
        XCTAssertEqual(inventory, EnvelopeInventory(legacy: true, perWallet: [a], adopted: [b], malformed: false))
        XCTAssertTrue(EnvelopeInventory(accounts: ["wallet.envelope.x.y"]).malformed)
        XCTAssertTrue(EnvelopeInventory(accounts: ["other"]).isEmpty)
    }

    // MARK: - Tags

    func testNamespaceOwnsTheLegacyTagAndValidPerWalletTagsOnly() throws {
        let namespace = WrappingKeyNamespace.production
        let id = try XCTUnwrap(WalletKeyID("ABC"))
        XCTAssertEqual(namespace.legacyTag, "com.rjnr.pocketnode.keys.wrapper")
        XCTAssertEqual(namespace.perWalletTag(id), "com.rjnr.pocketnode.keys.wrapper.wallet.ABC")

        XCTAssertTrue(namespace.owns("com.rjnr.pocketnode.keys.wrapper"))
        XCTAssertTrue(namespace.owns(namespace.perWalletTag(id)))
        XCTAssertFalse(namespace.owns("com.rjnr.pocketnode.keys.wrapperX"))
        XCTAssertFalse(namespace.owns("com.rjnr.pocketnode.keys.wrapper.wallet."))
        XCTAssertFalse(namespace.owns("com.rjnr.pocketnode.keys.wrapper.wallet.a.b"))
        XCTAssertFalse(namespace.owns("com.rjnr.pocketnode.keys.wrapper.other.ABC"))
        XCTAssertFalse(namespace.owns("com.rjnr.pocketnode.tests.wrapper"))
        XCTAssertFalse(namespace.owns("com.rjnr.pocketnode.tests.wrapper.wallet.ABC"))
    }
}
