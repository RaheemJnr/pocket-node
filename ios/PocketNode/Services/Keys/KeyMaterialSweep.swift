import Foundation

/// Deletes every Secure Enclave key Pocket Node owns: the legacy-tag key and
/// one per wallet.
///
/// The two lines both erasers share: the reinstall wipe (``InstallMarker``),
/// which hands in the tags it already listed, and Forgot PIN
/// (``WalletKeyStore/eraseAllKeyMaterial()``). Each caller keeps its own
/// guards and its own order around it; this is only the loop.
///
/// Best effort per key: a key that will not delete is left, and with no
/// envelope beside it a stray key decrypts nothing.
enum KeyMaterialSweep {
    static func deleteOwnedKeys(wrappers: any KeyWrapperProviding, tags: [String]) {
        let namespace = wrappers.namespace
        try? wrappers.wrapper(forTag: namespace.legacyTag).deleteKey()
        for tag in tags where tag != namespace.legacyTag && namespace.owns(tag) {
            try? wrappers.wrapper(forTag: tag).deleteKey()
        }
    }
}
