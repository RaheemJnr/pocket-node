@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The address book over the real shared repository and a real database file:
/// which database it uses, that the wallet id is read at every call, and that
/// the shared core's refusals come through as ``ContactFailure``.
@MainActor
final class ContactBookWiringTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.contactWiring.prefs"
    private let mainnetSuiteName = "com.rjnr.pocketnode.tests.contactWiring.mainnetPrefs"

    private var directory: URL!
    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!
    private var sync: SyncService!
    private var store: WalletStore!
    private var book: ContactBookService!

    private let addressA = SendFixtures.testnetAddress
    private let addressB = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgcexzrj"

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.contactWiring-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
        sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
        store = WalletStore(directory: directory)
        try store.save(record("w1", address: addressA))
        try store.beginAdd(record("w2", address: addressB))
        try store.commitAdd(id: "w2")
        book = AppContainer.makeContactBook(sync: sync, walletStore: store)
    }

    override func tearDown() async throws {
        await sync.shutdown()
        sync = nil
        book = nil
        defaults.removePersistentDomain(forName: suiteName)
        UserDefaults.standard.removePersistentDomain(forName: mainnetSuiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func record(_ id: String, address: String) -> WalletRecord {
        WalletRecord(id: id, name: "Wallet \(id)", type: WalletCreator.typeMnemonic,
                     derivationPath: WalletCreator.derivationPath, mainnetAddress: "",
                     testnetAddress: address, createdAt: 0)
    }

    private func added(_ outcome: ContactOutcome, file: StaticString = #filePath, line: UInt = #line) -> Contact? {
        guard case .saved(let contact) = outcome else {
            XCTFail("expected a saved contact, got \(outcome)", file: file, line: line)
            return nil
        }
        return contact
    }

    // MARK: - Wallet id at call time

    func testTheWalletIdIsReadAtEveryCallNotCapturedOnce() async throws {
        // The first wallet is active when the book is built.
        let firstOutcome = try await book.add(name: "Alice", address: addressA, notes: nil)
        XCTAssertEqual(added(firstOutcome)?.walletId, "w1")

        try store.setActive("w2", now: 5)
        let secondOutcome = try await book.add(name: "Bob", address: addressB, notes: nil)

        XCTAssertEqual(added(secondOutcome)?.walletId, "w2", "the row carries the wallet that was active when it was added")
    }

    func testTheListFollowsTheActiveWalletToo() async throws {
        _ = try await book.add(name: "Alice", address: addressA, notes: nil)
        try store.setActive("w2", now: 5)
        _ = try await book.add(name: "Bob", address: addressB, notes: nil)

        let forSecond = try await book.pickerContacts(matching: "")
        XCTAssertEqual(forSecond.map(\.name), ["Bob"], "the first wallet's contact is not shown to the second")

        try store.setActive("w1", now: 6)
        let forFirst = try await book.pickerContacts(matching: "")
        XCTAssertEqual(forFirst.map(\.name), ["Alice"])
    }

    func testNoReadableWalletMeansNoActiveWalletOnAnAddAndAnEmptyList() async throws {
        let emptyDirectory = directory.appendingPathComponent("empty")
        try FileManager.default.createDirectory(at: emptyDirectory, withIntermediateDirectories: true)
        let bare = AppContainer.makeContactBook(sync: sync, walletStore: WalletStore(directory: emptyDirectory))

        let outcome = try await bare.add(name: "Alice", address: addressA, notes: nil)
        XCTAssertEqual(outcome, .failed(.noActiveWallet))
        let listed = try await bare.pickerContacts(matching: "")
        XCTAssertTrue(listed.isEmpty)
    }

    // MARK: - Database and network

    func testTheBookUsesTheActiveNetworksDatabaseFile() async throws {
        _ = try await book.add(name: "Alice", address: addressA, notes: nil)
        await sync.shutdown()

        // The same folder, opened again on testnet, still has the row ...
        let reopened = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
        let testnetBook = AppContainer.makeContactBook(sync: reopened, walletStore: store)
        let testnetRows = try await testnetBook.pickerContacts(matching: "")
        XCTAssertEqual(testnetRows.map(\.name), ["Alice"])
        await reopened.shutdown()

        // ... and on mainnet it is a different file with nothing in it.
        UserDefaults.standard.removePersistentDomain(forName: mainnetSuiteName)
        let mainnetDefaults = try XCTUnwrap(UserDefaults(suiteName: mainnetSuiteName))
        let mainnetPreferences = UserDefaultsPreferences(defaults: mainnetDefaults)
        mainnetPreferences.setSelectedNetwork(network: .mainnet)
        let mainnetSync = SyncService(
            lightClient: LightClientService(network: .mainnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: mainnetPreferences,
            databaseDirectory: directory
        )
        let mainnetBook = AppContainer.makeContactBook(sync: mainnetSync, walletStore: store)
        let mainnetRows = try await mainnetBook.pickerContacts(matching: "")
        XCTAssertTrue(mainnetRows.isEmpty, "contacts are per network")
        XCTAssertEqual(mainnetBook.network, NetworkType.mainnet)
        XCTAssertNotEqual(
            SyncService.databasePath(network: .testnet, in: directory),
            SyncService.databasePath(network: .mainnet, in: directory)
        )
        await mainnetSync.shutdown()
        sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
    }

    func testTheBookIsBoundToTheNetworkOfTheSyncStack() {
        XCTAssertEqual(book.network, NetworkType.testnet)
    }

    // MARK: - Refusals from the shared core

    func testAnAddressOnTheOtherNetworkIsRefusedAsWrongNetwork() async throws {
        let outcome = try await book.add(name: "Alice", address: SendFixtures.mainnetAddress, notes: nil)

        XCTAssertEqual(outcome, .failed(.wrongNetwork(expected: "testnet", actual: "mainnet")))
    }

    func testTheSharedCoresOtherRefusalsComeThroughByName() async throws {
        let invalid = try await book.add(name: "Alice", address: "not-an-address", notes: nil)
        XCTAssertEqual(invalid, .failed(.invalidAddress))

        let noName = try await book.add(name: "   ", address: addressA, notes: nil)
        XCTAssertEqual(noName, .failed(.invalidName))

        let longNotes = try await book.add(name: "Alice", address: addressA, notes: String(repeating: "x", count: 257))
        XCTAssertEqual(longNotes, .failed(.notesTooLong))

        let savedOutcome = try await book.add(name: "Alice", address: addressA, notes: nil)
        let saved = added(savedOutcome)
        let duplicate = try await book.add(name: "Alice again", address: addressA, notes: nil)
        let savedId = try XCTUnwrap(saved?.id)
        XCTAssertEqual(duplicate, .failed(.duplicate(existingId: savedId)))

        let missing = try await book.update(id: "nope", name: "X", notes: nil)
        XCTAssertEqual(missing, .failed(.notFound(id: "nope")))
    }

    // MARK: - Round trips

    func testAddUpdateAndDeleteRoundTrip() async throws {
        let addOutcome = try await book.add(name: " Alice ", address: addressA, notes: " Rent ")
        let saved = try XCTUnwrap(added(addOutcome))
        XCTAssertEqual(saved.name, "Alice")
        XCTAssertEqual(saved.notes, "Rent")
        XCTAssertEqual(saved.network, "testnet")
        XCTAssertEqual(saved.useCount, 0)

        let updateOutcome = try await book.update(id: saved.id, name: "Alice B", notes: "Rent due")
        let updated = try XCTUnwrap(added(updateOutcome))
        XCTAssertEqual(updated.name, "Alice B")
        XCTAssertEqual(updated.address, addressA, "the address cannot change")

        let byAddress = try await book.contact(address: addressA)
        XCTAssertEqual(byAddress?.id, saved.id)
        let found = try await book.search("alice b")
        XCTAssertEqual(found.map(\.id), [saved.id])

        let deleted = try await book.delete(id: saved.id)
        XCTAssertEqual(added(deleted)?.id, saved.id)
        let gone = try await book.contact(id: saved.id)
        XCTAssertNil(gone)
    }

    func testMarkUsedFloatsAContactToTheTopOfThePicker() async throws {
        let aliceOutcome = try await book.add(name: "Alice", address: addressA, notes: nil)
        let alice = try XCTUnwrap(added(aliceOutcome))
        _ = try await book.add(name: "Bob", address: addressB, notes: nil)
        let before = try await book.pickerContacts(matching: "")
        XCTAssertEqual(before.map(\.name), ["Alice", "Bob"])

        // Bob is used, so he leads even though Alice sorts first.
        await book.markUsed(address: addressB)
        await book.markUsed(address: "ckt1nobodyhasthisaddress")

        let after = try await book.pickerContacts(matching: "")
        XCTAssertEqual(after.map(\.name), ["Bob", "Alice"])
        XCTAssertEqual(after.first?.useCount, 1)
        XCTAssertNotNil(after.first?.lastUsedAt)
        let untouched = try await book.contact(id: alice.id)
        XCTAssertEqual(untouched?.useCount, 0)
    }

    func testTheStreamReEmitsWhenARowChanges() async throws {
        var iterator = book.contacts().makeAsyncIterator()
        let first = await iterator.next()
        XCTAssertEqual(first?.count, 0)

        _ = try await book.add(name: "Alice", address: addressA, notes: nil)
        let second = await iterator.next()

        XCTAssertEqual(second?.map(\.name), ["Alice"])
    }
}
