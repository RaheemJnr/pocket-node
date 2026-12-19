import SwiftUI

struct NodeStatusView: View {
    @Environment(AppContainer.self) private var container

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
        }
        .navigationTitle(NodeStatusCopy.title)
        .navigationBarTitleDisplayMode(.inline)
        .task {
            // Poll while the screen is visible; the task is cancelled on exit.
            while !Task.isCancelled {
                await service.refresh()
                do {
                    try await Task.sleep(for: Self.refreshInterval)
                } catch {
                    return
                }
            }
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
