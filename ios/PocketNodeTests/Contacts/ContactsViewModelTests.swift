import XCTest

@testable import PocketNode

@MainActor
final class ContactsViewModelTests: XCTestCase {

    private var book: FakeContactBook!
    private var model: ContactsViewModel!
    private var observing: Task<Void, Never>?

    override func setUp() async throws {
        book = FakeContactBook([ContactFixtures.bob, ContactFixtures.alice, ContactFixtures.carol])
        model = ContactsViewModel(book: book)
    }

    override func tearDown() async throws {
        observing?.cancel()
        observing = nil
        model = nil
        book = nil
    }

    private func startObserving() async {
        observing = Task { [model] in await model?.observe() }
        await waitForCondition { !self.model.isLoading }
    }

    func testTheListIsSortedByNameOnceTheBookAnswers() async {
        XCTAssertTrue(model.isLoading)

        await startObserving()

        XCTAssertEqual(model.contacts.map(\.name), ["Alice", "Bob", "Carol"])
        XCTAssertFalse(model.isEmptyBook)
    }

    func testAnEmptyBookShowsTheEmptyStateNotNoMatches() async {
        book = FakeContactBook()
        model = ContactsViewModel(book: book)

        await startObserving()

        XCTAssertTrue(model.isEmptyBook)
        XCTAssertTrue(model.contacts.isEmpty)
    }

    func testAnAddFromAnotherScreenAppearsWithoutARefresh() async {
        await startObserving()

        _ = try? await book.add(name: "Dave", address: "ckt1dave", notes: nil)
        await waitForCondition { self.model.contacts.count == 4 }

        XCTAssertEqual(model.contacts.map(\.name), ["Alice", "Bob", "Carol", "Dave"])
    }

    func testSearchListsTheMatchesAndAnEmptyQueryBringsBackTheBook() async {
        await startObserving()

        model.updateQuery("ali")
        await waitForCondition { self.model.contacts.map(\.name) == ["Alice"] }
        XCTAssertEqual(model.contacts.map(\.name), ["Alice"])
        XCTAssertTrue(model.isSearching)

        model.updateQuery("")
        XCTAssertEqual(model.contacts.map(\.name), ["Alice", "Bob", "Carol"])
    }

    func testASearchWithNoMatchIsNotTheEmptyBook() async {
        await startObserving()

        model.updateQuery("zzz")
        await waitForCondition { !self.book.searchCalls.isEmpty }
        await Task.yield()

        XCTAssertTrue(model.contacts.isEmpty)
        XCTAssertFalse(model.isEmptyBook, "no matches is a different screen from an empty book")
    }

    func testDeleteAsksForConfirmationFirst() async {
        await startObserving()

        model.requestDelete(ContactFixtures.bob)

        XCTAssertEqual(model.pendingDelete, ContactFixtures.bob)
        XCTAssertTrue(book.deleteCalls.isEmpty, "nothing is deleted before the user confirms")
    }

    func testCancellingTheConfirmationKeepsTheContact() async {
        await startObserving()
        model.requestDelete(ContactFixtures.bob)

        model.cancelDelete()
        await model.confirmDelete()

        XCTAssertNil(model.pendingDelete)
        XCTAssertTrue(book.deleteCalls.isEmpty)
        XCTAssertEqual(model.contacts.count, 3)
    }

    func testConfirmingDeletesAndTheListFollows() async {
        await startObserving()
        model.requestDelete(ContactFixtures.bob)

        await model.confirmDelete()
        await waitForCondition { self.model.contacts.count == 2 }

        XCTAssertEqual(book.deleteCalls, ["b"])
        XCTAssertEqual(model.contacts.map(\.name), ["Alice", "Carol"])
        XCTAssertNil(model.error)
    }

    func testAFailedDeleteSaysSo() async {
        await startObserving()
        book.deleteError = NSError(domain: "test", code: 1)
        model.requestDelete(ContactFixtures.bob)

        await model.confirmDelete()

        XCTAssertEqual(model.error, ContactsCopy.genericDelete)
        XCTAssertEqual(model.contacts.count, 3)
    }

    func testDeletingAContactThatIsAlreadyGoneIsNotAnError() async {
        await startObserving()
        book.deleteOutcome = .failed(.notFound(id: "b"))
        model.requestDelete(ContactFixtures.bob)

        await model.confirmDelete()

        XCTAssertNil(model.error)
    }

    func testStoppingTheObservationEndsTheStream() async {
        await startObserving()
        XCTAssertEqual(book.activeStreams, 1)

        observing?.cancel()
        await waitForCondition { self.book.activeStreams == 0 }

        XCTAssertEqual(book.activeStreams, 0)
    }
}
