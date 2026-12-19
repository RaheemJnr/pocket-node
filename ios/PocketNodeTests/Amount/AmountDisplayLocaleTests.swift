import Foundation
import Observation
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// Every human amount on screen in the device's number format: per-locale
/// goldens for Home, Send (form and review), the Nervos DAO card and review,
/// and the Activity row and detail sheet; the #497 fee identity under es_ES;
/// a change of locale redrawing what is on screen; and the CSV export staying
/// machine text whatever the locale.
///
/// Decimal separators and digits are asserted literally. ru_RU and de_CH group
/// with a mark CLDR moves between releases (U+00A0 or U+202F; U+2019 or "'"),
/// so their goldens write `_` for the grouping mark and take it from the
/// locale, the way `AmountLocaleFromTests` asserts it against the allowlist.
@MainActor
final class AmountDisplayLocaleTests: XCTestCase {

    private let ckb = SendFixtures.ckb

    /// 12,345.60 CKB.
    private let balanceShannons: Int64 = 1_234_560_000_000

    // MARK: - Goldens

    private struct Golden {
        let identifier: String
        /// 12,345.60 as a balance.
        let balance: String
        /// 12,345.00 as a review amount (two to eight decimals).
        let amount: String
        /// 12,345.001 as the review total.
        let total: String
        /// 0.001 as the trimmed fee.
        let fee: String
        /// 0.001 as the six-decimal fee estimate.
        let feeEstimate: String
        /// 1.23456789 as trimmed DAO earnings.
        let fine: String
        /// 150.52 as a DAO review row.
        let daoRow: String
        /// +12,345.60 as an incoming Activity row.
        let incoming: String
    }

    /// `text` with every `_` replaced by `identifier`'s grouping mark.
    private func grouped(_ text: String, _ identifier: String) -> String {
        text.replacingOccurrences(of: "_", with: AmountLocale.from(Locale(identifier: identifier)).groupingSeparator)
    }

    /// An en_US golden written out in ar_EG: Arabic-Indic digits, U+066B for
    /// the decimal and U+066C for the grouping. A transliteration of a literal,
    /// not a call into the code under test.
    private func arabic(_ text: String) -> String {
        String(text.map { ch -> String in
            if let digit = ch.wholeNumberValue, ch.isASCII {
                return String(UnicodeScalar(0x0660 + digit)!)
            }
            switch ch {
            case ".": return "\u{066B}"
            case ",": return "\u{066C}"
            default: return String(ch)
            }
        }.joined())
    }

    private var goldens: [Golden] {
        [
            Golden(
                identifier: "en_US", balance: "12,345.60", amount: "12,345.00 CKB", total: "12,345.001 CKB",
                fee: "0.001 CKB", feeEstimate: "~0.001000 CKB", fine: "1.23456789", daoRow: "150.52 CKB",
                incoming: "+12,345.60 CKB"
            ),
            Golden(
                identifier: "es_ES", balance: "12.345,60", amount: "12.345,00 CKB", total: "12.345,001 CKB",
                fee: "0,001 CKB", feeEstimate: "~0,001000 CKB", fine: "1,23456789", daoRow: "150,52 CKB",
                incoming: "+12.345,60 CKB"
            ),
            Golden(
                identifier: "ru_RU", balance: grouped("12_345,60", "ru_RU"), amount: grouped("12_345,00 CKB", "ru_RU"),
                total: grouped("12_345,001 CKB", "ru_RU"), fee: "0,001 CKB", feeEstimate: "~0,001000 CKB",
                fine: "1,23456789", daoRow: "150,52 CKB", incoming: grouped("+12_345,60 CKB", "ru_RU")
            ),
            Golden(
                identifier: "de_CH", balance: grouped("12_345.60", "de_CH"), amount: grouped("12_345.00 CKB", "de_CH"),
                total: grouped("12_345.001 CKB", "de_CH"), fee: "0.001 CKB", feeEstimate: "~0.001000 CKB",
                fine: "1.23456789", daoRow: "150.52 CKB", incoming: grouped("+12_345.60 CKB", "de_CH")
            ),
            Golden(
                identifier: "ar_EG", balance: arabic("12,345.60"), amount: arabic("12,345.00") + " CKB",
                total: arabic("12,345.001") + " CKB", fee: arabic("0.001") + " CKB",
                feeEstimate: "~" + arabic("0.001000") + " CKB", fine: arabic("1.23456789"),
                daoRow: arabic("150.52") + " CKB", incoming: "+" + arabic("12,345.60") + " CKB"
            ),
        ]
    }

    func testTheGroupedGoldensReallyGroup() {
        // A placeholder that resolved to nothing would make ru_RU and de_CH
        // goldens ungrouped and let an ungrouping formatter through.
        XCTAssertFalse(AmountLocale.from(Locale(identifier: "ru_RU")).groupingSeparator.isEmpty)
        XCTAssertFalse(AmountLocale.from(Locale(identifier: "de_CH")).groupingSeparator.isEmpty)
        XCTAssertEqual(arabic("12,345.60"), "\u{0661}\u{0662}\u{066C}\u{0663}\u{0664}\u{0665}\u{066B}\u{0666}\u{0660}")
    }

    // MARK: Home

    private var homeDirectories: [URL] = []
    private let homeSuite = "com.rjnr.pocketnode.tests.amountDisplay.prefs"

    override func tearDown() async throws {
        for directory in homeDirectories { try? FileManager.default.removeItem(at: directory) }
        homeDirectories = []
        UserDefaults.standard.removePersistentDomain(forName: homeSuite)
    }

    private func home(_ store: AmountLocaleStore, shannons: Int64) throws -> HomeViewModel {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.amountDisplay-\(UUID().uuidString)")
        homeDirectories.append(directory)
        let walletStore = WalletStore(directory: directory)
        try walletStore.save(
            WalletRecord(
                id: "w1", name: "Main Wallet", type: WalletCreator.typeMnemonic,
                derivationPath: WalletCreator.derivationPath,
                mainnetAddress: SendFixtures.mainnetAddress, testnetAddress: SendFixtures.testnetAddress,
                mnemonicBackedUp: true, createdAt: 0
            )
        )
        let preferences = UserDefaultsPreferences(defaults: UserDefaults(suiteName: homeSuite)!)
        let sync = FakeSyncStatusProvider(
            balance: BalanceStatus(shannons: shannons, isCached: false, hasValue: true)
        )
        return HomeViewModel(walletStore: walletStore, preferences: preferences, amountLocale: store, sync: sync)
    }

    func testHomeBalanceInEachLocale() throws {
        for golden in goldens {
            let model = try home(.fixed(golden.identifier), shannons: balanceShannons)
            XCTAssertEqual(model.balanceText, "\(golden.balance) CKB", golden.identifier)
        }
    }

    // MARK: Send

    private func send(_ identifier: String, available: Int64) -> (SendViewModel, FakeSendService) {
        let service = FakeSendService()
        service.availableShannons = available
        service.feeEstimator = { _, _, _ in 100_000 }
        return (SendViewModel(service: service, amountLocale: .fixed(identifier)), service)
    }

    func testSendAvailableAndFeeEstimateInEachLocale() {
        for golden in goldens {
            let (model, _) = send(golden.identifier, available: balanceShannons)
            XCTAssertEqual(model.availableText, golden.balance, golden.identifier)
            XCTAssertEqual(model.estimatedFeeText, golden.feeEstimate, golden.identifier)
        }
    }

    func testSendReviewSheetFiguresInEachLocale() {
        for golden in goldens {
            let locale = AmountLocaleStore.fixed(golden.identifier).current
            XCTAssertEqual(SendReviewSheet.amountText(1_234_500_000_000, locale: locale), golden.amount, golden.identifier)
            XCTAssertEqual(SendReviewSheet.feeText(100_000, locale: locale), golden.fee, golden.identifier)
            XCTAssertEqual(SendReviewSheet.amountText(1_234_500_100_000, locale: locale), golden.total, golden.identifier)
        }
    }

    /// The review a real submit opens carries the figures the sheet draws.
    func testASubmittedReviewInSpanish() async {
        let (model, service) = send("es_ES", available: 20_000 * ckb)
        service.previewFee = 100_000
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("12345")
        await model.submit()

        guard let review = model.review else { return XCTFail("no review: \(model.alert?.message ?? "")") }
        let es = model.displayLocale
        XCTAssertEqual(SendReviewSheet.amountText(review.amountShannons, locale: es), "12.345,00 CKB")
        XCTAssertEqual(SendReviewSheet.feeText(review.feeShannons, locale: es), "0,001 CKB")
        XCTAssertEqual(SendReviewSheet.amountText(review.totalShannons, locale: es), "12.345,001 CKB")
    }

    func testTheDustWarningInSpanish() {
        let service = FakeSendService()
        service.availableShannons = 200 * ckb
        let model = SendViewModel(service: service, amountLocale: .fixed("es_ES"))

        model.updateAmount("150")

        // 200 - 150 - 0.0005 (one output at the fake's rate).
        XCTAssertEqual(
            model.dustWarning,
            "Heads up: this would leave 49,9995 CKB change, below the 61 CKB minimum cell size. "
                + "The send will be refused. Adjust the amount so the change is 0 or at least 61 CKB."
        )
    }

    func testTheSweepWarningInSpanish() {
        let es = AmountLocaleStore.fixed("es_ES").current
        XCTAssertEqual(
            SweepNotice(remainingShannons: 4_999_999_000, belowMinCell: true).message(es),
            "This sends nearly your whole balance. You will have 49,99999 CKB left, "
                + "which is not enough for another transaction."
        )
        XCTAssertEqual(
            SweepNotice(remainingShannons: 123_456_700_000, belowMinCell: false).message(es),
            "This sends nearly your whole balance. You will have 1.234,567 CKB left."
        )
    }

    // MARK: Review-sheet fee identity (#497)

    /// The send review sheet and the transaction detail sheet show one send's
    /// fee character for character the same, in every locale, including whole
    /// amounts that must not be grouped.
    func testTheTwoFeeSitesAgreeInSpanish() {
        let es = AmountLocaleStore.fixed("es_ES").current
        for fee: Int64 in [0, 1, 1_000, 100_000, 123_456, 61 * ckb, 1_000 * ckb, 1_234_567_890_123] {
            let record = ActivityFixtures.record(direction: "out", feeShannons: fee)
            XCTAssertEqual(record.formattedFee(locale: es), SendReviewSheet.feeText(fee, locale: es), "fee \(fee)")
        }
        XCTAssertEqual(SendReviewSheet.feeText(1_000 * ckb, locale: es), "1000 CKB", "a whole fee is never grouped")
    }

    func testTheTwoFeeSitesAgreeInEveryLocale() {
        for golden in goldens {
            let locale = AmountLocaleStore.fixed(golden.identifier).current
            let record = ActivityFixtures.record(direction: "out", feeShannons: 100_000)
            XCTAssertEqual(record.formattedFee(locale: locale), golden.fee, golden.identifier)
            XCTAssertEqual(record.formattedFee(locale: locale), SendReviewSheet.feeText(100_000, locale: locale))
        }
    }

    // MARK: DAO

    func testDaoCardAndReviewInEachLocale() {
        for golden in goldens {
            let locale = AmountLocaleStore.fixed(golden.identifier).current
            XCTAssertEqual("\(DaoDepositCard.ckb(1_234_500_000_000, locale)) CKB", golden.amount, golden.identifier)
            XCTAssertEqual(DaoDepositCard.ckbFine(123_456_789, locale), golden.fine, golden.identifier)
            XCTAssertEqual(DaoReviewSheet.amountText(15_052_000_000, locale: locale), golden.daoRow, golden.identifier)
        }
    }

    func testTheDaoViewModelHandsItsViewsTheStoreSymbols() {
        let store = AmountLocaleStore.fixed("es_ES")
        let model = DaoViewModel(service: FakeDaoService(), amountLocale: store, sleeper: RecordingSleeper())
        XCTAssertEqual(model.displayLocale, store.current)
        XCTAssertEqual(DaoDepositCard.ckb(model.service.availableShannons, model.displayLocale), "1.000,00")
    }

    // MARK: Activity

    func testActivityRowAmountInEachLocale() {
        let record = ActivityFixtures.record(
            balanceChange: "0x" + String(balanceShannons, radix: 16),
            direction: "in"
        )
        for golden in goldens {
            let locale = AmountLocaleStore.fixed(golden.identifier).current
            XCTAssertEqual(record.formattedAmount(locale: locale), golden.incoming, golden.identifier)
        }
    }

    /// The shared spec groups the whole part of an Activity amount in en_US
    /// (the old no-argument form, now removed, did not).
    func testAnEnglishActivityAmountIsGrouped() {
        let record = ActivityFixtures.record(
            balanceChange: "0x" + String(balanceShannons, radix: 16),
            direction: "out"
        )
        XCTAssertEqual(record.formattedAmount(locale: AmountLocale.enUS), "-12,345.60 CKB")
    }

    func testTheActivityViewModelHandsItsViewsTheStoreSymbols() {
        let store = AmountLocaleStore.fixed("ar_EG")
        let model = ActivityViewModel(source: FakeActivityPaging(), amountLocale: store)
        XCTAssertEqual(model.displayLocale, store.current)
    }

    // MARK: - A locale change redraws

    /// `true` once reading `read` again would give a different answer, which
    /// is what makes SwiftUI redraw a view whose body called it.
    private func redraws(_ read: @escaping @MainActor () -> Void, after change: () -> Void) -> Bool {
        let fired = LockedFlag()
        withObservationTracking {
            MainActor.assumeIsolated { read() }
        } onChange: {
            fired.set()
        }
        change()
        return fired.value
    }

    func testHomeRedrawsTheBalanceWhenTheLocaleChanges() throws {
        let store = AmountLocaleStore.fixed("es_ES")
        let model = try home(store, shannons: balanceShannons)
        XCTAssertEqual(model.balanceText, "12.345,60 CKB")

        XCTAssertTrue(redraws({ _ = model.balanceText }, after: { store.update(to: Locale(identifier: "en_US")) }))
        XCTAssertEqual(model.balanceText, "12,345.60 CKB")
    }

    func testSendRedrawsItsFiguresWhenTheLocaleChanges() {
        let store = AmountLocaleStore.fixed("es_ES")
        let service = FakeSendService()
        service.availableShannons = 200 * ckb
        let model = SendViewModel(service: service, amountLocale: store)
        model.updateAmount("150")
        XCTAssertEqual(model.availableText, "200,00")
        XCTAssertTrue(model.dustWarning?.contains("49,9995 CKB") ?? false)

        XCTAssertTrue(redraws({ _ = model.availableText }, after: { store.update(to: Locale(identifier: "en_US")) }))
        XCTAssertEqual(model.availableText, "200.00")
        XCTAssertTrue(model.dustWarning?.contains("49.9995 CKB") ?? false, model.dustWarning ?? "no warning")
        XCTAssertEqual(model.displayLocale, store.current)
    }

    func testDaoAndActivityRedrawWhenTheLocaleChanges() {
        let store = AmountLocaleStore.fixed("es_ES")
        let dao = DaoViewModel(service: FakeDaoService(), amountLocale: store, sleeper: RecordingSleeper())
        let activity = ActivityViewModel(source: FakeActivityPaging(), amountLocale: store)

        XCTAssertTrue(redraws({ _ = dao.displayLocale }, after: { store.update(to: Locale(identifier: "ru_RU")) }))
        XCTAssertTrue(redraws({ _ = activity.displayLocale }, after: { store.update(to: Locale(identifier: "de_CH")) }))
        XCTAssertEqual(dao.displayLocale.decimalSeparator, ".")
        XCTAssertEqual(activity.displayLocale.decimalSeparator, ".")
    }

    /// The remove-wallet screen reads the store in its own body (through
    /// `daoWarning`), not a snapshot taken by the navigation destination, so
    /// a locale change while it is open redraws the Nervos DAO amount.
    func testRemoveWalletRedrawsTheDaoWarningWhenTheLocaleChanges() {
        let store = AmountLocaleStore.fixed("es_ES")
        let shannons: Int64 = 100_000_000_000
        XCTAssertEqual(
            RemoveWalletSheet.daoWarning(shannons, network: "testnet", amountLocale: store),
            "This wallet has 1.000,00 CKB in Nervos DAO on Testnet. Removing the wallet does not withdraw it."
        )
        XCTAssertTrue(redraws(
            { _ = RemoveWalletSheet.daoWarning(shannons, network: "testnet", amountLocale: store) },
            after: { store.update(to: Locale(identifier: "en_US")) }
        ))
        XCTAssertTrue(
            RemoveWalletSheet.daoWarning(shannons, network: "testnet", amountLocale: store).contains("1,000.00 CKB")
        )
    }

    func testTheSameSymbolsDoNotRedraw() throws {
        let store = AmountLocaleStore.fixed("es_ES")
        let model = try home(store, shannons: balanceShannons)
        XCTAssertFalse(redraws({ _ = model.balanceText }, after: { store.update(to: Locale(identifier: "es_ES")) }))
    }

    // MARK: - CSV stays machine text

    private let utc = TimeZone(identifier: "UTC")!

    private func exported(_ identifier: String) async -> String? {
        let source = FakeActivityPaging()
        source.rows[ActivityFilter.all] = [
            ActivityFixtures.item(record: ActivityFixtures.record(
                txHash: "0xaa", timestamp: 1_709_337_600_000,
                balanceChange: "0x" + String(balanceShannons, radix: 16), direction: "in"
            )),
            ActivityFixtures.item(record: ActivityFixtures.record(
                txHash: "0xbb", timestamp: 1_709_337_600_000,
                balanceChange: "0x" + String(123_456_789, radix: 16), direction: "out", feeShannons: 123_456
            )),
        ]
        let model = ActivityViewModel(source: source, amountLocale: .fixed(identifier))
        model.onAppear()
        for _ in 0..<20 { await Task.yield() }
        model.exportHistory(now: Date(timeIntervalSince1970: 1_709_337_600), timeZone: utc)
        for _ in 0..<200 where !model.isExportPresented { await Task.yield() }
        return model.exportDocument?.text
    }

    func testTheCsvIsByteIdenticalInSpanishAndArabic() async throws {
        let exportedEnglish = await exported("en_US")
        let english = try XCTUnwrap(exportedEnglish)
        let lines = english.components(separatedBy: "\n")
        XCTAssertEqual(lines.count, 3)
        XCTAssertEqual(lines[1], "2024-03-02 00:00:00,0xaa,in,12345.60000000,,CONFIRMED,0x1170ea8,4")
        XCTAssertEqual(lines[2], "2024-03-02 00:00:00,0xbb,out,-1.23456789,0.00123456,CONFIRMED,0x1170ea8,4")

        for identifier in ["es_ES", "ar_EG"] {
            let exportedText = await exported(identifier)
            let text = try XCTUnwrap(exportedText, identifier)
            XCTAssertEqual(Array(text.utf8), Array(english.utf8), identifier)
            XCTAssertEqual(
                Array(CsvDocument(text: text).fileData), Array(CsvDocument(text: english).fileData), identifier
            )
        }
    }
}

/// A flag an observation callback can set from any thread.
private final class LockedFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var raised = false

    func set() {
        lock.lock()
        raised = true
        lock.unlock()
    }

    var value: Bool {
        lock.lock()
        defer { lock.unlock() }
        return raised
    }
}
