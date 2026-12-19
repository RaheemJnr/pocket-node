import Foundation
import XCTest

@testable import PocketNode

/// What happens when the Enclave or the Keychain says no.
final class WalletKeyStoreFailureTests: XCTestCase {
    private let service = "com.rjnr.pocketnode.tests.failure.keys"
    private let tag = "com.rjnr.pocketnode.tests.failure.wrapper"

    private var keychain: FailingKeyValueStore!
    private var wrappers: TestKeyWrappers!
    private var wrapper: StubKeyWrapper!
    private var store: WalletKeyStore!

    override func setUp() {
        super.setUp()
        keychain = FailingKeyValueStore(service: service)
        wrappers = TestKeyWrappers(namespace: WrappingKeyNamespace(legacyTag: tag))
        wrapper = wrappers.stub(forTag: wrappers.perWalletTag())
        store = WalletKeyStore(keychain: keychain, wrappers: wrappers)
        try? keychain.deleteAll()
        wrappers.deleteAllKeys()
    }

    override func tearDown() {
        keychain.failWrites(false)
        keychain.failDeletes(false)
        wrapper.fail(with: nil)
        wrappers.stub(forTag: wrappers.perWalletTag(TestWallet.other)).fail(with: nil)
        try? keychain.deleteAll()
        wrappers.deleteAllKeys()
        store = nil
        wrappers = nil
        wrapper = nil
        keychain = nil
        super.tearDown()
    }

    // MARK: - Authentication

    /// A cancelled prompt is not an error to shout about, so it has to stay
    /// distinguishable from a failed one.
    func testCancelledPromptSurfacesAsCancellation() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        wrapper.fail(with: .authenticationCancelled)

        await assertThrows(.authenticationCancelled) {
            _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet")
        }
    }

    /// A system or app cancel must not look like the user's own cancel.
    func testInterruptedPromptSurfacesAsInterruption() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        wrapper.fail(with: .authenticationInterrupted)

        await assertThrows(.authenticationInterrupted) {
            _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet")
        }
    }

    func testFailedAuthenticationSurfacesAsFailure() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        wrapper.fail(with: .authenticationFailed)

        await assertThrows(.authenticationFailed) {
            _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet")
        }
    }

    // MARK: - Invalidated wrapping key

    /// If the wrapping key is ever absent while an envelope exists (a Keychain
    /// restore that dropped the Secure Enclave key, say), the wallet is
    /// unreadable forever. That is a different conversation with the user than
    /// "no wallet here" or "try again", so it must not collapse into
    /// `.notFound`.
    func testMissingKeyOnLoadIsNotReportedAsMissingWallet() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        wrapper.simulateMissingKey(true)

        await assertThrows(.keyInvalidated) {
            _ = try await self.store.load(for: TestWallet.id, reason: "Unlock your wallet")
        }
    }

    /// Storing over a wallet whose key is gone would mint a fresh key and leave
    /// the old envelope permanently unreadable, with nothing to tell the user
    /// their previous wallet is stranded. Refuse instead: the slot is taken,
    /// whatever state its key is in, and nothing is written.
    func testStoreRefusesToMintAKeyOverAnExistingWallet() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        let before = try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id))
        wrapper.simulateMissingKey(true)

        await assertThrows(.slotOccupied) {
            try await self.store.store(WalletKeyBundle(privateKeyHex: "ccdd"), for: TestWallet.id)
        }
        XCTAssertEqual(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)), before)
    }

    /// With no wallet stored there is nothing to strand, so the first store on a
    /// clean device creates the key as usual.
    func testStoreCreatesTheKeyWhenThereIsNoWallet() async throws {
        let hasWallet = await store.hasAnyWallet
        XCTAssertFalse(hasWallet)

        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)

        let loaded = try await store.load(for: TestWallet.id, reason: "Unlock your wallet")
        XCTAssertEqual(loaded.privateKeyHex, "aabb")
    }

    // MARK: - Keychain failures

    /// The critical one: a write that cannot complete must leave the wallet that
    /// was already there intact and loadable, and must not leave the fresh
    /// key it made behind with no envelope.
    func testFailedKeychainWriteLeavesThePreviousWalletIntact() async throws {
        let original = WalletKeyBundle(privateKeyHex: "aabb", mnemonic: "one two")
        try await store.store(original, for: TestWallet.id)
        keychain.failWrites(true)

        await assertThrows(.keychain(errSecIO)) {
            try await self.store.store(WalletKeyBundle(privateKeyHex: "ccdd"), for: TestWallet.other)
        }

        keychain.failWrites(false)
        let loaded = try await store.load(for: TestWallet.id, reason: "Unlock your wallet")
        XCTAssertEqual(loaded, original)
        XCTAssertNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.other)))
        XCTAssertFalse(SecureEnclaveKeyWrapper(tag: wrappers.perWalletTag(TestWallet.other)).hasKey, "the fresh key goes with the failed write")
    }

    /// Same for a wrap that fails before anything is written.
    func testFailedWrapLeavesThePreviousWalletIntact() async throws {
        let original = WalletKeyBundle(privateKeyHex: "aabb", mnemonic: "one two")
        try await store.store(original, for: TestWallet.id)
        wrappers.stub(forTag: wrappers.perWalletTag(TestWallet.other)).fail(with: .authenticationFailed)

        await assertThrows(.authenticationFailed) {
            try await self.store.store(WalletKeyBundle(privateKeyHex: "ccdd"), for: TestWallet.other)
        }

        let loaded = try await store.load(for: TestWallet.id, reason: "Unlock your wallet")
        XCTAssertEqual(loaded, original)
        XCTAssertNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.other)))
    }

    func testFailedDeleteSurfacesTheKeychainStatus() async throws {
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        keychain.failDeletes(true)

        await assertThrows(.keychain(errSecIO)) { try await self.store.delete(walletID: TestWallet.id) }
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
