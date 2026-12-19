@preconcurrency import PocketNodeCore
import Foundation

/// The words of the FAQ. The entries, their order and their anchors come from
/// the shared `HelpCatalog` (Android's FAQ reads the same list); this file only
/// holds the text, one literal key per entry because the string-catalog scan
/// reads literals. `HelpCatalogCopyTests` fails when an anchor has no title or
/// no body, in any of the four languages.
///
/// Three answers are worded for iOS instead of ported: `close_during_sync`
/// (no background sync switch here, iOS pauses the app), `imported_funds` (no
/// "Scan other addresses" yet) and `notifications` (the iPhone decides when
/// checks run). The other nine are Android's text and translations as they are.
enum FaqCopy {
    static var screenTitle: String {
        String(localized: "faq.screen_title", defaultValue: "Help & FAQ", comment: "FAQ screen title")
    }
    static var settingsRow: String {
        String(localized: "settings.help_faq", defaultValue: "Help & FAQ", comment: "Settings row that opens the FAQ")
    }
    static var expanded: String {
        String(localized: "faq.expanded", defaultValue: "Expanded", comment: "Accessibility value of an FAQ question whose answer is showing")
    }
    static var collapsed: String {
        String(localized: "faq.collapsed", defaultValue: "Collapsed", comment: "Accessibility value of an FAQ question whose answer is hidden")
    }

    static func title(for anchor: FaqAnchor) -> String {
        switch anchor.id {
        case "sync":
            return String(localized: "faq.sync_title", defaultValue: "Why is the app syncing?", comment: "FAQ question")
        case "sync_mode":
            return String(localized: "faq.sync_mode_title", defaultValue: "Which sync mode should I pick?", comment: "FAQ question")
        case "block_height":
            return String(localized: "faq.block_height_title", defaultValue: "What is a block height?", comment: "FAQ question")
        case "activity":
            return String(localized: "faq.activity_title", defaultValue: "Why doesn't my balance update instantly?", comment: "FAQ question")
        case "pending":
            return String(localized: "faq.pending_title", defaultValue: "What does \"Pending\" mean on a transaction?", comment: "FAQ question")
        case "confirmations":
            return String(localized: "faq.confirmations_title", defaultValue: "What are confirmations?", comment: "FAQ question")
        case "balance_delay":
            return String(localized: "faq.balance_delay_title", defaultValue: "I just received CKB. Why don't I see it yet?", comment: "FAQ question")
        case "safe_during_sync":
            return String(localized: "faq.safe_during_sync_title", defaultValue: "Is my CKB safe while the app is syncing?", comment: "FAQ question")
        case "close_during_sync":
            return String(localized: "faq.close_during_sync_title", defaultValue: "What happens if I close the app during sync?", comment: "FAQ question")
        case "internet_required":
            return String(localized: "faq.internet_required_title", defaultValue: "Why does the app need internet?", comment: "FAQ question")
        case "imported_funds":
            return String(localized: "faq.imported_funds_title", defaultValue: "I imported a phrase from another wallet and my balance looks wrong", comment: "FAQ question")
        case "notifications":
            return String(localized: "faq.notifications_title", defaultValue: "What do wallet notifications tell me?", comment: "FAQ question")
        default:
            return ""
        }
    }

    static func body(for anchor: FaqAnchor) -> String {
        switch anchor.id {
        case "sync":
            return String(localized: "faq.sync_body", defaultValue: "Pocket Node runs a CKB light client on your phone. There is no central server you have to trust. To know your balance and your history, the app needs to download a portion of the blockchain. The first sync takes a couple of minutes. After that, updates are quick while the app is open. iOS pauses the app soon after you leave it, so it catches up again when you come back.", comment: "FAQ answer")
        case "sync_mode":
            return String(localized: "faq.sync_mode_body", defaultValue: "If this is your first wallet, pick New wallet: there is no past activity to find. If you used a CKB wallet in the last month, Recent activity is the right pick. From a specific block is for users restoring a wallet older than a month and who know roughly when they started. All history downloads everything since CKB launched and is slow. Only pick it if you actually need every transaction.", comment: "FAQ answer")
        case "block_height":
            return String(localized: "faq.block_height_body", defaultValue: "A block is one batch of transactions on the blockchain. The block height is just the count of how many blocks exist so far: block 1 is the first block ever, block 18,300,000 is much more recent. You do not need to memorise these numbers; the app uses them only to know how far along the sync is.\n\nIf you are importing an older wallet, the height you start from matters. Pick a height at or before your very first transaction so the app can see your whole history. Balances and past amounts are only exact when the sync reaches back to when your funds first arrived.", comment: "FAQ answer")
        case "activity":
            return String(localized: "faq.activity_body", defaultValue: "Your phone has to hear about a transaction from the network before showing it. New transactions usually appear within seconds. If something looks out of date, pull down on Activity to refresh; if the app is still syncing, wait for the sync to finish first.", comment: "FAQ answer")
        case "pending":
            return String(localized: "faq.pending_body", defaultValue: "Pending means the transaction outcome is unresolved. Confirmation time varies, and a transaction may remain pending if the network cannot confirm its status. Keep syncing and check its details. Do not resend while it is pending; elapsed time alone does not mean it failed.", comment: "FAQ answer")
        case "confirmations":
            return String(localized: "faq.confirmations_body", defaultValue: "Once your transaction is in a block, more blocks are added on top of it over time. Each new block is one confirmation. More confirmations means it is increasingly impossible to reverse. For most everyday amounts, one or two confirmations is enough.", comment: "FAQ answer")
        case "balance_delay":
            return String(localized: "faq.balance_delay_body", defaultValue: "Your phone has to hear about the incoming transaction from the network. Keep the app open: Home updates your balance on its own as the sync moves, and you can pull down on Activity to refresh the list. If the sender just sent it seconds ago, give it a minute. Most transactions show up almost immediately, but the network can be busy.", comment: "FAQ answer")
        case "safe_during_sync":
            return String(localized: "faq.safe_during_sync_body", defaultValue: "Yes. Your CKB lives on the blockchain, not in the app. Sync only catches your phone up on what already happened. Closing the app, restarting your phone, or being offline does not put your funds at risk. Only losing your recovery phrase does.", comment: "FAQ answer")
        case "close_during_sync":
            return String(localized: "faq.close_during_sync_body", defaultValue: "Sync resumes from where it left off the next time you open the app. You can close the app, lock your iPhone, or switch apps at any time. iOS pauses Pocket Node soon after you leave it, so most of the syncing happens while the app is open. If wallet notifications are on, your iPhone may run short checks in the background, but it decides when.", comment: "FAQ answer")
        case "internet_required":
            return String(localized: "faq.internet_required_body", defaultValue: "To check the blockchain itself, your phone has to talk to other CKB nodes around the world. The app does not send your private keys anywhere. Those stay on your phone. Without internet, the app can show you your last known balance but cannot send or receive new transactions.", comment: "FAQ answer")
        case "imported_funds":
            return String(localized: "faq.imported_funds_body", defaultValue: "Wallet apps like Neuron create many addresses from one recovery phrase and quietly rotate between them, including hidden change addresses. Pocket Node currently watches one address per account, so funds sitting on those other addresses do not show up here. That is why your balance can look lower than expected, and why a send can appear as a large negative amount with nothing received back: the change went to a sister address this app does not watch yet.\n\nYour funds are not lost. They are still controlled by your recovery phrase and nothing has left it. You can see and move them by opening the same phrase in the other wallet app.\n\nThere is a second reason amounts can look off. If this wallet received funds well before you imported it and the sync did not start far enough back, Pocket Node cannot see those older coins or correctly value the transactions that later spent them, so an old send can even look like money coming in. The fix is to sync from further back: set the sync to From a specific block at or before your first ever transaction, or All history, when you import, or change it later in Settings, Sync options. Once the sync covers your full history, balances and amounts are exact.", comment: "FAQ answer")
        case "notifications":
            return String(localized: "faq.notifications_body", defaultValue: "When wallet notifications are on, Pocket Node tells you when CKB arrives or a Nervos DAO withdrawal is ready to unlock. Notifications never show amounts or wallet names, so nothing private appears on your lock screen. Open the app to see the details.\n\nThe checks run in the background, so a notification can arrive late. Your iPhone decides when the app gets to run.\n\nOne thing to know: a payment you send from an older coin can sometimes show as CKB received. Nothing is wrong with your funds. A sync that starts further back fixes the wording.", comment: "FAQ answer")
        default:
            return ""
        }
    }
}
