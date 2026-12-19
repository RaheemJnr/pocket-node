@preconcurrency import PocketNodeCore

/// What a refused amount edit reads as, under the field it was typed into.
///
/// The shared parser decides the reason (`parseCkbAmount`) and answers with an
/// `AmountInputError` key; the sentence for each key lives here, the same
/// English as Android's. Copy that names the decimal separator is handed the
/// separator of the locale the text was parsed with.
enum AmountInputErrorCopy {

    /// The keys, as a Swift enum so the switch below is exhaustive with no
    /// default: a key added on the Kotlin side fails `AmountInputErrorCopyTests`
    /// until it is added here, and a case added here without a sentence does
    /// not compile.
    enum Key: String, CaseIterable {
        case wrongSeparator = "WRONG_SEPARATOR"
        case groupingNotAllowed = "GROUPING_NOT_ALLOWED"
        case multipleDecimalSeparators = "MULTIPLE_DECIMAL_SEPARATORS"
        case tooManyDecimals = "TOO_MANY_DECIMALS"
        case signNotAllowed = "SIGN_NOT_ALLOWED"
        case unsupportedCharacter = "UNSUPPORTED_CHARACTER"
        case tooLarge = "TOO_LARGE"

        /// The Swift key for a Kotlin one, by name. Nil only for a key this
        /// file does not know yet, which the tests refuse.
        init?(_ error: AmountInputError) {
            self.init(rawValue: error.name)
        }
    }

    /// The sentence for `error`, naming `separator` where the copy needs it.
    static func message(for error: AmountInputError, separator: String) -> String {
        // An unknown key still refused the edit; it reads as the most general
        // sentence rather than as nothing.
        message(for: Key(error) ?? .unsupportedCharacter, separator: separator)
    }

    static func message(for key: Key, separator: String) -> String {
        switch key {
        case .wrongSeparator:
            return String(
                localized: "amount.input_error.wrong_separator",
                defaultValue: "Use \(separator) for decimals, with no thousands separators.",
                comment: "Amount field: the other decimal separator was typed. The argument is the decimal separator."
            )
        case .groupingNotAllowed:
            return String(
                localized: "amount.input_error.grouping_not_allowed",
                defaultValue: "Type the amount without thousands separators or spaces. Use \(separator) for decimals.",
                comment: "Amount field: a thousands separator or a space was typed. The argument is the decimal separator."
            )
        case .multipleDecimalSeparators:
            return String(
                localized: "amount.input_error.multiple_decimal_separators",
                defaultValue: "Use \(separator) only once.",
                comment: "Amount field: a second decimal separator was typed. The argument is the decimal separator."
            )
        case .tooManyDecimals:
            return String(
                localized: "amount.input_error.too_many_decimals",
                defaultValue: "CKB has at most 8 decimal places.",
                comment: "Amount field: a ninth decimal place was typed"
            )
        case .signNotAllowed:
            return String(
                localized: "amount.input_error.sign_not_allowed",
                defaultValue: "Enter the amount without a + or - sign.",
                comment: "Amount field: a plus or minus sign was typed"
            )
        case .unsupportedCharacter:
            return String(
                localized: "amount.input_error.unsupported_character",
                defaultValue: "Use digits and \(separator) only.",
                comment: "Amount field: a letter or symbol was typed. The argument is the decimal separator."
            )
        case .tooLarge:
            return String(
                localized: "amount.input_error.too_large",
                defaultValue: "This amount is too large.",
                comment: "Amount field: the amount does not fit"
            )
        }
    }
}
