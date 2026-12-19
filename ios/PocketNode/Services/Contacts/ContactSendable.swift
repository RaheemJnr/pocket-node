@preconcurrency import PocketNodeCore

/// The address book's Kotlin types, declared safe to cross an isolation
/// boundary on the same terms as `SharedSendable.swift`: Swift 6 treats every
/// imported Kotlin class as non-`Sendable`, and SKIE's `async` wrappers are
/// `nonisolated`, so a call from the main actor is refused without these.
///
/// - `ContactRepository` is built from five `val` constructor parameters (the
///   store, the wallet id reader, the logger, the clock and the id source) and
///   keeps no state of its own. Every mutation lives in the store, which is a
///   Room DAO, serialised by the database.
/// - `ContactRow` is a Kotlin `data class` with `val` properties only.
/// - `ContactWriteResult` and its two cases are `data class`es over a row or an
///   error, and `ContactRepository.ContactError` and its cases are exceptions
///   holding at most two immutable values (ids and enum constants). Conformance
///   on a base class is inherited by the subclasses.
extension ContactRepository: @retroactive @unchecked Sendable {}
extension ContactRow: @retroactive @unchecked Sendable {}
extension ContactWriteResult: @retroactive @unchecked Sendable {}
extension ContactRepository.ContactError: @retroactive @unchecked Sendable {}
