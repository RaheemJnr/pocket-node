import XCTest

/// The address book, offline: add a contact from Settings, see it listed, pick
/// it in Send, and delete it.
///
/// Every test launches with `POCKETNODE_RESET_CONTACTS`, because contacts
/// outlive a wallet reset (by design) and the seeded wallet's id is fixed.
@MainActor
final class ContactsUITests: XCTestCase {

    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    // MARK: - Helpers

    private func launch() -> XCUIApplication {
        M3UITest.launch(extraEnvironment: ["POCKETNODE_RESET_CONTACTS": "1"])
    }

    private func openAddressBook(_ app: XCUIApplication) {
        let settings = app.buttons["root.settings"]
        XCTAssertTrue(settings.waitForExistence(timeout: 30), "Home never came up")
        settings.tap()
        let row = app.buttons["settings.addressBook"]
        XCTAssertTrue(row.waitForExistence(timeout: 10), "Settings has no Address Book row")
        row.tap()
        XCTAssertTrue(element(app, "contacts.root").waitForExistence(timeout: 10), "the address book did not open")
    }

    private func addContact(_ app: XCUIApplication, name: String, address: String) {
        app.buttons["contacts.add"].tap()
        let nameField = app.textFields["contacts.add.name"]
        XCTAssertTrue(nameField.waitForExistence(timeout: 10))
        M3UITest.type(name, into: nameField)
        M3UITest.type(address, into: app.textFields["contacts.add.address"])
        app.buttons["contacts.add.save"].tap()
    }

    /// Any element with this identifier. SwiftUI turns a combined or contained
    /// accessibility element into a different element type depending on its
    /// children, so a type-specific query is brittle for the screen roots.
    private func element(_ app: XCUIApplication, _ identifier: String) -> XCUIElement {
        app.descendants(matching: .any)[identifier].firstMatch
    }

    private func back(_ app: XCUIApplication) {
        app.navigationBars.buttons.element(boundBy: 0).tap()
    }

    // MARK: - Tests

    func testAddAContactFromSettingsThenPickItInSend() throws {
        let app = launch()
        openAddressBook(app)
        XCTAssertTrue(element(app, "contacts.empty").waitForExistence(timeout: 10), "a fresh book shows the empty state")

        addContact(app, name: "Alice", address: M3UITest.testnetAddress)

        XCTAssertTrue(app.staticTexts["Alice"].waitForExistence(timeout: 10), "the new contact is not in the list")
        XCTAssertFalse(element(app, "contacts.empty").exists)

        // Back to Home, then Send, and pick the contact.
        back(app)
        back(app)
        let send = app.buttons["home.send"]
        XCTAssertTrue(send.waitForExistence(timeout: 15), "Home did not come back")
        send.tap()
        XCTAssertTrue(app.textFields["send.recipient"].waitForExistence(timeout: 15))

        let picker = app.buttons["send.contactPicker"]
        XCTAssertTrue(picker.waitForExistence(timeout: 10), "Send has no contacts button")
        picker.tap()
        XCTAssertTrue(element(app, "send.contactPicker.sheet").waitForExistence(timeout: 10), "the picker sheet did not open")
        let row = app.buttons["send.contactPicker.row"].firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 10), "the picker does not list the contact")
        row.tap()

        M3UITest.assertValue(
            of: app.textFields["send.recipient"],
            equals: M3UITest.testnetAddress,
            "choosing a contact fills the recipient"
        )
    }

    func testDeleteAContactWithASwipeAndAConfirmation() throws {
        let app = launch()
        openAddressBook(app)
        addContact(app, name: "Alice", address: M3UITest.testnetAddress)
        let name = app.staticTexts["Alice"]
        XCTAssertTrue(name.waitForExistence(timeout: 10))

        name.swipeLeft()
        let delete = app.buttons["Delete"].firstMatch
        XCTAssertTrue(delete.waitForExistence(timeout: 5), "swiping a row does not offer Delete")
        delete.tap()

        // The confirmation comes first: cancelling keeps the contact.
        let cancel = app.alerts.buttons["Cancel"]
        XCTAssertTrue(cancel.waitForExistence(timeout: 5), "Delete did not ask for confirmation")
        cancel.tap()
        XCTAssertTrue(app.staticTexts["Alice"].exists, "cancelling deleted the contact")

        app.staticTexts["Alice"].swipeLeft()
        app.buttons["Delete"].firstMatch.tap()
        app.alerts.buttons["Delete"].firstMatch.tap()

        XCTAssertTrue(element(app, "contacts.empty").waitForExistence(timeout: 10), "the contact is still listed")
    }

    func testAnAddressOnTheOtherNetworkIsRefusedWithTheNetworkNamed() throws {
        let app = launch()
        openAddressBook(app)

        addContact(app, name: "Mallory", address: M3UITest.mainnetAddress)

        M3UITest.assertLabel(
            "contacts.add.error",
            equals: "This address is for mainnet; switch networks or pick a different address",
            in: app
        )
        XCTAssertTrue(app.textFields["contacts.add.name"].exists, "the form stays up on a refusal")
    }

    func testAContactWithTheSameAddressOffersTheExistingOne() throws {
        let app = launch()
        openAddressBook(app)
        addContact(app, name: "Alice", address: M3UITest.testnetAddress)
        XCTAssertTrue(app.staticTexts["Alice"].waitForExistence(timeout: 10))

        addContact(app, name: "Alice again", address: M3UITest.testnetAddress)

        M3UITest.assertLabel("contacts.add.error", equals: "An existing contact already uses this address", in: app)
        let existing = app.buttons["contacts.add.viewExisting"]
        XCTAssertTrue(existing.waitForExistence(timeout: 5))
        existing.tap()
        XCTAssertTrue(element(app, "contacts.detail.root").waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["contacts.detail.name"].firstMatch.waitForExistence(timeout: 5))
        M3UITest.assertLabel("contacts.detail.name", equals: "Alice", in: app)
    }
}
