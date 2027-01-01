import SwiftUI
import UIKit
import XCTest

@testable import PocketNode

/// Renders each onboarding screen and saves a PNG of it.
///
/// Same arrangement as `AuthScreenshotTests`: not a golden-image comparison,
/// there is no committed reference and nothing fails on a pixel change. What it
/// asserts is that each view lays out at all, and the images it leaves behind
/// are the visual evidence for the issue. Paths are printed so they can be
/// copied out of the simulator.
@MainActor
final class OnboardingScreenshotTests: XCTestCase {
    private let service = "com.rjnr.pocketnode.tests.onboarding.screenshots"

    private var keychain: KeychainStore!
    private var wrapper: SecureEnclaveKeyWrapper!
    private var directory: URL!
    private var walletStore: WalletStore!
    private var model: OnboardingViewModel!

    override func setUp() async throws {
        keychain = KeychainStore(service: service)
        wrapper = SecureEnclaveKeyWrapper(tag: service)
        try? keychain.deleteAll()
        try? wrapper.deleteKey()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("\(service)-\(UUID().uuidString)")
        walletStore = WalletStore(directory: directory)
        model = OnboardingViewModel(
            creator: WalletCreator(
                keyStore: WalletKeyStore(keychain: keychain, wrapper: wrapper),
                walletStore: walletStore,
                newWalletID: { TestWallet.id }
            )
        )
    }

    override func tearDown() async throws {
        try? keychain.deleteAll()
        try? wrapper.deleteKey()
        try? FileManager.default.removeItem(at: directory)
        model = nil
        walletStore = nil
        wrapper = nil
        keychain = nil
        directory = nil
    }

    func testWelcomeRenders() {
        save(render(flow()), named: "515-onboarding-welcome")
    }

    func testCreateRenders() {
        model.beginCreate()

        save(render(flow()), named: "515-onboarding-create")
    }

    func testImportPhraseRenders() {
        model.beginImport()

        save(render(flow()), named: "515-onboarding-import-phrase")
    }

    /// The restore for a broken active wallet with another one listed: the
    /// "Restoring" line and "Use a different wallet".
    func testRestoreWithAnotherWalletOffersTheSwitch() {
        let record = WalletRecord(
            id: "A1", name: "Savings", type: WalletCreator.typeMnemonic, derivationPath: WalletCreator.derivationPath,
            mainnetAddress: WalletCreatorTests.testMainnetAddress, testnetAddress: WalletCreatorTests.testTestnetAddress,
            createdAt: 1
        )
        let restore = OnboardingViewModel(
            creator: WalletCreator(keyStore: WalletKeyStore(keychain: keychain, wrapper: wrapper), walletStore: walletStore),
            restoring: record,
            hasPin: { true }
        )
        restore.offerSwitch(to: [.init(id: "B2", name: "Spending")], listedWalletCount: 2) { _ in .refused }
        XCTAssertEqual(restore.restoringLine, "Restoring \"Savings\"")
        XCTAssertEqual(restore.otherWallets.map(\.name), ["Spending"])

        save(render(NavigationStack { ImportWalletView(model: restore) }), named: "82-restore-use-a-different-wallet")
    }

    func testImportPrivateKeyRenders() {
        model.beginImport()

        // The private-key half is behind a segmented control, so it is rendered
        // on its own rather than by driving the picker.
        let view = NavigationStack { ImportWalletView(model: model, initialMode: .privateKey) }
        save(render(view), named: "515-onboarding-import-key")
    }

    /// Writing Tools can send text off the phone, so no field that takes a
    /// recovery word or a private key may offer them.
    func testWritingToolsAreOffForRecoveryWordsAndThePrivateKey() throws {
        guard #available(iOS 18, *) else { throw XCTSkip("Writing Tools need iOS 18") }
        let scene = try XCTUnwrap(UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }.first)
        for (mode, count) in [(ImportWalletView.Mode.phrase, 12), (.privateKey, 1)] {
            model.beginImport()
            let window = UIWindow(windowScene: scene)
            window.rootViewController = UIHostingController(rootView: ImportWalletView(model: model, initialMode: mode))
            window.makeKeyAndVisible()
            RunLoop.current.run(until: Date().addingTimeInterval(0.5))
            defer { window.isHidden = true }

            // The wallet name is the one other field, and it is no secret.
            let fields = Self.textInputs(in: window).filter { $0.keyboardType == .asciiCapable }
            XCTAssertGreaterThanOrEqual(fields.count, min(count, 4), "\(mode)")
            for field in fields {
                XCTAssertEqual(field.writingToolsBehavior, UIWritingToolsBehavior.none, "\(mode) \(type(of: field))")
                XCTAssertEqual(field.autocorrectionType, .no, "\(mode)")
            }
        }
    }

    private static func textInputs(in view: UIView) -> [any UITextInputTraits & UIView] {
        if let field = view as? UITextField { return [field] }
        if let field = view as? UITextView { return [field] }
        return view.subviews.flatMap(textInputs)
    }

    func testBackupStepRenders() async {
        await model.createWallet(wordCount: 12, name: "Main")
        XCTAssertEqual(model.step, .backup)

        save(render(flow()), named: "515-onboarding-backup")
    }

    // MARK: - Rendering

    private func flow() -> some View {
        OnboardingView(
            model: model,
            auth: AuthService(
                pin: PinService(keychain: KeychainStore(service: "\(service).pin"), cost: .testing),
                biometrics: StubBiometrics(availability: .faceID),
                preferences: UserDefaultsPreferences(defaults: UserDefaults(suiteName: "\(service).prefs")!)
            ),
            makeBackupViewModel: { [walletStore] in
                BackupViewModel(
                    walletKeyStore: StubWalletKeyReader(
                        result: .success(
                            WalletKeyBundle(
                                privateKeyHex: "00",
                                mnemonic: Array(repeating: "abandon", count: 12).joined(separator: " ")
                            )
                        )
                    ),
                    walletID: TestWallet.id,
                    walletStore: walletStore!,
                    auth: StubAuthGate(),
                    isOnboarding: true,
                    hasPin: { false }
                )
            },
            onFinished: {}
        )
    }

    /// Hosts the view at iPhone 16 Pro point size and draws it. See
    /// `AuthScreenshotTests.render` for why this goes through a real window.
    private func render(_ view: some View, size: CGSize = CGSize(width: 393, height: 852)) -> UIImage {
        let host = UIHostingController(rootView: view)
        host.view.frame = CGRect(origin: .zero, size: size)
        host.view.backgroundColor = .systemBackground

        let window = UIWindow(frame: host.view.frame)
        window.rootViewController = host
        window.makeKeyAndVisible()
        host.view.setNeedsLayout()
        host.view.layoutIfNeeded()
        RunLoop.current.run(until: Date().addingTimeInterval(0.35))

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
