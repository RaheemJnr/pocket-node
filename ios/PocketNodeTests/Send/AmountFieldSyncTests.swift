import SwiftUI
import UIKit
import XCTest
@testable import PocketNode

/// The amount field and the amount the model holds must never differ, however
/// fast the keys arrive. The real field, typed into at several speeds.
@MainActor
final class AmountFieldSyncTests: XCTestCase {

    /// Pauses between keys, in milliseconds. A pause of a turn or two is what
    /// lets a keystroke arrive while the last one is still being mirrored.
    private static let pauses: [Double] = [0, 1, 2, 4, 8, 12, 16, 20, 33]
    /// Enough to catch a key lost in one try of twelve about 98 times in 100,
    /// and short enough for CI. Raise it to 30 when the fields change.
    private static let rounds = 6
    /// A key that stays costs the full wait each time. Stopping here keeps a
    /// real failure, and its details, inside the CI time limit.
    private static let maxFailures = 3

    private var window: UIWindow!

    override func tearDown() async throws {
        window?.rootViewController = nil
        window?.isHidden = true
        window = nil
    }

    func testTheSendAmountFieldAndTheModelNeverDiffer() throws {
        let service = FakeSendService()
        let model = SendViewModel(service: service, amountLocale: .enUS)
        let field = try host(
            SendView(model: model, theme: .light, makeScanner: { _ in fatalError() }, onFinished: {})
        )

        let failures = typeRepeatedly(into: field, text: "12.5") { model.amount }

        XCTAssertEqual(failures, [], "\(failures.count) differed, stops at \(Self.maxFailures)")
        XCTAssertEqual(model.amountShannons, 1_250_000_000, "what the total is made from")
    }

    func testTheDepositAmountFieldAndTheDraftNeverDiffer() throws {
        let service = FakeDaoService()
        let model = DaoViewModel(
            service: service, amountLocale: AmountLocaleStore.enUS, sleeper: RecordingSleeper()
        )
        let field = try host(DaoDepositSheet(model: model, theme: .light))

        let failures = typeRepeatedly(into: field, text: "102.5") { service.depositDraft }

        XCTAssertEqual(failures, [], "\(failures.count) differed, stops at \(Self.maxFailures)")
    }

    /// A ninth decimal and a letter leave the field again at any speed, with
    /// the reason still under it. One test each: on a slow machine the two
    /// together could pass the CI time limit.
    func testARefusedNinthDecimalLeavesTheSendAmountField() throws {
        try checkThatTheSendAmountFieldDrops("9")
    }

    func testARefusedLetterLeavesTheSendAmountField() throws {
        try checkThatTheSendAmountFieldDrops("x")
    }

    private func checkThatTheSendAmountFieldDrops(_ refused: String) throws {
        let model = SendViewModel(service: FakeSendService(), amountLocale: .enUS)
        let field = try host(
            SendView(model: model, theme: .light, makeScanner: { _ in fatalError() }, onFinished: {})
        )

        let failures = typeRepeatedly(into: field, text: "1.12345678", then: refused) { model.amount }

        XCTAssertEqual(failures, [], "\(failures.count) differed, stops at \(Self.maxFailures)")
        XCTAssertNotNil(model.amountErrorText)
    }

    func testARefusedKeyLeavesTheDepositAmountField() throws {
        let service = FakeDaoService()
        let model = DaoViewModel(
            service: service, amountLocale: AmountLocaleStore.enUS, sleeper: RecordingSleeper()
        )
        let field = try host(DaoDepositSheet(model: model, theme: .light))

        let failures = typeRepeatedly(into: field, text: "102.12345678", then: "9") { service.depositDraft }

        XCTAssertEqual(failures, [], "\(failures.count) differed, stops at \(Self.maxFailures)")
        XCTAssertNotNil(model.depositInputErrorText)
    }

    /// A dropped delete would leave the model with more than the field shows.
    func testDeletingFastTakesTheSameDigitsFromTheFieldAndTheModel() throws {
        let model = SendViewModel(service: FakeSendService(), amountLocale: .enUS)
        let field = try host(
            SendView(model: model, theme: .light, makeScanner: { _ in fatalError() }, onFinished: {})
        )
        var failures: [String] = []
        search: for round in 0..<Self.rounds {
            for pause in Self.pauses {
                while field.hasText { field.deleteBackward() }
                spin(100)
                field.insertText("1000000")
                spin(100)
                for _ in 0..<4 {
                    field.deleteBackward()
                    if pause > 0 { spin(pause) }
                }
                spin(100)
                let shown = field.text ?? ""
                if shown != "100" || model.amount != "100" {
                    failures.append("round \(round), \(pause) ms: field \(shown), model \(model.amount)")
                    if failures.count == Self.maxFailures { break search }
                }
            }
        }

        XCTAssertEqual(failures, [], "\(failures.count) differed, stops at \(Self.maxFailures)")
    }

    /// An amount set without a key, and cleared again, reaches the field.
    func testAnAmountSetByTheModelReachesTheSendField() async throws {
        let service = FakeSendService()
        service.maxSendable = 500 * SendFixtures.ckb
        let model = SendViewModel(service: service, amountLocale: .enUS)
        model.updateRecipient(SendFixtures.testnetAddress)
        let field = try host(
            SendView(model: model, theme: .light, makeScanner: { _ in fatalError() }, onFinished: {})
        )

        await model.setMaxAmount()
        settle(200) { field.text == model.amount }
        XCTAssertFalse(model.amount.isEmpty)
        XCTAssertEqual(field.text, model.amount)

        model.applyPrefill(SendFixtures.testnetAddress)
        settle(200) { field.text == "" }
        XCTAssertEqual(field.text, "")
    }

    // MARK: - Helpers

    private func host(_ view: some View) throws -> UITextField {
        let scene = try XCTUnwrap(
            UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first
        )
        window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: view)
        window.makeKeyAndVisible()
        spin(500)
        let field = try XCTUnwrap(Self.decimalField(in: window), "no amount field")
        XCTAssertTrue(field.becomeFirstResponder())
        spin(500)
        return field
    }

    private static func decimalField(in view: UIView) -> UITextField? {
        if let field = view as? UITextField, field.keyboardType == .decimalPad { return field }
        for sub in view.subviews {
            if let found = decimalField(in: sub) { return found }
        }
        return nil
    }

    private func spin(_ milliseconds: Double) {
        RunLoop.current.run(until: Date().addingTimeInterval(milliseconds / 1000))
    }

    /// Waits for a redraw of the field, which on a loaded Mac can take longer
    /// than 100 ms. Only for what the field shows: the amount the app holds
    /// changes with the key itself, so it is never given this time.
    private func settle(_ atLeast: Double, _ isDone: () -> Bool) {
        spin(atLeast)
        let deadline = Date().addingTimeInterval(3)
        while !isDone(), Date() < deadline { spin(20) }
    }

    /// One line for each round that ended with the field, the model and the
    /// typed text not all the same.
    private func typeRepeatedly(
        into field: UITextField, text: String, then refused: String = "", held: () -> String
    ) -> [String] {
        var failures: [String] = []
        for round in 0..<Self.rounds {
            for pause in Self.pauses {
                while field.hasText { field.deleteBackward() }
                spin(100)
                for key in text + refused {
                    field.insertText(String(key))
                    if pause > 0 { spin(pause) }
                }
                spin(100)
                let kept = held()
                // A refused key leaves the field one redraw later.
                if !refused.isEmpty { settle(0) { field.text == text } }
                let shown = field.text ?? ""
                if shown != text || kept != text {
                    failures.append("round \(round), \(pause) ms: field \(shown), model \(kept)")
                    if failures.count == Self.maxFailures { return failures }
                }
            }
        }
        return failures
    }
}
