import Foundation
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The store's change notifications and the draft re-render they drive.
@MainActor
final class AmountLocaleStoreTests: XCTestCase {

    private final class Owner {}

    /// What the subscriber saw. A reference, so the handler mutates no
    /// captured variable.
    private final class Seen {
        var changes: [(old: String, new: String)] = []
    }

    private let es = AmountLocale.from(Locale(identifier: "es_ES"))
    private let en = AmountLocale.from(Locale(identifier: "en_US"))
    private let de = AmountLocale.from(Locale(identifier: "de_DE"))
    private let ar = AmountLocale.from(Locale(identifier: "ar_EG"))

    func testAChangeReachesTheSubscriberWithTheOldAndTheNewSymbols() {
        let store = AmountLocaleStore.fixed("es_ES")
        let owner = Owner()
        let seen = Seen()
        store.onChange(owner: owner) { old, new in seen.changes.append((old.decimalSeparator, new.decimalSeparator)) }

        store.update(to: Locale(identifier: "en_US"))

        XCTAssertEqual(seen.changes.map(\.old), [","])
        XCTAssertEqual(seen.changes.map(\.new), ["."])
        XCTAssertEqual(store.current, en)
    }

    func testTheSameSymbolsAreNotAChange() {
        let store = AmountLocaleStore.fixed("en_US")
        let owner = Owner()
        let seen = Seen()
        store.onChange(owner: owner) { old, new in seen.changes.append((old.decimalSeparator, new.decimalSeparator)) }

        store.update(to: Locale(identifier: "en_US"))

        XCTAssertTrue(seen.changes.isEmpty)
    }

    func testAGoneOwnerIsNoLongerCalled() {
        let store = AmountLocaleStore.fixed("en_US")
        let seen = Seen()
        do {
            let owner = Owner()
            store.onChange(owner: owner) { old, new in seen.changes.append((old.decimalSeparator, new.decimalSeparator)) }
        }

        store.update(to: Locale(identifier: "es_ES"))

        XCTAssertTrue(seen.changes.isEmpty)
    }

    func testTheDeviceStoreFollowsTheLocaleNotification() {
        let center = NotificationCenter()
        let store = AmountLocaleStore.followingDevice(center: center)
        XCTAssertEqual(store.current, AmountLocale.from(.autoupdatingCurrent))
        // The notification only rebuilds; with the device unchanged nothing moves.
        center.post(name: NSLocale.currentLocaleDidChangeNotification, object: nil)
        XCTAssertEqual(store.current, AmountLocale.from(.autoupdatingCurrent))
    }

    // MARK: - Re-render

    func testADraftIsWrittenOutAgainInTheNewSymbols() {
        XCTAssertEqual(AmountDraft.rerender("1,5", from: es, to: en), "1.5")
        XCTAssertEqual(AmountDraft.rerender("1.5", from: en, to: es), "1,5")
        XCTAssertEqual(AmountDraft.rerender("12,5", from: es, to: ar), "\u{0661}\u{0662}\u{066B}\u{0665}")
        XCTAssertEqual(AmountDraft.rerender("\u{0661}\u{0662}\u{066B}\u{0665}", from: ar, to: en), "12.5")
    }

    func testADraftThatStillMeansTheSameIsKeptAsTyped() {
        XCTAssertEqual(AmountDraft.rerender("007,50", from: es, to: de), "007,50")
        XCTAssertEqual(AmountDraft.rerender("100", from: es, to: en), "100")
    }

    func testTheSeparatorAloneEmptiesAndEmptyStaysEmpty() {
        XCTAssertEqual(AmountDraft.rerender(",", from: es, to: en), "")
        XCTAssertEqual(AmountDraft.rerender("", from: es, to: en), "")
    }

    /// A draft the old symbols refuse is left alone, never re-read.
    func testARefusedDraftIsLeftAlone() {
        XCTAssertEqual(AmountDraft.rerender("1.5", from: es, to: en), "1.5")
    }
}
