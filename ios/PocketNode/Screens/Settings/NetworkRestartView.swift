@preconcurrency import PocketNodeCore
import SwiftUI

/// Shown while a network switch waits for the app to be closed and opened
/// again. The app never quits itself, and the running node is left alone.
struct NetworkRestartView: View {
    let target: NetworkType
    let running: NetworkType
    let onStay: () -> Void

    var body: some View {
        ScrollView {
            VStack(spacing: 16) {
                Image(systemName: "arrow.clockwise.circle")
                    .font(.largeTitle)
                    .foregroundStyle(.secondary)
                    .accessibilityHidden(true)
                Text(NetworkSwitchCopy.restartTitle)
                    .font(.title2.weight(.semibold))
                Text(NodeStatusCopy.network(target))
                    .font(.headline)
                Text(NetworkSwitchCopy.restartInstruction(target))
                    .foregroundStyle(.secondary)
                Button(NetworkSwitchCopy.stay(running), action: onStay)
                    .buttonStyle(.bordered)
                    .accessibilityIdentifier("networkSwitch.stay")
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
