import XCTest

/// The app's own Swift sources, read from the checkout the tests were built
/// from, for guards no type check can express.
enum SourceFiles {
    /// `ios/PocketNode`, three levels up from this file
    /// (`ios/PocketNodeTests/Wallet/`).
    static let appRoot: URL = URL(fileURLWithPath: "\(#filePath)")
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .appendingPathComponent("PocketNode", isDirectory: true)

    static func app(_ relativePath: String) -> URL {
        appRoot.appendingPathComponent(relativePath)
    }

    /// Every `.swift` file under `ios/PocketNode`, with its contents.
    static func allAppSources() throws -> [(path: String, text: String)] {
        let enumerator = try XCTUnwrap(FileManager.default.enumerator(at: appRoot, includingPropertiesForKeys: nil))
        var files: [(String, String)] = []
        for case let url as URL in enumerator where url.pathExtension == "swift" {
            files.append((url.path, try String(contentsOf: url, encoding: .utf8)))
        }
        return files
    }
}

/// The wallet list's one source of truth is `wallet.json`. These keep the two
/// stand-ins that could compete with it from creeping back.
final class WalletListSourceGuardTests: XCTestCase {
    func testTheSourcesAreReachable() throws {
        let files = try SourceFiles.allAppSources()
        XCTAssertTrue(files.contains { $0.path.hasSuffix("Services/Wallet/WalletStore.swift") })
    }

    /// The UserDefaults `active_wallet_id` exists only because the shared
    /// preferences interface declares it. Nothing on iOS may read or write
    /// it: the active wallet is `wallet.json`'s `activeWalletId`.
    func testNothingCallsTheUserDefaultsActiveWalletId() throws {
        let pattern = try NSRegularExpression(pattern: #"(?<!func )\b(get|set)ActiveWalletId\("#)
        for (path, text) in try SourceFiles.allAppSources() {
            let range = NSRange(text.startIndex..., in: text)
            XCTAssertNil(pattern.firstMatch(in: text, range: range), "\(path) uses the UserDefaults active wallet id")
        }
    }

    /// I1: a wallet joins the list only through `WalletStore` (its
    /// `beginAdd` and `commitAdd`); the one other append is the debug seed
    /// beside the throwaway UI-test wallet.
    func testOnlyTheStoreAndTheDebugSeedAppendToTheList() throws {
        for (path, text) in try SourceFiles.allAppSources() where text.contains("records.append") {
            let allowed = path.hasSuffix("Services/Wallet/WalletStore.swift") || path.hasSuffix("PocketNode/AppContainer.swift")
            XCTAssertTrue(allowed, "\(path) appends to the wallet list")
            if path.hasSuffix("PocketNode/AppContainer.swift") {
                let seed = try XCTUnwrap(text.range(of: "private static func seedSecondWalletForTestingIfRequested"))
                let append = try XCTUnwrap(text.range(of: "records.append"))
                XCTAssertGreaterThan(append.lowerBound, seed.lowerBound, "only inside the debug seed")
                XCTAssertEqual(text.components(separatedBy: "records.append").count, 2, "exactly one append in AppContainer")
            }
        }
    }

    /// The migration's view of `wallet.json` is built in one place
    /// (`LegacyKeyMigration.Metadata.from`), so the launch gate and the
    /// creator can never disagree about whose keys the legacy envelope is.
    func testTheMigrationMetadataIsOnlyBuiltByTheSharedMapper() throws {
        let call = try NSRegularExpression(pattern: #"migrateLegacyKeysIfNeeded\(metadata: ([^)]*)"#)
        for (path, text) in try SourceFiles.allAppSources() {
            XCTAssertFalse(text.contains("asMigrationMetadata"), "\(path) keeps its own mapping")
            XCTAssertFalse(text.contains("var migrationMetadata"), "\(path) keeps its own mapping")
            guard !path.hasSuffix("Services/Keys/WalletKeyStore.swift") else { continue }
            let range = NSRange(text.startIndex..., in: text)
            for match in call.matches(in: text, range: range) {
                let argument = String(text[Range(match.range(at: 1), in: text)!])
                XCTAssertTrue(argument.hasPrefix(".from("), "\(path) passes \(argument)")
            }
        }
    }

    /// I2: only the key store routes, and every route says whether the
    /// legacy envelope may answer.
    func testOnlyTheKeyStoreRoutesAndAlwaysPassesTheLegacyGate() throws {
        for (path, text) in try SourceFiles.allAppSources() where text.contains("KeySlotRouter.route(") {
            XCTAssertTrue(path.hasSuffix("Services/Keys/WalletKeyStore.swift"), "\(path) routes keys itself")
            let calls = text.components(separatedBy: "KeySlotRouter.route(").dropFirst()
            // soleKeyHealth, replaceUnusableKeys, diagnostics, route(for:) (which
            // keyHealth, routes(_:toEnvelope:) and retire use) and resolvedSlot
            // (load, loadWithEnvelope and delete).
            XCTAssertEqual(calls.count, 5)
            for call in calls {
                let head = call.prefix(160)
                XCTAssertTrue(head.contains("legacyMayRoute: legacyMayRoute"), "a route without the legacy gate: \(head)")
            }
        }
    }

    /// I5: every public `WalletCreator` entry that writes keys or the list
    /// holds the wallet write lock for its whole run.
    func testEveryWalletCreatorWriterHoldsTheWriteLock() throws {
        let text = try String(contentsOf: SourceFiles.app("Services/Wallet/WalletCreator.swift"), encoding: .utf8)
        let writers = [
            "func createWallet(", "func importMnemonic(", "func importPrivateKey(",
            "func addCreatedWallet(", "func addImportedWallet(words:", "func addImportedWallet(privateKeyHex",
            "func restoreMnemonic(", "func restorePrivateKey(", "func retryUnlock(",
            "func replaceUnusableKeys(words:", "func replaceUnusableKeys(privateKeyHex",
            "func restoreUnmatchedKeys(words:", "func restoreUnmatchedKeys(privateKeyHex",
            "func rebuildMetadata(", "func adoptUnlistedKeys(",
        ]
        for writer in writers {
            let start = try XCTUnwrap(text.range(of: writer), "\(writer) is gone")
            let body = text[start.upperBound...]
            // The lock is taken within the first few lines: a creator that
            // reads the node's tip first does it before the lock on purpose.
            let firstLines = body.split(separator: "\n", maxSplits: 6, omittingEmptySubsequences: false).prefix(6).joined(separator: "\n")
            XCTAssertTrue(
                firstLines.contains("try await writeLock.withLock") || firstLines.contains("try await withUILock"),
                "\(writer) runs outside the write lock"
            )
        }
    }

    /// The shared database's `wallets` table is not the iOS wallet list and
    /// is never written.
    func testNothingTouchesTheSharedWalletsTable() throws {
        for (path, text) in try SourceFiles.allAppSources() {
            XCTAssertFalse(text.contains(".wallets()"), "\(path) reaches the shared wallets table")
        }
    }
}
