@preconcurrency import PocketNodeCore
import SwiftUI

/// The APC figure with a tap-to-explain sheet, Android's `ApcLabel`: the
/// number is realized compensation, which differs from the theoretical figure
/// other wallets show, and the explanation lives in one place.
struct ApcLabel: View {
    let apc: Double
    /// The device's number symbols, the same ones as the amounts beside it.
    let locale: AmountLocale
    var font: Font = .caption

    @State private var isExplaining = false

    var body: some View {
        Button {
            isExplaining = true
        } label: {
            HStack(spacing: 4) {
                Text(DaoCopy.apcLabel(apc, locale: locale))
                    .font(font)
                    .underline()
                Image(systemName: "info.circle")
                    .font(font)
                    .accessibilityHidden(true)
            }
            .foregroundStyle(.secondary)
        }
        .buttonStyle(.plain)
        .accessibilityHint(DaoCopy.apcHint)
        .alert(DaoCopy.apcInfoTitle, isPresented: $isExplaining) {
            Button(DaoCopy.gotIt, role: .cancel) {}
        } message: {
            Text(DaoCopy.apcInfoBody)
        }
    }
}
