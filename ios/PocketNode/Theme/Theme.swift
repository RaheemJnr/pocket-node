import SwiftUI

/// Color tokens mirroring the Android Material palette in
/// `android/app/src/main/java/com/rjnr/pocketnode/ui/theme/Theme.kt`.
///
/// Kept as a plain struct so it can be handed around by the `AppContainer`
/// without pulling in a styling framework.
struct Theme {
    let primary: Color
    let secondary: Color
    let background: Color
    let surface: Color
    let error: Color

    /// Light scheme: `LightColorScheme` in Theme.kt (Material 3 defaults for the
    /// tokens the Android side does not override).
    static let light = Theme(
        primary: Color(hex: 0x1976D2),
        secondary: Color(hex: 0x0288D1),
        background: Color(hex: 0xFFFBFE),
        surface: Color(hex: 0xFFFBFE),
        error: Color(hex: 0xB3261E)
    )

    /// Dark scheme: `DarkColorScheme` in Theme.kt. `primary` is the PocketGreen
    /// brand color.
    static let dark = Theme(
        primary: Color(hex: 0x1DD781),
        secondary: Color(hex: 0x81D4FA),
        background: Color(hex: 0x0D0D0D),
        surface: Color(hex: 0x1A1A1A),
        error: Color(hex: 0xF2B8B5)
    )

    static func forScheme(_ scheme: ColorScheme) -> Theme {
        scheme == .dark ? .dark : .light
    }

    /// Transaction-status colors, the same three the Android theme declares
    /// outside its two schemes (`SuccessGreen`, `ErrorRed`, `PendingAmber` in
    /// `Theme.kt`). Scheme-independent there and here: a failed transaction has
    /// to read as failed in both, and a status color that flipped with the
    /// scheme would stop meaning one thing.
    static let successGreen = Color(hex: 0x22C55E)
    static let errorRed = Color(hex: 0xFF4444)
    static let pendingAmber = Color(hex: 0xF59E0B)

    /// The Nervos DAO screen's colours, Android's `DaoScreen` values: the
    /// brand green for amounts and the bar, the cycle bar's amber and red
    /// phases, its dark track, and the orange the network chip uses for
    /// testnet.
    static let daoGreen = Color(hex: 0x1ED882)
    static let daoCycleSuggested = Color(hex: 0xF59E0B)
    static let daoCycleEnding = Color(hex: 0xEF4444)
    static let daoTrack = Color(hex: 0x252525)
    static let testnetOrange = Color(hex: 0xF57C00)
}

extension Theme {
    /// The eight wallet colours, Android's `WALLET_COLORS` in the same order
    /// (`ui/components/WalletAvatar.kt`). A record's `colorIndex` picks one.
    static let walletPaletteHex: [UInt32] = [
        0x6366F1, // Indigo
        0xF59E0B, // Amber
        0x10B981, // Emerald
        0xEF4444, // Red
        0x0EA5E9, // Sky
        0x8B5CF6, // Violet
        0xEC4899, // Pink
        0x14B8A6, // Teal
    ]

    /// The colour for `index`, clamped into the palette as Android does.
    static func walletColor(_ index: Int) -> Color {
        Color(hex: walletPaletteHex[clampedPaletteIndex(index)])
    }

    /// Whether initials on this palette colour are black. Android picks
    /// black when the colour's relative luminance is above 0.179, the sRGB
    /// threshold for text contrast; all eight palette colours clear it.
    static func walletUsesDarkText(_ index: Int) -> Bool {
        let hex = walletPaletteHex[clampedPaletteIndex(index)]
        func linear(_ byte: UInt32) -> Double {
            let value = Double(byte) / 255
            return value <= 0.03928 ? value / 12.92 : pow((value + 0.055) / 1.055, 2.4)
        }
        let luminance = 0.2126 * linear((hex >> 16) & 0xFF)
            + 0.7152 * linear((hex >> 8) & 0xFF)
            + 0.0722 * linear(hex & 0xFF)
        return luminance > 0.179
    }

    private static func clampedPaletteIndex(_ index: Int) -> Int {
        min(max(index, 0), walletPaletteHex.count - 1)
    }
}

extension Color {
    init(hex: UInt32) {
        self.init(
            .sRGB,
            red: Double((hex >> 16) & 0xFF) / 255.0,
            green: Double((hex >> 8) & 0xFF) / 255.0,
            blue: Double(hex & 0xFF) / 255.0,
            opacity: 1.0
        )
    }
}
