import SwiftUI
@preconcurrency import PocketNodeCore

/// The last stop before a broadcast (#490).
///
/// Every number here is the one the transaction will carry: the fee comes
/// from `SendPipeline.previewTransfer`, which runs the real cell selection,
/// and the same figure is handed back to the send as `expectedFeeShannons` so
/// the pipeline refuses to broadcast if a re-plan disagrees. A sheet that
/// quoted an estimate and then paid something else is the bug this closes.
struct SendReviewSheet: View {
    let review: SendReview

    /// The device's number symbols; every figure on the sheet uses them.
    let locale: AmountLocale

    let theme: Theme

    /// "I understand" on the sweep warning. A binding, because Confirm being
    /// disabled until it is ticked is the whole point of the warning.
    @Binding var acknowledged: Bool

    /// The saved name of the recipient, nil when the address is not saved.
    var recipientName: () async -> String? = { nil }

    let onConfirm: () -> Void
    let onCancel: () -> Void

    @State private var name: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                Text(SendCopy.reviewTitle)
                    .font(.title3.weight(.bold))
                Text(SendCopy.reviewSubtitle)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .padding(.top, 4)

                VStack(alignment: .leading, spacing: 8) {
                    Text(SendCopy.reviewRecipient)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    if let name {
                        Text(name)
                            .font(.subheadline.weight(.medium))
                            .fixedSize(horizontal: false, vertical: true)
                            .accessibilityIdentifier("review.recipientName")
                    }
                    Text(review.recipient)
                        .font(.subheadline.weight(.medium))
                        .fontDesign(.monospaced)
                        .machineText()
                        .lineLimit(nil)
                        .fixedSize(horizontal: false, vertical: true)
                        .textSelection(.enabled)
                        .accessibilityIdentifier("review.recipient")
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.top, 20)

                if let guidance = review.destinationGuidance {
                    Text(guidance)
                        .font(.footnote)
                        .foregroundStyle(Theme.pendingAmber)
                        .fixedSize(horizontal: false, vertical: true)
                        .padding(.top, 8)
                        .accessibilityIdentifier("review.destinationGuidance")
                }

                row(
                    label: SendCopy.reviewAmount,
                    value: Self.amountText(review.amountShannons, locale: locale),
                    identifier: "review.amount"
                )
                .padding(.top, 12)

                row(
                    // The same shared formatter the transaction detail sheet
                    // uses, so the two are character-identical for one send
                    // and a user can cross-check them (#497).
                    label: SendCopy.reviewFee,
                    value: Self.feeText(review.feeShannons, locale: locale),
                    identifier: "review.fee"
                )
                .padding(.top, 12)

                Divider().padding(.vertical, 16)

                row(
                    label: SendCopy.reviewTotal,
                    value: Self.amountText(review.totalShannons, locale: locale),
                    emphasised: true,
                    identifier: "review.total"
                )

                if let sweep = review.sweep {
                    sweepWarningCard(sweep)
                        .padding(.top, 16)
                }

                HStack(spacing: 12) {
                    Button(CommonCopy.cancel, action: onCancel)
                        .buttonStyle(.bordered)
                        .controlSize(.large)
                        .frame(maxWidth: .infinity)
                        .accessibilityIdentifier("review.cancel")

                    Button(SendCopy.confirm, action: onConfirm)
                        .buttonStyle(.borderedProminent)
                        .controlSize(.large)
                        .frame(maxWidth: .infinity)
                        .disabled(review.sweep != nil && !acknowledged)
                        .accessibilityIdentifier("review.confirm")
                }
                .padding(.top, 24)
            }
            .padding(24)
        }
        .background(theme.background)
        .presentationDetents([.medium, .large])
        .task { name = await recipientName() }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("review.sheet")
    }

    /// #447: a send that leaves the wallet empty, or with less than a usable
    /// cell, is almost always a surprise rather than an intent. The line
    /// states the real leftover and Confirm stays disabled until it is
    /// acknowledged.
    private func sweepWarningCard(_ sweep: SweepNotice) -> some View {
        VStack(alignment: .leading, spacing: 8) {
            Text(sweep.message(locale))
                .font(.subheadline)
                .accessibilityIdentifier("review.sweepWarning")

            // One tap target over the box and its label, so VoiceOver sees one
            // control rather than two.
            Toggle(isOn: $acknowledged) {
                Text(SendCopy.understand)
                    .font(.subheadline.weight(.medium))
            }
            .toggleStyle(CheckboxToggleStyle())
            .accessibilityIdentifier("review.acknowledge")
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Theme.errorRed.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
    }

    /// The Amount and Total rows: grouped, two to eight decimals, in `locale`.
    static func amountText(_ shannons: Int64, locale: AmountLocale) -> String {
        "\(formatCkbAmount(shannons: shannons, locale: locale)) CKB"
    }

    /// The Network fee row. The transaction detail sheet's fee row goes through
    /// the same shared `formatCkbTrimmed` (via `formattedFee(locale:)`), so the
    /// two read character for character the same for one send (#497).
    static func feeText(_ shannons: Int64, locale: AmountLocale) -> String {
        "\(formatCkbTrimmed(shannons: shannons, locale: locale)) CKB"
    }

    private func row(
        label: String,
        value: String,
        monospaced: Bool = false,
        emphasised: Bool = false,
        identifier: String
    ) -> some View {
        HStack(alignment: .top) {
            Text(label)
                .font(.subheadline)
                .foregroundStyle(.secondary)
            Spacer(minLength: 12)
            Text(value)
                .font(emphasised ? .headline : .subheadline.weight(.medium))
                .fontDesign(monospaced ? .monospaced : .default)
                .machineText(monospaced)
                .multilineTextAlignment(.trailing)
                .accessibilityIdentifier(identifier)
        }
    }
}

/// A checkbox, because SwiftUI's default `Toggle` on iOS is a switch and a
/// switch reads as a setting rather than as an acknowledgement.
struct CheckboxToggleStyle: ToggleStyle {
    func makeBody(configuration: Configuration) -> some View {
        Button {
            configuration.isOn.toggle()
        } label: {
            HStack(spacing: 10) {
                Image(systemName: configuration.isOn ? "checkmark.square.fill" : "square")
                    .imageScale(.large)
                configuration.label
                Spacer(minLength: 0)
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(configuration.isOn ? [.isButton, .isSelected] : .isButton)
    }
}
