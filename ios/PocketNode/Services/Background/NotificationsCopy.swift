import Foundation

/// The words of the wallet notifications opt-in: the onboarding step, the
/// Settings section, the one-time Home card and the help note. Kept in one
/// place so a test can pin them.
enum NotificationsCopy {
    // MARK: Onboarding step
    static var stepTitle: String {
        String(localized: "notifications.step_title", defaultValue: "Get notified about your wallet?", comment: "Wallet notifications: step title")
    }
    static var stepBody: String {
        String(localized: "notifications.step_body", defaultValue: "Pocket Node can check the chain now and then while the app is closed, and tell you when CKB arrives or a Nervos DAO withdrawal is ready to unlock.", comment: "Wallet notifications: step body")
    }
    static var stepBody2: String {
        String(localized: "notifications.step_body2", defaultValue: "Your iPhone decides when these checks run, so a notification can arrive late. Notifications never show amounts or wallet names.", comment: "Wallet notifications: step body2")
    }
    static var turnOn: String {
        String(localized: "notifications.turn_on", defaultValue: "Turn on notifications", comment: "Wallet notifications: turn on")
    }
    static var notNow: String {
        String(localized: "notifications.not_now", defaultValue: "Not now", comment: "Wallet notifications: not now")
    }
    static var denied: String {
        String(localized: "notifications.denied", defaultValue: "Notifications are off for Pocket Node. You can turn them on in iPhone Settings.", comment: "Wallet notifications: denied")
    }
    static var openSettings: String {
        String(localized: "notifications.open_settings", defaultValue: "Open Settings", comment: "Wallet notifications: open settings")
    }
    static var continueTitle: String {
        String(localized: "notifications.continue_title", defaultValue: "Continue", comment: "Wallet notifications: continue title")
    }

    // MARK: Settings
    static var sectionTitle: String {
        String(localized: "notifications.section_title", defaultValue: "Notifications", comment: "Wallet notifications: section title")
    }
    static var toggleTitle: String {
        String(localized: "notifications.toggle_title", defaultValue: "Wallet notifications", comment: "Wallet notifications: toggle title")
    }
    static var footer: String {
        String(localized: "notifications.footer", defaultValue: "Tells you when CKB arrives or a Nervos DAO withdrawal is ready to unlock. Checks run when your iPhone allows, so they can be late.", comment: "Wallet notifications: footer")
    }
    static var systemOff: String {
        String(localized: "notifications.system_off", defaultValue: "Notifications are off in iPhone Settings.", comment: "Wallet notifications: system off")
    }
    static var refreshOff: String {
        String(localized: "notifications.refresh_off", defaultValue: "Background App Refresh is off for Pocket Node, so notifications only come after you open the app.", comment: "Wallet notifications: refresh off")
    }
    static var lowPower: String {
        String(localized: "notifications.low_power", defaultValue: "Low Power Mode is on. Background checks are paused.", comment: "Wallet notifications: low power")
    }
    static var coverage: String {
        String(localized: "notifications.coverage", defaultValue: "Covers up to 3 wallets that are syncing. Other wallets are checked when you open them.", comment: "Wallet notifications: coverage")
    }

    // MARK: Home card
    static var cardTitle: String {
        String(localized: "notifications.card_title", defaultValue: "Get notified when CKB arrives?", comment: "Wallet notifications: card title")
    }
    static var cardBody: String {
        String(localized: "notifications.card_body", defaultValue: "Pocket Node can tell you about received CKB and Nervos DAO unlocks while the app is closed.", comment: "Wallet notifications: card body")
    }
    static var cardTurnOn: String {
        String(localized: "notifications.card_turn_on", defaultValue: "Turn on", comment: "Wallet notifications: card turn on")
    }
    static var cardNoThanks: String {
        String(localized: "notifications.card_no_thanks", defaultValue: "No thanks", comment: "Wallet notifications: card no thanks")
    }

    // MARK: Help
    static var helpTitle: String {
        String(localized: "notifications.help_title", defaultValue: "What do wallet notifications tell me?", comment: "Wallet notifications: help title")
    }
    static var helpBody: String {
        String(localized: "notifications.help_body", defaultValue: "When wallet notifications are on, Pocket Node tells you when CKB arrives or a Nervos DAO withdrawal is ready to unlock. Notifications never show amounts or wallet names, so nothing private appears on your lock screen. Open the app to see the details.", comment: "Wallet notifications: help body")
    }
    static var helpLate: String {
        String(localized: "notifications.help_late", defaultValue: "The checks run in the background, so a notification can arrive late. Your iPhone decides when the app gets to run.", comment: "Wallet notifications: help late")
    }
    static var helpOlderCoin: String {
        String(localized: "notifications.help_older_coin", defaultValue: "One thing to know: a payment you send from an older coin can sometimes show as CKB received. Nothing is wrong with your funds. A sync that starts further back fixes the wording.", comment: "Wallet notifications: help older coin")
    }

    static var all: [String] {
        [
        stepTitle, stepBody, stepBody2, turnOn, notNow, denied, openSettings, continueTitle,
        sectionTitle, toggleTitle, footer, systemOff, refreshOff, lowPower, coverage,
        cardTitle, cardBody, cardTurnOn, cardNoThanks, helpTitle, helpBody, helpLate, helpOlderCoin,
        ]
    }

    static var receivedTitle: String {
        String(localized: "notifications.post.received_title", defaultValue: "CKB received", comment: "Notification title: CKB arrived in a wallet. Never shows an amount or a wallet name")
    }
    static var receivedBodyMany: String {
        String(localized: "notifications.post.received_body_many", defaultValue: "New payments arrived. Open Pocket Node to see the details.", comment: "Notification body: several payments arrived")
    }
    static var receivedBody: String {
        String(localized: "notifications.post.received_body", defaultValue: "Open Pocket Node to see the details.", comment: "Notification body: one payment arrived")
    }
    static var daoUnlockTitle: String {
        String(localized: "notifications.post.dao_title", defaultValue: "Nervos DAO unlock ready", comment: "Notification title: a Nervos DAO withdrawal can be unlocked")
    }
    static var daoUnlockBody: String {
        String(localized: "notifications.post.dao_body", defaultValue: "A withdrawal can be unlocked now. Open Pocket Node to unlock it.", comment: "Notification body: a Nervos DAO withdrawal can be unlocked")
    }
}
