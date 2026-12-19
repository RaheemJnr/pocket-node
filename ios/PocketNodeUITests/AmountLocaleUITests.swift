import XCTest

/// Typing amounts on a Spanish (es_ES) phone, where the decimal pad's
/// separator key is a comma.
///
/// Before locale-aware input this was a dead end: the comma was refused and a
/// fraction could not be typed at all. The Send review sheet cannot be reached
/// offline (no balance, and 1.5 CKB is under the 61 CKB minimum), so the Send
/// half checks what the form does with the typed text, and the DAO half,
/// which has a fixture balance, follows the amount through to its review.
@MainActor
final class AmountLocaleUITests: XCTestCase {

    private static let spanish = ["-AppleLanguages", "(es)", "-AppleLocale", "es_ES"]
    private static let russian = ["-AppleLanguages", "(ru)", "-AppleLocale", "ru_RU"]

    /// es_ES groups with a point, so the shared parser reports a typed point
    /// as a thousands separator. The app runs in Spanish, so the reason does.
    private static let groupingCopy = "Escribe el importe sin separadores de miles ni espacios. Usa , para los decimales."

    override func setUp() {
        continueAfterFailure = false
    }

    private func attach(_ app: XCUIApplication, _ name: String) {
        let shot = XCTAttachment(screenshot: app.screenshot())
        shot.name = name
        shot.lifetime = .keepAlways
        add(shot)
    }

    func testSendAcceptsACommaAndRefusesAPointWithAReasonInSpanish() {
        let app = M3UITest.launchToSend(self, arguments: Self.spanish)

        let amount = app.textFields["send.amount"]
        M3UITest.type("1,5", into: amount)
        M3UITest.assertValue(of: amount, equals: "1,5", "the comma fraction is kept as typed")
        XCTAssertFalse(app.staticTexts["send.amountError"].firstMatch.exists, "nothing was refused")
        attach(app, "send-es-1,5")

        amount.typeText(".")
        let error = app.staticTexts["send.amountError"].firstMatch
        XCTAssertTrue(error.waitForExistence(timeout: 10), "a refused point says why")
        XCTAssertEqual(error.label, Self.groupingCopy)
        M3UITest.assertValue(of: amount, equals: "1,5", "the refused point does not linger")
        attach(app, "send-es-point-refused")

        // 1,5 reached validation as 1.5 CKB: under the minimum, not "Invalid amount".
        M3UITest.type(M3UITest.testnetAddress, into: app.textFields["send.recipient"])
        // Tapping the "Available" label (in Spanish) closes the keyboard.
        app.staticTexts["Disponible"].firstMatch.tap()
        app.buttons["send.submit"].firstMatch.tap()
        XCTAssertTrue(app.staticTexts["sendFailure.message"].firstMatch.waitForExistence(timeout: 15))
        M3UITest.assertLabel("sendFailure.message", equals: "La transferencia mínima es de 61 CKB", in: app)
    }

    /// ru_RU groups with a space, so there a typed point is the wrong decimal
    /// separator, refused and never reinterpreted.
    func testSendRefusesAPointAsTheWrongSeparatorInRussian() {
        let app = M3UITest.launchToSend(self, arguments: Self.russian)

        let amount = app.textFields["send.amount"]
        M3UITest.type("12,5", into: amount)
        M3UITest.assertValue(of: amount, equals: "12,5")

        amount.typeText(".")
        let error = app.staticTexts["send.amountError"].firstMatch
        XCTAssertTrue(error.waitForExistence(timeout: 10))
        XCTAssertEqual(error.label, "Для дробной части используйте знак «,» и не ставьте разделители тысяч.")
        M3UITest.assertValue(of: amount, equals: "12,5")
        attach(app, "send-ru-wrong-separator")
    }

    func testADaoDepositTypedWithACommaReachesTheReviewAsThatAmount() {
        let app = M3UITest.launch(
            route: "dao",
            extraEnvironment: ["POCKETNODE_DAO_FIXTURE": "1"],
            arguments: Self.spanish
        )
        let deposit = app.buttons["dao.deposit"]
        XCTAssertTrue(deposit.waitForExistence(timeout: 30))
        deposit.tap()

        let amount = app.textFields["dao.amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 10))
        let available = app.staticTexts["dao.available"].firstMatch
        XCTAssertTrue(available.waitForExistence(timeout: 10))
        XCTAssertTrue(available.label.hasSuffix(": 1.000,00 CKB"), "the fixture balance in es_ES: \(available.label)")
        amount.tap()
        amount.typeText("150,5")
        M3UITest.assertValue(of: amount, equals: "150,5")

        amount.typeText(".")
        let error = app.staticTexts["dao.amountError"].firstMatch
        XCTAssertTrue(error.waitForExistence(timeout: 10))
        XCTAssertEqual(error.label, Self.groupingCopy)
        M3UITest.assertValue(of: amount, equals: "150,5")
        attach(app, "dao-es-point-refused")

        amount.typeText("2")
        M3UITest.assertValue(of: amount, equals: "150,52")
        let continueButton = app.buttons["dao.continue"]
        _ = XCTWaiter().wait(
            for: [XCTNSPredicateExpectation(predicate: NSPredicate(format: "isEnabled == true"), object: continueButton)],
            timeout: 10
        )
        XCTAssertTrue(continueButton.isEnabled)
        attach(app, "dao-es-150,52")
        continueButton.tap()

        // The review shows the amount as it was typed: the same value, in the
        // same number format.
        M3UITest.assertLabel("dao.review.amount", equals: "150,52 CKB", in: app)
        attach(app, "dao-es-review")
        app.buttons["dao.review.cancel"].tap()
    }
}
