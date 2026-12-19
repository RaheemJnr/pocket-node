#if DEBUG
import SwiftUI
import UIKit

/// Debug-only: the last 20 lines of the background refresh spike's log, with a
/// Copy button. Release builds do not contain it.
struct BackgroundSpikeLogView: View {
    @State private var lines: [String] = BackgroundSpike.lastLines()
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            ScrollView {
                Text(lines.isEmpty ? "No runs logged yet." : lines.joined(separator: "\n"))
                    .font(.system(.caption, design: .monospaced))
                    .machineText()
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding()
                    .accessibilityIdentifier("settings.debugBgSpikeLogText")
            }
            .navigationTitle(Text(verbatim: "Background spike log"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .topBarLeading) {
                    Button { UIPasteboard.general.string = lines.joined(separator: "\n") } label: { Text(verbatim: "Copy") }
                        .disabled(lines.isEmpty)
                }
                ToolbarItem(placement: .topBarTrailing) {
                    Button { dismiss() } label: { Text(verbatim: "Done") }
                }
            }
        }
    }
}
#endif
