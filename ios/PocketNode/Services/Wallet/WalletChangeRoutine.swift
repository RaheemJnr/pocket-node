import Foundation

/// What every change of the active wallet does afterwards, in one place.
///
/// Any change of `activeWalletId` (a switch today; add-then-open and delete of
/// the active wallet later) ends here, and nothing starts sync directly:
/// the final `reroute` re-runs the restore routing, so a wallet that broke in
/// the meantime goes to its restore, and the gated activation then points the
/// sync layer at the new wallet.
///
/// A struct of closures so the root can build it from its own state and a
/// test can count what ran, and in which order.
@MainActor
struct WalletChangeRoutine {
    /// Pops every pushed screen: none of them belongs to the new wallet.
    let resetPath: () -> Void
    /// Blanks a payment status that belongs to another wallet.
    let dismissSendStatus: (_ activeId: String) -> Void
    /// Forgets the typed deposit amount.
    let clearDaoDraft: () -> Void
    /// Forgets the typed Send form, which was written for the old wallet.
    let clearSendDraft: () -> Void
    /// Builds Home again, for the new wallet.
    let rebuildHome: () -> Void
    /// Routes again from the top, which also starts the gated sync activation.
    let reroute: () async -> Void

    /// - Parameter resetsPath: false for an add that landed late, after the
    ///   user started another add: the screens on the path belong to that
    ///   newer flow and must stay. Every other step still runs.
    func run(activeId: String, resetsPath: Bool = true) async {
        if resetsPath { resetPath() }
        dismissSendStatus(activeId)
        clearDaoDraft()
        clearSendDraft()
        rebuildHome()
        await reroute()
    }
}
