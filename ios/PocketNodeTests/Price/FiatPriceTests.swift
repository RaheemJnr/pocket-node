@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// Answers each request only when the test lets it, so the switch can be
/// moved while one is in flight. Requests are numbered in the order made.
private final class HeldPriceHttp: NSObject, PriceHttp, @unchecked Sendable {
    private let lock = NSLock()
    private var gates: [DispatchSemaphore] = []
    private var bodies: [String] = []

    var count: Int { lock.withLock { gates.count } }

    func get(url: String) throws -> String {
        let (index, gate) = lock.withLock {
            let gate = DispatchSemaphore(value: 0)
            gates.append(gate)
            bodies.append("")
            return (gates.count - 1, gate)
        }
        guard gate.wait(timeout: .now() + 10) == .success else { throw URLError(.timedOut) }
        return lock.withLock { bodies[index] }
    }

    func answer(_ index: Int, usd: Double) {
        lock.withLock {
            bodies[index] = #"{"nervos-network":{"usd":\#(usd)}}"#
            gates[index].signal()
        }
    }
}

/// A `URLProtocol` that answers from the test, so the real session code runs
/// with no network. `.invalid` hosts, so a miss could reach nothing.
private final class StubPriceProtocol: URLProtocol, @unchecked Sendable {
    nonisolated(unsafe) static var redirects = false
    nonisolated(unsafe) static var body = Data()
    nonisolated(unsafe) static var hosts: [String] = []

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        let url = request.url!
        Self.hosts.append(url.host ?? "")
        if Self.redirects && url.host == "price.invalid" {
            let response = HTTPURLResponse(
                url: url, statusCode: 302, httpVersion: "HTTP/1.1",
                headerFields: ["Location": "https://elsewhere.invalid/"]
            )!
            client?.urlProtocol(self, wasRedirectedTo: URLRequest(url: URL(string: "https://elsewhere.invalid/")!), redirectResponse: response)
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        } else {
            let response = HTTPURLResponse(url: url, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: nil)!
            client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
            client?.urlProtocol(self, didLoad: Self.body)
        }
        client?.urlProtocolDidFinishLoading(self)
    }
}

/// A `PriceHttp` with canned answers. Called by the shared service on a
/// background thread.
private final class FakePriceHttp: NSObject, PriceHttp, @unchecked Sendable {
    private let lock = NSLock()
    private var storedBody: String?
    private var storedURLs: [String] = []

    /// What every request answers; nil fails the request.
    var body: String? {
        get { lock.withLock { storedBody } }
        set { lock.withLock { storedBody = newValue } }
    }

    var urls: [String] { lock.withLock { storedURLs } }

    func get(url: String) throws -> String {
        let answer = lock.withLock {
            storedURLs.append(url)
            return storedBody
        }
        guard let answer else { throw URLError(.notConnectedToInternet) }
        return answer
    }
}

/// The iPhone fiat line: the real shared `PriceService` over a fake HTTP call.
@MainActor
final class FiatPriceTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.fiat.prefs"

    private var defaults: UserDefaults!
    private var preferences: UserDefaultsPreferences!
    private var cache: UserDefaultsPriceCache!
    private var http: FakePriceHttp!
    private var network: NetworkType = .mainnet
    private var now: Int64 = 1_000_000

    /// 100,000 CKB.
    private let shannons: Int64 = 10_000_000_000_000
    private let coinGecko = #"{"nervos-network":{"usd":0.005}}"#

    override func setUp() async throws {
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        preferences = UserDefaultsPreferences(defaults: defaults)
        cache = UserDefaultsPriceCache(defaults: defaults)
        http = FakePriceHttp()
        network = .mainnet
        now = 1_000_000
    }

    override func tearDown() async throws {
        defaults.removePersistentDomain(forName: suiteName)
        defaults = nil
        preferences = nil
        cache = nil
        http = nil
    }

    private func makeModel() -> FiatPriceModel {
        AppContainer.makeFiatPriceModel(
            preferences: preferences,
            http: http,
            cache: cache,
            network: { [unowned self] in network },
            nowMs: { [unowned self] in now }
        )
    }

    private func line(_ model: FiatPriceModel) -> String? {
        model.line(shannons: shannons, hasBalance: true, locale: .enUS)
    }

    func testTheSwitchIsOnByDefaultAndIsRemembered() {
        XCTAssertTrue(preferences.isPriceServiceEnabled())

        preferences.setPriceServiceEnabled(enabled: false)

        XCTAssertFalse(UserDefaultsPreferences(defaults: defaults).isPriceServiceEnabled())
        XCTAssertNotNil(defaults.object(forKey: "network_service_price_enabled"))
    }

    func testTheCacheKeepsThePriceAndItsTime() throws {
        XCTAssertNil(cache.read())

        cache.write(price: 0.005, fetchedAtMs: 42)

        let stored = try XCTUnwrap(cache.read())
        XCTAssertEqual(stored.price, 0.005)
        XCTAssertEqual(stored.fetchedAtMs, 42)
    }

    func testATestLaunchNeverReachesAProvider() throws {
        // The unit test host and every screen test's launch environment.
        for environment in [
            ["XCTestConfigurationFilePath": "/tmp/tests"],
            ["POCKETNODE_UITEST_OFFLINE": "1"],
            ["POCKETNODE_NETWORK": "testnet"],
            ["POCKETNODE_SKIP_ONBOARDING": "1"],
        ] {
            XCTAssertTrue(AppContainer.priceHttp(environment: environment) is TestLaunchPrice.Http)
            XCTAssertTrue(AppContainer.priceCache(environment: environment) is TestLaunchPrice.Cache)
        }
        XCTAssertTrue(AppContainer.priceHttp() is TestLaunchPrice.Http)
    }

    func testANormalLaunchAsksTheRealProviders() {
        let environment = ["HOME": "/var/mobile"]

        XCTAssertTrue(AppContainer.priceHttp(environment: environment) is URLSessionPriceHttp)
        XCTAssertTrue(AppContainer.priceCache(environment: environment) is UserDefaultsPriceCache)
    }

    func testTheRequestHeadersNameNoDeviceAndPretendToBeNoBrowser() {
        let headers = URLSessionPriceHttp.configuration().httpAdditionalHeaders as? [String: String]

        XCTAssertEqual(headers, ["User-Agent": "CFNetwork", "Accept-Language": "en"])
    }

    func testALivePriceIsShown() async {
        http.body = coinGecko
        let model = makeModel()
        XCTAssertEqual(line(model), "≈ - USD")

        await model.refreshIfStale()

        XCTAssertEqual(line(model), "≈ $500.00 USD")
        XCTAssertEqual(http.urls, [PricePolicy.shared.COINGECKO_URL])
    }

    func testARecentCachedPriceIsShownWhenBothProvidersFail() async {
        // The shared service reads the real clock, so the model has to as well.
        now = Int64(Date().timeIntervalSince1970 * 1000)
        cache.write(price: 0.002, fetchedAtMs: now - 3_600_000)
        let model = makeModel()

        await model.refreshIfStale()

        XCTAssertEqual(line(model), "≈ $200.00 USD")
        XCTAssertEqual(http.urls, [PricePolicy.shared.COINGECKO_URL, PricePolicy.shared.BINANCE_URL])
    }

    func testWithNoPriceAtAllTheDashIsShown() async {
        let model = makeModel()

        await model.refreshIfStale()

        XCTAssertEqual(line(model), "≈ - USD")
        XCTAssertEqual(http.urls.count, 2)
    }

    func testSwitchedOffThereIsNoLineAndNoRequest() async {
        preferences.setPriceServiceEnabled(enabled: false)
        http.body = coinGecko
        let model = makeModel()

        await model.refreshIfStale()

        XCTAssertNil(line(model))
        XCTAssertEqual(http.urls, [])
    }

    func testTurningTheSwitchOffClearsTheLineAndOnFetchesAtOnce() async {
        http.body = coinGecko
        let model = makeModel()
        await model.refreshIfStale()

        XCTAssertNil(model.setEnabled(false))

        XCTAssertNil(line(model))
        XCTAssertNil(model.price)
        XCTAssertEqual(http.urls.count, 1)

        await model.setEnabled(true)?.value

        XCTAssertEqual(line(model), "≈ $500.00 USD")
        XCTAssertEqual(http.urls.count, 2)
    }

    private func makeModel(http: any PriceHttp) -> FiatPriceModel {
        AppContainer.makeFiatPriceModel(
            preferences: preferences, http: http, cache: cache,
            network: { .mainnet }, nowMs: { [unowned self] in now }
        )
    }

    private func waitForRequests(_ count: Int, _ http: HeldPriceHttp) async throws {
        for _ in 0..<1000 where http.count < count { try await Task.sleep(for: .milliseconds(5)) }
        XCTAssertEqual(http.count, count)
    }

    /// An answer asked for before the switch moved is not the new one's.
    func testAnAnswerAskedForBeforeTheSwitchMovedIsDropped() async throws {
        let http = HeldPriceHttp()
        let model = makeModel(http: http)
        let first = Task { await model.refreshIfStale() }
        try await waitForRequests(1, http)

        model.setEnabled(false)
        let second = try XCTUnwrap(model.setEnabled(true))
        try await waitForRequests(2, http)
        http.answer(0, usd: 0.009)
        await first.value

        XCTAssertNil(model.price)
        http.answer(1, usd: 0.005)
        await second.value
        XCTAssertEqual(model.price, 0.005)
    }

    func testSwitchedOffDuringARequestNothingIsShownOrSaved() async throws {
        let http = HeldPriceHttp()
        let model = makeModel(http: http)
        let first = Task { await model.refreshIfStale() }
        try await waitForRequests(1, http)

        model.setEnabled(false)
        http.answer(0, usd: 0.005)
        await first.value

        XCTAssertNil(model.price)
        XCTAssertNil(cache.read())
    }

    func testTwoCallersShareOneRequest() async throws {
        let http = HeldPriceHttp()
        let model = makeModel(http: http)
        let first = Task { await model.refreshIfStale() }
        try await waitForRequests(1, http)
        let second = Task { await model.refreshIfStale() }
        for _ in 0..<20 { await Task.yield() }

        XCTAssertEqual(http.count, 1)
        http.answer(0, usd: 0.005)
        await first.value
        await second.value
        XCTAssertEqual(http.count, 1)
        XCTAssertEqual(model.price, 0.005)
    }

    func testALivePriceInMemoryExpiresWithTheSharedCacheAge() async {
        http.body = coinGecko
        let model = makeModel()
        await model.refreshIfStale()
        http.body = nil
        // The service's own cache must not answer either.
        defaults.removeObject(forKey: "ckb_usd_price_fetched_at")

        now += PricePolicy.shared.MAX_CACHE_AGE_MS
        await model.refreshIfStale()
        XCTAssertEqual(line(model), "≈ $500.00 USD")

        now += 1
        await model.refreshIfStale()
        XCTAssertEqual(line(model), "≈ - USD")
    }

    /// Back after more than a day: the old price is gone before the new one
    /// has arrived.
    func testAnExpiredPriceIsNotShownWhileTheNextFetchRuns() async throws {
        let http = HeldPriceHttp()
        let model = makeModel(http: http)
        let first = Task { await model.refreshIfStale() }
        try await waitForRequests(1, http)
        http.answer(0, usd: 0.005)
        await first.value

        now += PricePolicy.shared.MAX_CACHE_AGE_MS + 1
        XCTAssertEqual(line(model), "≈ - USD", "before any refresh")

        let second = Task { await model.refreshIfStale() }
        try await waitForRequests(2, http)
        XCTAssertNil(model.price)
        XCTAssertEqual(line(model), "≈ - USD")

        http.answer(1, usd: 0.006)
        await second.value
        XCTAssertEqual(line(model), "≈ $600.00 USD")
    }

    func testACachedPriceAgesFromItsOwnFetchTime() async {
        let real = Int64(Date().timeIntervalSince1970 * 1000)
        cache.write(price: 0.002, fetchedAtMs: real - PricePolicy.shared.MAX_CACHE_AGE_MS + 60_000)
        now = real
        let model = makeModel()
        await model.refreshIfStale()
        XCTAssertEqual(line(model), "≈ $200.00 USD")
        defaults.removeObject(forKey: "ckb_usd_price_fetched_at")

        now += 120_000
        await model.refreshIfStale()

        XCTAssertEqual(line(model), "≈ - USD")
    }

    // MARK: - The real request code

    private func stubbedHttp(redirects: Bool, body: Data) -> URLSessionPriceHttp {
        StubPriceProtocol.redirects = redirects
        StubPriceProtocol.body = body
        StubPriceProtocol.hosts = []
        let configuration = URLSessionPriceHttp.configuration()
        configuration.protocolClasses = [StubPriceProtocol.self]
        return URLSessionPriceHttp(configuration: configuration)
    }

    /// `get` blocks, so never on the main actor.
    private func fetch(_ http: URLSessionPriceHttp) async -> Result<String, Error> {
        await Task.detached { Result { try http.get(url: "https://price.invalid/") } }.value
    }

    func testARedirectIsNotFollowed() async {
        let http = stubbedHttp(redirects: true, body: Data("followed".utf8))

        let result = await fetch(http)

        XCTAssertEqual(StubPriceProtocol.hosts, ["price.invalid"])
        XCTAssertNotEqual(try? result.get(), "followed")
    }

    func testAnOversizedAnswerFails() async {
        let limit = URLSessionPriceHttp.maxResponseBytes
        let atLimit = await fetch(stubbedHttp(redirects: false, body: Data(repeating: 0x61, count: limit)))
        XCTAssertEqual(try? atLimit.get().count, limit)

        let over = await fetch(stubbedHttp(redirects: false, body: Data(repeating: 0x61, count: limit + 1)))
        XCTAssertThrowsError(try over.get())
    }

    func testTestnetHidesTheLineAndAsksNobody() async {
        network = .testnet
        http.body = coinGecko
        let model = makeModel()

        await model.refreshIfStale()

        XCTAssertNil(line(model))
        XCTAssertEqual(http.urls, [])
    }

    /// The node runs on mainnet while testnet is saved, as after a launch that
    /// could not read the saved choice.
    func testTheLineFollowsTheRunningNetworkNotTheSavedOne() async {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.fiat-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: directory) }
        preferences.setSelectedNetwork(network: .mainnet)
        let (_, sync) = AppContainer.makeNodeStack(
            preferences: preferences, api: UniffiLightClientApi(), databaseDirectory: directory
        )
        preferences.setSelectedNetwork(network: .testnet)
        http.body = coinGecko
        let model = AppContainer.makeFiatPriceModel(sync: sync, preferences: preferences, http: http, cache: cache)

        await model.refreshIfStale()

        XCTAssertEqual(line(model), "≈ $500.00 USD")
        await sync.shutdown()
    }

    func testAPriceIsNotAskedForAgainWithinAMinute() async {
        http.body = coinGecko
        let model = makeModel()
        await model.refreshIfStale()

        now += PricePolicy.shared.STALENESS_THRESHOLD_MS - 1
        await model.refreshIfStale()
        XCTAssertEqual(http.urls.count, 1)

        now += 1
        await model.refreshIfStale()
        XCTAssertEqual(http.urls.count, 2)
    }

    func testTheValueIsFormattedForTheDevicesLocale() async {
        http.body = coinGecko
        let model = makeModel()
        await model.refreshIfStale()
        let spanish = AmountLocale.from(Locale(identifier: "es_ES"))

        XCTAssertEqual(
            model.line(shannons: shannons * 10, hasBalance: true, locale: spanish),
            "≈ $5.000,00 USD"
        )
    }

    func testNoFiatValueWithoutABalanceOnScreen() async throws {
        http.body = coinGecko
        let model = makeModel()
        await model.refreshIfStale()
        let sync = FakeSyncStatusProvider(balance: BalanceStatus(shannons: shannons, isCached: false, hasValue: false))
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.fiat-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: directory) }
        let home = HomeViewModel(
            walletStore: WalletStore(directory: directory),
            preferences: preferences,
            amountLocale: .enUS,
            sync: sync,
            fiatPrice: model
        )

        XCTAssertNil(home.fiatLine)

        sync.balance.hasValue = true

        XCTAssertEqual(home.fiatLine, "≈ $500.00 USD")
    }
}
