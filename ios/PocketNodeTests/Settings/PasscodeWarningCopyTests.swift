import XCTest
@testable import PocketNode

/// The passcode warning shown on the backup step, the import screen and
/// Settings Security. It must stay true to `SecureEnclaveKeyWrapper`: turning
/// off the passcode deletes the wallet key, a new Face ID enrolment does not.
final class PasscodeWarningCopyTests: XCTestCase {

    func testEnglishCopyIsExact() {
        XCTAssertEqual(
            SettingsCopy.passcodeRemovalWarning,
            "If you turn off this iPhone's passcode, iOS deletes the wallet key on this iPhone. Keep your recovery phrase safe: it is how you restore the wallet."
        )
    }

    func testCopyDoesNotBlameFaceIdAndHasNoEmDash() {
        let text = SettingsCopy.passcodeRemovalWarning
        XCTAssertFalse(text.contains("Face ID"))
        XCTAssertFalse(text.contains("Touch ID"))
        XCTAssertFalse(text.contains("\u{2014}"))
    }
}
