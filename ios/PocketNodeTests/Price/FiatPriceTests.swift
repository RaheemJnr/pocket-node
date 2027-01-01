@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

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

        XCTAssertEqual(headers, ["User-Agent": "PocketNode", "Accept-Language": "en"])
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
        cache.write(price: 0.002, fetchedAtMs: Int64(Date().timeIntervalSince1970 * 1000) - 3_600_000)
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

    func testTestnetHidesTheLineAndAsksNobody() async {
        network = .testnet
        http.body = coinGecko
        let model = makeModel()

        await model.refreshIfStale()

        XCTAssertNil(line(model))
        XCTAssertEqual(http.urls, [])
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
