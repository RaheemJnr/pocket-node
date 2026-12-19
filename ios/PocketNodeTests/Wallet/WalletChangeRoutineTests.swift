import XCTest

@testable import PocketNode

/// The one path after any change of the active wallet: each step once, in
/// order, with the reroute last and nothing that starts sync directly.
@MainActor
final class WalletChangeRoutineTests: XCTestCase {
    func testEveryStepRunsOnceInOrder() async {
        let calls = Captured<[String]>()
        calls.value = []
        let routine = WalletChangeRoutine(
            resetPath: { calls.value?.append("path") },
            dismissSendStatus: { calls.value?.append("status:\($0)") },
            clearDaoDraft: { calls.value?.append("draft") },
            clearSendDraft: { calls.value?.append("sendDraft") },
            rebuildHome: { calls.value?.append("home") },
            reroute: { calls.value?.append("reroute") }
        )

        await routine.run(activeId: "B")

        XCTAssertEqual(calls.value, ["path", "status:B", "draft", "sendDraft", "home", "reroute"])
    }

    func testTheRerouteRunsAfterHomeIsRebuilt() async {
        let homeBuilt = Captured<Bool>()
        let sawHomeAtReroute = Captured<Bool>()
        let routine = WalletChangeRoutine(
            resetPath: {},
            dismissSendStatus: { _ in },
            clearDaoDraft: {},
            clearSendDraft: {},
            rebuildHome: { homeBuilt.value = true },
            reroute: { sawHomeAtReroute.value = homeBuilt.value }
        )

        await routine.run(activeId: "B")

        XCTAssertEqual(sawHomeAtReroute.value, true)
    }

    /// N4: a late add (another began meanwhile) must not reset the newer
    /// flow's path; every other step still runs, in order.
    func testALateAddKeepsThePathAndRunsEveryOtherStep() async {
        let calls = Captured<[String]>()
        calls.value = []
        let routine = WalletChangeRoutine(
            resetPath: { calls.value?.append("path") },
            dismissSendStatus: { calls.value?.append("status:\($0)") },
            clearDaoDraft: { calls.value?.append("draft") },
            clearSendDraft: { calls.value?.append("sendDraft") },
            rebuildHome: { calls.value?.append("home") },
            reroute: { calls.value?.append("reroute") }
        )

        await routine.run(activeId: "B", resetsPath: false)

        XCTAssertEqual(calls.value, ["status:B", "draft", "sendDraft", "home", "reroute"])
    }

    /// The root passes `isCurrent` as `resetsPath` for an opened add.
    func testTheRootKeepsThePathForAnOpenedAddThatIsNotCurrent() throws {
        let root = try String(contentsOf: SourceFiles.app("Navigation/RootView.swift"), encoding: .utf8)
        XCTAssertTrue(root.contains("afterWalletChange(activeId: added.record.id, resetsPath: isCurrent)"))
    }

    /// N2: an ignored late add says where the wallet is; a listed-only one
    /// keeps its own line; an opened one needs none.
    func testTheNoticeForALateAdd() {
        let added = OnboardingViewModel.AddedWallet(
            record: WalletRecord(id: "N", name: "N", type: "mnemonic", mainnetAddress: "m", testnetAddress: "t", createdAt: 1),
            wasCreated: true
        )
        XCTAssertEqual(AddFlowCoordinator.notice(for: .ignored), "Added. Open it from Wallets.")
        XCTAssertEqual(AddFlowCoordinator.notice(for: .listedOnly(added, notice: "x", isCurrent: true)), "x")
        XCTAssertNil(AddFlowCoordinator.notice(for: .opened(added, isCurrent: true)))
    }

    /// N2: a wallet created late still wears the "Not backed up" badge.
    func testALateCreatedWalletStillShowsNotBackedUp() {
        let record = WalletRecord(
            id: "N", name: "N", type: "mnemonic", derivationPath: "m/44'/309'/0'/0/0",
            mainnetAddress: "m", testnetAddress: "t", mnemonicBackedUp: false, createdAt: 1
        )
        let entry = WalletEntry(record: record, displayName: "N", isActive: false, health: .usable)
        XCTAssertEqual(entry.badges, [.notBackedUp])
    }

    // MARK: - Source guards

    /// Nothing in the switching code starts sync itself: the reroute does, once
    /// the gate allows it.
    func testNoWalletChangeCodeCallsActivateSyncDirectly() throws {
        for name in ["WalletSwitcher", "WalletChangeRoutine", "WalletActivityGuard"] {
            let text = try String(contentsOf: SourceFiles.app("Services/Wallet/\(name).swift"), encoding: .utf8)
            XCTAssertFalse(text.contains("activateSync"), "\(name) starts sync directly")
        }
        let root = try String(contentsOf: SourceFiles.app("Navigation/RootView.swift"), encoding: .utf8)
        let after = try XCTUnwrap(root.range(of: "private func afterWalletChange"))
        let end = try XCTUnwrap(root.range(of: "    /// The Wallets screen's model", range: after.upperBound..<root.endIndex))
        XCTAssertFalse(root[after.lowerBound..<end.lowerBound].contains("activateSync"))
    }

    /// W9: any change of the active wallet ends in the root's after-change
    /// routine. Only the switcher, the add flow's opener file and the root
    /// call `switchActive(`; the root alone builds an `AddedWalletOpener`; and
    /// the root's own switch and its handling of an opened add both call
    /// `afterWalletChange(`.
    func testOnlyTheRootBuildsTheOpenerAndEveryOpenEndsInTheAfterChangeRoutine() throws {
        let sources = try SourceFiles.allAppSources()
        for (path, text) in sources where text.contains("switchActive(") {
            let allowed = path.hasSuffix("Services/Wallet/WalletSwitcher.swift")
                || path.hasSuffix("Services/Wallet/AddedWalletOpener.swift")
                || path.hasSuffix("Navigation/RootView.swift")
            XCTAssertTrue(allowed, "\(path) calls switchActive")
        }
        XCTAssertEqual(
            Self.openerBuilders(in: sources).map { URL(fileURLWithPath: $0).lastPathComponent },
            ["RootView.swift"],
            "an AddedWalletOpener is built only by the root"
        )

        let root = try String(contentsOf: SourceFiles.app("Navigation/RootView.swift"), encoding: .utf8)
        let chunks = root.components(separatedBy: "private func ").dropFirst()
        for chunk in chunks where chunk.contains("switchActive(") {
            XCTAssertTrue(chunk.contains("afterWalletChange("), "a switch that lands must run the after-change routine")
        }
        let finish = try XCTUnwrap(chunks.first { $0.hasPrefix("finishAdd(") }, "the root handles a landed add")
        XCTAssertTrue(finish.contains("case .opened"))
        XCTAssertTrue(finish.contains("afterWalletChange("), "an opened add ends in the after-change routine")
    }

    /// Negative control: the shape a reviewer probed with, an `AppContainer`
    /// extension that opens an added wallet with no after-change routine.
    func testTheOpenerGuardSeesAnExtensionOutsideTheRoot() {
        let probe = """
            extension AppContainer {
                func reviewProbeOpen() async {
                    _ = await AddedWalletOpener(switcher: walletSwitcher).open("x", expectingActive: "y")
                }
            }
            """
        let sources = [
            (path: "/app/PocketNode/Navigation/RootView.swift", text: "let o = AddedWalletOpener(switcher: s)"),
            (path: "/app/PocketNode/AppContainer.swift", text: probe),
            (path: "/app/PocketNode/Services/Wallet/AddedWalletOpener.swift", text: "struct AddedWalletOpener { }; AddedWalletOpener(switcher: s)"),
        ]
        XCTAssertEqual(
            Self.openerBuilders(in: sources).map { URL(fileURLWithPath: $0).lastPathComponent },
            ["RootView.swift", "AppContainer.swift"]
        )
    }

    /// N1: the other ways to build one are caught too, and the coordinator,
    /// which lives in its own file, gets no exemption.
    func testTheOpenerGuardSeesInitSpellingsAndGivesTheCoordinatorNoExemption() {
        let spellings = [
            "let o = AddedWalletOpener.init(switcher: s)",
            "let o: AddedWalletOpener = .init(switcher: s)",
            "let o: AddedWalletOpener? = .init(switcher: s)",
            "let o: AddedWalletOpener! = .init(switcher: s)",
            "let o = AddedWalletOpener ( switcher: s)",
        ]
        for text in spellings {
            XCTAssertEqual(
                Self.openerBuilders(in: [(path: "/app/PocketNode/AppContainer.swift", text: text)]).count, 1, text
            )
        }
        let coordinator = [(path: "/app/PocketNode/Services/Wallet/AddFlowCoordinator.swift", text: "AddedWalletOpener(switcher: s)")]
        XCTAssertEqual(Self.openerBuilders(in: coordinator).count, 1, "the coordinator file is not exempt")
        let plainUse = [(path: "/app/PocketNode/Services/Wallet/AddFlowCoordinator.swift", text: "opener: AddedWalletOpener,")]
        XCTAssertTrue(Self.openerBuilders(in: plainUse).isEmpty, "naming the type is not building it")
    }

    func testTheCoordinatorLivesInItsOwnFile() throws {
        let opener = try String(contentsOf: SourceFiles.app("Services/Wallet/AddedWalletOpener.swift"), encoding: .utf8)
        XCTAssertFalse(opener.contains("class AddFlowCoordinator"))
        let coordinator = try String(contentsOf: SourceFiles.app("Services/Wallet/AddFlowCoordinator.swift"), encoding: .utf8)
        XCTAssertTrue(coordinator.contains("class AddFlowCoordinator"))
    }

    /// Files that build an `AddedWalletOpener`, its own file aside: a call, an
    /// `.init` call, or a type-annotated `.init`.
    static func openerBuilders(in sources: [(path: String, text: String)]) -> [String] {
        let pattern = #"AddedWalletOpener\s*(\(|\.init\b)|:\s*AddedWalletOpener[?!]?\s*=\s*\.init\b"#
        return sources
            .filter { source in
                !source.path.hasSuffix("Services/Wallet/AddedWalletOpener.swift")
                    && source.text.range(of: pattern, options: .regularExpression) != nil
            }
            .map(\.path)
    }
}
