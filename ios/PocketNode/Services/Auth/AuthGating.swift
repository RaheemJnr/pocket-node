import Foundation

/// The re-authentication gate in front of one sensitive action.
///
/// `AuthService` conforms directly: its `requireAuth(reason:)` has this exact
/// shape. Tests substitute a stub so the gate can be exercised without a PIN
/// pad or a biometric prompt.
///
/// It lives here rather than beside its first caller because it no longer has
/// one first caller. `BackupViewModel` asks it before decrypting the recovery
/// phrase and `SendService` asks it before reaching a key, and a service
/// depending on a protocol declared inside a screen is a layering the code map
/// is right to flag. The two conformances and the stub are unchanged; only the
/// file moved.
@MainActor
protocol AuthGating: AnyObject {
    func requireAuth(reason: String) async -> Bool
    /// ``requireAuth(reason:)`` that tells the user's refusal from an
    /// interruption and returns the evaluated biometric context for the key
    /// unwrap to reuse (one Face ID prompt per action).
    func requireAuthGrant(reason: String) async -> AuthGrant
    /// ``requireAuthGrant(reason:)`` for an action that unwraps the wallet key
    /// right after this step (send, phrase reveal, DAO, restore hint export).
    /// When iOS itself will prompt for that key, the app's own PIN is skipped
    /// and the user answers one system prompt, not two. Actions that never
    /// touch the key keep ``requireAuthGrant(reason:)``. `keyID` is the key of
    /// the wallet the action targets, which is not always the active one.
    func requireKeyAuthGrant(reason: String, keyID: WalletKeyID?) async -> AuthGrant
    /// Bumped on every session lock. A reveal records it before prompting and
    /// drops its result if it moved, so a phrase never lands behind the lock.
    ///
    /// `SendService` does not check it, on purpose: a send the user approved
    /// should finish even if the app is backgrounded and locks while it signs
    /// and broadcasts, and it puts no secret on screen for the lock to hide.
    var lockGeneration: Int { get }
}

extension AuthService: AuthGating {}

extension AuthGating {
    /// For gates with no key prompt to defer to: the plain grant.
    func requireKeyAuthGrant(reason: String, keyID: WalletKeyID?) async -> AuthGrant {
        await requireAuthGrant(reason: reason)
    }

    /// For gates with no context to give: the Bool answer, every refusal read
    /// as the user's own.
    func requireAuthGrant(reason: String) async -> AuthGrant {
        await requireAuth(reason: reason) ? .granted(nil) : .declined
    }
}
