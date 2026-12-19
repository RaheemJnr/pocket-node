import XCTest

@testable import PocketNode

/// The Send screen's contact picker: what it lists, in what order, and what
/// choosing a contact does to the form.
@MainActor
final class SendContactPickerTests: XCTestCase {

    private var service: FakeSendService!
    private var book: FakeContactBook!
    private var model: SendViewModel!

    private func used(_ contact: Contact, _ count: Int) -> Contact {
        Contact(
            id: contact.id, name: contact.name, address: contact.address,
            notes: contact.notes, lastUsedAt: 1, useCount: count
        )
    }

    override func setUp() async throws {
        service = FakeSendService()
        // Carol is used most, Alice once, Bob never.
        book = FakeContactBook([
            used(ContactFixtures.alice, 1),
            ContactFixtures.bob,
            used(ContactFixtures.carol, 5),
        ])
        model = SendViewModel(service: service, amountLocale: .enUS, contacts: book)
    }

    override func tearDown() async throws {
        service = nil
        book = nil
        model = nil
    }

    // MARK: - Picking

    func testPickingAContactFillsTheRecipient() {
        model.isContactPickerPresented = true

        model.pickContact(ContactFixtures.alice)

        XCTAssertEqual(model.recipient, SendFixtures.testnetAddress)
        XCTAssertFalse(model.isContactPickerPresented, "choosing closes the sheet")
        XCTAssertEqual(model.addressIndicator?.message, "Recognized address format")
    }

    func testPickingReplacesWhatWasTypedAndLeavesTheAmountAlone() {
        model.updateRecipient("ckt1typed")
        model.updateAmount("100")

        model.pickContact(ContactFixtures.alice)

        XCTAssertEqual(model.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(model.amount, "100")
    }

    func testPickingNeverReachesTheKeyOrTheBook() {
        model.pickContact(ContactFixtures.alice)

        XCTAssertTrue(service.sendCalls.isEmpty)
        XCTAssertTrue(service.previewCalls.isEmpty)
        XCTAssertTrue(book.markedUsed.isEmpty, "a use is counted when a send is accepted, not when a contact is picked")
    }

    func testPickingDropsAnOpenReview() async {
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")
        await model.submit()
        XCTAssertNotNil(model.review)

        model.pickContact(ContactFixtures.bob)

        XCTAssertNil(model.review, "the reviewed draft is gone once the recipient changes")
    }

    // MARK: - Listing

    func testTheEmptyQueryListsTheMostUsedFirstThenTheRest() async throws {
        let picker = try XCTUnwrap(model.makeContactPicker())

        await picker.load()

        XCTAssertEqual(picker.contacts.map(\.name), ["Carol", "Alice", "Bob"])
        XCTAssertFalse(picker.isLoading)
    }

    func testNobodyIsListedTwice() async throws {
        let picker = try XCTUnwrap(model.makeContactPicker())

        await picker.load()

        XCTAssertEqual(Set(picker.contacts.map(\.id)).count, picker.contacts.count)
    }

    func testAnUnusedBookListsEveryoneByName() async throws {
        book = FakeContactBook([ContactFixtures.bob, ContactFixtures.alice])
        model = SendViewModel(service: service, amountLocale: .enUS, contacts: book)
        let picker = try XCTUnwrap(model.makeContactPicker())

        await picker.load()

        XCTAssertEqual(picker.contacts.map(\.name), ["Alice", "Bob"])
    }

    func testTypingSearchesInsteadOfListing() async throws {
        let picker = try XCTUnwrap(model.makeContactPicker())
        await picker.load()

        picker.updateQuery("bo")
        await waitForCondition { picker.contacts.map(\.name) == ["Bob"] }

        XCTAssertEqual(picker.contacts.map(\.name), ["Bob"])
        XCTAssertEqual(book.pickerCalls.last, "bo")
    }

    func testTheEmptyLinesAreAndroidsTwo() async throws {
        book = FakeContactBook()
        model = SendViewModel(service: service, amountLocale: .enUS, contacts: book)
        let picker = try XCTUnwrap(model.makeContactPicker())
        await picker.load()
        XCTAssertEqual(
            picker.emptyMessage,
            "No saved contacts yet. Add one from Settings, then Address Book."
        )

        picker.updateQuery("zzz")
        await waitForCondition { !self.book.pickerCalls.dropFirst().isEmpty }
        await Task.yield()
        XCTAssertEqual(picker.emptyMessage, "No matches for \"zzz\"")
    }

    func testAStorageFailureIsNotPassedOffAsAnEmptyBook() async throws {
        book.searchError = NSError(domain: "db", code: 1)
        let picker = try XCTUnwrap(model.makeContactPicker())

        picker.updateQuery("a")
        await waitForCondition { picker.loadFailed }

        XCTAssertTrue(picker.contacts.isEmpty)
        XCTAssertEqual(picker.emptyMessage, ContactsCopy.genericLoad)
    }

    func testWithoutABookTheFormHasNoPicker() {
        let bare = SendViewModel(service: service, amountLocale: .enUS)

        XCTAssertFalse(bare.hasContactBook)
        XCTAssertNil(bare.makeContactPicker())
    }

    // MARK: - Ordering rule on its own

    func testRecentFirstKeepsTheRecentOrderAndDropsDuplicatesFromTheRest() {
        let ordered = contactsRecentFirst(
            recent: [ContactFixtures.carol, ContactFixtures.alice],
            all: [ContactFixtures.alice, ContactFixtures.bob, ContactFixtures.carol]
        )

        XCTAssertEqual(ordered.map(\.id), ["c", "a", "b"])
    }

    func testRecentFirstWithNothingRecentIsTheWholeBookAsGiven() {
        let all = [ContactFixtures.alice, ContactFixtures.bob]

        XCTAssertEqual(contactsRecentFirst(recent: [], all: all), all)
    }
}
