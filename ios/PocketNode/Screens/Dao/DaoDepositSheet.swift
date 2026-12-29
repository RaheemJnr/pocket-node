@preconcurrency import PocketNodeCore
import SwiftUI

/// The deposit amount form, Android's `DepositBottomSheet` with two changes:
/// 62 CKB is always kept back (no toggle, because a full-balance deposit almost
/// never builds), and Continue opens a review rather than the prompt.
///
/// The amount lives on the service (`depositDraft`) so a lock does not lose it.
struct DaoDepositSheet: View {
    @Bindable var model: DaoViewModel
    let theme: Theme
    @Environment(\.dismiss) private var dismiss

    @State private var showsRules = false

    /// A keystroke the model refused, held until it has been drawn. Nil at
    /// every other time: the field is the draft, not a copy of it. See
    /// ``draftBinding``.
    @State private var refusedDraft: String?

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    Text(DaoCopy.availableLine(DaoDepositCard.ckb(model.service.availableShannons, model.displayLocale)))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .accessibilityIdentifier("dao.available")
                    if model.service.availableIsCached {
                        Text(HomeCopy.lastKnownBalance)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .accessibilityIdentifier("dao.availableCached")
                    }

                    VStack(alignment: .leading, spacing: 6) {
                        Text(DaoCopy.amountLabel)
                            .font(.subheadline.weight(.medium))
                        HStack(spacing: 8) {
                            TextField(String(102), text: draftBinding)
                            .onChange(of: refusedDraft) { _, refused in
                                guard refused != nil else { return }
                                Task { @MainActor in refusedDraft = nil }
                            }
                            .keyboardType(.decimalPad)
                            .textFieldStyle(.roundedBorder)
                            .font(.title3.monospacedDigit())
                            .accessibilityIdentifier("dao.amount")

                            Button(DaoCopy.maxButton, action: model.useMax)
                                .buttonStyle(.bordered)
                                .disabled(!model.canUseMax)
                                .accessibilityIdentifier("dao.max")
                        }
                        if let error = model.depositInputErrorText ?? model.depositError {
                            Text(error)
                                .font(.footnote)
                                .foregroundStyle(theme.error)
                                .accessibilityIdentifier("dao.amountError")
                        }
                    }

                    if let month = model.estimatedReward(days: 30), let year = model.estimatedReward(days: 360) {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(DaoCopy.estimatedRewards)
                                .font(.subheadline.weight(.medium))
                            Text(DaoCopy.estimatedReward(days: 30, amount: formatCkbFixed(shannons: month, decimals: 4, locale: model.displayLocale)))
                            Text(DaoCopy.estimatedReward(days: 360, amount: formatCkbFixed(shannons: year, decimals: 4, locale: model.displayLocale)))
                        }
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                    }

                    DisclosureGroup(DaoCopy.rulesTitle, isExpanded: $showsRules) {
                        VStack(alignment: .leading, spacing: 6) {
                            ForEach(DaoCopy.rules, id: \.self) { rule in
                                Text(verbatim: "\u{2022} \(rule)")
                                    .font(.footnote)
                                    .foregroundStyle(.secondary)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                            }
                        }
                        .padding(.top, 6)
                    }
                    .font(.subheadline)

                    Button {
                        model.continueDeposit()
                    } label: {
                        Text(DaoCopy.continueButton).frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .controlSize(.large)
                    .disabled(!model.canContinueDeposit)
                    .accessibilityIdentifier("dao.continue")
                }
                .padding(20)
            }
            .background(theme.background)
            .navigationTitle(DaoCopy.depositSheetTitle)
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button(DaoCopy.cancel) { dismiss() }
                        .accessibilityIdentifier("dao.depositCancel")
                }
            }
        }
        .presentationDetents([.medium, .large])
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dao.depositSheet")
    }

    /// `SendView.amountBinding`'s twin: the keystroke reaches the draft in the
    /// field's own setter, and a refused one is read back until it has
    /// been drawn, so that SwiftUI redraws the field.
    private var draftBinding: Binding<String> {
        Binding(
            get: { refusedDraft ?? model.service.depositDraft },
            set: { typed in
                model.updateDepositDraft(typed)
                guard model.service.depositDraft != typed else {
                    refusedDraft = nil
                    return
                }
                refusedDraft = typed
            }
        )
    }
}
