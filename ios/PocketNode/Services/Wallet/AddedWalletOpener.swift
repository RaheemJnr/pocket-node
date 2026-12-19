import Foundation

/// What happens to a wallet the add flow just stored: it becomes the active
/// wallet, through the same guarded switch every wallet change takes, or it
/// stays listed and not active.
///
/// There is no second path: when a payment, a DAO operation or another wallet
/// change is running (or the active wallet moved on since the flow began), the
/// switcher refuses, and the new wallet is left for the user to open from the
/// Wallets screen. Each refusal has its own words.
///
/// Only the root builds one (see `WalletChangeRoutineTests`): a switch that
/// lands must end in the root's after-change routine.
@MainActor
struct AddedWalletOpener {
    enum Result: Equatable {
        /// The wallet is active now. The root runs its after-change routine,
        /// then sends a created wallet to Backup and asks an imported one for
        /// its sync choice.
        case opened
        /// Listed, not active, with the line to show on the Wallets screen.
        case listedOnly(notice: String)
    }

    let switcher: WalletSwitcher

    /// - Parameter expectingActive: the active wallet when the add flow
    ///   began; a switch that finds another one reports stale and the new
    ///   wallet stays where it is.
    func open(_ walletId: String, expectingActive: String) async -> Result {
        let outcome = await switcher.switchActive(to: walletId, expectingActive: expectingActive)
        return Self.result(for: outcome)
    }

    /// The mapping, apart from the switch.
    static func result(for outcome: SwitchOutcome) -> Result {
        switch outcome {
        case .switched:
            return .opened
        case .busy:
            // Something is running: it will have finished when the user looks.
            return .listedOnly(notice: WalletsCopy.addedNotOpened)
        case .stale:
            return .listedOnly(notice: WalletsCopy.stale)
        case .refused, .needsRestore, .unchanged:
            // Nothing is running, so "when the current action finishes" would
            // be wrong.
            return .listedOnly(notice: WalletsCopy.addedOpenFromWallets)
        }
    }
}
