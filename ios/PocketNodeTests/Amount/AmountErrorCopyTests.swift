import Foundation
@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The builder refusals that name an amount (dust change, a refused sweep)
/// write it in machine format: "60.123 CKB" is sixty thousand CKB to an es_ES
/// reader. What the Send dialog shows is keyed copy with the amount carried as
/// shannons and written in the device's symbols, and the raw line is withheld.
/// The Nervos DAO screen words its dust refusals without an amount and never
/// shows the raw text. Also: the APC in the locale's decimal, rounded on the
/// decimal form, and notifications carrying no digits at all.
///
/// The raw texts are the builder's exact words (`TransactionBuilder`).
@MainActor
final class AmountErrorCopyTests: XCTestCase {

    private let sendDust =
        "Dust change refused: this send would leave 60.123 CKB of change below the 61 CKB minimum cell "
        + "capacity, which would be silently absorbed as transaction fee. Try sending a slightly different "
        + "amount or sending your full balance minus the fee."
    private let depositDust =
        "Dust change refused: this DAO deposit would leave 49.99 CKB below the 61 CKB minimum, which would "
        + "be silently absorbed as transaction fee. Adjust the deposit amount and retry."
    private let sweepRefused =
        "Sweep refused: the funds found (60.5 CKB) minus the fee would be below the 61 CKB minimum cell capacity."

    private func locale(_ identifier: String) -> AmountLocale {
        AmountLocaleStore.fixed(identifier).current
    }

    // MARK: - Send

    func testSendDustNamesTheChangeInTheDeviceLocale() {
        let classified = classifySendError(raw: sendDust)
        XCTAssertEqual(classified.key, SendErrorKey.dustChange)
        XCTAssertEqual(classified.amountShannons?.int64Value, 6_012_300_000)

        let english = SendErrorCopy.message(for: classified, locale: locale("en_US"))
        XCTAssertTrue(english.contains("leave 60.123 CKB of change"), english)
        let spanish = SendErrorCopy.message(for: classified, locale: locale("es_ES"))
        XCTAssertTrue(spanish.contains("leave 60,123 CKB of change"), spanish)
        XCTAssertFalse(spanish.contains("60.123"), spanish)
        let arabic = SendErrorCopy.message(for: classified, locale: locale("ar_EG"))
        XCTAssertTrue(arabic.contains("\u{0666}\u{0660}\u{066B}\u{0661}\u{0662}\u{0663} CKB"), arabic)
    }

    func testTheSendDialogWithholdsTheRawLineAndRedrawsPerLocale() {
        let alert = SendAlert(message: SendErrorCopy.message(forRaw: sendDust), detail: sendDust, canRetry: false)
        XCTAssertNil(alert.truncatedDetail)
        XCTAssertTrue(alert.message(in: locale("es_ES")).contains("60,123 CKB"))
        XCTAssertTrue(alert.message(in: locale("en_US")).contains("60.123 CKB"))
        XCTAssertFalse(alert.message.contains("60.123"), "the stored fallback names no amount")
    }

    func testOtherFailuresKeepTheirRawLineAndMessage() {
        let raw = "Broadcast rejected: PoolRejectedRBF"
        let alert = SendAlert(message: SendErrorCopy.message(forRaw: raw), detail: raw, canRetry: true)
        XCTAssertEqual(alert.truncatedDetail, raw)
        XCTAssertEqual(alert.message(in: locale("es_ES")), alert.message)

        let insufficient = "Insufficient balance: have 6100000000, need at least 6200001000"
        let refused = SendAlert(message: SendErrorCopy.message(forRaw: insufficient), detail: insufficient, canRetry: false)
        XCTAssertNil(refused.truncatedDetail, "shannon counts are machine text too")
    }

    func testARefusedSweepNamesTheFundsFound() {
        let classified = classifySendError(raw: sweepRefused)
        XCTAssertEqual(classified.key, SendErrorKey.sweepRefused)
        XCTAssertEqual(
            SendErrorCopy.message(for: classified, locale: locale("en_US")),
            "The funds found (60.5 CKB) are too small to move: after the network fee they would be below "
                + "the 61 CKB minimum cell capacity."
        )
        XCTAssertTrue(SendErrorCopy.message(for: classified, locale: locale("es_ES")).contains("(60,5 CKB)"))
    }

    // MARK: - Insufficient balance

    private let insufficient = "Insufficient balance: have 6100000000, need at least 6200001000"

    /// The have and need figures come back as shannons and are written in the
    /// device's symbols; the raw line (bare shannon counts) stays withheld.
    func testInsufficientBalanceNamesHaveAndNeedInEachLocale() {
        let classified = classifySendError(raw: insufficient)
        XCTAssertEqual(classified.key, SendErrorKey.insufficientBalance)
        XCTAssertEqual(classified.haveShannons?.int64Value, 6_100_000_000)
        XCTAssertEqual(classified.needShannons?.int64Value, 6_200_001_000)

        let lead = "Insufficient balance for this transaction. "
        let expected: [(String, String)] = [
            ("en_US", "You have 61 CKB; it needs at least 62.00001 CKB."),
            ("es_ES", "You have 61 CKB; it needs at least 62,00001 CKB."),
            ("ru_RU", "You have 61 CKB; it needs at least 62,00001 CKB."),
            ("ar_EG", "You have \u{0666}\u{0661} CKB; it needs at least "
                + "\u{0666}\u{0662}\u{066B}\u{0660}\u{0660}\u{0660}\u{0660}\u{0661} CKB."),
        ]
        let alert = SendAlert(message: SendErrorCopy.message(forRaw: insufficient), detail: insufficient, canRetry: false)
        XCTAssertNil(alert.truncatedDetail)
        for (identifier, tail) in expected {
            XCTAssertEqual(SendErrorCopy.message(for: classified, locale: locale(identifier)), lead + tail, identifier)
            XCTAssertEqual(alert.message(in: locale(identifier)), lead + tail, identifier)
        }
    }

    /// The shared policy's recipient-minimum refusal carries the exact minimum;
    /// the dialog writes it with the device's symbols, never rounded down.
    func testTheRecipientMinimumNamesTheExactAmountInEachLocale() {
        let raw = "Recipient minimum refused: this recipient requires at least 63.5 CKB to store the output."
        let classified = classifySendError(raw: raw)
        XCTAssertEqual(classified.key, SendErrorKey.recipientMinimum)
        XCTAssertEqual(classified.amountShannons?.int64Value, 6_350_000_000)
        XCTAssertNil(classified.shownDetail)

        let expected: [(String, String)] = [
            ("en_US", "63.5"),
            ("es_ES", "63,5"),
            ("ru_RU", "63,5"),
            ("ar_EG", "\u{0666}\u{0663}\u{066B}\u{0665}"),
        ]
        let alert = SendAlert(message: SendErrorCopy.message(forRaw: raw), detail: raw, canRetry: false)
        XCTAssertNil(alert.truncatedDetail)
        XCTAssertFalse(alert.message.contains("63"), "the stored fallback names no amount")
        for (identifier, amount) in expected {
            let sentence = "This recipient requires at least \(amount) CKB to store the output."
            XCTAssertEqual(SendErrorCopy.message(for: classified, locale: locale(identifier)), sentence, identifier)
            XCTAssertEqual(alert.message(in: locale(identifier)), sentence, identifier)
        }
    }

    /// A deposit the cells cannot cover names both figures on the DAO screen
    /// too, and a withdraw's fee shortfall is worded as the fee it is.
    func testTheDaoScreenNamesInsufficientFiguresAndTheWithdrawFeeInEachLocale() {
        let deposit = "Insufficient balance. Need 45000100000, have 40000000000"
        XCTAssertEqual(
            DaoCopy.message(for: deposit, op: .deposit, locale: locale("es_ES")),
            "Insufficient balance for this transaction. You have 400 CKB; it needs at least 450,001 CKB."
        )
        XCTAssertEqual(DaoCopy.message(for: "Insufficient balance", op: .deposit), DaoCopy.notEnoughForDeposit)

        let fee = "Insufficient balance to cover withdraw fee. Need 1000 shannons, have 0"
        XCTAssertEqual(classifySendError(raw: fee).key, SendErrorKey.feeShortfall)
        let expected: [(String, String, String)] = [
            ("en_US", "0", "0.00001"),
            ("es_ES", "0", "0,00001"),
            ("ru_RU", "0", "0,00001"),
            ("ar_EG", "\u{0660}", "\u{0660}\u{066B}\u{0660}\u{0660}\u{0660}\u{0660}\u{0661}"),
        ]
        for (identifier, have, need) in expected {
            XCTAssertEqual(
                DaoCopy.message(for: fee, op: .withdraw, locale: locale(identifier)),
                "Not enough CKB outside your deposits to pay the network fee. You have \(have) CKB available; the fee is \(need) CKB.",
                identifier
            )
        }
        XCTAssertFalse(DaoCopy.message(for: fee, op: .withdraw).contains("shannons"))
    }

    /// A DAO refusal that names an amount keeps its source and is worded when
    /// drawn, so a locale change while it is on screen redraws it; one that
    /// names none has no source and keeps its sentence.
    func testADaoAmountRefusalIsWordedAtDrawTime() throws {
        let fee = "Insufficient balance to cover withdraw fee. Need 1000 shannons, have 0"
        let source = try XCTUnwrap(DaoCopy.amountSource(for: fee, op: .withdraw))
        XCTAssertTrue(source.message(in: locale("en_US")).contains("the fee is 0.00001 CKB"))
        XCTAssertTrue(source.message(in: locale("es_ES")).contains("the fee is 0,00001 CKB"))

        let alert = DaoAlert(walletId: "w", message: source.message(in: locale("en_US")), detail: fee, source: source)
        XCTAssertTrue(alert.message(in: locale("ru_RU")).contains("the fee is 0,00001 CKB"))
        let plain = DaoAlert(walletId: "w", message: "m", detail: nil)
        XCTAssertEqual(plain.message(in: locale("es_ES")), "m")

        XCTAssertNil(DaoCopy.amountSource(for: "Insufficient balance", op: .deposit))
        XCTAssertNil(DaoCopy.amountSource(for: depositDust, op: .deposit))
        XCTAssertNil(DaoCopy.amountSource(for: DaoGateway.companion.ALREADY_UNLOCKED_MESSAGE, op: .unlock))
    }

    func testInsufficientBalanceWithoutBothFiguresNamesNoAmount() {
        let raw = "Insufficient balance including transaction fee"
        let alert = SendAlert(message: SendErrorCopy.message(forRaw: raw), detail: raw, canRetry: false)
        XCTAssertEqual(alert.message(in: locale("es_ES")), "Insufficient balance for this transaction.")
    }

    // MARK: - Minimum cell (the send pipeline's own pre-flight refusal)

    /// The pipeline logs integer shannons; the dialog shows the keyed copy in
    /// every locale and withholds the raw line.
    func testTheMinimumCellRefusalShowsNoMachineAmountInAnyLocale() {
        let raw = "Output capacity 6000000000 shannons is below the minimum 6100000000 shannons (61 CKB)"
        let classified = classifySendError(raw: raw)
        XCTAssertEqual(classified.key, SendErrorKey.belowMinimumCell)
        XCTAssertNil(classified.shownDetail)
        let alert = SendAlert(message: SendErrorCopy.message(forRaw: raw), detail: raw, canRetry: false)
        XCTAssertNil(alert.truncatedDetail)
        for identifier in ["en_US", "es_ES", "ru_RU", "ar_EG"] {
            XCTAssertEqual(
                alert.message(in: locale(identifier)),
                "Minimum transfer amount is 61 CKB due to CKB's cell model.",
                identifier
            )
        }
    }

    // MARK: - Nervos DAO deposit

    /// Classified through the shared key, not an English match, and worded
    /// without the amount, so no locale can misread it.
    func testADaoDepositDustRefusalShowsNoMachineAmount() {
        let message = DaoCopy.message(for: depositDust, op: .deposit)
        XCTAssertEqual(message, DaoCopy.depositDust)
        XCTAssertFalse(message.contains("49.99"))
        XCTAssertEqual(DaoCopy.depositPreflightMessage(for: depositDust), DaoCopy.depositChangeTooSmall)
        XCTAssertFalse(DaoCopy.depositChangeTooSmall.contains("49.99"))
    }

    /// A withdraw has no amount to adjust: its dust copy asks for a little
    /// more CKB in the wallet instead.
    func testADaoWithdrawDustRefusalHasItsOwnCopyWithoutAmountAdvice() {
        let withdrawDust =
            "Dust change refused: this DAO withdraw would leave 0.5 CKB below the 61 CKB minimum, which would be "
            + "silently absorbed as transaction fee. Use a wallet cell with a slightly different capacity to cover the fee."
        for op in [DaoCopy.Operation.withdraw, .unlock] {
            let message = DaoCopy.message(for: withdrawDust, op: op)
            XCTAssertEqual(message, DaoCopy.withdrawDust)
            XCTAssertFalse(message.localizedCaseInsensitiveContains("amount"), message)
            XCTAssertTrue(message.contains("Add a little CKB"), message)
        }
    }

    /// A negative change (the fee outgrew its reservation) reads with no
    /// amount on both screens, never as raw text.
    func testANegativeDustChangeNamesNoAmount() {
        let negative =
            "Dust change refused: this DAO deposit would leave -0.0005 CKB below the 61 CKB minimum, which would "
            + "be silently absorbed as transaction fee. Adjust the deposit amount and retry."
        XCTAssertNil(classifySendError(raw: negative).amountShannons)
        XCTAssertEqual(DaoCopy.message(for: negative, op: .deposit), DaoCopy.depositDust)
        let alert = SendAlert(message: SendErrorCopy.message(forRaw: negative), detail: negative, canRetry: false)
        XCTAssertNil(alert.truncatedDetail)
        XCTAssertFalse(alert.message(in: locale("es_ES")).contains("0005"))
    }

    // MARK: - APC

    func testTheApcUsesTheLocaleDecimalAndRoundsTheDecimalTieUp() {
        XCTAssertEqual(DaoCopy.apcLabel(2.48, locale: locale("en_US")), "APC about 2.48%")
        XCTAssertEqual(DaoCopy.apcLabel(2.48, locale: locale("es_ES")), "APC about 2,48%")
        XCTAssertEqual(DaoCopy.apcLabel(1.005, locale: locale("en_US")), "APC about 1.01%")
        XCTAssertEqual(DaoCopy.apcLabel(1.005, locale: locale("es_ES")), "APC about 1,01%")
        XCTAssertEqual(DaoCopy.apcLabel(.nan, locale: locale("en_US")), "APC about 0.00%")
    }

    // MARK: - Notifications carry no amounts

    func testNotificationTextHasNoDigitsWhateverTheCount() {
        let kinds: [WalletEvent.Kind] = [
            .received(count: 1), .received(count: 2), .received(count: 98_765), .received(count: Int.max), .daoUnlockReady,
        ]
        for kind in kinds {
            let text = NotificationPoster.text(for: kind)
            for string in [text.title, text.body] {
                XCTAssertFalse(string.isEmpty)
                XCTAssertNil(string.rangeOfCharacter(from: .decimalDigits), "digit in: \(string)")
            }
        }
    }

    /// The opt-in copy names a wallet count (Settings coverage) but never a
    /// CKB amount.
    func testNotificationOptInCopyNamesNoAmount() {
        let amount = try! NSRegularExpression(pattern: "[0-9][0-9.,]*\\s*CKB")
        for string in NotificationsCopy.all {
            let range = NSRange(string.startIndex..., in: string)
            XCTAssertNil(amount.firstMatch(in: string, range: range), "amount in: \(string)")
        }
    }
}
