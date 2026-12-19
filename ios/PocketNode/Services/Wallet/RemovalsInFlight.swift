import Foundation

/// The wallets whose removal is still running, and the purges put off for
/// the rest of this launch. In memory only.
///
/// A removal writes the tombstone first and finishes in steps: the sync layer
/// moves off the wallet, then the keys and rows go. Between those steps any
/// reroute (the one after the Face ID or PIN prompt, the one a wallet change
/// ends in) runs the launch settle, which would otherwise delete the rows
/// while a registration or poll for that wallet is still running and could
/// write them back. The settle therefore skips a whole tombstone (keys and
/// rows) while its id is in flight.
///
/// Marks are tokens, not a flag per id: only the call that made a mark can
/// end it, so a second, refused removal of the same id cannot clear the
/// first one's mark.
///
/// A purge is put off (``deferPurge(_:)``) when the wait for the sync layer
/// ran out. The settle then skips that id's purge until the process ends, so
/// the next reroute of this launch cannot purge under a slow registration;
/// the next launch, with both sets empty, purges.
///
/// Memory only on purpose: a kill clears both, and the next launch settles
/// the tombstone as it always did. One instance, owned by `AppContainer`,
/// shared by the launch gate and the remover.
@MainActor
final class RemovalsInFlight {
    struct Token: Hashable {
        fileprivate let id: String
        fileprivate let serial: Int
    }

    private var marks: [String: Set<Int>] = [:]
    private var nextSerial = 0
    private var deferredPurges: Set<String> = []

    /// Marks `id` in flight. Only the returned token ends this mark.
    func begin(_ id: String) -> Token {
        nextSerial += 1
        marks[id, default: []].insert(nextSerial)
        return Token(id: id, serial: nextSerial)
    }

    /// Ends the mark `token` made. Another call's mark on the same id stays.
    func end(_ token: Token) {
        marks[token.id]?.remove(token.serial)
        if marks[token.id]?.isEmpty == true { marks[token.id] = nil }
    }

    func contains(_ id: String) -> Bool { marks[id]?.isEmpty == false }
    var isEmpty: Bool { marks.isEmpty }

    /// Puts off `id`'s purge for the rest of this launch.
    func deferPurge(_ id: String) { deferredPurges.insert(id) }
    func isPurgeDeferred(_ id: String) -> Bool { deferredPurges.contains(id) }
}
