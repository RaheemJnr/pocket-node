import Foundation
@preconcurrency import PocketNodeCore

/// The last good CKB/USD price, for a start where neither provider answers.
/// Android's two `price_cache` keys. Freshness is `PriceService`'s decision.
final class UserDefaultsPriceCache: NSObject, PriceCache, @unchecked Sendable {
    private static let priceKey = "ckb_usd_price"
    private static let fetchedAtKey = "ckb_usd_price_fetched_at"

    private let defaults: UserDefaults

    init(defaults: UserDefaults = .standard) {
        self.defaults = defaults
    }

    func read_() -> CachedPrice? {
        guard let fetchedAt = defaults.object(forKey: Self.fetchedAtKey) as? NSNumber else { return nil }
        return CachedPrice(price: defaults.double(forKey: Self.priceKey), fetchedAtMs: fetchedAt.int64Value)
    }

    func write(price: Double, fetchedAtMs: Int64) {
        defaults.set(price, forKey: Self.priceKey)
        defaults.set(fetchedAtMs, forKey: Self.fetchedAtKey)
    }
}
