import Security
import XCTest

@testable import PocketNode

/// `WalletKeyStore.deleteRemovedWalletKeys(_:mustKeep:)`: exact accounts only,
/// the wallet's own Secure Enclave key first, never `wallet.envelope` or the
/// legacy-tag key, never an id the caller says to keep.
///
/// Over a throwaway Keychain service and tag namespace, with the simulator's
/// software keys. Envelope bytes are placeholders: the call reads inventory
/// (account names) and deletes, it never decrypts.
final class WalletKeyStoreRemovedKeysTests: XCTestCase {
    private var service: String!
    private var keychain: ScriptableKeychain!
    private var wrappers: TestKeyWrappers!
    private var listed: WalletStore.ListedWallets = .none

    private let x = WalletKeyID("X")!
    private let y = WalletKeyID("Y")!
    private let xy = WalletKeyID("XY")!
    private let a = WalletKeyID("A")!

    override func setUp() {
        super.setUp()
        service = "com.rjnr.pocketnode.tests.removedKeys.\(UUID().uuidString)"
        keychain = ScriptableKeychain(service: service)
        wrappers = TestKeyWrappers()
        listed = .none
    }

    override func tearDown() {
        try? KeychainStore(service: service).deleteAll()
        wrappers.deleteAllKeys(ids: [x, y, xy, a])
        keychain = nil
        wrappers = nil
        super.tearDown()
    }

    private func makeStore() -> WalletKeyStore {
        let current = listed
        return WalletKeyStore(keychain: keychain, wrappers: wrappers, ensureInstallCleared: { true }, listedWallets: { current })
    }

    private func plantEnvelope(_ account: String) throws {
        try keychain.set(Data("envelope:\(account)".utf8), account: account)
    }

    private func plantKey(tag: String) throws {
        _ = try wrappers.wrapper(forTag: tag).wrap(Data(repeating: 0x01, count: 32))
        XCTAssertTrue(wrappers.wrapper(forTag: tag).hasKey)
    }

    /// `wallet.envelope.<id>` under its own Enclave key.
    private func plantPerWallet(_ id: WalletKeyID) throws {
        try plantEnvelope(WalletKeyAccount.envelope(for: id))
        try plantKey(tag: wrappers.perWalletTag(id))
    }

    private func plantLegacy() throws {
        try plantEnvelope(WalletKeyAccount.legacyEnvelope)
        try plantKey(tag: wrappers.legacyTag)
    }

    /// Everything a wallet could lose: every account with its bytes, and
    /// every Enclave tag.
    private struct Inventory: Equatable {
        var accounts: [String: Data]
        var tags: [String]
    }

    private func inventory() throws -> Inventory {
        var accounts: [String: Data] = [:]
        for account in keychain.rawAccounts() { accounts[account] = keychain.raw(account) }
        return Inventory(accounts: accounts, tags: try wrappers.storedTags().sorted())
    }

    // MARK: - Exact accounts

    func testOnlyTheNamedWalletsAccountAndKeyGo() async throws {
        try plantLegacy()
        try plantPerWallet(x)
        try plantPerWallet(y)
        try plantPerWallet(xy)
        try plantEnvelope(WalletKeyAccount.adopted(for: a))
        let before = try inventory()

        let presence = try await makeStore().deleteRemovedWalletKeys(x, mustKeep: [y, xy])

        XCTAssertEqual(presence, .absent)
        var expected = before
        expected.accounts[WalletKeyAccount.envelope(for: x)] = nil
        expected.tags.removeAll { $0 == wrappers.perWalletTag(x) }
        XCTAssertEqual(try inventory(), expected, "exactly X's envelope and X's Enclave key")
        // Spelled out: the three things the spec names.
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.legacyEnvelope), "wallet.envelope stays")
        XCTAssertTrue(wrappers.legacy.hasKey, "the legacy-tag Enclave key stays")
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.envelope(for: xy)), "an id that merely starts with X stays")
        XCTAssertTrue(wrappers.perWallet(xy).hasKey)
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.envelope(for: y)))
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.adopted(for: a)))
    }

    func testAnAdoptedSlotLosesOnlyTheAdoptedAccount() async throws {
        try plantLegacy()
        try plantEnvelope(WalletKeyAccount.adopted(for: x))
        try plantPerWallet(y)
        let before = try inventory()

        let presence = try await makeStore().deleteRemovedWalletKeys(x, mustKeep: [y])

        XCTAssertEqual(presence, .absent)
        var expected = before
        expected.accounts[WalletKeyAccount.adopted(for: x)] = nil
        XCTAssertEqual(try inventory(), expected, "the legacy tag and wallet.envelope are not this wallet's to delete")
        XCTAssertTrue(wrappers.legacy.hasKey)
    }

    func testItWorksBesideAMultiWalletListWithTheLegacyEnvelope() async throws {
        listed = .many
        try plantLegacy()
        try plantPerWallet(x)
        try plantPerWallet(y)
        let before = try inventory()

        let presence = try await makeStore().deleteRemovedWalletKeys(x, mustKeep: [y])

        XCTAssertEqual(presence, .absent)
        var expected = before
        expected.accounts[WalletKeyAccount.envelope(for: x)] = nil
        expected.tags.removeAll { $0 == wrappers.perWalletTag(x) }
        XCTAssertEqual(try inventory(), expected)
    }

    // MARK: - Order

    func testTheEnclaveKeyGoesBeforeAnyKeychainAccount() async throws {
        try plantPerWallet(x)
        try plantEnvelope(WalletKeyAccount.adopted(for: x))
        keychain.resetMutations()
        let log = EventLog()
        let probe = OrderingWrapper(tag: wrappers.perWalletTag(x)) { [keychain] in
            log.add("se-delete after \(keychain!.mutations.count) keychain deletes")
        }
        wrappers.use(probe, forTag: wrappers.perWalletTag(x))

        _ = try await makeStore().deleteRemovedWalletKeys(x, mustKeep: [])

        XCTAssertEqual(log.events, ["se-delete after 0 keychain deletes"], "the Enclave key is deleted first")
        XCTAssertEqual(keychain.mutations, [
            "delete:\(WalletKeyAccount.envelope(for: x))",
            "delete:\(WalletKeyAccount.adopted(for: x))",
        ], "then the envelope, then the adopted account")
    }

    func testAFailedEnvelopeDeleteLeavesTheEnvelopePresentSoTheRetryCanFinish() async throws {
        try plantPerWallet(x)
        keychain.script(failDeletes: [WalletKeyAccount.envelope(for: x)])
        let store = makeStore()

        do {
            _ = try await store.deleteRemovedWalletKeys(x, mustKeep: [])
            XCTFail("expected the Keychain refusal")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .keychain(errSecIO))
        }
        XCTAssertNotNil(keychain.raw(WalletKeyAccount.envelope(for: x)), "the envelope is still named")
        let presence = await store.envelopePresence(for: x)
        XCTAssertEqual(presence, .present, "so the planner plans the delete again")

        keychain.script()
        let after = try await store.deleteRemovedWalletKeys(x, mustKeep: [])
        XCTAssertEqual(after, .absent)
        XCTAssertFalse(wrappers.perWallet(x).hasKey)
    }

    // MARK: - Idempotent and tolerant

    func testItIsIdempotentAndToleratesAnythingAlreadyGone() async throws {
        try plantPerWallet(x)
        let store = makeStore()
        let first = try await store.deleteRemovedWalletKeys(x, mustKeep: [])
        let second = try await store.deleteRemovedWalletKeys(x, mustKeep: [])
        XCTAssertEqual(first, .absent)
        XCTAssertEqual(second, .absent)

        // The envelope gone but its Enclave key left behind, and the reverse.
        try plantKey(tag: wrappers.perWalletTag(x))
        let third = try await store.deleteRemovedWalletKeys(x, mustKeep: [])
        XCTAssertEqual(third, .absent)
        XCTAssertFalse(wrappers.perWallet(x).hasKey)
        try plantEnvelope(WalletKeyAccount.envelope(for: x))
        let fourth = try await store.deleteRemovedWalletKeys(x, mustKeep: [])
        XCTAssertEqual(fourth, .absent)
    }

    // MARK: - mustKeep

    func testAnIdInMustKeepIsRefusedBeforeAnythingIsTouched() async throws {
        try plantLegacy()
        try plantPerWallet(x)
        try plantPerWallet(y)
        let before = try inventory()
        keychain.resetMutations()

        do {
            _ = try await makeStore().deleteRemovedWalletKeys(x, mustKeep: [x, y])
            XCTFail("expected a refusal")
        } catch {
            XCTAssertEqual(error as? WalletKeyStoreError, .notReplaceable)
        }

        XCTAssertEqual(try inventory(), before, "keychain and Enclave untouched")
        XCTAssertTrue(keychain.mutations.isEmpty)
    }

    // MARK: - A refused lookup is not an absence

    func testARefusedInventoryAfterTheDeleteReadsUnknownNotAbsent() async throws {
        try plantPerWallet(x)
        keychain.script(failAccounts: true)
        let presence = try await makeStore().deleteRemovedWalletKeys(x, mustKeep: [])
        XCTAssertEqual(presence, .unknown)
        keychain.script()
        XCTAssertNil(keychain.raw(WalletKeyAccount.envelope(for: x)), "the delete itself landed")
    }
}

private final class EventLog: @unchecked Sendable {
    private let lock = NSLock()
    private var _events: [String] = []
    var events: [String] { lock.lock(); defer { lock.unlock() }; return _events }
    func add(_ event: String) { lock.lock(); _events.append(event); lock.unlock() }
}

/// A real wrapper that tells a closure when its key is deleted.
private final class OrderingWrapper: KeyWrapping, @unchecked Sendable {
    private let real: SecureEnclaveKeyWrapper
    private let onDelete: @Sendable () -> Void

    init(tag: String, onDelete: @escaping @Sendable () -> Void) {
        real = SecureEnclaveKeyWrapper(tag: tag)
        self.onDelete = onDelete
    }

    var isHardwareBacked: Bool { real.isHardwareBacked }
    var hasKey: Bool { real.hasKey }
    var keyPresence: KeyMaterialPresence { real.keyPresence }
    var keyLabel: WrappingKeyLabel { real.keyLabel }
    func wrap(_ dataKey: Data) throws -> Data { try real.wrap(dataKey) }
    func unwrap(_ wrapped: Data, reason: String) throws -> Data { try real.unwrap(wrapped, reason: reason) }
    func deleteKey() throws {
        onDelete()
        try real.deleteKey()
    }
}
