@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The CSV the Activity screen exports: the rows it assembles, the dates in a
/// fixed time zone, the file name, and that the export reads every page.
@MainActor
final class ActivityExportTests: XCTestCase {

    private let utc = TimeZone(identifier: "UTC")!
    private let header = "Date,Transaction Hash,Direction,Amount (CKB),Fee (CKB),Status,Block Number,Confirmations"

    private func item(hash: String, change: String, timestamp: Int64 = 1_709_337_600_000) -> ActivityItem {
        ActivityFixtures.item(record: ActivityFixtures.record(
            txHash: hash,
            timestamp: timestamp,
            balanceChange: change
        ))
    }

    private func settle(_ model: ActivityViewModel) async {
        for _ in 0..<20 {
            await Task.yield()
        }
        _ = model
    }

    func testNoHistoryIsTheHeaderOnly() {
        XCTAssertEqual(ActivityCsv.build([], timeZone: utc), header)
    }

    func testRowsUseTheSharedFormatAndAFixedTimeZone() {
        let csv = ActivityCsv.build([
            item(hash: "0xaa", change: "10000000000"),
            item(hash: "0xbb", change: "-50000000"),
        ], timeZone: utc)
        let lines = csv.components(separatedBy: "\n")
        XCTAssertEqual(lines.count, 3)
        XCTAssertEqual(lines[0], header)
        XCTAssertEqual(lines[1], "2024-03-02 00:00:00,0xaa,out,-100.00000000,0.00000000,CONFIRMED,0x1170ea8,4")
        XCTAssertTrue(lines[2].contains(",-0.50000000,"), "a small negative keeps its sign")
    }

    private func cells(_ item: ActivityItem) -> [String] {
        ActivityCsv.build([item], timeZone: utc).components(separatedBy: "\n")[1].components(separatedBy: ",")
    }

    private func record(direction: String, change: String = "0x2540be400", feeShannons: Int64? = nil) -> ActivityItem {
        ActivityFixtures.item(record: ActivityFixtures.record(
            timestamp: 1_709_337_600_000,
            balanceChange: change,
            direction: direction,
            feeShannons: feeShannons
        ))
    }

    func testOutgoingAmountIsNegative() {
        XCTAssertEqual(cells(record(direction: "out"))[3], "-100.00000000")
    }

    func testIncomingAmountIsPositiveAndHasNoFee() {
        let c = cells(record(direction: "in", feeShannons: 2000))
        XCTAssertEqual(c[3], "100.00000000")
        XCTAssertEqual(c[4], "")
    }

    func testSelfTransferAmountHasNoSign() {
        XCTAssertEqual(cells(record(direction: "self"))[3], "100.00000000")
    }

    func testFeeComesFromFeeShannonsWhenKnown() {
        XCTAssertEqual(cells(record(direction: "out", feeShannons: 2000))[4], "0.00002000")
    }

    func testFeeFallsBackToTheLegacyFieldWhenUnknown() {
        // The fixture's legacy fee is "0x0".
        XCTAssertEqual(cells(record(direction: "out"))[4], "0.00000000")
    }

    func testDatesFollowTheGivenTimeZone() {
        let tokyo = TimeZone(identifier: "Asia/Tokyo")!
        XCTAssertEqual(ActivityCsv.dateText(1_709_337_600_000, timeZone: tokyo), "2024-03-02 09:00:00")
    }

    func testFileNameCarriesNetworkAndDay() {
        let day = Date(timeIntervalSince1970: 1_709_337_600)
        XCTAssertEqual(
            ActivityCsv.fileName(network: NetworkType.testnet, now: day, timeZone: utc),
            "pocket-node-history-testnet-20240302.csv"
        )
        XCTAssertEqual(
            ActivityCsv.fileName(network: NetworkType.mainnet, now: day, timeZone: utc),
            "pocket-node-history-mainnet-20240302.csv"
        )
    }

    func testTheDocumentIsUtf8WithABom() {
        XCTAssertEqual(Array(CsvDocument(text: "a,b").fileData), [0xEF, 0xBB, 0xBF, 0x61, 0x2C, 0x62])
    }

    func testExportReadsEveryPageNotJustTheVisibleOne() async {
        let source = FakeActivityPaging()
        let total = ActivityViewModel.pageSize * 2 + 3
        source.rows[ActivityFilter.all] = (0..<total).map { item(hash: "0x\($0)", change: "100000000") }
        let model = ActivityViewModel(source: source, amountLocale: .enUS)
        model.onAppear()
        await settle(model)
        XCTAssertEqual(model.rows.count, ActivityViewModel.pageSize, "only the first page is on screen")

        model.exportHistory(now: Date(timeIntervalSince1970: 1_709_337_600), timeZone: utc)
        for _ in 0..<200 where !model.isExportPresented { await Task.yield() }

        XCTAssertTrue(model.isExportPresented)
        XCTAssertEqual(model.exportFileName, "pocket-node-history-testnet-20240302.csv")
        XCTAssertEqual(model.exportDocument?.text.components(separatedBy: "\n").count, total + 1)

        model.exportSheetClosed()
        XCTAssertFalse(model.isExportPresented)
        XCTAssertNil(model.exportDocument)
    }

    func testExportIsOffWithNoHistory() async {
        let source = FakeActivityPaging()
        let model = ActivityViewModel(source: source, amountLocale: .enUS)
        model.onAppear()
        await settle(model)
        XCTAssertFalse(model.canExport)
    }
}
