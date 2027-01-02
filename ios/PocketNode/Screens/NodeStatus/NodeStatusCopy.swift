import Foundation
@preconcurrency import PocketNodeCore

/// Every word the Node Status screen shows that is not a value read from the light client.
enum NodeStatusCopy {
    static var sectionNode: String {
        String(localized: "node.section_node", defaultValue: "Node", comment: "Node status section header")
    }
    static var rowStatus: String {
        String(localized: "node.row_status", defaultValue: "Status", comment: "Node status row label")
    }
    static var rowNetwork: String {
        String(localized: "node.row_network", defaultValue: "Network", comment: "Node status row label")
    }
    /// "CKB Mainnet" or "CKB Testnet": the network the node was started on,
    /// named through `NetworkNames.title`.
    static func network(_ network: NetworkType) -> String {
        let name = NetworkNames.title(network.name)
        return String(localized: "node.network_value", defaultValue: "CKB \(name)", comment: "Node status: the network the light client runs on. The argument is Mainnet or Testnet")
    }
    static var sectionChain: String {
        String(localized: "node.section_chain", defaultValue: "Chain", comment: "Node status section header")
    }
    static var rowTipBlock: String {
        String(localized: "node.row_tip_block", defaultValue: "Tip block", comment: "Node status row label: the newest block number")
    }
    static var rowTipHash: String {
        String(localized: "node.row_tip_hash", defaultValue: "Tip hash", comment: "Node status row label: the newest block hash")
    }
    static var rowPeers: String {
        String(localized: "node.row_peers", defaultValue: "Peers", comment: "Node status row label: connected peer count")
    }
    static var sectionLastError: String {
        String(localized: "node.section_last_error", defaultValue: "Last error", comment: "Node status section header")
    }
    static var sectionAppErrors: String {
        String(localized: "node.section_app_errors", defaultValue: "App errors", comment: "Node status section header: failures the app recorded")
    }
    static var appErrorsEmpty: String {
        String(localized: "node.app_errors_empty", defaultValue: "No app errors recorded", comment: "Node status: shown when no app error has been recorded")
    }
    static var appErrorsCopyAll: String {
        String(localized: "node.app_errors_copy_all", defaultValue: "Copy all", comment: "Node status button that copies every recorded app error")
    }
    static var appErrorsClear: String {
        String(localized: "node.app_errors_clear", defaultValue: "Clear", comment: "Node status button that deletes the recorded app errors")
    }
    static var start: String {
        String(localized: "node.start", defaultValue: "Start", comment: "Node status button that starts the light client")
    }
    static var stop: String {
        String(localized: "node.stop", defaultValue: "Stop", comment: "Node status button that stops the light client")
    }
    static var relaunchNotice: String {
        String(localized: "node.relaunch_notice", defaultValue: "The node stays stopped until you relaunch the app.", comment: "Node status footer after stopping the node")
    }
    static var title: String {
        String(localized: "node.title", defaultValue: "Node Status", comment: "Node status screen title")
    }
}
