@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The DAO path's key handling: the Kotlin key array is zero on every way out,
/// the bundle is never kept, and only a key read that proves the keys
/// unusable reroutes the app.
@MainActor
final class DaoServiceKeyHandlingTests: XCTestCase {
    private var feed: FakeDaoFeed!
    private var keys: FakeKeyLoader!
    private var auth: StubAuthGate!
    private var sync: FakeDaoSyncState!
    private var activeWallet: DaoWalletSnapshot?
    private var service: DaoService!
    private var issued: [KotlinByteArray] = []
    private var unusableSignals = 0

    override func setUp() async throws {
        feed = FakeDaoFeed()
        keys = FakeKeyLoader()
        auth = StubAuthGate()
        sync = FakeDaoSyncState()
        activeWallet = DaoFixtures.wallet()
        issued = []
        unusableSignals = 0
        service = DaoService(
            feed: feed,
            keys: keys,
            auth: auth,
            wallet: { [unowned self] in self.activeWallet },
            network: { .testnet },
            sync: sync,
            background: FakeBackgroundTasks()
        )
        service.onKeyIssued = { [unowned self] key in self.issued.append(key) }
        service.onKeysUnusable = { [unowned self] in self.unusableSignals += 1 }
    }

    override func tearDown() async throws {
        service = nil
        feed = nil
        keys = nil
        auth = nil
        sync = nil
    }

    private func assertAllZero(_ key: KotlinByteArray?, file: StaticString = #filePath, line: UInt = #line) {
        guard let key else { return XCTFail("no key was issued", file: file, line: line) }
        XCTAssertEqual(key.size, 32, file: file, line: line)
        XCTAssertTrue(key.data.allSatisfy { $0 == 0 }, "key bytes survived", file: file, line: line)
    }

    private let deposited = DaoFixtures.position("a1", status: .deposited)

    func testTheKeyIsZeroAfterASuccessfulOperation() async {
        let result = await service.withdraw(deposited)

        XCTAssertEqual(result, .sent(DaoFixtures.txHash))
        XCTAssertTrue(feed.keysSeen.first === issued.first, "the feed signed with the issued array")
        assertAllZero(issued.first)
    }

    func testTheKeyIsZeroAfterTheFeedThrows() async {
        feed.operationResult = .failure(FakeFeedError(message: "Insufficient balance"))

        _ = await service.deposit(amount: 150 * DaoFixtures.ckb)

        XCTAssertEqual(feed.depositCalls.count, 1)
        assertAllZero(issued.first)
        XCTAssertEqual(service.alert?.message, DaoCopy.notEnoughForDeposit)
    }

    func testTheKeyIsZeroAfterTheRecheckRefuses() async {
        feed.conflictAnswers = [.success(nil), .success(DaoConflict.companion.RESERVED_MESSAGE)]

        let result = await service.withdraw(deposited)

        XCTAssertEqual(result, .refused(DaoConflict.companion.RESERVED_MESSAGE))
        XCTAssertTrue(feed.withdrawCalls.isEmpty)
        assertAllZero(issued.first)
    }

    func testTheKeyIsZeroAfterAWalletChangeRefuses() async {
        keys.whileLoading = { [unowned self] in self.sync.activeWalletId = DaoFixtures.otherWalletId }

        _ = await service.deposit(amount: 150 * DaoFixtures.ckb)

        assertAllZero(issued.first)
    }

    func testTheServiceKeepsNoBundleAndNoKeyMaterial() async {
        _ = await service.withdraw(deposited)

        // Every stored property of the service, after an operation: none may
        // hold the bundle, the key hex, the phrase or a key array.
        for child in Mirror(reflecting: service!).children {
            XCTAssertFalse(child.value is PocketNode.WalletKeyBundle, "\(child.label ?? "?") holds a bundle")
            XCTAssertFalse(child.value is KotlinByteArray, "\(child.label ?? "?") holds a key array")
            if let text = child.value as? String {
                XCTAssertFalse(text.contains(DaoFixtures.keyHex), "\(child.label ?? "?") holds the key hex")
                XCTAssertFalse(text.contains("abandon"), "\(child.label ?? "?") holds the phrase")
            }
        }
    }

    func testAKeyReadThatProvesTheKeysUnusableReroutes() async {
        keys.result = .failure(.keyInvalidated)

        let result = await service.withdraw(deposited)

        guard case .failed(let alert) = result else { return XCTFail("expected a failure, got \(result)") }
        XCTAssertEqual(unusableSignals, 1)
        XCTAssertEqual(alert.message, "Could not read this wallet's keys. Restore it from your recovery phrase.")
        XCTAssertTrue(feed.withdrawCalls.isEmpty)
    }

    func testATransientKeyErrorOnlyAlerts() async {
        keys.result = .failure(.authenticationFailed)

        let result = await service.withdraw(deposited)

        guard case .failed(let alert) = result else { return XCTFail("expected a failure, got \(result)") }
        XCTAssertEqual(unusableSignals, 0)
        XCTAssertEqual(alert.message, "Authentication failed: the wallet key was not unlocked.")
        XCTAssertNil(service.claims.inFlight)
    }

    func testAStoredKeyThatIsNotAScalarIsRefused() async {
        keys.result = .success(PocketNode.WalletKeyBundle(privateKeyHex: "zz"))

        let result = await service.withdraw(deposited)

        guard case .failed(let alert) = result else { return XCTFail("expected a failure, got \(result)") }
        XCTAssertEqual(alert.message, DaoCopy.keysUnreadable)
        XCTAssertTrue(issued.isEmpty, "no key array was ever made")
    }
}
