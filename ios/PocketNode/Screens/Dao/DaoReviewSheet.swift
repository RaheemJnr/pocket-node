@preconcurrency import PocketNodeCore
import SwiftUI

/// The last stop before a DAO operation's prompt, the same shape as
/// `SendReviewSheet`. Cancel sends nothing; Confirm hands over to the service,
/// which asks for authentication next.
struct DaoReviewSheet: View {

    /// One labelled figure.
    struct Row: Identifiable {
        let label: String
        let shannons: Int64
        var emphasised = false
        let identifier: String
        var id: String { identifier }
    }

    let title: String
    let rows: [Row]

    /// The device's number symbols; every figure on the sheet uses them.
    let locale: AmountLocale

    let note: String?
    let confirmTitle: String
    let theme: Theme
    let onConfirm: () -> Void
    let onCancel: () -> Void

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Text(title)
                    .font(.title3.weight(.bold))
                    .accessibilityIdentifier("dao.review.title")

                ForEach(rows) { row in
                    if row.emphasised {
                        Divider().padding(.vertical, 14)
                    }
                    HStack(alignment: .top) {
                        Text(row.label)
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                        Spacer(minLength: 12)
                        Text(Self.amountText(row.shannons, locale: locale))
                            .font(row.emphasised ? .headline.monospacedDigit() : .subheadline.weight(.medium).monospacedDigit())
                            .accessibilityIdentifier(row.identifier)
                    }
                    .padding(.top, row.emphasised ? 0 : 12)
                }

                if let note {
                    Text(note)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .padding(.top, 16)
                }

                HStack(spacing: 12) {
                    Button(DaoCopy.cancel, action: onCancel)
                        .buttonStyle(.bordered)
                        .controlSize(.large)
                        .frame(maxWidth: .infinity)
                        .accessibilityIdentifier("dao.review.cancel")

                    Button(confirmTitle, action: onConfirm)
                        .buttonStyle(.borderedProminent)
                        .controlSize(.large)
                        .frame(maxWidth: .infinity)
                        .accessibilityIdentifier("dao.review.confirm")
                }
                .padding(.top, 24)
            }
            .padding(24)
        }
        .background(theme.background)
        .presentationDetents([.medium, .large])
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dao.review.sheet")
    }
}

extension DaoReviewSheet {

    /// One row's figure: every significant decimal, never grouped, in `locale`.
    static func amountText(_ shannons: Int64, locale: AmountLocale) -> String {
        "\(formatCkbTrimmed(shannons: shannons, locale: locale)) CKB"
    }

    static func deposit(_ review: DaoViewModel.DepositReview, locale: AmountLocale, theme: Theme, onConfirm: @escaping () -> Void, onCancel: @escaping () -> Void) -> DaoReviewSheet {
        DaoReviewSheet(
            title: DaoCopy.depositReviewTitle,
            rows: [
                Row(label: DaoCopy.amountRow, shannons: review.amountShannons, identifier: "dao.review.amount"),
                Row(label: DaoCopy.feeAboutRow, shannons: review.feeShannons, identifier: "dao.review.fee"),
                Row(label: DaoCopy.totalAboutRow, shannons: review.totalShannons, emphasised: true, identifier: "dao.review.total"),
            ],
            locale: locale,
            note: DaoCopy.depositReviewNote,
            confirmTitle: DaoCopy.depositButton,
            theme: theme,
            onConfirm: onConfirm,
            onCancel: onCancel
        )
    }

    static func withdraw(_ position: DaoPosition, fee: Int64, locale: AmountLocale, theme: Theme, onConfirm: @escaping () -> Void, onCancel: @escaping () -> Void) -> DaoReviewSheet {
        DaoReviewSheet(
            title: DaoCopy.withdrawReviewTitle,
            rows: [
                Row(label: DaoCopy.depositRow, shannons: position.capacity, identifier: "dao.review.deposit"),
                Row(label: DaoCopy.earnedRow, shannons: position.compensation, identifier: "dao.review.earned"),
                Row(label: DaoCopy.feeAboutRow, shannons: fee, identifier: "dao.review.fee"),
            ],
            locale: locale,
            note: DaoCopy.withdrawReviewNote,
            confirmTitle: DaoCopy.withdrawButton,
            theme: theme,
            onConfirm: onConfirm,
            onCancel: onCancel
        )
    }

    static func unlock(_ position: DaoPosition, fee: Int64, receives: Int64, locale: AmountLocale, theme: Theme, onConfirm: @escaping () -> Void, onCancel: @escaping () -> Void) -> DaoReviewSheet {
        DaoReviewSheet(
            title: DaoCopy.unlockReviewTitle,
            rows: [
                Row(label: DaoCopy.depositRow, shannons: position.capacity, identifier: "dao.review.deposit"),
                Row(label: DaoCopy.compensationRow, shannons: position.compensation, identifier: "dao.review.compensation"),
                Row(label: DaoCopy.feeRow, shannons: fee, identifier: "dao.review.fee"),
                Row(label: DaoCopy.youReceiveRow, shannons: receives, emphasised: true, identifier: "dao.review.receive"),
            ],
            locale: locale,
            note: nil,
            confirmTitle: DaoCopy.unlockButton,
            theme: theme,
            onConfirm: onConfirm,
            onCancel: onCancel
        )
    }
}
