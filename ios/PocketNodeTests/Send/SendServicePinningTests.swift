@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// `SendService` and the wallet activity guard: the hold comes before the
/// validator and the prompt, is released when the key has signed (not when the
/// broadcast ends), and the send is pinned to the wallet that was reviewed.
@MainActor
final class SendServicePinningTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.sendPinning.prefs"
    private var directory: URL!
    private var defaults: UserDefaults!
    private var sync: SyncService!
    private var store: WalletStore!
    private var keys: FakeKeyLoader!
    private var auth: StubAuthGate!
    private var activityGuard: WalletActivityGuard!
    private var send: SendService!

    private let addressA = SendFixtures.testnetAddress
    private let addressB = "ckt1qzda0cr08m85hc8jlnfp3zer7xulejywt49kt2rr0vthywaa50xwsqw6vjzy9kahx3lyvlgap8dp8ewd8g80pcgcexzrj"

    override func setUp() async throws {
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.sendPinning-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        let preferences = UserDefaultsPreferences(defaults: defaults)
        preferences.setSelectedNetwork(network: .testnet)
        sync = SyncService(
            lightClient: LightClientService(network: .testnet, autoStart: false),
            api: UniffiLightClientApi(),
            preferences: preferences,
            databaseDirectory: directory
        )
        await sync.markCacheVerifiedForTesting()
        store = WalletStore(directory: directory)
        try store.save(record("w1"))
        try store.beginAdd(record("w2"))
        try store.commitAdd(id: "w2")
        keys = FakeKeyLoader()
        auth = StubAuthGate()
        activityGuard = WalletActivityGuard()
        send = SendService(
            sync: sync,
            walletStore: store,
            walletKeyStore: keys,
            auth: auth,
            preferences: preferences,
            activityGuard: activityGuard
        )
    }

    override func tearDown() async throws {
        send.shutdown()
        await sync.shutdown()
        send = nil
        sync = nil
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
    }

    private func record(_ id: String) -> WalletRecord {
        WalletRecord(
            id: id,
            name: "Wallet \(id)",
            type: WalletCreator.typeMnemonic,
            derivationPath: WalletCreator.derivationPath,
            mainnetAddress: "",
            testnetAddress: id == "w2" ? addressB : addressA,
            createdAt: 0
        )
    }

    private func review(wallet: String = "w1", from: String? = nil) throws -> ReviewedTransfer {
        try ReviewedTransfer(
            walletId: wallet,
            fromAddress: from ?? (wallet == "w2" ? addressB : addressA),
            network: .testnet,
            recipients: [RecipientOutput(address: SendFixtures.testnetAddress, amountShannons: 10_000_000_000)],
            feeShannons: 1000,
            generation: 1,
            isBulk: false
        )
    }

    private struct Hung: Error {}

    // MARK: - Order

    /// The hold is taken before the prompt: while Face ID or the PIN is up for
    /// this payment, a wallet change is already refused.
    func testTheHoldIsTakenBeforeTheAuthPrompt() async throws {
        let heldDuringPrompt = Captured<Bool>()
        auth.granted = false
        auth.whilePrompting = { [unowned self] in heldDuringPrompt.value = self.activityGuard.blocksWalletChange }

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        XCTAssertEqual(heldDuringPrompt.value, true)
        XCTAssertEqual(auth.requestCount, 1)
        XCTAssertEqual(auth.keyRequestCount, 1, "a send unwraps the key right after, so it takes the one-prompt key path")
        XCTAssertEqual(auth.lastKeyID, WalletKeyID("w1"), "the gate is told which wallet's key the send unwraps")
        guard case .failure(let error) = result else { return XCTFail("a refused prompt sends nothing") }
        XCTAssertTrue(error.isCancellation)
        XCTAssertFalse(activityGuard.blocksWalletChange, "released on the way out")
    }

    func testAWalletChangeInProgressRefusesTheSendBeforeAnythingElse() async throws {
        let change = try XCTUnwrap(activityGuard.tryBegin(.walletChange))

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        XCTAssertEqual(result, .failure(.walletChanging))
        XCTAssertEqual(auth.requestCount, 0, "no prompt for a send that cannot start")
        XCTAssertTrue(keys.loads.isEmpty)
        activityGuard.end(change)
    }

    // MARK: - Release

    /// A broadcast that never answers must not hold wallet changes off: the
    /// hold goes when the key has signed.
    func testTheHoldIsReleasedWhenSignedNotWhenTheBroadcastEnds() async throws {
        let signed = Captured<Bool>()
        let finish = Captured<CheckedContinuation<Void, Never>>()
        send.broadcastOverride = { _, _, _, onSigned in
            onSigned()
            signed.value = true
            await withCheckedContinuation { finish.value = $0 }
            throw Hung()
        }
        let review = try review()
        let task = Task { @MainActor in await self.send.sendReviewed(review, isCurrent: { true }) }

        await waitUntil { signed.value == true && !self.activityGuard.blocksWalletChange }

        XCTAssertEqual(signed.value, true)
        XCTAssertFalse(activityGuard.blocksWalletChange, "released at signing, while the broadcast still hangs")
        XCTAssertTrue(send.isBusy, "a network switch still has to wait")
        XCTAssertNotNil(finish.value, "the broadcast is still in flight")
        finish.value?.resume()
        _ = await task.value
        XCTAssertFalse(activityGuard.blocksWalletChange)
        XCTAssertFalse(send.isBusy)
    }

    func testTheHoldIsReleasedWhenTheSendFailsBeforeSigning() async throws {
        keys.result = .failure(.notFound)

        _ = await send.sendReviewed(try review(), isCurrent: { true })

        XCTAssertFalse(activityGuard.blocksWalletChange)
    }

    // MARK: - Snapshot

    /// The key is the reviewed wallet's, by its own id.
    func testTheKeyIsLoadedForThePinnedRecord() async throws {
        send.broadcastOverride = { _, _, _, _ in throw Hung() }

        _ = await send.sendReviewed(try review(), isCurrent: { true })

        XCTAssertEqual(keys.loads.map(\.id), [WalletKeyID("w1")!])
    }

    /// `reviewValidator` stays: a wallet switched away during the prompt signs
    /// nothing and loads no key.
    func testAWalletSwitchedDuringThePromptLoadsNoKey() async throws {
        auth.whilePrompting = { [unowned self] in try? self.store.setActive("w2", now: 1) }

        let result = await send.sendReviewed(try review(), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation, "a wallet that moved is a message, not the user's cancel")
        XCTAssertEqual(error.message, SendCopy.changedWhileSending)
        XCTAssertTrue(keys.loads.isEmpty)
    }

    /// A review whose address is not the record's is refused with no key load,
    /// the case the two wallets sharing one address used to hide.
    func testAReviewWhoseAddressIsNotTheRecordsIsRefusedBeforeAnyKeyLoad() async throws {
        let result = await send.sendReviewed(try review(wallet: "w1", from: addressB), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation, "a wallet that moved is a message, not the user's cancel")
        XCTAssertEqual(error.message, SendCopy.changedWhileSending)
        XCTAssertTrue(keys.loads.isEmpty)
        XCTAssertEqual(auth.requestCount, 0)
        XCTAssertFalse(activityGuard.blocksWalletChange)
    }

    func testAReviewForAWalletThatIsNotActiveIsNotSent() async throws {
        let result = await send.sendReviewed(try review(wallet: "w2"), isCurrent: { true })

        guard case .failure(let error) = result else { return XCTFail("nothing may be sent") }
        XCTAssertFalse(error.isCancellation, "a wallet that moved is a message, not the user's cancel")
        XCTAssertEqual(error.message, SendCopy.changedWhileSending)
        XCTAssertEqual(auth.requestCount, 0)
        XCTAssertFalse(activityGuard.blocksWalletChange)
    }

    // MARK: - Retry

    func testRetryIsRefusedUnlessTheRowsWalletIsActive() async throws {
        let result = await send.retry(txHash: SendFixtures.txHash, walletId: "w2")

        XCTAssertEqual(result, .failure(.switchBack))
        XCTAssertEqual(SendError.switchBack.message, "Switch back to this wallet to retry.")
        XCTAssertFalse(activityGuard.blocksWalletChange)
    }

    func testRetryIsRefusedWhileAWalletChangeIsInProgress() async throws {
        let change = try XCTUnwrap(activityGuard.tryBegin(.walletChange))

        let result = await send.retry(txHash: SendFixtures.txHash, walletId: "w1")

        XCTAssertEqual(result, .failure(.walletChanging))
        XCTAssertEqual(SendError.walletChanging.message, "Switching wallets. Try again in a moment.")
        activityGuard.end(change)
    }

    /// A retry for the active wallet gets past both refusals, takes and
    /// releases the hold, and reaches the pipeline (which has no such row
    /// here, so its own answer comes back: not a switch-back or busy refusal).
    func testRetryForTheActiveWalletReachesThePipelineAndReleasesTheHold() async throws {
        let result = await send.retry(txHash: SendFixtures.txHash, walletId: "w1")

        guard case .failure(let error) = result else { return XCTFail("no such row to broadcast") }
        XCTAssertNotEqual(error, .switchBack)
        XCTAssertNotEqual(error, .walletChanging)
        XCTAssertFalse(activityGuard.blocksWalletChange)
    }

    // MARK: - Status

    /// The status the poller publishes carries the wallet the send was for.
    func testAPublishedStatusCarriesTheSendingWalletsId() async throws {
        let hash = "0x" + String(repeating: "cc", count: 32)
        send.broadcastOverride = { _, _, _, onSigned in
            onSigned()
            return hash
        }

        _ = await send.sendReviewed(try review(), isCurrent: { true })
        await waitUntil { self.send.status.txHash == hash }

        XCTAssertEqual(send.status.txHash, hash)
        XCTAssertEqual(send.status.walletId, "w1")
    }

    /// A's broadcast lands after the user switched to B and started a send:
    /// the hash is A's, so it is never shown as B's.
    func testALateBroadcastOfAnotherWalletsSendIsNotShownAsTheActiveOnes() async throws {
        let hashA = "0x" + String(repeating: "aa", count: 32)
        let finishA = Captured<CheckedContinuation<Void, Never>>()
        let signedA = Captured<Bool>()
        send.broadcastOverride = { _, _, _, onSigned in
            onSigned()
            signedA.value = true
            await withCheckedContinuation { finishA.value = $0 }
            return hashA
        }
        let reviewA = try review(wallet: "w1")
        let taskA = Task { @MainActor in await self.send.sendReviewed(reviewA, isCurrent: { true }) }
        await waitUntil { signedA.value == true && !self.activityGuard.blocksWalletChange }
        XCTAssertFalse(activityGuard.blocksWalletChange)

        try store.setActive("w2", now: 5)
        send.dismissStatusIfNot("w2")

        let finishB = Captured<CheckedContinuation<Void, Never>>()
        send.broadcastOverride = { _, _, _, _ in
            await withCheckedContinuation { finishB.value = $0 }
            throw Hung()
        }
        let reviewB = try review(wallet: "w2")
        let taskB = Task { @MainActor in await self.send.sendReviewed(reviewB, isCurrent: { true }) }
        await waitUntil { finishB.value != nil }

        finishA.value?.resume()
        _ = await taskA.value
        // Give the poller's first reading time to be published.
        try await Task.sleep(for: .milliseconds(300))

        XCTAssertNotEqual(send.status.txHash, hashA, "wallet A's payment is shown on wallet B")
        XCTAssertNotEqual(send.status.walletId, "w1", "and nothing of A's is visible on B")
        finishB.value?.resume()
        _ = await taskB.value
    }

    /// P3: wallet A's broadcast fails after signing, with no hash, after the
    /// switch to B and while B's send is in flight. A's failure is recorded for
    /// A and never touches B's status or its busy state.
    func testALateFailureOfAnotherWalletsSendDoesNotOverwriteTheCurrentSend() async throws {
        let finishA = Captured<CheckedContinuation<Void, Never>>()
        let signedA = Captured<Bool>()
        send.broadcastOverride = { _, _, _, onSigned in
            onSigned()
            signedA.value = true
            await withCheckedContinuation { finishA.value = $0 }
            throw Hung()
        }
        let reviewA = try review(wallet: "w1")
        let taskA = Task { @MainActor in await self.send.sendReviewed(reviewA, isCurrent: { true }) }
        await waitUntil { signedA.value == true && !self.activityGuard.blocksWalletChange }
        try store.setActive("w2", now: 5)
        send.dismissStatusIfNot("w2")

        let finishB = Captured<CheckedContinuation<Void, Never>>()
        send.broadcastOverride = { _, _, _, _ in
            await withCheckedContinuation { finishB.value = $0 }
            return "0x" + String(repeating: "bb", count: 32)
        }
        let reviewB = try review(wallet: "w2")
        let taskB = Task { @MainActor in await self.send.sendReviewed(reviewB, isCurrent: { true }) }
        await waitUntil { finishB.value != nil }
        // The status reaches `send.status` through the poller's flow, a hop
        // after the broadcast is entered; wait for it, not a fixed pause.
        await waitUntil { self.send.status.phase == .sending && self.send.status.walletId == "w2" }
        XCTAssertEqual(send.status.phase, .sending, "B's send is in flight")

        finishA.value?.resume()
        _ = await taskA.value
        try await Task.sleep(for: .milliseconds(200))

        XCTAssertEqual(send.status.phase, .sending, "A's failure is not shown on B, and B stays busy")
        XCTAssertEqual(send.status.walletId, "w2")
        XCTAssertNotNil(send.lateFailures["w1"], "recorded for A")
        XCTAssertNil(send.lateFailures["w2"])
        finishB.value?.resume()
        _ = await taskB.value
    }

    /// Two sends from one wallet overlap (the first signed, its broadcast
    /// still running): the first's late failure leaves the second's status.
    func testALateFailureOfAnEarlierSendFromTheSameWalletDoesNotOverwriteTheLaterOne() async throws {
        let finishFirst = Captured<CheckedContinuation<Void, Never>>()
        let signedFirst = Captured<Bool>()
        send.broadcastOverride = { _, _, _, onSigned in
            onSigned()
            signedFirst.value = true
            await withCheckedContinuation { finishFirst.value = $0 }
            throw Hung()
        }
        let first = try review(wallet: "w1")
        let firstTask = Task { @MainActor in await self.send.sendReviewed(first, isCurrent: { true }) }
        await waitUntil { signedFirst.value == true && !self.activityGuard.blocksWalletChange }

        let finishSecond = Captured<CheckedContinuation<Void, Never>>()
        send.broadcastOverride = { _, _, _, _ in
            await withCheckedContinuation { finishSecond.value = $0 }
            return "0x" + String(repeating: "dd", count: 32)
        }
        let second = try review(wallet: "w1")
        let secondTask = Task { @MainActor in await self.send.sendReviewed(second, isCurrent: { true }) }
        await waitUntil { finishSecond.value != nil }
        await waitUntil { self.send.status.phase == .sending }

        finishFirst.value?.resume()
        _ = await firstTask.value
        try await Task.sleep(for: .milliseconds(200))

        XCTAssertEqual(send.status.phase, .sending, "the second send is still the one in flight")
        XCTAssertNotNil(send.lateFailures["w1"])
        finishSecond.value?.resume()
        _ = await secondTask.value
    }

    /// A finished transaction's owner entry is dropped; a running one's kept.
    func testTheOwnerEntryIsDroppedWhenTheTransactionSettles() async throws {
        let hash = "0x" + String(repeating: "ee", count: 32)
        send.broadcastOverride = { _, _, _, onSigned in
            onSigned()
            return hash
        }
        _ = await send.sendReviewed(try review(), isCurrent: { true })
        XCTAssertEqual(send.watchedTransactionCount, 1)

        send.forgetIfSettled(SendStatus(phase: .pending, txHash: hash))
        XCTAssertEqual(send.watchedTransactionCount, 1, "still being watched")
        send.forgetIfSettled(SendStatus(phase: .confirmed, txHash: hash))
        XCTAssertEqual(send.watchedTransactionCount, 0)
    }

    // MARK: - Balance

    /// Sync still holds the previous wallet's reading right after a change.
    func testTheAvailableBalanceIsZeroUntilSyncHoldsTheActiveWallet() throws {
        guard case .loaded(let list, _) = store.loadState() else { return XCTFail() }
        sync.activate(list: list)
        sync.publish(BalanceResponse(address: addressA, capacity: "0x64", capacityCkb: "0", asOfBlock: "0x1"), isCached: false)
        XCTAssertEqual(send.availableShannons, 100)

        try store.setActive("w2", now: 5)

        XCTAssertEqual(send.availableShannons, 0, "A's balance is not B's")
    }

    /// A cached figure is shown but is not live; a verified read is.
    func testTheBalanceIsLiveOnlyAfterAVerifiedReadForTheActiveWallet() throws {
        guard case .loaded(let list, _) = store.loadState() else { return XCTFail() }
        sync.activate(list: list)
        XCTAssertFalse(send.balanceIsLive, "nothing read yet")
        XCTAssertFalse(send.availableIsCached)

        sync.publish(BalanceResponse(address: addressA, capacity: "0x64", capacityCkb: "0", asOfBlock: "0x1"), isCached: true)
        XCTAssertEqual(send.availableShannons, 100, "the last known figure is still there to show")
        XCTAssertTrue(send.availableIsCached)
        XCTAssertFalse(send.balanceIsLive)

        sync.publish(BalanceResponse(address: addressA, capacity: "0x64", capacityCkb: "0", asOfBlock: "0x1"), isCached: false)
        XCTAssertTrue(send.balanceIsLive)
        XCTAssertFalse(send.availableIsCached)

        try store.setActive("w2", now: 5)

        XCTAssertFalse(send.balanceIsLive, "A's live read is not B's")
        XCTAssertFalse(send.availableIsCached)
    }

    // MARK: - Status

    func testAStatusForAnotherWalletIsHidden() {
        let mine = SendStatus(phase: .pending, message: "Waiting", txHash: "0x1", walletId: "w1")

        XCTAssertEqual(SendService.visibleStatus(mine, activeId: "w1"), mine)
        XCTAssertEqual(SendService.visibleStatus(mine, activeId: "w2"), SendStatus())
        let untagged = SendStatus(phase: .sending)
        XCTAssertEqual(SendService.visibleStatus(untagged, activeId: "w2"), untagged)
    }

    // MARK: - Helpers

    private func waitUntil(_ condition: @MainActor () -> Bool) async {
        for _ in 0..<1000 {
            if condition() { return }
            try? await Task.sleep(for: .milliseconds(10))
        }
        XCTFail("the condition never became true within 10 seconds")
    }
}
