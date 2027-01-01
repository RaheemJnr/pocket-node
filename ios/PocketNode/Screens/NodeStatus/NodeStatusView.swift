import SwiftUI

struct NodeStatusView: View {
    @Environment(AppContainer.self) private var container
    @State private var appErrors: AppErrorsModel?

    private static let refreshInterval = Duration.seconds(5)

    private var theme: Theme { container.theme }
    private var service: LightClientService { container.lightClient }

    var body: some View {
        List {
            Section(NodeStatusCopy.sectionNode) {
                row(NodeStatusCopy.rowStatus, service.status.label, id: "nodeStatus.status")
                // The network the node and the database were opened on at
                // launch, not the saved preference: the two only differ in
                // the launch after a switch is saved.
                row(NodeStatusCopy.rowNetwork, NodeStatusCopy.network(container.sync.network), id: "nodeStatus.network")
            }

            Section(NodeStatusCopy.sectionChain) {
                row(NodeStatusCopy.rowTipBlock, service.tipNumber.formatted(.number.grouping(.automatic)), id: "nodeStatus.tipBlock")
                row(NodeStatusCopy.rowTipHash, shortHash(service.tipHash), id: "nodeStatus.tipHash")
                row(NodeStatusCopy.rowPeers, String(service.peerCount), id: "nodeStatus.peers")
            }

            if let error = service.lastError {
                Section(NodeStatusCopy.sectionLastError) {
                    Text(error)
                        .font(.footnote)
                        .foregroundStyle(theme.error)

                    if !service.isInitialized {
                        Button(CommonCopy.retry) { Task { await service.retryInit() } }
                            .accessibilityIdentifier("nodeStatus.retry")
                    }
                }
            }

            Section {
                Button(NodeStatusCopy.start) { Task { await service.start() } }
                    .disabled(!service.controls.canStart)
                Button(NodeStatusCopy.stop) { Task { await service.stop() } }
                    .disabled(!service.controls.canStop)
            } footer: {
                // Stopping is terminal: the Rust bridge keeps its runtime,
                // storage and network handles in globals it cannot clear, so
                // Start never comes back this launch (#487).
                if service.controls.showsRelaunchNotice {
                    Text(NodeStatusCopy.relaunchNotice)
                        .accessibilityIdentifier("nodeStatus.relaunchNotice")
                }
            }

            if let appErrors {
                appErrorsSection(appErrors)
            }
        }
        .navigationTitle(NodeStatusCopy.title)
        .navigationBarTitleDisplayMode(.inline)
        .task {
            // Poll while the screen is visible; the task is cancelled on exit.
            let errors = appErrors ?? container.makeAppErrorsModel()
            appErrors = errors
            while !Task.isCancelled {
                errors.reload()
                await service.refresh()
                do {
                    try await Task.sleep(for: Self.refreshInterval)
                } catch {
                    return
                }
            }
        }
    }

    // The section's identifier sits on its header: one on the Section would
    // replace the buttons' own.
    private func appErrorsSection(_ model: AppErrorsModel) -> some View {
        Section {
            if model.entries.isEmpty {
                Text(NodeStatusCopy.appErrorsEmpty)
                    .foregroundStyle(.secondary)
            } else {
                ForEach(Array(model.entries.enumerated()), id: \.offset) { _, entry in
                    Text(AppErrorsModel.line(entry))
                        .font(.caption.monospaced())
                        .machineText()
                        .foregroundStyle(.secondary)
                        .lineLimit(4)
                }
                Button(NodeStatusCopy.appErrorsCopyAll) { model.copyAll() }
                    .accessibilityIdentifier("nodeStatus.appErrors.copy")
                Button(NodeStatusCopy.appErrorsClear, role: .destructive) { model.clear() }
                    .accessibilityIdentifier("nodeStatus.appErrors.clear")
            }
        } header: {
            Text(NodeStatusCopy.sectionAppErrors)
                .accessibilityIdentifier("nodeStatus.appErrors")
        }
    }

    private func row(_ label: String, _ value: String, id: String? = nil) -> some View {
        LabeledContent(label) {
            Text(value)
                .font(.body.monospacedDigit())
                .foregroundStyle(.primary)
                .accessibilityIdentifier(id ?? "")
        }
    }

    private func shortHash(_ hash: String) -> String {
        guard hash.count > 18 else { return hash.isEmpty ? "-" : hash }
        return "\(hash.prefix(10))…\(hash.suffix(6))"
    }
}
