import SwiftUI

extension View {
    /// Addresses, hashes and other machine strings are typeset as `zxx` (no
    /// linguistic content), which has no hyphenation, so a UI language that
    /// hyphenates (Spanish did, and English typesetting does too) never breaks
    /// one with a "-" a reader could copy or misread as part of it. The text
    /// still wraps, at any character. Every monospaced text gets this;
    /// `MachineTextGuardTests` keeps it that way.
    func machineText(_ isEnabled: Bool = true) -> some View {
        typesettingLanguage(Locale.Language(identifier: "zxx"), isEnabled: isEnabled)
    }
}
