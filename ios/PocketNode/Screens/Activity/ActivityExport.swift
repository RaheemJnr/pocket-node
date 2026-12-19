import Foundation
@preconcurrency import PocketNodeCore
import SwiftUI
import UniformTypeIdentifiers

/// The transaction history as a CSV, assembled by the shared exporter.
///
/// The text itself is the shared core's job (`TransactionCsvExporter`, the
/// same code Android runs); this side only supplies the date formatter and
/// the file name.
enum ActivityCsv {

    /// `2024-03-02 09:00:00`: fixed pattern and POSIX digits so the column
    /// reads the same on every device, in the time zone the user is in.
    static func dateText(_ timestampMs: Int64, timeZone: TimeZone = .current) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyy-MM-dd HH:mm:ss"
        formatter.timeZone = timeZone
        return formatter.string(from: Date(timeIntervalSince1970: TimeInterval(timestampMs) / 1000))
    }

    static func build(_ items: [ActivityItem], timeZone: TimeZone = .current) -> String {
        let exporter = TransactionCsvExporter { dateText($0.int64Value, timeZone: timeZone) }
        let rows = items.map { item -> TransactionCsvRow in
            let record = item.record
            return TransactionCsvRow(
                timestampMs: record.timestamp,
                txHash: record.txHash,
                direction: record.direction,
                balanceChange: record.balanceChange,
                fee: record.fee,
                status: record.status,
                blockNumber: record.blockNumber,
                confirmations: record.confirmations,
                feeShannons: record.feeShannons
            )
        }
        return exporter.exportToCsv(rows: rows)
    }

    /// `pocket-node-history-testnet-20240302.csv`.
    static func fileName(
        network: NetworkType,
        now: Date = Date(),
        timeZone: TimeZone = .current
    ) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "yyyyMMdd"
        formatter.timeZone = timeZone
        return "pocket-node-history-\(network.name.lowercased())-\(formatter.string(from: now)).csv"
    }
}

/// A CSV ready to hand to `fileExporter`.
struct CsvDocument: FileDocument {
    static var readableContentTypes: [UTType] { [.commaSeparatedText] }

    let text: String

    init(text: String) {
        self.text = text
    }

    init(configuration: ReadConfiguration) throws {
        guard let data = configuration.file.regularFileContents,
              let text = String(data: data, encoding: .utf8)
        else { throw CocoaError(.fileReadCorruptFile) }
        self.text = text
    }

    /// UTF-8 with a BOM so Excel on Windows renders non-ASCII data correctly;
    /// Android writes the same prefix.
    var fileData: Data { Data([0xEF, 0xBB, 0xBF]) + Data(text.utf8) }

    func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: fileData)
    }
}

extension ActivityPaging {

    /// Every cached transaction for the active wallet and network, newest
    /// first, read page by page until a short page. The export is the whole
    /// history, not the rows the list has scrolled to.
    func allHistory() async throws -> [ActivityItem] {
        var all: [ActivityItem] = []
        var index = 0
        while true {
            let page = try await self.page(filter: ActivityFilter.all, pageIndex: index)
            all.append(contentsOf: page)
            if page.count < ActivityViewModel.pageSize { return all }
            index += 1
        }
    }
}

/// The Export button, the system "save as" sheet and the failure alert. A
/// modifier of its own: folded into the screen's body they made the
/// expression too large for the type checker.
struct ActivityExportModifier: ViewModifier {
    let model: ActivityViewModel

    func body(content: Content) -> some View {
        content
        .toolbar {
            ToolbarItem(placement: .topBarTrailing) {
                Button {
                    model.exportHistory()
                } label: {
                    Image(systemName: "square.and.arrow.up")
                }
                .disabled(!model.canExport)
                .accessibilityLabel(ActivityCopy.exportButton)
                .accessibilityIdentifier("activity.export")
            }
        }
        // The overload with `onCancellation`: on iOS 17 the completion
        // handler is not called when the user backs out.
        .fileExporter(
            isPresented: Binding(
                get: { model.isExportPresented },
                set: { presented in if !presented { model.exportSheetClosed() } }
            ),
            document: model.exportDocument,
            contentTypes: [.commaSeparatedText],
            defaultFilename: model.exportFileName,
            onCompletion: { result in
                if case .failure(let error) = result {
                    model.exportSheetClosed(error: error)
                } else {
                    model.exportSheetClosed()
                }
            },
            onCancellation: { model.exportSheetClosed() }
        )
        .alert(
            ActivityCopy.exportFailedTitle,
            isPresented: Binding(
                get: { model.exportError != nil },
                set: { presented in if !presented { model.dismissExportError() } }
            )
        ) {
            Button(ActivityCopy.ok, role: .cancel) { model.dismissExportError() }
        } message: {
            Text(model.exportError ?? "")
        }
    }
}
