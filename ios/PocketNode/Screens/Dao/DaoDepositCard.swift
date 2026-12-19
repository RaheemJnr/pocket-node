@preconcurrency import PocketNodeCore
import SwiftUI

/// One DAO position: its amount and earnings, where it is in its cycle, one
/// status line, and the one action it allows, if any.
///
/// Everything it decides comes from the view model, so the card has no rules
/// of its own: a row is actionable exactly when the guards say so.
struct DaoDepositCard: View {
    let position: DaoPosition

    /// The device's number symbols for the amount and the earnings.
    let locale: AmountLocale

    let theme: Theme
    let statusLine: String?
    let isConfirming: Bool
    let canWithdraw: Bool
    let canUnlock: Bool
    let onWithdraw: () -> Void
    let onUnlock: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .firstTextBaseline) {
                // i18n-allow: an amount and the CKB ticker
                Text(verbatim: "\(Self.ckb(position.capacity, locale)) CKB")
                    .font(.headline.monospacedDigit())
                Spacer(minLength: 8)
                // i18n-allow: an amount and the CKB ticker
                Text(verbatim: "+\(Self.ckbFine(position.compensation, locale)) CKB")
                    .font(.subheadline.monospacedDigit())
                    .foregroundStyle(Theme.daoGreen)
            }

            HStack {
                Text(Self.statusName(position.status))
                    .font(.caption.weight(.semibold))
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(theme.primary.opacity(0.12), in: Capsule())
                Spacer(minLength: 8)
                if position.apc > 0 {
                    ApcLabel(apc: position.apc, locale: locale)
                }
            }

            if position.status == .deposited || position.status == .withdrawing {
                CompensationProgressBar(progress: position.cycleProgress, phase: position.cyclePhase)
            }

            if let statusLine {
                HStack(spacing: 6) {
                    if isConfirming {
                        ProgressView().controlSize(.mini)
                    }
                    Text(statusLine)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
                .accessibilityElement(children: .combine)
                .accessibilityIdentifier("dao.status.\(position.outPoint.key)")
            }

            if canWithdraw {
                Button(DaoCopy.withdrawButton, action: onWithdraw)
                    .buttonStyle(.bordered)
                    .frame(maxWidth: .infinity, alignment: .trailing)
                    .accessibilityIdentifier("dao.withdraw.\(position.outPoint.key)")
            } else if canUnlock {
                Button(DaoCopy.unlockButton, action: onUnlock)
                    .buttonStyle(.borderedProminent)
                    .frame(maxWidth: .infinity, alignment: .trailing)
                    .accessibilityIdentifier("dao.unlock.\(position.outPoint.key)")
            }
        }
        .padding()
        .background(theme.surface, in: RoundedRectangle(cornerRadius: 14))
        .overlay(RoundedRectangle(cornerRadius: 14).stroke(theme.primary.opacity(0.2), lineWidth: 1))
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("dao.row.\(position.outPoint.key)")
    }

    static func statusName(_ status: DaoPositionStatus) -> String {
        switch status {
        case .depositing: return DaoCopy.statusDepositing
        case .deposited: return DaoCopy.statusDeposited
        case .withdrawing: return DaoCopy.statusWithdrawing
        case .locked: return DaoCopy.statusLocked
        case .unlockable: return DaoCopy.statusUnlockable
        case .unlocking: return DaoCopy.statusUnlocking
        case .completed: return DaoCopy.statusCompleted
        case .unknown: return DaoCopy.statusUnknownLabel
        }
    }

    /// An amount in `locale`: grouped, two to eight decimals.
    static func ckb(_ shannons: Int64, _ locale: AmountLocale) -> String {
        formatCkbAmount(shannons: shannons, locale: locale)
    }

    /// Compensation is small, so it keeps every significant decimal. Never
    /// grouped: a trimmed figure can have no fraction, and grouping without
    /// one reads as a different number in another locale.
    static func ckbFine(_ shannons: Int64, _ locale: AmountLocale) -> String {
        formatCkbTrimmed(shannons: shannons, locale: locale)
    }
}
