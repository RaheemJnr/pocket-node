import Foundation
@preconcurrency import PocketNodeCore

/// The two closures the shared `ContactRepository` is built over.
///
/// Both are made here, in a `nonisolated` context, on purpose: a closure
/// formed inside a `@MainActor` type inherits that isolation, and the Kotlin
/// repository calls them from whatever thread its coroutine runs on. A main
/// actor closure called from there trips Swift 6's isolation check.
enum ContactWiring {

    /// The active wallet's id, read from the wallet registry at every call.
    ///
    /// Not captured once: the repository scopes every read and write to the
    /// wallet that is active when it is asked, so a wallet switch changes what
    /// the address book shows without anything being rebuilt. Nil when no
    /// wallet list can be read (the shared core then answers "no active
    /// wallet" for a scoped add and an empty list for a read).
    nonisolated static func activeWalletIdReader(_ store: WalletStore) -> () -> String? {
        { store.load()?.id }
    }

    /// A fresh row id.
    nonisolated static func newId() -> String {
        UUID().uuidString
    }
}
