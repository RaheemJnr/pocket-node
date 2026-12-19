@preconcurrency import PocketNodeCore

/// The typed Send form, held in memory so it survives the app lock.
///
/// Locking swaps the lock screen in for the whole app shell, which destroys
/// the Send screen and its view model while the navigation path survives. The
/// screen is then pushed again with a new view model, and without this the
/// recipient and amount the user had typed are gone.
///
/// Deliberately memory only: this type has no persistence dependency, writes
/// nothing to disk, defaults, the Keychain or a log, and dies with the
/// process. It holds what the user typed into the form and nothing else: no
/// review, no signed bytes, no key and no authentication result.
///
/// One draft, one owner, one epoch. The newest view model to restore owns the
/// slot, and every forgetting (an exit, a wallet change, an erase, a mismatch)
/// starts a new epoch. A view model writes only while it is the owner and its
/// epoch is the current one, so a replaced or abandoned form (kept alive by a
/// confirm still awaiting its broadcast, or by the locale listener) can never
/// write, clear or take the draft again.
@MainActor
final class SendDraftStore {

    /// The user-entered fields of the Send form. The MAX pill and the fee line
    /// are not state of their own: MAX writes the amount, and the fee is
    /// recomputed from the amount and the recipient.
    struct Draft: Equatable {
        let walletId: String
        let network: NetworkType
        let recipient: String
        let amount: String
        /// The symbols ``amount`` was typed under, so a restore under other
        /// symbols (a region change while locked) reads it as the same amount.
        let locale: AmountLocale
        /// The address the route that opened this form prefilled (a contact's
        /// send), nil for a plain Send. A rebuild of the same route is told
        /// from a fresh route by this, whatever the recipient was edited to.
        let prefillSource: String?
    }

    private var draft: Draft?
    private weak var owner: AnyObject?

    /// How many times the draft has been forgotten on purpose.
    private(set) var generation = 0

    /// Replaces the stored draft. An empty form is nothing to keep. Ignored
    /// from a view model that no longer owns the slot or whose epoch is over.
    func save(
        owner: AnyObject, epoch: Int, walletId: String, network: NetworkType, recipient: String, amount: String,
        locale: AmountLocale, prefillSource: String?
    ) {
        guard self.owner === owner, epoch == generation else { return }
        guard !recipient.isEmpty || !amount.isEmpty else {
            draft = nil
            return
        }
        draft = Draft(
            walletId: walletId, network: network, recipient: recipient, amount: amount, locale: locale,
            prefillSource: prefillSource
        )
    }

    /// The draft for this wallet on this network, and ownership of the slot
    /// for `owner` either way. A draft that belongs to a different wallet or
    /// network is dropped rather than left to match later; one asked for with
    /// no wallet id yet is kept, since nothing says it is not this wallet's.
    func restore(owner: AnyObject, walletId: String?, network: NetworkType) -> Draft? {
        self.owner = owner
        guard let draft else { return nil }
        guard let walletId else { return nil }
        guard draft.walletId == walletId, draft.network == network else {
            clear()
            return nil
        }
        return draft
    }

    /// Empties the slot when a send starts, so a form rebuilt by a lock while
    /// the send is under way does not offer the same payment again. Not a
    /// forgetting: the epoch does not move, and the confirming form can write
    /// its fields back if the send fails.
    func take(owner: AnyObject) {
        guard self.owner === owner else { return }
        draft = nil
    }

    /// Whether `owner` is the view model whose form the slot belongs to.
    func isOwner(_ owner: AnyObject) -> Bool {
        self.owner === owner
    }

    /// Empties the slot for its owner, once the send it was taken for has been
    /// accepted. Never touches a newer owner's slot.
    func release(owner: AnyObject) {
        guard self.owner === owner else { return }
        draft = nil
    }

    /// Forgets the draft and ends every view model's epoch: the user left
    /// Send, or the wallet or network it was typed for is gone.
    func clear() {
        draft = nil
        generation += 1
    }

    /// Called when the Send screen leaves the screen. Leaving because the app
    /// locked is not an exit (the screen is torn down behind the lock and is
    /// pushed again after unlock); every other way off the screen is.
    func screenDisappeared(sessionGated: Bool) {
        guard !sessionGated else { return }
        clear()
    }
}
