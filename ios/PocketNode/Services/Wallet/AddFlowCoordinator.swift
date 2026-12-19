import Foundation

/// Owns the add flow that is on screen and decides what a landed add may do.
///
/// A result is acted on only while its flow is the current one. The form's
/// back button is hidden while an add runs, but an add can still land late
/// (it waited on the wallet lock); if the user has started another add since,
/// the late one leaves that flow, its screens and the path alone. The wallet
/// it stored is listed either way.
///
/// A reference type held by the container, so every screen reads the same
/// current flow.
@MainActor
@Observable
final class AddFlowCoordinator {
    /// What a landed add came to, for the root to carry out.
    enum Completion: Equatable {
        /// The flow is no longer the current one: do nothing.
        case ignored
        /// The wallet is active. `isCurrent` is false when another add began
        /// while the switch ran: the root then only runs its after-change
        /// routine and leaves the new flow's screens alone.
        case opened(OnboardingViewModel.AddedWallet, isCurrent: Bool)
        /// Listed, not active, with the line to show.
        case listedOnly(OnboardingViewModel.AddedWallet, notice: String, isCurrent: Bool)
    }

    /// The line the Wallets list shows for a completion that has no screen of
    /// its own to carry it: an ignored late add says where to find the wallet.
    static func notice(for completion: Completion) -> String? {
        switch completion {
        case .ignored: return WalletsCopy.addedOpenFromWallets
        case .opened: return nil
        case .listedOnly(_, let notice, _): return notice
        }
    }

    /// The flow's view model while its screens are pushed.
    private(set) var current: OnboardingViewModel?
    /// How many screens the path held before the flow pushed its own, so the
    /// flow pops exactly what it pushed.
    private(set) var basePathCount = 0

    @ObservationIgnored private var token: UUID?

    /// Starts a flow, replacing any earlier one: its late result is ignored.
    func begin(
        expectingActive: String,
        basePathCount: Int,
        opener: AddedWalletOpener,
        makeModel: (@escaping @MainActor (OnboardingViewModel.AddedWallet) async -> Void) -> OnboardingViewModel,
        onCompletion: @escaping @MainActor (Completion) async -> Void
    ) -> OnboardingViewModel {
        let mine = UUID()
        token = mine
        self.basePathCount = basePathCount
        let model = makeModel { [weak self] added in
            guard let self else { return }
            await self.landed(added, token: mine, expectingActive: expectingActive, opener: opener, onCompletion: onCompletion)
        }
        current = model
        return model
    }

    /// Forgets the current flow, so a result still on its way is ignored.
    func end() {
        token = nil
        current = nil
    }

    private func landed(
        _ added: OnboardingViewModel.AddedWallet,
        token mine: UUID,
        expectingActive: String,
        opener: AddedWalletOpener,
        onCompletion: @MainActor (Completion) async -> Void
    ) async {
        // Checked before anything is switched: a stale flow changes nothing.
        guard token == mine else {
            await onCompletion(.ignored)
            return
        }
        let result = await opener.open(added.record.id, expectingActive: expectingActive)
        let isCurrent = token == mine
        switch result {
        case .opened:
            await onCompletion(.opened(added, isCurrent: isCurrent))
        case .listedOnly(let notice):
            await onCompletion(.listedOnly(added, notice: notice, isCurrent: isCurrent))
        }
        // The flow is over once its result was carried out.
        if token == mine { end() }
    }
}
