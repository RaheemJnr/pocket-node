#if DEBUG
import Foundation
@preconcurrency import PocketNodeCore

/// The price for a launch made by a test: a fixed, made-up one, so no test
/// run asks a provider or leaves a price in the saved cache. The unit test
/// host is known by XCTest's variable, a screen test launch by any of the
/// app's `POCKETNODE_` variables, which nothing else sets.
enum TestLaunchPrice {
    static func applies(to environment: [String: String]) -> Bool {
        environment["XCTestConfigurationFilePath"] != nil
            || environment.keys.contains { $0.hasPrefix("POCKETNODE_") }
    }

    final class Http: NSObject, PriceHttp, @unchecked Sendable {
        /// CoinGecko's shape.
        func get(url: String) throws -> String {
            #"{"nervos-network":{"usd":0.005}}"#
        }
    }

    final class Cache: NSObject, PriceCache, @unchecked Sendable {
        func read() -> CachedPrice? { nil }
        func write(price: Double, fetchedAtMs: Int64) {}
    }
}
#endif
