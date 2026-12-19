import XCTest

@testable import PocketNode

/// One `AppContainer` per process: the light client service inside it
/// initialises the node, and the node can be initialised once.
///
/// A source scan, on purpose. The test host has already built the app's one
/// container; constructing an `AppDelegate` here would build a second, which
/// is the very thing this pins.
final class AppDelegateTests: XCTestCase {
    private var appSources: URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()  // Background
            .deletingLastPathComponent()  // PocketNodeTests
            .deletingLastPathComponent()  // ios
            .appendingPathComponent("PocketNode", isDirectory: true)
    }

    /// Both handlers are registered before `didFinishLaunching` returns, in
    /// every build, and the plist permits exactly the identifiers the code
    /// spells. The delegate shows nothing in the foreground and opens the app
    /// normally on a tap.
    func testBackgroundHandlersAreRegisteredAndPermitted() throws {
        let delegate = try String(contentsOf: appSources.appendingPathComponent("AppDelegate.swift"), encoding: .utf8)
        let register = try XCTUnwrap(delegate.range(of: "BackgroundRegistration.register(container: container)"))
        let returns = try XCTUnwrap(delegate.range(of: "return true"))
        XCTAssertLessThan(register.lowerBound, returns.lowerBound)
        XCTAssertTrue(delegate.contains("center.delegate = self"))
        XCTAssertTrue(delegate.contains("NotificationPoster.category()"))

        let registration = try String(
            contentsOf: appSources.appendingPathComponent("Services/Background/BackgroundRegistration.swift"),
            encoding: .utf8
        )
        XCTAssertTrue(registration.contains("BackgroundRefreshIdentifier.refresh"))
        XCTAssertTrue(registration.contains("BackgroundRefreshIdentifier.catchup"))

        let plist = try String(
            contentsOf: appSources.deletingLastPathComponent().appendingPathComponent("project.yml"), encoding: .utf8
        )
        for identifier in [
            BackgroundRefreshIdentifier.refresh, BackgroundRefreshIdentifier.catchup, BackgroundRefreshIdentifier.spike,
        ] {
            XCTAssertTrue(plist.contains("- \(identifier)"), "\(identifier) is permitted in the plist")
        }
        XCTAssertTrue(plist.contains("- processing"))
        XCTAssertTrue(plist.contains("- fetch"))
    }

    func testContainerIsSingleInstance() throws {
        let enumerator = try XCTUnwrap(FileManager.default.enumerator(
            at: appSources, includingPropertiesForKeys: nil
        ))
        var builders: [String] = []
        for case let url as URL in enumerator where url.pathExtension == "swift" {
            let text = try String(contentsOf: url, encoding: .utf8)
            for line in text.split(separator: "\n") {
                let code = line.trimmingCharacters(in: .whitespaces)
                if code.hasPrefix("//") { continue }
                if code.contains("AppContainer()") { builders.append(url.lastPathComponent) }
            }
        }
        XCTAssertEqual(builders, ["AppDelegate.swift"], "AppContainer() must be built only by the delegate")

        let app = try String(
            contentsOf: appSources.appendingPathComponent("PocketNodeApp.swift"), encoding: .utf8
        )
        XCTAssertTrue(app.contains("@UIApplicationDelegateAdaptor(AppDelegate.self)"))
        XCTAssertTrue(app.contains("delegate.container"))
    }
}
