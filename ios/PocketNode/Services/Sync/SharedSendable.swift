@preconcurrency import PocketNodeCore

/// Kotlin types that are safe to hand across an isolation boundary.
///
/// Swift 6 treats every imported Kotlin class as non-`Sendable`, so calling one
/// of SKIE's `async` wrappers (which are `nonisolated`) from the main actor is
/// rejected: the receiver and its arguments would be "sent" out of the actor.
/// The declarations below say, for four specific types, that this is fine.
///
/// Each one is justified rather than blanket:
///
/// - `SingleWalletSyncService` holds `@Volatile` references and `StateFlow`s,
///   both thread-safe by construction, and hands the rest of its work to a
///   coroutine scope of its own. Kotlin/Native's memory model has allowed
///   objects to be shared between threads since 1.7.20, which is what the whole
///   shared core already relies on.
/// - `SyncMode` is an enum constant: four process-wide singletons with no state.
/// - `KotlinLong` and `KotlinBoolean` are immutable boxes around a primitive.
/// - `SyncProgress` is a Kotlin `data class` with `val` properties only
///   (Booleans, Longs, a Double, a String and a nullable Long), so it is an
///   immutable value. It is the element type of `syncProgress`, and the
///   `for await` that mirrors it onto `SyncService` pulls each element out of
///   SKIE's iterator, whose `next()` is nonisolated, into a main-actor task.
///   Xcode 16's compiler rejects that hand-over for a non-`Sendable` element
///   ("non-sendable result type cannot be sent from nonisolated context")
///   while Xcode 26's accepts it, so only CI caught it. Every other Kotlin
///   element type observed that way (`KotlinBoolean`, `BalanceResponse`,
///   `PendingBroadcastRecord`, `SendProgress`) is already declared here.
///
/// The same reasoning `UniffiLightClientApi` is declared `@unchecked Sendable`
/// under. Do not widen this list without the same kind of argument: a Kotlin
/// class with plain `var` state would be a real race.
extension SingleWalletSyncService: @retroactive @unchecked Sendable {}
/// - `ActivityFeed` carries two `MutableStateFlow`s (thread-safe by
///   construction) and two pieces of plain mutable state that are not:
///   `rescanAttempted`, an ordinary `MutableSet`, and `broadcastJob`, an
///   ordinary `var`. Neither is a race here, and the reason is the call sites
///   rather than the types. `broadcastJob` is written only by
///   `observeBroadcasts`, which `SyncService` calls from `activate` on the
///   main actor. `rescanAttempted` is read and written only inside
///   `readBalance`, and `SyncService.refreshBalance` single-flights that: it
///   refuses to start a second read while `balanceRead` is non-nil, and that
///   property too is main-actor-only. So both are effectively confined to one
///   actor with no concurrent second caller. If a second balance reader is
///   ever added, or `observeBroadcasts` is called off the main actor, guard
///   `rescanAttempted` with a `Mutex` before widening this.
/// - `NetworkType`, `ActivityFilter`, `TxDisplayState`, `TxFailureReason` and
///   `ElapsedUnit` are enum constants: process-wide singletons with no state.
/// - `Script`, `BalanceResponse`, `TransactionRecord`, `PendingBroadcastRecord`,
///   `ActivityItem` and `ElapsedBucket` are Kotlin `data class`es with `val`
///   properties only, so they are immutable values in every sense but the
///   compiler's.
extension ActivityFeed: @retroactive @unchecked Sendable {}
extension NetworkType: @retroactive @unchecked Sendable {}
extension ActivityFilter: @retroactive @unchecked Sendable {}
extension TxDisplayState: @retroactive @unchecked Sendable {}
extension TxFailureReason: @retroactive @unchecked Sendable {}
extension ElapsedUnit: @retroactive @unchecked Sendable {}
extension ElapsedBucket: @retroactive @unchecked Sendable {}
extension Script: @retroactive @unchecked Sendable {}
extension BalanceResponse: @retroactive @unchecked Sendable {}
extension TransactionRecord: @retroactive @unchecked Sendable {}
extension PendingBroadcastRecord: @retroactive @unchecked Sendable {}
extension ActivityItem: @retroactive @unchecked Sendable {}
extension SyncMode: @retroactive @unchecked Sendable {}
extension SyncProgress: @retroactive @unchecked Sendable {}
extension KotlinLong: @retroactive @unchecked Sendable {}
extension KotlinBoolean: @retroactive @unchecked Sendable {}
/// The send path, on the same terms as the rest of this file.
///
/// - `SendPipeline` is the money path and is the most carefully guarded type
///   in the shared core: everything that can race is behind its `sendMutex`
///   or its `sessionMutex`, and the two plain fields it holds
///   (`broadcastedThisSession` and the session set's mutex) are only ever
///   touched under the latter. It is designed to be called concurrently.
/// - `SendStatusPoller` holds one `MutableStateFlow`, thread-safe by
///   construction, and one `Job` reference written only from `start`/`stop`,
///   both of which `SendService` calls on the main actor.
/// - `SendContext`, `SendProgress`, `RecipientOutput`, `TransferPlan` and
///   `SweepWarning` are Kotlin `data class`es with `val` properties only, so
///   they are immutable values in every sense but the compiler's. The two
///   reference members `SendContext` carries (a `CoroutineScope` and a plain
///   function) are themselves thread-safe.
/// - `SendState` is an enum constant: process-wide singletons with no state.
/// - `SharedScope` wraps one `CoroutineScope`, which is immutable.
/// - `LedgerReader` and `TransactionBuilder` hold no mutable state of their
///   own; `LedgerReader`'s caches are the injected stores, each with its own
///   guarantees, and `TransactionBuilder` is pure.
/// - `PrivateKeySigner` owns a `ByteArray` written only by `close()`. It is
///   created, used and closed inside one function on the main actor, and is
///   never shared.
/// - `KotlinByteArray` is the buffer that key lives in, with the same
///   argument.
extension SendPipeline: @retroactive @unchecked Sendable {}
extension SendStatusPoller: @retroactive @unchecked Sendable {}
extension SendContext: @retroactive @unchecked Sendable {}
extension SendProgress: @retroactive @unchecked Sendable {}
extension SendState: @retroactive @unchecked Sendable {}
extension SweepWarning: @retroactive @unchecked Sendable {}
extension RecipientOutput: @retroactive @unchecked Sendable {}
extension TransferPlan: @retroactive @unchecked Sendable {}
extension SharedScope: @retroactive @unchecked Sendable {}
extension LedgerReader: @retroactive @unchecked Sendable {}
extension TransactionBuilder: @retroactive @unchecked Sendable {}
extension PrivateKeySigner: @retroactive @unchecked Sendable {}
extension KotlinByteArray: @retroactive @unchecked Sendable {}
/// The restore hint export's reads (#559), on the same terms.
///
/// - `RoomKmpSyncProgressStore` and `RoomKmpTransactionStore` hold a Room DAO
///   (whose queries run on Room's own query context and are safe to call from
///   any thread), a logger and a clock, all `val`s set once in the
///   initializer. They have no mutable state of their own.
/// - `SyncProgressRecord` is a Kotlin `data class` with `val` properties only.
extension RoomKmpSyncProgressStore: @retroactive @unchecked Sendable {}
/// Holds only the store above; no state of its own.
extension SyncProgressStartStore: @retroactive @unchecked Sendable {}
/// The Nervos DAO screen, on the same terms.
///
/// - `DaoFeed` holds only `val` collaborators and one `Mutex`; everything it
///   changes lives in Room, and its operations run behind that mutex.
/// - `DaoTarget`, `DaoFeedSnapshot`, `PendingDepositView` and `DaoConflict`
///   are plain classes with `val` properties only. `DaoDeposit`, `OutPoint`
///   and `EpochInfo` are `data class`es with `val` properties only.
/// - `DaoCellStatus`, `CyclePhase` and `ClaimFate` are enum constants.
extension DaoFeed: @retroactive @unchecked Sendable {}
extension DaoTarget: @retroactive @unchecked Sendable {}
extension DaoFeedSnapshot: @retroactive @unchecked Sendable {}
extension PendingDepositView: @retroactive @unchecked Sendable {}
extension DaoConflict: @retroactive @unchecked Sendable {}
extension DaoDeposit: @retroactive @unchecked Sendable {}
extension OutPoint: @retroactive @unchecked Sendable {}
extension EpochInfo: @retroactive @unchecked Sendable {}
extension DaoCellStatus: @retroactive @unchecked Sendable {}
extension CyclePhase: @retroactive @unchecked Sendable {}
extension ClaimFate: @retroactive @unchecked Sendable {}
extension RoomKmpTransactionStore: @retroactive @unchecked Sendable {}
extension SyncProgressRecord: @retroactive @unchecked Sendable {}
/// The Forgot PIN erase of the local database, on the same terms.
///
/// - `LocalWalletDataEraser` holds one `val`, the database, and its one call
///   runs DELETE statements through a Room DAO on Room's own query context.
///   It has no mutable state, and `SyncService` builds it, uses it and drops
///   it inside one main-actor function.
extension LocalWalletDataEraser: @retroactive @unchecked Sendable {}

/// The remove sheet's two reads (Nervos DAO capacity, transactions still
/// confirming) go through these stores. Each is a pure passthrough to a Room
/// DAO with no mutable state of its own, and its rows are immutable data
/// classes.
extension RoomKmpDaoCellStore: @retroactive @unchecked Sendable {}
extension RoomKmpPendingBroadcastStore: @retroactive @unchecked Sendable {}
extension DaoCellRow: @retroactive @unchecked Sendable {}

/// ReviewedTransfer owns defensive recipient copies and otherwise immutable values.
extension ReviewedTransfer: @retroactive @unchecked Sendable {}

/// Sub-account discovery's candidate writes and reads.
///
/// - `RoomKmpSubAccountCandidateStore` is a passthrough to one Room DAO (whose
///   queries run on Room's own query context) with no mutable state of its
///   own; `SyncService` also builds one over the other network's database,
///   uses it and closes that database inside one main-actor function.
/// - `SubAccountCandidateRecord` is a Kotlin `data class` with `val`
///   properties only.
extension RoomKmpSubAccountCandidateStore: @retroactive @unchecked Sendable {}
extension SubAccountCandidateRecord: @retroactive @unchecked Sendable {}
/// The history recovery panel's model, on the same terms.
///
/// - `RecoveryPresentation` and `RecoveryHint` are Kotlin `data class`es with
///   `val` properties only (a Boolean, Strings and read-only lists of
///   `RecoveryHint`); every other member is a computed `String`. They are the
///   element type of `HistoryRecoveryReader.observePresentation`, which
///   `ActivityService` and `SyncService` mirror onto the main actor with
///   `for await`, the same hand-over `SyncProgress` needed for Xcode 16.
extension RecoveryPresentation: @retroactive @unchecked Sendable {}
extension RecoveryHint: @retroactive @unchecked Sendable {}
