import SwiftUI

/// The app-wide unlock gate, shown by `RootView` whenever the session is
/// locked and a PIN exists.
///
/// Mirrors Android's `AuthScreen` plus `PinEntryScreen`: biometrics when the
/// user has opted in, the 6-digit pad either way, the attempts remaining, a
/// live countdown while locked out, and the reset-and-restore explanation once
/// the permanent lock is reached.
///
/// Dependencies are passed rather than read from the environment so the view
/// can be rendered against a throwaway Keychain in a test.
struct LockView: View {
    let auth: AuthService
    /// Opens Forgot PIN. Nil hides the link.
    var onForgotPin: (() -> Void)? = nil

    /// Direct instead of `auth.pin` so the observation is on the service whose
    /// properties this view actually reads.
    private var pin: PinService { auth.pin }

    @Environment(\.scenePhase) private var scenePhase

    @State private var digits = ""
    @State private var errorMessage: String?
    @State private var errorToken = 0
    @State private var isVerifying = false
    /// Drives the lockout countdown. Only runs while a lockout is active.
    @State private var ticker: Task<Void, Never>?
    /// Set once the first refresh has been attempted, clean or not.
    @State private var didAttemptLoad = false

    var body: some View {
        VStack(spacing: 32) {
            header

            switch PinGateContent.resolve(
                hasLoadedState: pin.hasLoadedState,
                didAttemptLoad: didAttemptLoad,
                isPermanentlyLocked: pin.isPermanentlyLocked
            ) {
            case .loading:
                loading
            case .permanentLock:
                permanentLock
            case .pad:
                PinEntryView(
                    title: AuthCopy.enterPin,
                    subtitle: nil,
                    footnote: footnote,
                    error: errorMessage,
                    errorToken: errorToken,
                    isBusy: isVerifying,
                    isEnabled: !pin.isLockedOut,
                    digits: $digits,
                    onComplete: { entered in Task { await submit(entered) } }
                )

                if auth.canUseBiometrics {
                    Button {
                        Task { await auth.unlockWithBiometrics() }
                    } label: {
                        Label(
                            SettingsCopy.unlockWith(auth.biometricAvailability.displayName),
                            systemImage: auth.biometricAvailability.symbolName
                        )
                    }
                    .buttonStyle(.bordered)
                    .accessibilityIdentifier("lock.biometric")
                }

                if didAttemptLoad {
                    forgotPinLink(prominent: pin.remainingAttempts <= 2)
                }
            }

            Spacer(minLength: 0)
        }
        .padding(.horizontal, 32)
        .padding(.top, 48)
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .top)
        // See `HomeView`: without this the identifier would be pushed down
        // onto every key of the pin pad, replacing `pin.key.*`.
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("lock.root")
        .task {
            await auth.refresh()
            didAttemptLoad = true
            startTickerIfNeeded()
            // Offer the sensor straight away, as Android does on `AuthScreen`,
            // so the common case is one glance rather than six taps. Skipped
            // once the PIN is permanently locked, which `canUseBiometrics`
            // already accounts for.
            if auth.canUseBiometrics {
                await auth.unlockWithBiometrics()
            }
        }
        // A store that could not be read at launch (a prewarm before the first
        // device unlock) becomes readable once the user unlocks the phone, and
        // the app is brought forward right after. Re-reading here is what turns
        // an `unknown` presence into a real answer without a relaunch.
        .onChange(of: scenePhase) { _, phase in
            guard phase == .active else { return }
            Task { await auth.refresh() }
        }
        .onDisappear { stopTicker() }
    }

    private var header: some View {
        VStack(spacing: 12) {
            Image(systemName: "lock.fill")
                .font(.system(size: 36))
                .foregroundStyle(.secondary)
                .accessibilityLabel(AuthCopy.locked)

            // i18n-allow: the app's name is a brand
            Text(verbatim: "Pocket Node")
                .font(.title.weight(.semibold))

            Text(AuthCopy.walletLocked)
                .font(.subheadline)
                .foregroundStyle(.secondary)

            if let message = auth.biometricMessage {
                Text(message)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            }

            if let notice = auth.lockNotice {
                Text(notice)
                    .font(.footnote)
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
                    .accessibilityIdentifier("lock.notice")
            }
        }
    }

    /// A neutral stand-in while the PIN's failure state is read.
    private var loading: some View {
        ProgressView()
            .padding(.top, 16)
            .accessibilityLabel(CommonCopy.loading)
            .accessibilityIdentifier("lock.loading")
    }

    /// Reached after 10 cumulative failures. There is no timer to wait out:
    /// the way back is Forgot PIN, which erases this iPhone's wallets so they
    /// can be restored from their recovery phrases.
    private var permanentLock: some View {
        VStack(spacing: 16) {
            Text(AuthCopy.permanentLockTitle)
                .font(.title3.weight(.semibold))

            Text(AuthCopy.permanentLockBody)
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)

            forgotPinLink(prominent: true)
        }
        .padding(.top, 16)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("lock.permanent")
    }

    /// "Forgot PIN?": a plain link, or a bordered button that says what it
    /// does once few attempts are left and on the permanent lock.
    @ViewBuilder
    private func forgotPinLink(prominent: Bool) -> some View {
        if let onForgotPin {
            if prominent {
                Button(action: onForgotPin) {
                    Text(AuthCopy.forgotPinProminent)
                        .multilineTextAlignment(.center)
                }
                .buttonStyle(.bordered)
                .tint(.red)
                .accessibilityIdentifier("lock.forgotPin")
            } else {
                Button(AuthCopy.forgotPinLink, action: onForgotPin)
                    .font(.footnote)
                    .accessibilityIdentifier("lock.forgotPin")
            }
        }
    }

    /// The neutral status line under the dots: the countdown while locked out,
    /// otherwise how many tries are left.
    private var footnote: String? {
        if pin.isLockedOut { return AuthCopy.countdown(pin.lockoutRemainingSeconds) }
        if errorMessage != nil { return nil }
        let remaining = pin.remainingAttempts
        guard remaining < PinService.maxAttempts else { return nil }
        return AuthCopy.attemptsRemaining(remaining)
    }

    private func submit(_ entered: String) async {
        guard !isVerifying else { return }
        isVerifying = true
        errorMessage = nil
        let generation = auth.lockGeneration
        let unlocked = await auth.unlock(pin: entered)
        isVerifying = false
        digits = ""

        guard !unlocked else {
            stopTicker()
            return
        }
        // The app went to the background while the PIN was being checked, so
        // the session stayed locked whatever the result. Show the plain lock
        // screen rather than an error, but keep the countdown running in case
        // that attempt started a lockout.
        guard auth.lockGeneration == generation else {
            startTickerIfNeeded()
            return
        }

        errorToken += 1
        errorMessage = AuthCopy.pinFailure(auth: auth)
        startTickerIfNeeded()
    }

    /// Re-reads the policy once a second so the countdown ticks down and the
    /// pad re-enables the moment the lockout expires. A refresh is six Keychain
    /// reads and no KDF, and the task stops as soon as the lockout is over.
    private func startTickerIfNeeded() {
        guard pin.isLockedOut, ticker == nil else { return }
        ticker = Task {
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(1))
                if Task.isCancelled { return }
                await pin.refresh()
                if !pin.isLockedOut {
                    // The wait is over; clear the stale countdown text.
                    errorMessage = nil
                    stopTicker()
                    return
                }
            }
        }
    }

    private func stopTicker() {
        ticker?.cancel()
        ticker = nil
    }
}

/// What a PIN gate (``LockView``, the step-up challenge sheet) shows in place
/// of the pad. Pure so the rule can be tested without rendering a view.
enum PinGateContent: Equatable {
    /// Before the first refresh: the permanent-lock flag is still the
    /// placeholder `false` the service seeds, and the pad would flash on the
    /// first frame of a cold start after a permanent lock.
    case loading
    case permanentLock
    case pad

    /// Waits only for the first refresh to be attempted, not for one that
    /// reads cleanly. A read that keeps coming back dirty (a damaged
    /// failure counter, say) would otherwise hold a spinner up for good,
    /// although `PinService.verify` still checks a PIN against it, and a
    /// match heals the counter. The biometric button has its own, stricter
    /// rule (`AuthService.canUseBiometrics` needs a clean read).
    static func resolve(hasLoadedState: Bool, didAttemptLoad: Bool, isPermanentlyLocked: Bool) -> PinGateContent {
        guard hasLoadedState || didAttemptLoad else { return .loading }
        return isPermanentlyLocked ? .permanentLock : .pad
    }
}
