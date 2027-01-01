import Foundation
@preconcurrency import PocketNodeCore

/// The shared `PriceHttp` on URLSession: the two price providers are the only
/// hosts asked (`PricePolicy`), and only while the fiat price switch is on.
///
/// The session keeps nothing (no cookies, cache or credentials) and the
/// headers that would name the phone's system versions and its language are
/// replaced with fixed, plain ones.
///
/// `get` blocks, as the shared contract asks. `PriceService` calls it off the
/// main thread; it must never be called from the main actor.
final class URLSessionPriceHttp: NSObject, PriceHttp, @unchecked Sendable {
    /// Whole-request limit, which is also what bounds the blocking wait.
    static let timeout: TimeInterval = 10

    static func configuration() -> URLSessionConfiguration {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.timeoutIntervalForRequest = timeout
        configuration.timeoutIntervalForResource = timeout
        configuration.httpShouldSetCookies = false
        configuration.httpCookieAcceptPolicy = .never
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        configuration.urlCache = nil
        configuration.requestCachePolicy = .reloadIgnoringLocalCacheData
        configuration.httpAdditionalHeaders = ["User-Agent": "PocketNode", "Accept-Language": "en"]
        return configuration
    }

    private let session = URLSession(configuration: URLSessionPriceHttp.configuration())

    /// The body whatever the status code; an error page fails to parse and the
    /// shared service tries the next provider. Throws on a transport failure.
    func get(url: String) throws -> String {
        guard let target = URL(string: url) else { throw URLError(.badURL) }
        let response = ResponseBox()
        let done = DispatchSemaphore(value: 0)
        session.dataTask(with: target) { data, _, error in
            if let data, error == nil {
                response.result = .success(String(decoding: data, as: UTF8.self))
            } else {
                response.result = .failure(error ?? URLError(.badServerResponse))
            }
            done.signal()
        }.resume()
        done.wait()
        return try response.result.get()
    }

    /// Written once before the semaphore is signalled, read only after it.
    private final class ResponseBox: @unchecked Sendable {
        var result: Result<String, Error> = .failure(URLError(.unknown))
    }
}
