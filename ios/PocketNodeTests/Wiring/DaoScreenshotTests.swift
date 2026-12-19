@preconcurrency import PocketNodeCore
import SwiftUI
import UIKit
import XCTest

@testable import PocketNode

/// Renders the Nervos DAO screen in each state it draws differently, light and
/// dark, and attaches a PNG of each. The same arrangement as
/// `WiringScreenshotTests`: not a golden-image comparison, the assertion is
/// that each state lays out at all, and the images are the evidence.
@MainActor
final class DaoScreenshotTests: XCTestCase {

    private func model(
        _ positions: [DaoPosition],
        pending: [DaoPendingDeposit] = [],
        configure: (FakeDaoService) -> Void = { _ in }
    ) async -> DaoViewModel {
        let service = FakeDaoService()
        service.loadResult = .success(DaoScreenData(positions: positions, pendingDeposits: pending))
        service.localResult = positions
        configure(service)
        let model = DaoViewModel(service: service, amountLocale: .enUS, sleeper: RecordingSleeper())
        await model.refresh()
        return model
    }

    private func screen(_ model: DaoViewModel, theme: Theme) -> some View {
        NavigationStack { DaoView(model: model, theme: theme) }
    }

    private func both(_ name: String, _ make: (Theme) -> AnyView) {
        save(render(make(.light), style: .light), named: "\(name)-light")
        save(render(make(.dark), style: .dark), named: "\(name)-dark")
    }

    func testEmpty() async {
        let m = await model([])
        both("dao-empty") { AnyView(self.screen(m, theme: $0)) }
    }

    func testEveryStatusAndAPendingDeposit() async {
        let m = await model(FixtureDaoFeed.positions, pending: [FixtureDaoFeed.pendingDeposit])
        both("dao-list") { AnyView(self.screen(m, theme: $0)) }
    }

    func testCompletedTab() async {
        let m = await model([DaoFixtures.position(status: .completed)])
        m.tab = .completed
        both("dao-completed") { AnyView(self.screen(m, theme: $0)) }
    }

    func testLocalPhaseBanner() async {
        let m = await model([DaoFixtures.position(status: .deposited)]) { $0.isRegistered = false }
        both("dao-local") { AnyView(self.screen(m, theme: $0)) }
    }

    func testNeedsSyncMode() async {
        let m = await model([]) { $0.syncModeChosen = false }
        both("dao-needs-sync-mode") { AnyView(self.screen(m, theme: $0)) }
    }

    func testDepositSheetWithAnError() async {
        let m = await model([])
        m.service.depositDraft = "50"
        both("dao-deposit-sheet") { AnyView(DaoDepositSheet(model: m, theme: $0)) }
    }

    func testTheThreeReviewSheets() async {
        let m = await model(FixtureDaoFeed.positions)
        let deposited = FixtureDaoFeed.positions[0]
        let unlockable = FixtureDaoFeed.positions[2]
        let review = DaoViewModel.DepositReview(walletId: DaoFixtures.walletId, amountShannons: 150 * DaoFixtures.ckb, feeShannons: 1_200)
        both("dao-review-deposit") { AnyView(DaoReviewSheet.deposit(review, locale: m.displayLocale, theme: $0, onConfirm: {}, onCancel: {})) }
        both("dao-review-withdraw") {
            AnyView(DaoReviewSheet.withdraw(deposited, fee: m.withdrawFee, locale: m.displayLocale, theme: $0, onConfirm: {}, onCancel: {}))
        }
        both("dao-review-unlock") {
            AnyView(
                DaoReviewSheet.unlock(
                    unlockable, fee: m.unlockFee, receives: m.unlockReceives(unlockable),
                    locale: m.displayLocale, theme: $0, onConfirm: {}, onCancel: {}
                )
            )
        }
    }

    func testHomeWithStake() throws {
        let directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.daoShots-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: directory) }
        let suite = "com.rjnr.pocketnode.tests.daoShots.prefs"
        let defaults = UserDefaults(suiteName: suite)!
        defer { defaults.removePersistentDomain(forName: suite) }
        let walletStore = WalletStore(directory: directory)
        try walletStore.save(
            WalletRecord(
                id: "w1", name: "Main Wallet", type: WalletCreator.typeMnemonic,
                derivationPath: WalletCreator.derivationPath,
                mainnetAddress: SendFixtures.mainnetAddress, testnetAddress: SendFixtures.testnetAddress,
                mnemonicBackedUp: true, createdAt: 0
            )
        )
        let home = HomeViewModel(walletStore: walletStore, preferences: UserDefaultsPreferences(defaults: defaults), amountLocale: .enUS)
        both("dao-home-stake") { theme in
            AnyView(
                NavigationStack {
                    HomeView(model: home, theme: theme, onReceive: {}, onSend: {}, onActivity: {}, onBackUp: {}, onDao: {})
                        .navigationTitle("Pocket Node")
                }
            )
        }
    }

    // MARK: - Rendering

    private func render(_ view: AnyView, style: UIUserInterfaceStyle, size: CGSize = CGSize(width: 393, height: 852)) -> UIImage {
        let host = UIHostingController(rootView: view.environment(\.colorScheme, style == .dark ? .dark : .light))
        host.overrideUserInterfaceStyle = style
        host.view.frame = CGRect(origin: .zero, size: size)
        host.view.backgroundColor = .systemBackground

        let window = UIWindow(frame: host.view.frame)
        window.overrideUserInterfaceStyle = style
        window.rootViewController = host
        window.makeKeyAndVisible()
        host.view.setNeedsLayout()
        host.view.layoutIfNeeded()
        RunLoop.current.run(until: Date().addingTimeInterval(0.5))

        return UIGraphicsImageRenderer(size: size).image { _ in
            host.view.drawHierarchy(in: host.view.bounds, afterScreenUpdates: true)
        }
    }

    private func save(_ image: UIImage, named name: String) {
        guard let png = image.pngData() else {
            XCTFail("\(name) produced no image data")
            return
        }
        XCTAssertGreaterThan(png.count, 5_000, "\(name) rendered as a blank or near-blank page")

        let attachment = XCTAttachment(data: png, uniformTypeIdentifier: "public.png")
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)

        let url = URL(fileURLWithPath: NSTemporaryDirectory()).appendingPathComponent("\(name).png")
        do {
            try png.write(to: url)
            print("SCREENSHOT \(name): \(url.path)")
        } catch {
            XCTFail("could not write \(name): \(error)")
        }
    }
}
