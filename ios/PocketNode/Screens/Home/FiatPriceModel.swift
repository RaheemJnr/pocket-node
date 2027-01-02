import Foundation
@preconcurrency import PocketNodeCore

/// The price behind the fiat line under Home's balance. One per launch, shared
/// by Home and the Settings switch, so turning the switch off clears the line
/// at once. The fetch rules are Android's (`HomeViewModel.kt`) and the shared
/// `PricePolicy`: mainnet only, every five minutes while Home is visible, and
/// on coming back if the price is older than a minute.
@MainActor
@Observable
final class FiatPriceModel {
    /// The Settings switch.
    private(set) var isEnabled: Bool
    private(set) var price: Double?

    private let service: PriceService
    private let preferences: any NetworkServicesPreferences
    private let network: @MainActor () -> NetworkType
    private let nowMs: @MainActor () -> Int64

    @ObservationIgnored private var lastFetchAtMs: Int64?
    /// When a provider answered with ``price``: now for a live answer, the
    /// cache's own time for a cached one.
    @ObservationIgnored private var priceAtMs: Int64?
    /// Bumped by the switch, so an answer asked for before it is dropped.
    @ObservationIgnored private var generation = 0
    @ObservationIgnored private var inFlight: Task<Void, Never>?

    init(
        service: PriceService,
        preferences: any NetworkServicesPreferences,
        network: @escaping @MainActor () -> NetworkType,
        nowMs: @escaping @MainActor () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) }
    ) {
        self.service = service
        self.preferences = preferences
        self.network = network
        self.nowMs = nowMs
        isEnabled = preferences.isPriceServiceEnabled()
    }

    /// The line for a balance, or nil for none: switch off, testnet (its coins
    /// have no value), or no balance on screen to price.
    func line(shannons: Int64, hasBalance: Bool, locale: AmountLocale) -> String? {
        guard hasBalance, isFiatShown(network: network(), priceServiceEnabled: isEnabled) else { return nil }
        // Checked here too, so the first draw after a long absence cannot
        // show a price the refresh has not dropped yet.
        guard let price, !isPriceExpired, let cents = fiatCents(shannons: shannons, price: price) else {
            return HomeCopy.fiatUnavailable
        }
        return HomeCopy.fiatUsd(formatFiatCents(cents: cents.int64Value, locale: locale))
    }

    /// The Settings switch. Off clears the price with no request; on fetches
    /// at once. Returns that fetch.
    @discardableResult
    func setEnabled(_ enabled: Bool) -> Task<Void, Never>? {
        preferences.setPriceServiceEnabled(enabled: enabled)
        isEnabled = enabled
        generation += 1
        inFlight = nil
        price = nil
        priceAtMs = nil
        lastFetchAtMs = nil
        guard enabled else { return nil }
        return Task { await fetch() }
    }

    /// Runs until the caller's task is cancelled, which Home does on leaving
    /// the screen or the foreground.
    func refreshWhileVisible() async {
        while !Task.isCancelled {
            await refreshIfStale()
            try? await Task.sleep(for: .milliseconds(PricePolicy.shared.REFRESH_INTERVAL_MS))
        }
    }

    func refreshIfStale() async {
        // Before the request, so an old price is not on screen while it runs.
        dropExpiredPrice()
        if let lastFetchAtMs {
            let age = nowMs() - lastFetchAtMs
            // A negative age is a clock set back: fetch again.
            if age >= 0 && age < PricePolicy.shared.STALENESS_THRESHOLD_MS { return }
        }
        await fetch()
    }

    /// One request at a time; a second caller waits for the first. Its own
    /// task, so leaving Home mid-request does not throw the answer away.
    private func fetch() async {
        if let inFlight {
            await inFlight.value
            return
        }
        guard PricePolicy.shared.shouldFetch(network: network(), priceServiceEnabled: isEnabled) else {
            price = nil
            return
        }
        let asked = generation
        let task = Task {
            let result = try? await service.fetchCkbUsd()
            guard asked == generation else { return }
            inFlight = nil
            if let live = result as? PriceResultLive {
                price = live.price
                priceAtMs = nowMs()
            } else if let cached = result as? PriceResultCached {
                price = cached.price
                priceAtMs = cached.fetchedAtMs
            } else {
                // Nothing new: an earlier price stays while it is as fresh
                // as the shared cache would allow, and the next appearance
                // tries again.
                dropExpiredPrice()
                return
            }
            lastFetchAtMs = nowMs()
        }
        inFlight = task
        await task.value
    }

    /// The shared 24 hour rule (`PricePolicy.MAX_CACHE_AGE_MS`) for the price
    /// held in memory. A time in the future (the clock was set back) is not
    /// trusted either.
    private var isPriceExpired: Bool {
        guard let priceAtMs else { return false }
        let age = nowMs() - priceAtMs
        return age < 0 || age > PricePolicy.shared.MAX_CACHE_AGE_MS
    }

    private func dropExpiredPrice() {
        guard isPriceExpired else { return }
        price = nil
        priceAtMs = nil
    }
}
