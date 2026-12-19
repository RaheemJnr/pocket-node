import Security
import XCTest

@testable import PocketNode

/// Offline round-trip tests for the wallet key store.
///
/// They run against a throwaway Keychain service and a throwaway wrapping-key
/// tag, so nothing here can touch a real wallet on the maintainer's simulator.
/// On the simulator the wrapping key is a software P-256 key (there is no
/// Secure Enclave), which exercises every code path except the biometric
/// prompt. `WalletKeyStoreDeviceTests` covers the hardware side.
final class WalletKeyStoreTests: XCTestCase {
    private let service = "com.rjnr.pocketnode.tests.keys"
    private let tag = "com.rjnr.pocketnode.tests.wrapper"

    private var keychain: KeychainStore!
    private var wrapper: SecureEnclaveKeyWrapper!
    private var store: WalletKeyStore!

    override func setUp() {
        super.setUp()
        keychain = KeychainStore(service: service)
        wrapper = SecureEnclaveKeyWrapper(tag: tag)
        store = WalletKeyStore(keychain: keychain, wrapper: wrapper)
        wipe()
    }

    override func tearDown() {
        wipe()
        store = nil
        wrapper = nil
        keychain = nil
        super.tearDown()
    }

    private func wipe() {
        try? keychain.deleteAll()
        try? wrapper.deleteKey()
    }

    // MARK: - Round trips

    func testStoreThenLoadRoundTripsBundleWithMnemonic() async throws {
        let bundle = WalletKeyBundle(
            privateKeyHex: "9f1a2b3c4d5e6f708192a3b4c5d6e7f8091a2b3c4d5e6f708192a3b4c5d6e7f8",
            mnemonic: "abandon abandon abandon abandon abandon abandon "
                + "abandon abandon abandon abandon abandon about"
        )

        try await store.store(bundle, for: TestWallet.id)
        let loaded = try await store.load(for: TestWallet.id, reason: "Unlock your wallet")

        XCTAssertEqual(loaded, bundle)
    }

    func testStoreThenLoadRoundTripsBundleWithoutMnemonic() async throws {
        let bundle = WalletKeyBundle(privateKeyHex: "00112233445566778899aabbccddeeff")

        try await store.store(bundle, for: TestWallet.id)
        let loaded = try await store.load(for: TestWallet.id, reason: "Unlock your wallet")

        XCTAssertEqual(loaded, bundle)
        XCTAssertNil(loaded.mnemonic)
    }

    /// The JSON written to the Keychain has to stay the shape Android writes, so
    /// #511 can swap in the shared Kotlin model without a data migration.
    func testBundleJSONUsesTheAndroidFieldNames() throws {
        let bundle = WalletKeyBundle(privateKeyHex: "aabb", mnemonic: "one two")
        let json = try XCTUnwrap(
            JSONSerialization.jsonObject(with: JSONEncoder().encode(bundle)) as? [String: Any]
        )

        XCTAssertEqual(json["privateKeyHex"] as? String, "aabb")
        XCTAssertEqual(json["mnemonic"] as? String, "one two")
    }

    /// Kotlin's serializer emits an explicit null for an absent mnemonic; Swift
    /// omits the key. Both must decode.
    func testBundleDecodesExplicitNullMnemonic() throws {
        let json = Data(#"{"privateKeyHex":"aabb","mnemonic":null}"#.utf8)

        let bundle = try JSONDecoder().decode(WalletKeyBundle.self, from: json)

        XCTAssertEqual(bundle.privateKeyHex, "aabb")
        XCTAssertNil(bundle.mnemonic)
    }

    // MARK: - Presence

    func testHasWalletFlipsWithStoreAndDelete() async throws {
        var has = await store.hasAnyWallet
        XCTAssertFalse(has)

        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        has = await store.hasAnyWallet
        XCTAssertTrue(has)

        try await store.delete(walletID: TestWallet.id)
        has = await store.hasAnyWallet
        XCTAssertFalse(has)
    }

    func testDeleteLeavesNoKeychainItems() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb", mnemonic: "one two"), for: TestWallet.id)

        try await store.delete(walletID: TestWallet.id)

        XCTAssertNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertFalse(wrapper.hasKey)
    }

    func testLoadWithoutAStoredWalletFailsClosed() async {
        await assertThrows(.notFound) { _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet") }
    }

    // MARK: - Integrity

    /// A single flipped byte anywhere in the envelope has to fail: in the
    /// ciphertext the GCM tag catches it, in the header the parser does.
    func testTamperedCiphertextFailsAsCorrupt() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb", mnemonic: "one two"), for: TestWallet.id)

        var envelope = try XCTUnwrap(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        envelope[envelope.count - 1] ^= 0x01
        try keychain.set(envelope, account: WalletKeyAccount.envelope(for: TestWallet.id))

        await assertThrows(.corrupt) { _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet") }
    }

    func testTruncatedEnvelopeFailsAsCorrupt() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)

        let envelope = try XCTUnwrap(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        try keychain.set(envelope.prefix(envelope.count / 2), account: WalletKeyAccount.envelope(for: TestWallet.id))

        await assertThrows(.corrupt) { _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet") }
    }

    /// A length field pointing past the end of the buffer must be rejected
    /// before it is used to slice it.
    func testOversizedWrappedKeyLengthFailsAsCorrupt() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)

        var envelope = try XCTUnwrap(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        envelope.replaceSubrange(1..<5, with: [0x00, 0x00, 0xFF, 0xFF])
        try keychain.set(envelope, account: WalletKeyAccount.envelope(for: TestWallet.id))

        await assertThrows(.corrupt) { _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet") }
    }

    func testZeroWrappedKeyLengthFailsAsCorrupt() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)

        var envelope = try XCTUnwrap(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        envelope.replaceSubrange(1..<5, with: [0x00, 0x00, 0x00, 0x00])
        try keychain.set(envelope, account: WalletKeyAccount.envelope(for: TestWallet.id))

        await assertThrows(.corrupt) { _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet") }
    }

    /// An envelope from a future layout must be refused, not guessed at.
    func testUnknownEnvelopeVersionFailsAsCorrupt() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)

        var envelope = try XCTUnwrap(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        // 0x01 and 0x02 (with the wrapping key's label, #557) are known.
        envelope[0] = 0x03
        try keychain.set(envelope, account: WalletKeyAccount.envelope(for: TestWallet.id))

        await assertThrows(.corrupt) { _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet") }
    }

    /// A data key from a different wrapping key must not open the bundle: the
    /// GCM tag check is what fails closed here, not a length or format check.
    func testEnvelopeFromAnotherWalletFailsClosed() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        let foreign = try XCTUnwrap(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))

        try await store.delete(walletID: TestWallet.id)
        try await store.store(WalletKeyBundle(privateKeyHex: "ccdd"), for: TestWallet.id)
        try keychain.set(foreign, account: WalletKeyAccount.envelope(for: TestWallet.id))

        do {
            _ = try await store.load(for: TestWallet.id, reason: "Unlock your wallet")
            XCTFail("a foreign envelope must not open")
        } catch let error as WalletKeyStoreError {
            // Which way it fails depends on the Enclave: the wrapped key belongs
            // to a key pair that no longer exists, so decryption is refused, and
            // were it somehow unwrapped the GCM tag would still reject it. The
            // point is that it is a typed failure and never a bundle.
            XCTAssertNotEqual(error, .notFound)
        }
    }

    /// A slot holds one wallet: storing into an occupied one is refused and
    /// the first wallet stays exactly as it was. (Before per-wallet keys a
    /// second store replaced the first; nothing relies on that any more.)
    func testSecondStoreIntoAnOccupiedSlotIsRefused() async throws {
        let first = WalletKeyBundle(privateKeyHex: "aabb", mnemonic: "one two")
        let second = WalletKeyBundle(privateKeyHex: "ccdd")

        try await store.store(first, for: TestWallet.id)
        do {
            try await store.store(second, for: TestWallet.id)
            XCTFail("an occupied slot must refuse")
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, .slotOccupied)
        }
        let loaded = try await store.load(for: TestWallet.id, reason: "Unlock your wallet")

        XCTAssertEqual(loaded, first)
    }

    /// Every write uses a fresh data key and nonce, so storing the same bundle
    /// twice must not produce the same bytes.
    func testEachStoreUsesFreshRandomness() async throws {
        let bundle = WalletKeyBundle(privateKeyHex: "aabb")

        try await store.store(bundle, for: TestWallet.id)
        let first = try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id))

        try await store.delete(walletID: TestWallet.id)
        try await store.store(bundle, for: TestWallet.id)

        XCTAssertNotEqual(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)), first)
    }

    /// Nothing recognisable may sit in the Keychain in the clear.
    func testStoredEnvelopeDoesNotContainThePlaintext() async throws {
        let bundle = WalletKeyBundle(privateKeyHex: "deadbeef", mnemonic: "one two")

        try await store.store(bundle, for: TestWallet.id)

        let envelope = try XCTUnwrap(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertNil(envelope.range(of: Data("deadbeef".utf8)))
        XCTAssertNil(envelope.range(of: Data("privateKeyHex".utf8)))
    }

    // MARK: - Keychain protection class

    /// The protection attributes are the difference between an item that leaves
    /// the device and one that does not, so they are asserted on the real item
    /// rather than trusted from the write path.
    func testEnvelopeItemIsDeviceOnlyAndNotSynchronizable() async throws {
        // Written twice, so the attributes asserted are the ones left by
        // SecItemUpdate (the path every rewrite of a stored envelope takes:
        // rebind, retire, replace) and not only by the add.
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        let stored = try XCTUnwrap(keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        try keychain.set(stored, account: WalletKeyAccount.envelope(for: TestWallet.id))

        let query: [String: Any] = [
            kSecClass as String: kSecClassGenericPassword,
            kSecAttrService as String: service,
            kSecAttrAccount as String: WalletKeyAccount.envelope(for: TestWallet.id),
            kSecReturnAttributes as String: true,
            kSecMatchLimit as String: kSecMatchLimitOne,
        ]
        var result: CFTypeRef?
        XCTAssertEqual(SecItemCopyMatching(query as CFDictionary, &result), errSecSuccess)
        let attributes = try XCTUnwrap(result as? [String: Any])

        XCTAssertEqual(
            attributes[kSecAttrAccessible as String] as? String,
            kSecAttrAccessibleWhenPasscodeSetThisDeviceOnly as String
        )
        let synchronizable = (attributes[kSecAttrSynchronizable as String] as? Bool) ?? false
        XCTAssertFalse(synchronizable)
    }

    // MARK: - Hardware backing

    /// There is no Secure Enclave in the simulator, so the wrapping key is a
    /// software key and this must report false. The device counterpart in
    /// `WalletKeyStoreDeviceTests` asserts the opposite on real hardware.
    func testIsHardwareBackedIsFalseOnTheSimulator() async throws {
        try XCTSkipUnless(isSimulator, "Hardware backing is asserted by WalletKeyStoreDeviceTests")

        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)

        XCTAssertFalse(wrapper.isHardwareBacked)
    }

    func testDiagnosticsReportsItemPresenceWithoutKeyMaterial() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "deadbeef"), for: TestWallet.id)

        let report = await store.diagnostics(for: TestWallet.id)

        XCTAssertTrue(report.contains("route: E"))
        XCTAssertTrue(report.contains("tag kind: perWallet"))
        XCTAssertTrue(report.contains("E ids: [w1]"))
        XCTAssertTrue(report.contains("L present: false"))
        XCTAssertTrue(report.contains("wrappingKey present: true"))
        XCTAssertFalse(report.contains("deadbeef"))
    }

    // MARK: - Helpers

    private var isSimulator: Bool {
        #if targetEnvironment(simulator)
        return true
        #else
        return false
        #endif
    }

    private func assertThrows(
        _ expected: WalletKeyStoreError,
        file: StaticString = #filePath,
        line: UInt = #line,
        _ body: () async throws -> Void
    ) async {
        do {
            try await body()
            XCTFail("expected \(expected) but the call succeeded", file: file, line: line)
        } catch let error as WalletKeyStoreError {
            XCTAssertEqual(error, expected, file: file, line: line)
        } catch {
            XCTFail("expected \(expected) but got \(error)", file: file, line: line)
        }
    }
}
