import Foundation
@preconcurrency import PocketNodeCore

/// Every word of the network switch: the Settings dialog and the restart screen.
enum NetworkSwitchCopy {
    static func confirmTitle(_ target: NetworkType) -> String {
        let name = NetworkNames.title(target.name)
        return String(localized: "network_switch.confirm_title", defaultValue: "Switch to CKB \(name)?", comment: "Network switch dialog title. The argument is Mainnet or Testnet")
    }
    static func confirmBody(running: NetworkType) -> String {
        let name = NetworkNames.title(running.name)
        return String(localized: "network_switch.confirm_body", defaultValue: "Pocket Node needs to close and open again to switch. Your wallets and your \(name) data stay on this iPhone, and you can switch back at any time.", comment: "Network switch dialog body. The argument is the current network, Mainnet or Testnet")
    }
    static func unfinishedWarning(running: NetworkType) -> String {
        let name = NetworkNames.title(running.name)
        return String(localized: "network_switch.unfinished_warning", defaultValue: "A payment or Nervos DAO step on \(name) is still waiting. It continues when you switch back.", comment: "Extra paragraph in the network switch dialog. The argument is the current network, Mainnet or Testnet")
    }
    static var confirmButton: String {
        String(localized: "network_switch.confirm_button", defaultValue: "Switch", comment: "Network switch dialog button that saves the choice")
    }
    static var refusedTitle: String {
        String(localized: "network_switch.refused_title", defaultValue: "Can't switch network yet", comment: "Title of the dialog that refuses a network switch")
    }
    static func refusal(_ refusal: NetworkSwitchModel.Refusal, running: NetworkType) -> String {
        switch refusal {
        case .busy(let reason):
            return reason.message
        case .unreadable:
            return String(localized: "network_switch.refused_unreadable", defaultValue: "Pocket Node could not check for unfinished payments. Try again in a moment.", comment: "Network switch refused: the wallet's records could not be read")
        }
    }
    static var restartTitle: String {
        String(localized: "network_switch.restart_title", defaultValue: "Restart to finish", comment: "Title of the screen shown after choosing another network")
    }
    static func restartInstruction(_ target: NetworkType) -> String {
        let name = NetworkNames.title(target.name)
        return String(localized: "network_switch.restart_instruction", defaultValue: "Open the app switcher, swipe Pocket Node away, then open it again to continue on CKB \(name).", comment: "How to close and reopen the app. The argument is the chosen network, Mainnet or Testnet")
    }
    static var reopenTitle: String {
        String(localized: "network_switch.reopen_title", defaultValue: "Restart needed", comment: "Title of the screen shown when the saved network differs from the one the app is running on")
    }
    static func reopenInstruction(_ target: NetworkType) -> String {
        let name = NetworkNames.title(target.name)
        return String(localized: "network_switch.reopen_instruction", defaultValue: "Pocket Node needs to be closed and opened again to continue on CKB \(name). Open the app switcher, swipe Pocket Node away, then open it again.", comment: "Shown when the saved network differs from the one the app is running on. The argument is the saved network, Mainnet or Testnet")
    }
    static func stay(_ running: NetworkType) -> String {
        let name = NetworkNames.title(running.name)
        return String(localized: "network_switch.stay", defaultValue: "Stay on \(name)", comment: "Button that cancels a network switch. The argument is the current network, Mainnet or Testnet")
    }
}

/// What the Settings network dialog is showing.
enum NetworkSwitchAlert: Equatable {
    case confirm(running: NetworkType, target: NetworkType, hasUnfinishedWork: Bool)
    case refused(NetworkSwitchModel.Refusal, running: NetworkType)

    var title: String {
        switch self {
        case .confirm(_, let target, _): return NetworkSwitchCopy.confirmTitle(target)
        case .refused: return NetworkSwitchCopy.refusedTitle
        }
    }

    var message: String {
        switch self {
        case .confirm(let running, _, let hasUnfinishedWork):
            let body = NetworkSwitchCopy.confirmBody(running: running)
            guard hasUnfinishedWork else { return body }
            return body + "\n\n" + NetworkSwitchCopy.unfinishedWarning(running: running)
        case .refused(let refusal, let running): return NetworkSwitchCopy.refusal(refusal, running: running)
        }
    }
}
