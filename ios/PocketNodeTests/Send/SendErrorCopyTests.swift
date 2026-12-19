@preconcurrency import PocketNodeCore
import XCTest

@testable import PocketNode

/// The sentences behind the shared send-error keys.
///
/// The Kotlin core classifies; this file's subject is the Swift side of the
/// seam: every key has a sentence, none is empty, and the English a user
/// reads for a given failure has not moved.
@MainActor
final class SendErrorCopyTests: XCTestCase {

    func testEveryKeyHasANonEmptySentenceWithoutAnEmDash() {
        for key in SendErrorKey.entries {
            let message = SendErrorCopy.message(for: ClassifiedSendError(key: key, rawDetail: "detail", amountShannons: nil, haveShannons: nil, needShannons: nil))
            XCTAssertFalse(message.isEmpty, "\(key)")
            XCTAssertFalse(message.contains("\u{2014}"), "\(key): \(message)")
            // The switch ends in a default that reads as `other`, so a key
            // with no sentence of its own would show up as a generic failure.
            if key != SendErrorKey.other {
                XCTAssertFalse(message.hasPrefix("Transaction failed:"), "\(key) has no sentence of its own")
            }
        }
    }

    /// The raw text of this refusal is itself an English sentence for the user: under a translated
    /// message (es, ru, zh) it would show the same advice twice, so no raw detail is offered.
    func testTheWalletTooLargeForMaxRefusalOffersNoRawDetail() {
        let raw = "This wallet has too many coins to calculate the maximum. Enter an amount instead."
        let classified = classifySendError(raw: raw)
        XCTAssertEqual(classified.key, SendErrorKey.walletTooLargeForMax)
        XCTAssertNil(classified.shownDetail)
    }

    func testTheKeysTheClassifierCanReturnAreExactlyTheKeysWeCover() {
        XCTAssertEqual(SendErrorKey.entries.count, 18)
    }

    func testEveryKeyReadsAsTodaysEnglish() {
        let cases: [(String, String)] = [
            ("Failed to get cells: timeout",
             "Could not fetch your available funds. Please ensure your wallet is synced and try again."),
            ("This wallet has too many coins to calculate the maximum. Enter an amount instead.",
             "This wallet has too many coins to calculate the maximum. Enter an amount instead."),
            ("No cells available for this address",
             "Not enough funds available. Please wait for your wallet to fully sync."),
            ("Insufficient cells to cover 100 CKB",
             "Not enough funds available. Please wait for your wallet to fully sync."),
            ("Insufficient balance: need 200, have 100", "Insufficient balance for this transaction."),
            ("Output capacity below minimum 61 CKB",
             "Minimum transfer amount is 61 CKB due to CKB's cell model."),
            ("Dust change refused: 3 CKB",
             "This exact amount would leave less than 61 CKB of change, which CKB cannot store as a "
                + "separate output and the protocol would silently absorb into the transaction fee. Try "
                + "sending a slightly different amount, or send your full balance minus the fee."),
            ("Broadcast rejected: Resolve failed Unknown(OutPoint(0xabc))",
             "This send depends on a previous transaction that hasn't confirmed yet. "
                + "Wait for it to confirm, or reopen the app and try again."),
            ("Broadcast rejected: Resolve failed Dead(OutPoint(0xabc))",
             "Some of the coins for this transaction were already spent. "
                + "Reopen the app to refresh your balance, then try again."),
            ("light client not ready", "The wallet is still starting up. Please wait a moment and try again."),
            ("Broadcast rejected: script verification failed",
             "The network rejected this transaction. Reopen the app to refresh your wallet, then try again."),
            ("Broadcast rejected: PoolRejectedRBF",
             "The network rejected this transaction. Please reopen the app and try again."),
            ("Send failed - native returned null",
             "Could not send the transaction. Please reopen the app and try again."),
            ("Wallet is not synced yet",
             "Wallet is still syncing. Please wait for sync to complete before sending."),
            ("Malformed json in the response",
             "Internal error processing transaction data. Please try again or restart the app."),
            ("kaboom", "Transaction failed: kaboom"),
            ("kaboom 100% of %@", "Transaction failed: kaboom 100% of %@"),
        ]
        for (raw, expected) in cases {
            XCTAssertEqual(SendErrorCopy.message(forRaw: raw), expected, raw)
        }
    }

    func testAFailureWithNoMessageReadsAsUnknown() {
        XCTAssertEqual(SendErrorCopy.message(forRaw: nil), "Transaction failed: Unknown error")
    }
}
