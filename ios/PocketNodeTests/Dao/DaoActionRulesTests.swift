import XCTest

@testable import PocketNode

/// The DAO guards, case for case against Android's `DaoActionGuardsTest`,
/// `DaoTargetTest` and the `shouldClearPendingAction` and
/// `outsideWindowPromptCount` cases of `DaoViewModelTest`, plus the stricter
/// iOS rules.
final class DaoActionRulesTests: XCTestCase {

    private let wallet = DaoFixtures.walletId
    private let me = DaoFixtures.outPoint("ab")
    private let other = DaoFixtures.outPoint("cd")

    private func position(_ status: DaoPositionStatus = .unlockable, outPoint: DaoOutPoint? = nil, outside: Bool = false, awaiting: Bool = false) -> DaoPosition {
        DaoPosition(
            outPoint: outPoint ?? me,
            capacity: 200 * DaoFixtures.ckb,
            status: status,
            depositBlockNumber: 500,
            outsideSyncWindow: outside,
            awaitingIndex: awaiting
        )
    }

    private func claim(_ kind: DaoClaim.Kind, key: String?, walletId: String? = nil) -> DaoClaim {
        DaoClaim(token: UUID(), walletId: walletId ?? wallet, kind: kind, key: key, txHash: nil, startedAt: Date())
    }

    private func canAct(
        _ p: DaoPosition,
        inFlight: DaoClaim? = nil,
        held: [DaoClaim] = [],
        reserved: Set<String> = [],
        phase: DaoScreenPhase = .live,
        activeWalletId: String? = DaoFixtures.walletId
    ) -> Bool {
        var claims = DaoClaims(inFlight: inFlight)
        for c in held { claims.held[DaoClaims.heldKey(walletId: c.walletId, key: c.key!)] = c }
        return DaoActionRules.canAct(p, claims: claims, activeWalletId: activeWalletId, reserved: reserved, phase: phase)
    }

    // MARK: - Android DaoActionGuardsTest

    func testAnUnlockableDepositWithNothingInFlightIsActionable() {
        XCTAssertTrue(canAct(position()))
    }

    func testASavedUnverifiedRowIsNeverActionableEvenInTheLivePhase() {
        let saved = DaoFixtures.position(status: .deposited, saved: true)
        XCTAssertFalse(canAct(saved))
        XCTAssertFalse(canAct(DaoFixtures.position(status: .unlockable, saved: true)))
        XCTAssertTrue(canAct(DaoFixtures.position(status: .deposited)))
    }

    func testTheButtonClosesWhileThisOutpointIsUnlocking() {
        XCTAssertFalse(canAct(position(), inFlight: claim(.unlock, key: me.key)))
    }

    func testTheButtonClosesWhileThisOutpointIsWithdrawing() {
        XCTAssertFalse(canAct(position(.deposited), inFlight: claim(.withdraw, key: me.key)))
    }

    func testAnotherPositionsPendingActionDoesNotCloseThisButton() {
        XCTAssertTrue(canAct(position(), inFlight: claim(.unlock, key: other.key)))
    }

    func testADepositInFlightElsewhereDoesNotCloseThisButton() {
        XCTAssertTrue(canAct(position(), inFlight: claim(.deposit(10_200_000_000), key: nil)))
    }

    func testTheOverlaidUnlockingStatusClosesTheButtonAfterARelaunch() {
        XCTAssertFalse(canAct(position(.unlocking)))
    }

    func testTheOverlaidWithdrawingStatusClosesTheButtonAfterARelaunch() {
        XCTAssertFalse(canAct(position(.withdrawing)))
    }

    func testClaimTargetsIgnoreADepositWhichHasNoOutpoint() {
        let claims = { (c: DaoClaim?) in DaoClaims(inFlight: c) }
        XCTAssertFalse(DaoActionRules.isClaimed(me.key, claims: claims(claim(.deposit(1), key: nil)), activeWalletId: wallet))
        XCTAssertTrue(DaoActionRules.isClaimed(me.key, claims: claims(claim(.unlock, key: me.key)), activeWalletId: wallet))
        XCTAssertTrue(DaoActionRules.isClaimed(me.key, claims: claims(claim(.withdraw, key: me.key)), activeWalletId: wallet))
        XCTAssertFalse(DaoActionRules.isClaimed(me.key, claims: claims(nil), activeWalletId: wallet))
    }

    // MARK: - Android DaoTargetTest

    private var deposited: DaoPosition { position(.deposited, outPoint: DaoFixtures.outPoint("aa")) }
    private var unlockable: DaoPosition { position(.unlockable, outPoint: DaoFixtures.outPoint("bb")) }
    private var locked: DaoPosition { position(.locked, outPoint: DaoFixtures.outPoint("cc")) }
    private var active: [DaoPosition] { [deposited, unlockable, locked] }

    func testWithdrawResolvesOnlyADepositedDeposit() {
        XCTAssertEqual(DaoActionRules.resolveTarget(active, key: deposited.outPoint.key, status: .deposited), deposited)
        XCTAssertNil(DaoActionRules.resolveTarget(active, key: unlockable.outPoint.key, status: .deposited))
    }

    func testUnlockResolvesOnlyAnUnlockableDeposit() {
        XCTAssertEqual(DaoActionRules.resolveTarget(active, key: unlockable.outPoint.key, status: .unlockable), unlockable)
        XCTAssertNil(DaoActionRules.resolveTarget(active, key: locked.outPoint.key, status: .unlockable))
    }

    func testADepositThatMovedOnOrLeftTheListClosesTheDialog() {
        let nowWithdrawing = position(.withdrawing, outPoint: DaoFixtures.outPoint("aa"))
        XCTAssertNil(DaoActionRules.resolveTarget([nowWithdrawing], key: deposited.outPoint.key, status: .deposited))
        XCTAssertNil(DaoActionRules.resolveTarget([], key: deposited.outPoint.key, status: .deposited))
        XCTAssertNil(DaoActionRules.resolveTarget(active, key: nil, status: .deposited))
    }

    // MARK: - Android shouldClearPendingAction

    func testListClearedTable() {
        let withdraw = claim(.withdraw, key: me.key)
        let unlock = claim(.unlock, key: me.key)
        let cases: [(String, DaoClaim, [DaoPosition], Bool)] = [
            ("withdraw: outpoint now LOCKED", withdraw, [position(.locked)], true),
            ("withdraw: outpoint now UNLOCKABLE", withdraw, [position(.unlockable)], true),
            ("withdraw: outpoint still DEPOSITED", withdraw, [position(.deposited)], false),
            ("withdraw: original outpoint gone, a new withdrawing cell listed", withdraw, [position(.locked, outPoint: other)], true),
            ("unlock: outpoint gone", unlock, [position(.deposited, outPoint: other)], true),
            ("unlock: list empty", unlock, [], true),
            ("unlock: outpoint still present", unlock, [position(.unlockable)], false),
            ("unlock: still present as UNLOCKING", unlock, [position(.unlocking)], false),
            ("unlock: outpoint survives the spend as COMPLETED", unlock, [position(.completed)], true),
            ("deposit claims are never held, so never cleared here", claim(.deposit(1), key: nil), [], false),
        ]
        for (name, c, positions, expected) in cases {
            XCTAssertEqual(DaoActionRules.listCleared(c, positions: positions), expected, name)
        }
    }

    // MARK: - Android outsideWindowPromptCount

    func testRescanPromptIgnoresARetiredOutsideWindowDeposit() {
        XCTAssertEqual(DaoActionRules.outsideWindowPromptCount([position(.completed, outside: true)]), 0)
    }

    func testRescanPromptStillFiresForALiveOutsideWindowDeposit() {
        XCTAssertEqual(DaoActionRules.outsideWindowPromptCount([position(.deposited, outside: true)]), 1)
    }

    func testRescanPromptIgnoresDepositsTheLightClientCanSee() {
        XCTAssertEqual(DaoActionRules.outsideWindowPromptCount([position(.deposited)]), 0)
    }

    func testRescanPromptIgnoresDepositsAwaitingTheIndex() {
        XCTAssertEqual(DaoActionRules.outsideWindowPromptCount([position(.deposited, awaiting: true)]), 0)
    }

    // MARK: - iOS-only guards

    func testAReservedOutpointClosesTheButton() {
        XCTAssertFalse(canAct(position(), reserved: [me.key]))
        XCTAssertTrue(canAct(position(), reserved: [other.key]))
    }

    func testAReservationMatchesWhateverTheIndexSpelling() {
        let decimal = DaoOutPoint(txHash: me.txHash.uppercased().replacingOccurrences(of: "0X", with: "0x"), index: "0")
        XCTAssertEqual(decimal.key, me.key)
        XCTAssertFalse(canAct(position(), reserved: [decimal.key]))
    }

    func testAPositionAwaitingTheIndexIsNotActionable() {
        XCTAssertFalse(canAct(position(awaiting: true)))
    }

    func testAPositionOutsideTheSyncWindowIsNotActionable() {
        XCTAssertFalse(canAct(position(.deposited, outside: true)))
        XCTAssertTrue(
            DaoActionRules.canAct(
                position(.deposited, outside: true), claims: DaoClaims(), activeWalletId: wallet,
                reserved: [], phase: .live, allowOutsideWindow: true
            )
        )
    }

    func testNothingIsActionableOutsideTheLivePhase() {
        XCTAssertFalse(canAct(position(), phase: .loading))
        XCTAssertFalse(canAct(position(), phase: .needsSyncMode))
        XCTAssertFalse(canAct(position(), phase: .local(reason: "x")))
    }

    func testAHeldClaimForOneWalletNeverClosesAnotherWalletsRow() {
        let held = claim(.withdraw, key: me.key, walletId: DaoFixtures.otherWalletId)
        XCTAssertTrue(canAct(position(.deposited), held: [held]))
        XCTAssertFalse(canAct(position(.deposited), held: [held], activeWalletId: DaoFixtures.otherWalletId))
    }

    // MARK: - Overview

    func testOverviewSortsWeighsTheApcAndSumsCompensation() {
        let positions = [
            DaoFixtures.position("a1", capacity: 100 * DaoFixtures.ckb, compensation: 10, block: 5, apc: 2.0),
            DaoFixtures.position("a2", capacity: 300 * DaoFixtures.ckb, compensation: 20, block: 9, apc: 3.0),
            DaoFixtures.position("a3", capacity: 50 * DaoFixtures.ckb, compensation: 5, block: 7, apc: 0),
            DaoFixtures.position("a4", status: .completed, capacity: 70 * DaoFixtures.ckb, compensation: 7, block: 1),
        ]

        let overview = DaoActionRules.overview(positions)

        XCTAssertEqual(overview.active.map(\.depositBlockNumber), [9, 7, 5])
        XCTAssertEqual(overview.completed.count, 1)
        XCTAssertEqual(overview.totalLocked, 450 * DaoFixtures.ckb)
        XCTAssertEqual(overview.totalCompensation, 42, "compensation sums every position, completed too")
        XCTAssertEqual(overview.apc, (2.0 * 100 + 3.0 * 300) / 400, accuracy: 1e-9)
    }

    func testOverviewFallsBackToAndroidsApcWithNothingMeasured() {
        XCTAssertEqual(DaoActionRules.overview([DaoFixtures.position()]).apc, 2.47)
        XCTAssertEqual(DaoActionRules.overview([]).apc, 2.47)
    }
}
