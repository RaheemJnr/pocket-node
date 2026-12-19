import XCTest

@testable import PocketNode

@MainActor
final class EditContactViewModelTests: XCTestCase {

    private var book: FakeContactBook!

    override func setUp() async throws {
        book = FakeContactBook([ContactFixtures.alice, ContactFixtures.bob])
    }

    override func tearDown() async throws {
        book = nil
    }

    func testTheFormStartsFromTheStoredContact() async {
        let model = EditContactViewModel(book: book, contactId: "a")
        XCTAssertTrue(model.isLoading)

        await model.load()

        XCTAssertFalse(model.isLoading)
        XCTAssertEqual(model.name, "Alice")
        XCTAssertEqual(model.address, SendFixtures.testnetAddress)
        XCTAssertEqual(model.notes, "Rent")
        XCTAssertNil(model.errorMessage)
    }

    func testAMissingContactSaysNotFound() async {
        let model = EditContactViewModel(book: book, contactId: "nope")

        await model.load()

        XCTAssertEqual(model.errorMessage, "Contact not found")
    }

    func testSavingSendsTheNewNameAndNotesAndEndsTheForm() async {
        let model = EditContactViewModel(book: book, contactId: "a")
        await model.load()
        model.updateName("Alice B")
        model.updateNotes("  New rent  ")

        await model.save()

        XCTAssertTrue(model.saved)
        XCTAssertEqual(book.updateCalls.count, 1)
        XCTAssertEqual(book.updateCalls.first?.id, "a")
        XCTAssertEqual(book.updateCalls.first?.name, "Alice B")
        XCTAssertEqual(book.updateCalls.first?.notes, "New rent")
        XCTAssertEqual(book.stored.first { $0.id == "a" }?.name, "Alice B")
    }

    func testClearingTheNotesClearsThem() async {
        let model = EditContactViewModel(book: book, contactId: "a")
        await model.load()
        model.updateNotes("   ")

        await model.save()

        XCTAssertTrue(model.saved)
        XCTAssertEqual(book.updateCalls.first?.notes, "")
        XCTAssertNil(book.stored.first { $0.id == "a" }?.notes)
    }

    func testTheAddressIsNeverPartOfTheUpdate() async {
        let model = EditContactViewModel(book: book, contactId: "a")
        await model.load()

        await model.save()

        XCTAssertEqual(book.stored.first { $0.id == "a" }?.address, SendFixtures.testnetAddress)
    }

    func testARefusedNameShowsItsCopyAndKeepsTheForm() async {
        let model = EditContactViewModel(book: book, contactId: "a")
        await model.load()
        book.updateOutcome = .failed(.invalidName)
        model.updateName("")

        await model.save()

        XCTAssertFalse(model.saved)
        XCTAssertEqual(model.errorMessage, "Name must be 1-64 characters")
    }

    func testNotesTooLongAndAMissingContactAreRefusedWithTheirCopy() async {
        let model = EditContactViewModel(book: book, contactId: "a")
        await model.load()

        book.updateOutcome = .failed(.notesTooLong)
        await model.save()
        XCTAssertEqual(model.errorMessage, "Notes must be 256 characters or fewer")

        book.updateOutcome = .failed(.notFound(id: "a"))
        await model.save()
        XCTAssertEqual(model.errorMessage, "Contact not found")
    }

    func testSavingBeforeTheContactLoadedDoesNothing() async {
        let model = EditContactViewModel(book: book, contactId: "a")

        await model.save()

        XCTAssertTrue(book.updateCalls.isEmpty)
        XCTAssertFalse(model.saved)
    }

    func testAStorageFailureOnLoadSaysSo() async {
        book.lookupError = NSError(domain: "db", code: 1)
        let model = EditContactViewModel(book: book, contactId: "a")

        await model.load()

        XCTAssertEqual(model.errorMessage, ContactsCopy.genericLoad)
    }
}
