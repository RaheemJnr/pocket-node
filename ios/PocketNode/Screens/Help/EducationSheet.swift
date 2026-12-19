import SwiftUI

/// The sheet a `?` button opens: the topic's title and body, a "Got it"
/// button, and (where the caller can navigate) "Open FAQ".
///
/// Stateless like Android's `EducationSheet`: the caller owns which topic is
/// up. It scrolls and its buttons stack at accessibility text sizes, so
/// nothing is clipped at the largest Dynamic Type.
struct EducationSheet: View {
    let topic: EducationTopic
    let theme: Theme
    /// Called with the topic's FAQ anchor. Nil hides "Open FAQ".
    var onOpenFaq: ((String) -> Void)?

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text(topic.title)
                    .font(.title2.weight(.semibold))
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityAddTraits(.isHeader)
                    .accessibilityIdentifier("education.title")

                Text(topic.body)
                    .font(.body)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("education.body")

                buttons
                    .padding(.top, 8)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(24)
        }
        .background(theme.background)
        .presentationDetents([.medium, .large])
        .presentationDragIndicator(.visible)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("education.root")
    }

    /// Side by side when they fit, stacked when they do not.
    private var buttons: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) {
                Spacer(minLength: 0)
                openFaqButton
                gotItButton
            }
            VStack(spacing: 12) {
                gotItButton
                openFaqButton
            }
        }
    }

    @ViewBuilder
    private var openFaqButton: some View {
        if let onOpenFaq {
            Button(EducationCopy.openFaq) { onOpenFaq(topic.faqAnchor) }
                .buttonStyle(.bordered)
                .accessibilityIdentifier("education.openFaq")
        }
    }

    private var gotItButton: some View {
        Button(EducationCopy.gotIt) { dismiss() }
            .buttonStyle(.borderedProminent)
            .accessibilityIdentifier("education.gotIt")
    }
}

/// The `?` button beside a heading or a field: a 44 pt target around a small
/// glyph, labelled for VoiceOver.
struct HelpButton: View {
    let identifier: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            Image(systemName: "questionmark.circle")
                .font(.body)
                .foregroundStyle(.secondary)
                .frame(minWidth: 44, minHeight: 44)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(EducationCopy.helpLabel)
        .accessibilityIdentifier(identifier)
    }
}
