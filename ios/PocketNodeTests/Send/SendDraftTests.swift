@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The Send form survives the app lock: what is kept, when it comes back, and
/// every way it is forgotten.
@MainActor
final class SendDraftTests: XCTestCase {

    private var service: FakeSendService!
    private var store: SendDraftStore!
    /// Held so a store owner is not released between the calls of one test.
    private var owner: NSObject!

    override func setUp() async throws {
        service = FakeSendService()
        store = SendDraftStore()
        owner = NSObject()
    }

    override func tearDown() async throws {
        service = nil
        store = nil
        owner = nil
    }

    private func makeModel(locale: AmountLocaleStore = .enUS) -> SendViewModel {
        SendViewModel(service: service, amountLocale: locale, drafts: store)
    }

    /// The store seen the way a view model sees it.
    private func stored() -> SendDraftStore.Draft? {
        store.restore(owner: owner, walletId: "test-wallet", network: .testnet)
    }

    private func save(_ recipient: String = "r", _ amount: String = "1", wallet: String = "A") {
        store.restore(owner: owner, walletId: nil, network: .testnet)
        store.save(
            owner: owner, epoch: store.generation, walletId: wallet, network: .testnet, recipient: recipient,
            amount: amount, locale: .enUS, prefillSource: nil
        )
    }

    // MARK: - Store

    func testTheStoreRoundTripsTheTypedFields() {
        save(SendFixtures.testnetAddress, "12.5")

        let draft = store.restore(owner: owner, walletId: "A", network: .testnet)

        XCTAssertEqual(draft?.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(draft?.amount, "12.5")
    }

    func testARestoreNeedsTheSameWalletAndTheSameNetwork() {
        save()
        XCTAssertNil(store.restore(owner: owner, walletId: "B", network: .testnet))

        save()
        XCTAssertNil(store.restore(owner: owner, walletId: "A", network: .mainnet))
        XCTAssertNil(store.restore(owner: owner, walletId: "A", network: .testnet), "a mismatch drops the draft for good")
    }

    /// A wallet id that is not known yet says nothing against the draft.
    func testARestoreWithNoWalletIdYetKeepsTheDraft() {
        save()

        XCTAssertNil(store.restore(owner: owner, walletId: nil, network: .testnet))
        XCTAssertNotNil(store.restore(owner: owner, walletId: "A", network: .testnet))
    }

    func testAnEmptyFormIsNotKept() {
        save()
        save("", "")

        XCTAssertNil(store.restore(owner: owner, walletId: "A", network: .testnet))
    }

    // MARK: - View model

    func testANewViewModelRestoresWhatTheLastOneHeld() {
        let first = makeModel()
        first.updateRecipient(SendFixtures.testnetAddress)
        first.updateAmount("100")

        let second = makeModel()

        XCTAssertEqual(second.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(second.amount, "100")
        XCTAssertTrue(second.canSubmit)
        XCTAssertTrue(second.didRestoreDraft)
        XCTAssertFalse(first.didRestoreDraft)
    }

    func testADraftForAnotherWalletIsNotRestored() {
        let first = makeModel()
        first.updateRecipient(SendFixtures.testnetAddress)
        first.updateAmount("100")

        service.walletId = "other-wallet"
        let second = makeModel()

        XCTAssertEqual(second.recipient, "")
        XCTAssertEqual(second.amount, "")
    }

    func testADraftForAnotherNetworkIsNotRestored() {
        let first = makeModel()
        first.updateRecipient(SendFixtures.testnetAddress)
        first.updateAmount("100")

        service.network = NetworkType.mainnet
        let second = makeModel()

        XCTAssertEqual(second.recipient, "")
        XCTAssertEqual(second.amount, "")
    }

    /// The lock drops an open review. The rebuilt form has the two fields and
    /// no review, and Confirm reaches nothing until a new Review is made.
    func testAnOpenReviewIsDroppedByTheLockAndNothingCanBeConfirmed() async {
        let first = makeModel()
        first.updateRecipient(SendFixtures.testnetAddress)
        first.updateAmount("100")
        await first.submit()
        XCTAssertNotNil(first.review, "the review was open when the app locked")

        let second = makeModel()

        XCTAssertNil(second.review)
        XCTAssertFalse(second.canConfirm)
        XCTAssertEqual(second.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(second.amount, "100")
        await second.confirm()
        XCTAssertTrue(service.sendCalls.isEmpty, "nothing is signed from a review that did not survive")

        await second.submit()
        XCTAssertNotNil(second.review, "Review again rebuilds it from the restored fields")
        XCTAssertEqual(service.previewCalls.count, 2)
    }

    func testARestoredDraftTooLargeForTheBalanceShowsTheNormalMessageAndKeepsItsFields() async {
        let first = makeModel()
        first.updateRecipient(SendFixtures.testnetAddress)
        first.updateAmount("5000")
        service.availableShannons = 10 * SendFixtures.ckb

        let second = makeModel()
        await second.submit()

        XCTAssertEqual(second.alert?.message, SendCopy.insufficientBalance)
        XCTAssertEqual(second.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(second.amount, "5000")
    }

    func testAPrefillReplacesTheStoredDraft() {
        let first = makeModel()
        first.updateRecipient("older-recipient")
        first.updateAmount("100")

        let second = makeModel()
        second.applyPrefill(SendFixtures.testnetAddress)

        XCTAssertEqual(second.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(second.amount, "")
        let third = makeModel()
        XCTAssertEqual(third.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(third.amount, "")
    }

    /// What `SendRoute` does when it builds the screen, so a test can drive the
    /// route's decision without a view.
    private func routeBuild(prefill: String?) -> SendViewModel {
        let model = makeModel()
        if let prefill, model.shouldApplyPrefill(prefill) { model.applyPrefill(prefill) }
        return model
    }

    /// A send started from a contact: after a lock the rebuilt form restored
    /// the typed amount for the same recipient, and the route must not apply
    /// its prefill over it.
    func testASendStartedFromAContactKeepsItsAmountAcrossALock() throws {
        let first = routeBuild(prefill: SendFixtures.testnetAddress)
        first.updateAmount("12.5")

        let second = routeBuild(prefill: SendFixtures.testnetAddress)

        XCTAssertEqual(second.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(second.amount, "12.5")

        let root = try String(contentsOf: SourceFiles.app("Navigation/RootView.swift"), encoding: .utf8)
        XCTAssertTrue(
            root.contains("if let prefill, model.shouldApplyPrefill(prefill) { model.applyPrefill(prefill) }"),
            "SendRoute decides its prefill the way routeBuild does"
        )
    }

    /// A contact's send replaces any other draft that was kept: it never shows
    /// someone else's recipient or amount under the contact's name.
    func testAContactPrefillReplacesADraftForAnotherRecipient() {
        let first = makeModel()
        first.updateRecipient(SendFixtures.mainnetAddress)
        first.updateAmount("100")

        let second = routeBuild(prefill: SendFixtures.testnetAddress)

        XCTAssertEqual(second.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(second.amount, "")
    }

    /// A send started from a contact whose recipient the user then edited:
    /// after a lock the same route is rebuilt with the same prefill, and the
    /// edited form must come back, not the contact with an empty amount.
    func testAnEditedRecipientOnAContactRouteSurvivesALock() {
        let first = routeBuild(prefill: SendFixtures.testnetAddress)
        first.updateRecipient(SendFixtures.mainnetAddress)
        first.updateAmount("12.5")

        let second = routeBuild(prefill: SendFixtures.testnetAddress)

        XCTAssertEqual(second.recipient, SendFixtures.mainnetAddress)
        XCTAssertEqual(second.amount, "12.5")
    }

    /// The same address from a plain Send's leftover draft is a fresh route
    /// for that contact: the contact wins.
    func testAContactSendAfterAPlainSendsDraftReplacesIt() {
        let first = makeModel()
        first.updateRecipient(SendFixtures.testnetAddress)
        first.updateAmount("100")

        let second = routeBuild(prefill: SendFixtures.testnetAddress)

        XCTAssertEqual(second.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(second.amount, "")
    }

    // MARK: - A send in flight

    /// The interleaving the review found: Confirm is awaiting its broadcast,
    /// the app locks and unlocks, the screen is rebuilt. The form that comes
    /// back must be empty, not the payment that is already on its way.
    func testAFormRebuiltWhileASendIsInFlightComesUpEmpty() async {
        let old = makeModel()
        old.updateRecipient(SendFixtures.testnetAddress)
        old.updateAmount("100")
        await old.submit()
        var rebuilt: SendViewModel?
        service.onSend = { [unowned self] in rebuilt = self.makeModel() }

        await old.confirm()

        XCTAssertEqual(service.sendCalls.count, 1)
        XCTAssertEqual(rebuilt?.recipient, "")
        XCTAssertEqual(rebuilt?.amount, "")
        XCTAssertFalse(rebuilt?.canSubmit ?? true)
        XCTAssertEqual(makeModel().recipient, "", "an accepted send leaves nothing behind")
    }

    /// The same interleaving, but the send then fails. The form that was
    /// rebuilt during the send stays empty and nothing is written for it: a
    /// send was confirmed, and an empty form is the safe side (known limit).
    func testAFailedSendThatStraddledALockLeavesTheFormEmpty() async {
        let old = makeModel()
        old.updateRecipient(SendFixtures.testnetAddress)
        old.updateAmount("100")
        await old.submit()
        var rebuilt: SendViewModel?
        service.onSend = { [unowned self] in rebuilt = self.makeModel() }
        service.sendResult = .failure(SendError(message: "node said no"))

        await old.confirm()

        XCTAssertEqual(rebuilt?.recipient, "")
        XCTAssertEqual(makeModel().recipient, "")
        XCTAssertEqual(makeModel().amount, "")
    }

    func testACancelledAuthenticationGivesTheDraftBack() async {
        let model = makeModel()
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")
        await model.submit()
        service.sendResult = .failure(SendError.cancelled)

        await model.confirm()

        XCTAssertEqual(makeModel().amount, "100")
    }

    /// An earlier transaction is still watched (its status holds a hash). A
    /// cancelled Face ID on the next send is decided by this call's own
    /// result, not by that shared status, so the form is kept.
    func testACancelledAuthWhileAnEarlierTransactionIsWatchedKeepsTheDraft() async {
        let first = makeModel()
        first.updateRecipient(SendFixtures.testnetAddress)
        first.updateAmount("100")
        await first.submit()
        service.status = SendStatus(phase: .pending, txHash: SendFixtures.txHash, walletId: "test-wallet")
        service.sendResult = .failure(SendError.cancelled)

        await first.confirm()

        XCTAssertEqual(first.amount, "100")
        let afterLock = makeModel()
        XCTAssertEqual(afterLock.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(afterLock.amount, "100")
    }

    /// The user leaves Send (an explicit exit) while the broadcast is still
    /// going and it then fails before a hash. No other form is built: the
    /// confirming one is still the owner, and the exit must still hold.
    func testAnExitDuringASendThatThenFailsDoesNotBringTheDraftBack() async {
        let old = makeModel()
        old.updateRecipient(SendFixtures.testnetAddress)
        old.updateAmount("100")
        await old.submit()
        service.onSend = { [unowned self] in self.store.screenDisappeared(sessionGated: false) }
        service.sendResult = .failure(SendError(message: "node said no"))

        await old.confirm()

        XCTAssertEqual(makeModel().recipient, "")
        XCTAssertEqual(makeModel().amount, "")
    }

    /// The same after the exit: a contact's send opens with the contact, not
    /// with the payment that was abandoned.
    func testAContactSendAfterAnExitDuringAFailedSendShowsTheContact() async {
        let old = makeModel()
        old.updateRecipient(SendFixtures.mainnetAddress)
        old.updateAmount("100")
        await old.submit()
        service.onSend = { [unowned self] in self.store.screenDisappeared(sessionGated: false) }
        service.sendResult = .failure(SendError(message: "node said no"))
        await old.confirm()

        let contact = routeBuild(prefill: SendFixtures.testnetAddress)

        XCTAssertEqual(contact.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(contact.amount, "")
    }

    /// The wallet changes while the send is in flight, then the send fails.
    /// Nothing is rebuilt in between.
    func testAWalletChangeDuringASendThatThenFailsDoesNotBringTheDraftBack() async {
        let old = makeModel()
        old.updateRecipient(SendFixtures.testnetAddress)
        old.updateAmount("100")
        await old.submit()
        service.onSend = { [unowned self] in self.store.clear() }
        service.sendResult = .failure(SendError(message: "changed while sending"))

        await old.confirm()

        XCTAssertEqual(makeModel().recipient, "")
        XCTAssertEqual(makeModel().amount, "")
    }

    /// Wallet A's send is signed, the user switches to B, and the broadcast
    /// fails afterwards. A's recipient and amount never show under B, and
    /// never under A again either.
    func testAWalletSwitchDuringTheBroadcastNeverLeaksTheFormIntoTheNewWallet() async {
        let old = makeModel()
        old.updateRecipient(SendFixtures.testnetAddress)
        old.updateAmount("100")
        await old.submit()
        service.onSend = { [unowned self] in
            self.store.clear()
            self.service.walletId = "wallet-B"
        }
        service.sendResult = .failure(SendError(message: "changed while sending"))

        await old.confirm()

        let underB = makeModel()
        XCTAssertEqual(underB.recipient, "")
        XCTAssertEqual(underB.amount, "")
        service.walletId = "test-wallet"
        XCTAssertEqual(makeModel().recipient, "", "nor does it come back under the first wallet")
    }

    /// Every write is keyed to the wallet the form was built for, whatever the
    /// service says later.
    func testAFormWritesUnderTheWalletItWasBuiltFor() {
        let model = makeModel()
        service.walletId = "wallet-B"

        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")

        let draft = store.restore(owner: owner, walletId: "test-wallet", network: .testnet)
        XCTAssertEqual(draft?.walletId, "test-wallet", "the draft is the wallet the form was built for's")
        XCTAssertEqual(draft?.recipient, SendFixtures.testnetAddress)
    }

    /// After any forgetting a form is read-only for good.
    func testAFormIsReadOnlyAfterAnyClear() {
        let model = makeModel()
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100")

        store.clear()
        model.updateRecipient(SendFixtures.mainnetAddress)
        model.updateAmount("200")

        XCTAssertEqual(makeModel().recipient, "")
        XCTAssertEqual(makeModel().amount, "")
    }

    /// A write from the live form while its own payment is being broadcast
    /// (here a region change re-rendering the amount) must not put the sent
    /// payment back, or a lock after the send would offer it again.
    func testASaveDuringTheBroadcastDoesNotResurrectTheSentPayment() async {
        let locale = AmountLocaleStore.fixed("en_US")
        let model = makeModel(locale: locale)
        model.updateRecipient(SendFixtures.testnetAddress)
        model.updateAmount("100.5")
        await model.submit()
        service.onSend = { locale.update(to: Locale(identifier: "de_DE")) }

        await model.confirm()

        let afterLock = makeModel(locale: .fixed("de_DE"))
        XCTAssertEqual(afterLock.recipient, "")
        XCTAssertEqual(afterLock.amount, "")
        XCTAssertFalse(afterLock.canSubmit)
    }

    // MARK: - Owner

    /// A view model that was replaced (kept alive by its confirm or its
    /// locale listener) cannot overwrite or clear what the live form keeps.
    func testAReplacedViewModelCannotTouchTheNewOnesDraft() {
        let old = makeModel()
        old.updateRecipient("old-recipient")
        old.updateAmount("1")

        let live = makeModel()
        live.updateRecipient(SendFixtures.testnetAddress)
        live.updateAmount("100")

        old.updateRecipient("stale")
        old.updateAmount("2")

        let next = makeModel()
        XCTAssertEqual(next.recipient, SendFixtures.testnetAddress)
        XCTAssertEqual(next.amount, "100")
    }

    func testAReplacedViewModelCannotTakeTheDraftOut() async {
        let old = makeModel()
        old.updateRecipient(SendFixtures.testnetAddress)
        old.updateAmount("100")
        await old.submit()
        let live = makeModel()

        await old.confirm()

        XCTAssertEqual(live.amount, "100")
        let next = makeModel()
        XCTAssertEqual(next.amount, "100", "the live form's draft was not taken by the replaced one")
    }

    func testALocaleChangeOnAReplacedViewModelDoesNotRewriteTheDraft() {
        let locale = AmountLocaleStore.fixed("en_US")
        let old = makeModel(locale: locale)
        old.updateRecipient(SendFixtures.testnetAddress)
        old.updateAmount("1.5")
        let live = makeModel(locale: locale)
        live.updateAmount("7.5")

        locale.update(to: Locale(identifier: "de_DE"))

        XCTAssertEqual(live.amount, "7,5")
        XCTAssertEqual(makeModel(locale: .fixed("de_DE")).amount, "7,5", "the replaced form's 1,5 did not overwrite it")
    }

    // MARK: - Locale

    func testADraftKeptUnderOneRegionReadsTheSameAmountUnderAnother() {
        let first = makeModel(locale: .fixed("en_US"))
        first.updateRecipient(SendFixtures.testnetAddress)
        first.updateAmount("12.5")

        let second = makeModel(locale: .fixed("de_DE"))

        XCTAssertEqual(second.amount, "12,5")
        XCTAssertEqual(second.amountShannons, 1_250_000_000)
    }

    // MARK: - Clearing

    func testLeavingTheScreenClearsTheDraftButALockDoesNot() {
        save()

        store.screenDisappeared(sessionGated: true)
        XCTAssertNotNil(store.restore(owner: owner, walletId: "A", network: .testnet), "the lock tears the screen down and must keep the form")

        store.screenDisappeared(sessionGated: false)
        XCTAssertNil(store.restore(owner: owner, walletId: "A", network: .testnet), "back, close and a finished send forget it")
    }

    /// The root's wiring, pinned: the exit signal is the screen disappearing
    /// while the session is not gated. The lock sets the gate synchronously
    /// before the shell is torn down, so it never reads as an exit.
    func testTheRouteReadsTheExitFromTheGateAtDisappear() throws {
        let root = try String(contentsOf: SourceFiles.app("Navigation/RootView.swift"), encoding: .utf8)
        XCTAssertTrue(root.contains("container.sendDrafts.screenDisappeared(sessionGated: container.auth.isGated)"))
        XCTAssertTrue(root.contains("clearSendDraft: { container.sendDrafts.clear() }"))
    }

    func testAWalletChangeClearsTheDraft() async {
        save()
        let routine = WalletChangeRoutine(
            resetPath: {}, dismissSendStatus: { _ in }, clearDaoDraft: {},
            clearSendDraft: { [store] in store?.clear() },
            rebuildHome: {}, reroute: {}
        )

        await routine.run(activeId: "B")

        XCTAssertNil(store.restore(owner: owner, walletId: "A", network: .testnet))
    }

    /// Forgot PIN's erase ends in the routing reset, and it forgets the draft.
    func testTheRoutingResetThatFollowsAnEraseClearsTheDraft() throws {
        let root = try String(contentsOf: SourceFiles.app("Navigation/RootView.swift"), encoding: .utf8)
        let start = try XCTUnwrap(root.range(of: "private func relaunchRouting()"))
        let end = try XCTUnwrap(root.range(of: "// MARK: - Wallet change", range: start.upperBound..<root.endIndex))
        XCTAssertTrue(root[start.lowerBound..<end.lowerBound].contains("container.sendDrafts.clear()"))
    }

    // MARK: - Memory only

    /// The store has no way to reach a disk, a defaults domain, the Keychain
    /// or a log.
    func testTheDraftStoreHasNoPersistenceOrLoggingDependency() throws {
        let text = try String(contentsOf: SourceFiles.app("Screens/Send/SendDraftStore.swift"), encoding: .utf8)
        let code = text.split(separator: "\n").filter { !$0.trimmingCharacters(in: .whitespaces).hasPrefix("//") }
            .joined(separator: "\n")
        for forbidden in [
            "UserDefaults", "Keychain", "FileManager", "NSLog", "print(", "Logger", "os_log", "write(", "Codable",
            "Encodable", "SecItem", "WalletPreferences", "Database", "@AppStorage", "SceneStorage",
        ] {
            XCTAssertFalse(code.contains(forbidden), "SendDraftStore must stay memory only: \(forbidden)")
        }
        let imports = code.split(separator: "\n").filter { $0.hasPrefix("import ") || $0.hasPrefix("@preconcurrency import ") }
        XCTAssertEqual(imports.map(String.init), ["@preconcurrency import PocketNodeCore"])
    }
}
