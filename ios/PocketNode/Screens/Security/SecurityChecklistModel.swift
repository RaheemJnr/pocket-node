import Foundation
@preconcurrency import PocketNodeCore

/// What the security checklist says about the active wallet, from the shared
/// `SecurityChecklist` rules so both apps agree on what "secure" means.
///
/// Android parity: the app PIN, plus the active wallet's recovery phrase when
/// that wallet has one of its own. A raw-key wallet and a sub-account (whose
/// phrase is its parent's) list the PIN alone.
enum SecurityChecklistState {
    /// The shared checklist for `record` with the PIN as stored.
    ///
    /// Only a confirmed ``PinPresence/present`` counts as a PIN: an unreadable
    /// store proves nothing, and a checklist that ticked "PIN" on it would be
    /// claiming protection it cannot see.
    static func make(pinPresence: PinPresence, record: WalletRecord?) -> SecurityChecklist {
        SecurityChecklist(
            pinPresent: pinPresence == .present,
            isMnemonicWallet: record?.hasOwnPhrase ?? false,
            mnemonicBackedUp: record?.mnemonicBackedUp ?? false
        )
    }
}

/// Where the Home banner sends the user.
///
/// The banner is shown while the active wallet's phrase is not backed up. When
/// that is the only thing missing it goes straight to the backup flow; when the
/// PIN is missing too (Android's "Secure your wallet" banner) it opens the
/// checklist, which lists both. On iOS the PIN is mandatory, so the second case
/// is a state the shell normally repairs before Home shows; it is handled here
/// because Android's rule is, and because a store that reads as absent must not
/// send the user to a screen that claims everything else is fine.
enum SecurityBannerRoute: Equatable {
    case backup
    case checklist

    /// The shared banner kind for the two facts, mapped to a destination.
    static func target(pinPresence: PinPresence, needsBackup: Bool) -> SecurityBannerRoute {
        let kind = SecurityBannerKind.companion.of(
            pinPresent: pinPresence != .absent,
            backupDone: !needsBackup
        )
        switch kind {
        case .secureWallet, .setUpPin: return .checklist
        case .backUpPhrase, .none: return .backup
        default: return .backup
        }
    }

    /// The Home banner's body for this destination.
    var bannerBody: String {
        switch self {
        case .backup: return HomeCopy.backupBody
        case .checklist: return SecurityCopy.secureWalletBannerBody
        }
    }

    /// The Home banner's title for this destination.
    var bannerTitle: String {
        switch self {
        case .backup: return HomeCopy.backupTitle
        case .checklist: return SecurityCopy.secureWalletBanner
        }
    }
}
