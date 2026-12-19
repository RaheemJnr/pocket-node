import SwiftUI

/// A wallet's coloured circle with its first letter, Android's `WalletAvatar`.
struct WalletAvatar: View {
    let name: String
    let colorIndex: Int
    var size: CGFloat = 36

    var body: some View {
        ZStack {
            Circle().fill(Theme.walletColor(colorIndex))
            Text(initial)
                .font(.system(size: size * 0.4, weight: .semibold))
                .foregroundStyle(Theme.walletUsesDarkText(colorIndex) ? Color.black : Color.white)
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }

    private var initial: String {
        name.first.map { String($0).uppercased() } ?? "?"
    }
}
