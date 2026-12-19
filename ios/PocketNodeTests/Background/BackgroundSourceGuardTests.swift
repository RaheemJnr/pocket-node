import XCTest

/// Source guards over `Services/Background`: nothing that runs in the
/// background may take the node down. A stopped node stays stopped for the
/// rest of the process (the bridge cannot restart it), and `shutdown` closes
/// the sync database for good, so the next foreground in the same process
/// would be left with a dead node.
final class BackgroundSourceGuardTests: XCTestCase {
    private var backgroundFolder: URL {
        URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()  // Background
            .deletingLastPathComponent()  // PocketNodeTests
            .deletingLastPathComponent()  // ios
            .appendingPathComponent("PocketNode/Services/Background", isDirectory: true)
    }

    private func sources() throws -> [(name: String, text: String)] {
        let files = try FileManager.default.contentsOfDirectory(at: backgroundFolder, includingPropertiesForKeys: nil)
            .filter { $0.pathExtension == "swift" }
        // The background handlers' view of the sync layer (`SyncService: BackgroundNode`) lives
        // outside the folder, in this file, and is held to the same rules.
        let conformance = backgroundFolder
            .deletingLastPathComponent()
            .appendingPathComponent("Sync/ReconcileContextBox.swift")
        return try (files + [conformance]).map { ($0.lastPathComponent, try String(contentsOf: $0, encoding: .utf8)) }
    }

    /// Background code must never be able to move funds: it holds no reference
    /// to anything that signs, sends or reads a key, and it does not register
    /// or change the node's scripts either (the foreground owns registration).
    func testNoSigningOrBroadcastSymbols() throws {
        let files = try sources()
        XCTAssertFalse(files.isEmpty, "guard would pass vacuously: no sources under \(backgroundFolder.path)")
        let forbidden = [
            "SendService", "SendPipeline", "DaoService", "WalletKeyStore", "AuthService", "KeyManager",
            "TransactionBuilder", "sendTransaction", "PrivateKeySigner", "setScripts",
        ]
        for file in files {
            for token in forbidden {
                XCTAssertFalse(file.text.contains(token), "\(file.name) contains \(token)")
            }
        }
    }

    func testNoStopOrShutdown() throws {
        let files = try sources()
        XCTAssertFalse(files.isEmpty, "guard would pass vacuously: no sources under \(backgroundFolder.path)")
        let forbidden = [".stop(", "stopLightClient", "shutdown(", "quiesceForErase"]
        for file in files {
            for token in forbidden {
                XCTAssertFalse(file.text.contains(token), "\(file.name) contains \(token)")
            }
        }
    }
}
