import Foundation

/// Storage seam for `BackupViewModel` and the restore hint export: lets tests
/// substitute a store that has no record or throws from `update`, without
/// touching a real `WalletStore` file on disk. `WalletStore` conforms via the
/// extension below; production code never sees this protocol name.
///
/// There is no plain save here on purpose: a flow that started for one wallet
/// changes that wallet's record by id (``update(id:_:)``), never whichever
/// wallet happens to be active when it finishes.
protocol WalletRecordStoring {
    /// The active wallet's record.
    func load() -> WalletRecord?
    /// The listed record with this id.
    func record(id: String) -> WalletRecord?
    /// Changes one listed record; never creates a list or adds a wallet.
    func update(id: String, _ change: (WalletRecord) -> WalletRecord) throws
}

extension WalletStore: WalletRecordStoring {}
