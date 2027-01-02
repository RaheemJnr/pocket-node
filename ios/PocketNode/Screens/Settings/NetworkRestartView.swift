@preconcurrency import PocketNodeCore
import SwiftUI

/// Shown while a network switch waits for the app to be closed and opened
/// again, or for the saved network to match the running node's again. The app
/// never quits itself, and the running node is left alone.
struct NetworkRestartView: View {
    let target: NetworkType
    let running: NetworkType
    /// Drops the pending choice. Nil when there is none to drop, which also
    /// changes the words: nothing here was just chosen.
    let onStay: (() -> Void)?

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                Image(systemName: "arrow.clockwise.circle")
                    .font(.largeTitle)
                    .foregroundStyle(.secondary)
                    .accessibilityHidden(true)
                Text(onStay == nil ? NetworkSwitchCopy.reopenTitle : NetworkSwitchCopy.restartTitle)
                    .font(.title2.weight(.semibold))
                Text(NodeStatusCopy.network(target))
                    .font(.headline)
                Text(onStay == nil
                    ? NetworkSwitchCopy.reopenInstruction(target)
                    : NetworkSwitchCopy.restartInstruction(target))
                    .foregroundStyle(.secondary)
                if let onStay {
                    Button(NetworkSwitchCopy.stay(running), action: onStay)
                        .buttonStyle(.bordered)
                        .accessibilityIdentifier("networkSwitch.stay")
                }
            }
            .multilineTextAlignment(.center)
            .padding(32)
            .frame(maxWidth: .infinity)
        }
        .background(Color(uiColor: .systemBackground))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("networkSwitch.restartScreen")
    }
}
