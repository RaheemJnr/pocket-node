@preconcurrency import PocketNodeCore
import SwiftUI

/// Which FAQ entries are open. Plain value type so the rule is testable
/// without a view: a deep link opens exactly the entry it names, and an anchor
/// the catalog does not list opens nothing.
struct FaqExpansion: Equatable {
    private(set) var expanded: Set<String>
    /// The entry to scroll to when the screen appears, if the link was valid.
    let scrollTarget: String?

    init(initialAnchor: String?, entries: [String] = FaqExpansion.anchors) {
        if let initialAnchor, entries.contains(initialAnchor) {
            expanded = [initialAnchor]
            scrollTarget = initialAnchor
        } else {
            expanded = []
            scrollTarget = nil
        }
    }

    func isExpanded(_ anchor: String) -> Bool { expanded.contains(anchor) }

    mutating func toggle(_ anchor: String) {
        if expanded.contains(anchor) { expanded.remove(anchor) } else { expanded.insert(anchor) }
    }

    /// The shared catalog's anchors, in display order.
    static var anchors: [String] { HelpCatalog.shared.faq.map(\.id) }
}

/// Settings > Help & FAQ, and where an education sheet's "Open FAQ" lands.
///
/// The list is the shared `HelpCatalog.faq`, the same twelve questions in the
/// same order as Android's `FaqScreen`. Tapping a question opens or closes its
/// answer; a screen opened with an anchor shows that answer open and scrolled
/// into view.
struct FaqView: View {
    let theme: Theme
    @State private var expansion: FaqExpansion

    /// - Parameter initialAnchor: the entry to open on arrival; nil opens the
    ///   list collapsed.
    init(theme: Theme, initialAnchor: String? = nil) {
        self.theme = theme
        _expansion = State(wrappedValue: FaqExpansion(initialAnchor: initialAnchor))
    }

    private var entries: [FaqAnchor] { HelpCatalog.shared.faq }

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                VStack(spacing: 0) {
                    ForEach(entries, id: \.id) { entry in
                        row(entry)
                        Divider()
                    }
                }
            }
            .task {
                guard let target = expansion.scrollTarget else { return }
                // After the first layout, so the open answer has its height.
                try? await Task.sleep(for: .milliseconds(150))
                withAnimation { proxy.scrollTo(target, anchor: .top) }
            }
        }
        .background(theme.background)
        .navigationTitle(FaqCopy.screenTitle)
        .navigationBarTitleDisplayMode(.inline)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("faq.root")
    }

    private func row(_ entry: FaqAnchor) -> some View {
        let isOpen = expansion.isExpanded(entry.id)
        return VStack(alignment: .leading, spacing: 8) {
            Button {
                withAnimation(.easeInOut(duration: 0.2)) { expansion.toggle(entry.id) }
            } label: {
                HStack(alignment: .firstTextBaseline, spacing: 12) {
                    Text(FaqCopy.title(for: entry))
                        .font(.headline)
                        .multilineTextAlignment(.leading)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    Image(systemName: isOpen ? "chevron.up" : "chevron.down")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.secondary)
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityValue(isOpen ? FaqCopy.expanded : FaqCopy.collapsed)
            .accessibilityIdentifier("faq.entry.\(entry.id)")

            if isOpen {
                Text(FaqCopy.body(for: entry))
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("faq.body.\(entry.id)")
            }
        }
        .padding(.horizontal, 16)
        .padding(.vertical, 12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .id(entry.id)
    }
}
