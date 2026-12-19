@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

@MainActor
final class AddContactViewModelTests: XCTestCase {

    private var book: FakeContactBook!
    private var model: AddContactViewModel!

    override func setUp() async throws {
        book = FakeContactBook()
        model = AddContactViewModel(book: book)
    }

    override func tearDown() async throws {
        model = nil
        book = nil
    }

    private func fill(name: String = "Alice", address: String = SendFixtures.testnetAddress, notes: String = "") {
        model.updateName(name)
        model.updateAddress(address)
        model.updateNotes(notes)
    }

    // MARK: - Success

    func testASavedContactEndsTheFormAndReachesTheBook() async {
        fill(notes: "  Rent  ")

        await model.save()

        XCTAssertNotNil(model.savedContact)
        XCTAssertNil(model.errorMessage)
        XCTAssertEqual(book.addCalls.count, 1)
        XCTAssertEqual(book.addCalls.first?.name, "Alice")
        XCTAssertEqual(book.addCalls.first?.address, SendFixtures.testnetAddress)
        XCTAssertEqual(book.addCalls.first?.notes, "Rent", "notes are trimmed")
    }

    func testBlankNotesAreSentAsNone() async {
        fill(notes: "   ")

        await model.save()

        XCTAssertNil(book.addCalls.first?.notes)
    }

    func testThePastedAddressIsTrimmed() {
        model.updateAddress("  \(SendFixtures.testnetAddress)\n")

        XCTAssertEqual(model.address, SendFixtures.testnetAddress)
    }

    func testAPrefilledAddressStartsInTheField() {
        let prefilled = AddContactViewModel(book: book, prefilledAddress: " \(SendFixtures.testnetAddress) ")

        XCTAssertEqual(prefilled.address, SendFixtures.testnetAddress)
    }

    // MARK: - Required fields

    func testNameAndAddressAreRequiredBeforeAnythingIsAsked() async {
        await model.save()
        XCTAssertEqual(model.errorMessage, ContactsCopy.requiredError)

        fill(name: "Alice", address: "")
        await model.save()
        XCTAssertEqual(model.errorMessage, ContactsCopy.requiredError)

        fill(name: "   ", address: SendFixtures.testnetAddress)
        await model.save()
        XCTAssertEqual(model.errorMessage, ContactsCopy.requiredError)

        XCTAssertTrue(book.addCalls.isEmpty)
    }

    // MARK: - Every refusal maps to its copy

    private func refuse(_ failure: ContactFailure) async {
        book.addOutcome = .failed(failure)
        fill()
        await model.save()
    }

    func testInvalidAddress() async {
        await refuse(.invalidAddress)

        XCTAssertEqual(model.errorMessage, "Address could not be decoded. Check the format.")
        XCTAssertNil(model.savedContact)
    }

    func testWrongNetworkNamesTheAddressesNetwork() async {
        await refuse(.wrongNetwork(expected: "testnet", actual: "mainnet"))

        XCTAssertEqual(
            model.errorMessage,
            "This address is for mainnet; switch networks or pick a different address"
        )
    }

    func testDuplicateOffersTheExistingContact() async {
        await refuse(.duplicate(existingId: "abc"))

        XCTAssertEqual(model.errorMessage, "An existing contact already uses this address")
        XCTAssertEqual(model.duplicateContactId, "abc")
    }

    func testInvalidName() async {
        await refuse(.invalidName)

        XCTAssertEqual(model.errorMessage, "Name must be 1-64 characters")
        XCTAssertNil(model.duplicateContactId)
    }

    func testNotesTooLong() async {
        await refuse(.notesTooLong)

        XCTAssertEqual(model.errorMessage, "Notes must be 256 characters or fewer")
    }

    func testNoActiveWallet() async {
        await refuse(.noActiveWallet)

        XCTAssertEqual(model.errorMessage, "No active wallet to scope this contact to")
    }

    func testAnUnnamedFailureAndAStorageErrorBothSayCouldNotSave() async {
        await refuse(.generic)
        XCTAssertEqual(model.errorMessage, "Could not save contact")

        book.addOutcome = nil
        book.addError = NSError(domain: "db", code: 1)
        await model.save()
        XCTAssertEqual(model.errorMessage, "Could not save contact")
        XCTAssertNil(model.savedContact)
    }

    func testEditingAfterARefusalClearsIt() async {
        await refuse(.duplicate(existingId: "abc"))

        model.updateAddress("ckt1other")

        XCTAssertNil(model.errorMessage)
        XCTAssertNil(model.duplicateContactId)
    }

    func testASecondTapWhileSavingDoesNotAddTwice() async {
        fill()
        book.onAdd = { [weak self] in
            // Re-enter exactly where a second tap would land.
            await self?.model.save()
        }

        await model.save()

        XCTAssertEqual(book.addCalls.count, 1)
    }

    // MARK: - Failure mapping from the shared core

    func testEveryContactErrorOfTheSharedCoreMapsToAFailureAndCopy() {
        let cases: [(ContactRepository.ContactError, ContactFailure)] = [
            (ContactRepository.ContactErrorInvalidAddress.shared, .invalidAddress),
            (ContactRepository.ContactErrorWrongNetwork(expected: .testnet, actual: .mainnet),
             .wrongNetwork(expected: "testnet", actual: "mainnet")),
            (ContactRepository.ContactErrorDuplicateAddress(existingId: "x"), .duplicate(existingId: "x")),
            (ContactRepository.ContactErrorInvalidName.shared, .invalidName),
            (ContactRepository.ContactErrorNotesTooLong.shared, .notesTooLong),
            (ContactRepository.ContactErrorNoActiveWallet.shared, .noActiveWallet),
            (ContactRepository.ContactErrorNotFound(id: "y"), .notFound(id: "y")),
        ]
        for (error, expected) in cases {
            let mapped = ContactFailure(error)
            XCTAssertEqual(mapped, expected)
            XCTAssertFalse(ContactsCopy.message(for: mapped).isEmpty)
        }
    }
}
