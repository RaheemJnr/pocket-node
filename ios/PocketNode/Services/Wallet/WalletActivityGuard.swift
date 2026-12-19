import Foundation

/// Says which wallet-bound activity is running, so a wallet change never
/// starts under a payment or a DAO operation and neither starts under a
/// wallet change.
///
/// Container-owned and main-actor only. It is a courtesy layer on top of the
/// checks that already make signing for the wrong wallet impossible (the
/// review validator, the post-prompt wallet re-check): it gives the user a
/// clear answer ("busy") instead of a silent refusal further down.
@MainActor
@Observable
final class WalletActivityGuard {
    enum Holder: Equatable {
        case send(walletId: String)
        case dao(walletId: String)
        case walletChange
    }

    struct Token: Hashable {
        let id: UUID
    }

    private var holders: [Token: Holder] = [:]

    /// Takes a hold, or nil when the rules refuse it: a send or a DAO
    /// operation is refused while a wallet change is held, and a wallet
    /// change is refused while anything is held (a second wallet change
    /// included).
    func tryBegin(_ holder: Holder) -> Token? {
        switch holder {
        case .send, .dao:
            if holders.values.contains(.walletChange) { return nil }
        case .walletChange:
            if !holders.isEmpty { return nil }
        }
        let token = Token(id: UUID())
        holders[token] = holder
        return token
    }

    /// Releases a hold. A token that is unknown, or already released, does
    /// nothing, so every exit path may call it.
    func end(_ token: Token) {
        holders[token] = nil
    }

    /// True while anything is held. Drives disabling the wallet chip and the
    /// wallet rows.
    var blocksWalletChange: Bool { !holders.isEmpty }

    /// What stands in the way of a wallet change: a send first, then a DAO
    /// operation, then another wallet change. Nil when nothing is held.
    var blockingReason: BusyReason? {
        var found: BusyReason?
        for holder in holders.values {
            switch holder {
            case .send: return .send
            case .dao: found = .dao
            case .walletChange: if found == nil { found = .walletChange }
            }
        }
        return found
    }
}

/// Why a wallet change was refused for being busy.
enum BusyReason: Equatable {
    case send
    case dao
    case walletChange

    /// What to tell the user.
    var message: String {
        switch self {
        case .send: return String(localized: "busy.send", defaultValue: "Finish the payment in progress, then try again.", comment: "Action refused while a payment runs")
        case .dao: return String(localized: "busy.dao", defaultValue: "Wait for the Nervos DAO transaction to finish, then try again.", comment: "Action refused while a Nervos DAO transaction runs")
        case .walletChange: return String(localized: "busy.wallet_change", defaultValue: "Pocket Node is finishing another wallet change. Try again in a moment.", comment: "Action refused while a wallet is added, removed or switched")
        }
    }
}

/// What a switch away from a broken wallet (the restore screen's "Use a
/// different wallet") came to.
enum SwitchAwayResult: Equatable {
    case switched
    case refused
    case busy(BusyReason)
}
