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
        configuration.httpAdditionalHeaders = ["User-Agent": "CFNetwork", "Accept-Language": "en"]
        return configuration
    }

    /// A price answer is a few dozen bytes; anything past this is not one.
    static let maxResponseBytes = 64 * 1024

    private let session: URLSession

    init(configuration: URLSessionConfiguration = URLSessionPriceHttp.configuration()) {
        session = URLSession(configuration: configuration)
        super.init()
    }

    /// The body whatever the status code; an error page fails to parse and the
    /// shared service tries the next provider. A redirect is not followed, so
    /// no host but the two providers is ever asked. Throws on a transport
    /// failure and on a body over ``maxResponseBytes``.
    func get(url: String) throws -> String {
        guard let target = URL(string: url) else { throw URLError(.badURL) }
        let receiver = Receiver()
        let task = session.dataTask(with: target)
        task.delegate = receiver
        task.resume()
        receiver.done.wait()
        return try receiver.result.get()
    }

    /// One request's answer. The session calls it on its own serial queue;
    /// `result` is written once before the semaphore is signalled and read
    /// only after it.
    private final class Receiver: NSObject, URLSessionDataDelegate, @unchecked Sendable {
        let done = DispatchSemaphore(value: 0)
        var result: Result<String, Error> = .failure(URLError(.unknown))
        private var body = Data()
        private var isTooLarge = false

        func urlSession(
            _ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
            newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void
        ) {
            completionHandler(nil)
        }

        func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
            guard !isTooLarge else { return }
            guard body.count + data.count <= URLSessionPriceHttp.maxResponseBytes else {
                isTooLarge = true
                body = Data()
                dataTask.cancel()
                return
            }
            body.append(data)
        }

        func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
            if isTooLarge {
                result = .failure(URLError(.dataLengthExceedsMaximum))
            } else if let error {
                result = .failure(error)
            } else {
                result = .success(String(decoding: body, as: UTF8.self))
            }
            done.signal()
        }
    }
}
