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

    /// What the amount field shows, mirrored with the draft the model kept,
    /// for the reason `SendView` mirrors its amount: a binding whose setter
    /// refuses an edit cannot put the field back, so the refused character
    /// would stay on screen while the draft behind it was the previous text.
    @State private var draftText = ""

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
                            TextField(String(102), text: $draftText)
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
                    .onChange(of: draftText) { _, typed in syncDraft(typed) }
                    // MAX, a locale change, a wallet switch and a cleared draft
                    // all set the draft without a keystroke. `initial: true`
                    // seeds the field with a draft kept from an earlier sheet.
                    .onChange(of: model.service.depositDraft, initial: true) { _, kept in
                        if draftText != kept { draftText = kept }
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

    /// `SendView.syncAmount`'s twin: hands the keystroke to the model and, one
    /// main-actor turn later, puts the field back if the model refused it. It
    /// cannot loop: the write-back hands the model the draft it already holds,
    /// which it ignores.
    @MainActor
    private func syncDraft(_ typed: String) {
        model.updateDepositDraft(typed)
        let kept = model.service.depositDraft
        guard kept != typed else { return }
        Task { @MainActor in
            if draftText != kept { draftText = kept }
        }
    }
}
