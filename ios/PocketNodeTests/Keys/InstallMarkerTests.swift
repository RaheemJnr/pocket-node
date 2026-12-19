import XCTest

@testable import PocketNode

/// The reinstall wipe, driven directly rather than through `AppContainer`, so no
/// light client starts up during the test.
final class InstallMarkerTests: XCTestCase {
    private let suiteName = "com.rjnr.pocketnode.tests.installMarker"
    private let service = "com.rjnr.pocketnode.tests.installMarker.keys"

    private var defaults: UserDefaults!
    private var keychain: FailingKeyValueStore!
    private var wrappers: TestKeyWrappers!
    private var marker: InstallMarker!
    /// The app container's folder for this test: `wallet.json` and the file
    /// marker. Empty, as on a fresh install, unless a test puts them there.
    private var directory: URL!

    override func setUp() {
        super.setUp()
        UserDefaults.standard.removePersistentDomain(forName: suiteName)
        defaults = UserDefaults(suiteName: suiteName)
        keychain = FailingKeyValueStore(service: service)
        wrappers = TestKeyWrappers()
        directory = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.installMarker-\(UUID().uuidString)")
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        marker = InstallMarker(defaults: defaults, directory: directory, protectedDataAvailable: { true })
        try? keychain.deleteAll()
    }

    private var fileMarker: URL { directory.appendingPathComponent(InstallMarker.fileMarkerName) }
    private var walletFile: URL { directory.appendingPathComponent("wallet.json") }

    override func tearDown() {
        keychain.failDeletes(false)
        keychain.failAccounts(nil)
        keychain.ignoreDeleteAll(false)
        try? keychain.deleteAll()
        wrappers.deleteAllKeys()
        defaults.removePersistentDomain(forName: suiteName)
        try? FileManager.default.removeItem(at: directory)
        defaults = nil
        keychain = nil
        wrappers = nil
        marker = nil
        super.tearDown()
    }

    private func makeStore() -> WalletKeyStore {
        WalletKeyStore(keychain: keychain, wrappers: wrappers)
    }

    /// A legacy envelope and its key at the legacy tag, as a build from before
    /// per-wallet keys left them.
    private func plantLegacyWallet() throws {
        let wrapped = try wrappers.legacy.wrap(Data(repeating: 0x01, count: 32))
        guard case .label(let label) = wrappers.legacy.keyLabel else { return XCTFail("no label") }
        let envelope = WalletKeyEnvelope.encode(wrappedDataKey: wrapped, ciphertext: Data(repeating: 0x02, count: 40), keyLabel: label)
        try keychain.set(envelope, account: WalletKeyAccount.legacyEnvelope)
    }

    // MARK: - Three signals decide "fresh" (review round 3)

    /// The prewarm hazard: the defaults read empty on a device that has a
    /// wallet, and the Keychain answers. `wallet.json` in the container
    /// proves the install is not fresh: nothing is wiped, and the marker is
    /// recorded in both forms.
    func testStaleEmptyDefaultsBesideWalletMetadataNeverWipes() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        try Data("{}".utf8).write(to: walletFile)

        let result = marker.check(keychain: keychain, wrappers: wrappers)

        XCTAssertEqual(result, .notFresh)
        XCTAssertTrue(marker.isRecorded)
        XCTAssertTrue(FileManager.default.fileExists(atPath: fileMarker.path), "both forms recorded")
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertTrue(wrappers.perWallet().hasKey)
    }

    /// The file marker alone proves it too, even with no `wallet.json`.
    func testStaleEmptyDefaultsBesideTheFileMarkerNeverWipes() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        try Data("1".utf8).write(to: fileMarker)

        XCTAssertFalse(marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers))

        XCTAssertTrue(marker.isRecorded)
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
    }

    /// A container whose files cannot be looked up proves nothing either way:
    /// no wipe, no record, ask again later.
    func testAnUnreadableContainerSignalNeitherWipesNorRecords() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        let blocked = FileManager.default.temporaryDirectory
            .appendingPathComponent("com.rjnr.pocketnode.tests.installMarker.blocked-\(UUID().uuidString)")
        try Data("not a directory".utf8).write(to: blocked)
        defer { try? FileManager.default.removeItem(at: blocked) }
        let blockedMarker = InstallMarker(defaults: defaults, directory: blocked, protectedDataAvailable: { true })
        XCTAssertEqual(InstallMarker.presence(of: blocked.appendingPathComponent("wallet.json"), fileManager: .default), .unknown)

        XCTAssertEqual(blockedMarker.check(keychain: keychain, wrappers: wrappers), .pending)

        XCTAssertFalse(blockedMarker.isRecorded)
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertFalse(blockedMarker.ensureRecorded(keychain: keychain, wrappers: wrappers))
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
    }

    /// A true fresh install: all three absent, readable. The wipe runs and
    /// both forms of the marker are recorded.
    func testATrueFreshInstallWipesAndRecordsBothForms() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)

        XCTAssertEqual(marker.check(keychain: keychain, wrappers: wrappers), .fresh(wiped: true))

        XCTAssertEqual(try keychain.accounts(), [])
        XCTAssertTrue(marker.isRecorded)
        XCTAssertTrue(FileManager.default.fileExists(atPath: fileMarker.path))
    }

    /// Installs recorded before the file marker existed get it on their next
    /// launch.
    func testARecordedInstallGetsTheFileMarker() {
        defaults.set(InstallMarker.currentVersion, forKey: InstallMarker.defaultsKey)
        XCTAssertFalse(FileManager.default.fileExists(atPath: fileMarker.path))

        XCTAssertEqual(marker.check(keychain: keychain, wrappers: wrappers), .recorded)

        XCTAssertTrue(FileManager.default.fileExists(atPath: fileMarker.path))
        let excluded = (try? fileMarker.resourceValues(forKeys: [.isExcludedFromBackupKey]))?.isExcludedFromBackup
        XCTAssertEqual(excluded, true)
    }

    // MARK: - No defaults write before it is safe (review round 4)

    /// Whether protected data is available, switchable by the test.
    private final class Availability: @unchecked Sendable {
        private let lock = NSLock()
        private var _value: Bool
        init(_ value: Bool) { _value = value }
        var value: Bool {
            get { lock.lock(); defer { lock.unlock() }; return _value }
            set { lock.lock(); defer { lock.unlock() }; _value = newValue }
        }
    }

    private func makeDirectoryReadOnly(_ url: URL) throws {
        try FileManager.default.setAttributes([.posixPermissions: 0o555], ofItemAtPath: url.path)
        addTeardownBlock {
            try? FileManager.default.setAttributes([.posixPermissions: 0o755], ofItemAtPath: url.path)
        }
    }

    /// Not fresh, and the container cannot take the file marker, with
    /// protected data available: the defaults are not written either, since
    /// they only ever follow the file marker. Never a wipe, and the install
    /// still counts as cleared. (Protected data unavailable is the next test.)
    func testNotFreshDoesNotWriteDefaultsWhenTheContainerIsNotWritable() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        try Data("{}".utf8).write(to: walletFile)
        try makeDirectoryReadOnly(directory)

        XCTAssertEqual(marker.check(keychain: keychain, wrappers: wrappers), .notFresh)

        XCTAssertFalse(FileManager.default.fileExists(atPath: fileMarker.path))
        XCTAssertNil(defaults.object(forKey: InstallMarker.defaultsKey), "no defaults write")
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertTrue(marker.ensureRecorded(keychain: keychain, wrappers: wrappers), "proven not fresh: cleared")
    }

    /// Not fresh while protected data is unavailable: the file marker lands,
    /// the defaults wait; a later check with protected data writes them.
    func testNotFreshWritesDefaultsOnlyOnceProtectedDataIsAvailable() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        try Data("{}".utf8).write(to: walletFile)
        let availability = Availability(false)
        let gated = InstallMarker(defaults: defaults, directory: directory, protectedDataAvailable: { availability.value })

        XCTAssertEqual(gated.check(keychain: keychain, wrappers: wrappers), .notFresh)
        XCTAssertTrue(FileManager.default.fileExists(atPath: fileMarker.path), "the file marker goes first")
        XCTAssertNil(defaults.object(forKey: InstallMarker.defaultsKey))
        XCTAssertTrue(gated.ensureRecorded(keychain: keychain, wrappers: wrappers))

        availability.value = true
        XCTAssertEqual(gated.check(keychain: keychain, wrappers: wrappers), .notFresh)
        XCTAssertTrue(gated.isRecorded)
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
    }

    /// A fresh install's wipe with protected data unavailable: the file
    /// marker alone records it, so the next check reads "not fresh" and the
    /// wallet created meanwhile is never wiped.
    func testAFreshWipeRecordedOnlyInTheFileNeverWipesTheNextWallet() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.other)
        let gated = InstallMarker(defaults: defaults, directory: directory, protectedDataAvailable: { false })

        XCTAssertEqual(gated.check(keychain: keychain, wrappers: wrappers), .fresh(wiped: true))
        XCTAssertNil(defaults.object(forKey: InstallMarker.defaultsKey))
        XCTAssertTrue(FileManager.default.fileExists(atPath: fileMarker.path))

        try await makeStore().store(WalletKeyBundle(privateKeyHex: "ccdd"), for: TestWallet.id)
        XCTAssertEqual(gated.check(keychain: keychain, wrappers: wrappers), .notFresh)
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
    }

    /// A fresh install whose file marker cannot land is not cleared: without
    /// it a later check could not tell a new wallet from a leftover. With
    /// protected data available that is a write the system refused (a full
    /// disk, say), reported as such so the user is told to free up storage
    /// rather than to unlock (review round 5).
    func testAFreshInstallWhoseFileMarkerCannotLandIsReportedAsUnwritable() throws {
        try makeDirectoryReadOnly(directory)

        XCTAssertEqual(marker.check(keychain: keychain, wrappers: wrappers), .setupFilesUnwritable)

        XCTAssertFalse(marker.isRecorded)
        XCTAssertFalse(marker.ensureRecorded(keychain: keychain, wrappers: wrappers))
        XCTAssertEqual(marker.ensureCleared(keychain: keychain, wrappers: wrappers), .setupFilesUnwritable)
    }

    /// The same without protected data: a locked container, simply pending.
    func testAFreshInstallWhoseFileMarkerCannotLandWhileLockedStaysPending() throws {
        try makeDirectoryReadOnly(directory)
        let locked = InstallMarker(defaults: defaults, directory: directory, protectedDataAvailable: { false })

        XCTAssertEqual(locked.check(keychain: keychain, wrappers: wrappers), .pending)
        XCTAssertEqual(locked.ensureCleared(keychain: keychain, wrappers: wrappers), .pending)
    }

    /// Each clearance reaches the user as its own copy: storage not ready
    /// (unlock), or setup files unwritable (free up storage); neither counts
    /// toward the reinstall hint.
    @MainActor
    func testEachClearanceReachesTheUserAsItsOwnMessage() async throws {
        for (clearance, error, copy) in [
            (InstallClearance.pending, WalletKeyStoreError.installCleanupPending, OnboardingViewModel.storageSetupPendingMessage),
            (.setupFilesUnwritable, .installSetupUnwritable, OnboardingViewModel.setupFilesUnwritableMessage),
        ] {
            let store = WalletKeyStore(keychain: keychain, wrappers: wrappers, installClearance: { clearance })
            do {
                try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
                XCTFail("must refuse")
            } catch let refused as WalletKeyStoreError {
                XCTAssertEqual(refused, error)
                XCTAssertFalse(refused.provesKeysUnusable)
            }
            let creationError = WalletCreationError.keyStorageFailed(error)
            XCTAssertEqual(OnboardingViewModel.message(for: creationError), copy)
            XCTAssertTrue(creationError.isStorageNotReady)
            XCTAssertEqual(LaunchGate.rebuildOutcome(error: creationError, healthAfter: .usable), .storageNotReady)
        }
        XCTAssertFalse(OnboardingViewModel.setupFilesUnwritableMessage.contains("\u{2014}"))
        XCTAssertEqual(try keychain.accounts(), [])
    }

    func testFilePresenceKeepsNoSuchFileApartFromAFailedLookup() throws {
        XCTAssertEqual(InstallMarker.presence(of: walletFile, fileManager: .default), .absent)
        try Data("{}".utf8).write(to: walletFile)
        XCTAssertEqual(InstallMarker.presence(of: walletFile, fileManager: .default), .present)
    }

    /// Keychain items outlive the app, `UserDefaults` does not. An install with
    /// items but no marker is therefore a reinstall over someone else's wallet.
    func testFreshInstallWipesLeftoverItems() async throws {
        let store = makeStore()
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb", mnemonic: "one two"), for: TestWallet.id)
        let hadWallet = await store.hasAnyWallet
        XCTAssertTrue(hadWallet)

        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertTrue(wiped)
        XCTAssertNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertFalse(wrappers.perWallet().hasKey)
        let hasWallet = await store.hasAnyWallet
        XCTAssertFalse(hasWallet)
    }

    /// Every kind of envelope and every key in the tag family goes: the
    /// legacy envelope, an adopted one, two per-wallet ones, the legacy key
    /// and two per-wallet keys. The marker is recorded only after the
    /// accounts read back empty.
    func testWipeCoversTheWholeEnvelopeAndTagFamily() async throws {
        let store = makeStore()
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        try await store.store(WalletKeyBundle(privateKeyHex: "ccdd"), for: TestWallet.other)
        try plantLegacyWallet()
        let legacyBytes = try XCTUnwrap(keychain.get(account: WalletKeyAccount.legacyEnvelope))
        try keychain.set(legacyBytes, account: WalletKeyAccount.adopted(for: WalletKeyID("adopted-one")!))
        XCTAssertEqual(try keychain.accounts().count, 4)
        XCTAssertTrue(wrappers.legacy.hasKey)
        XCTAssertTrue(wrappers.perWallet(TestWallet.id).hasKey)
        XCTAssertTrue(wrappers.perWallet(TestWallet.other).hasKey)

        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertTrue(wiped)
        XCTAssertTrue(marker.isRecorded)
        XCTAssertEqual(try keychain.accounts(), [])
        XCTAssertFalse(wrappers.legacy.hasKey)
        XCTAssertFalse(wrappers.perWallet(TestWallet.id).hasKey)
        XCTAssertFalse(wrappers.perWallet(TestWallet.other).hasKey)
    }

    /// A Keychain that refuses the lookup (locked, or before the first
    /// unlock) is not an empty one: nothing is wiped and nothing recorded,
    /// so a device that has a wallet keeps it and the next launch retries.
    func testUnreadableKeychainNeitherWipesNorRecords() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        keychain.failAccounts(errSecInteractionNotAllowed)

        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertFalse(wiped)
        XCTAssertFalse(marker.isRecorded)
        keychain.failAccounts(nil)
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertTrue(wrappers.perWallet().hasKey)
    }

    /// The marker depends on the read-back: a `deleteAll` that claims
    /// success but leaves envelopes behind is not recorded.
    func testWipeIsNotRecordedUntilTheAccountsReadBackEmpty() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        keychain.ignoreDeleteAll(true)

        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertFalse(wiped)
        XCTAssertFalse(marker.isRecorded)
    }

    /// A Secure Enclave key that will not delete is an orphan once its
    /// envelope is gone: it never blocks the marker.
    func testAFailingTagDeleteStillRecords() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        wrappers.stub(forTag: wrappers.perWalletTag()).fail(with: .deleteFailed(errSecIO))

        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertTrue(wiped)
        XCTAssertTrue(marker.isRecorded)
        XCTAssertEqual(try keychain.accounts(), [])
        wrappers.stub(forTag: wrappers.perWalletTag()).fail(with: nil)
    }

    /// A refused Secure Enclave tag lookup is not an empty one: the marker
    /// is not recorded, so the per-wallet keys it could not see are swept on
    /// a later launch instead of leaking for good (review F6).
    func testARefusedTagLookupDoesNotRecordWhenThereIsSomethingToWipe() async throws {
        let stale = WalletKeyID("STALE-1")!
        let staleTag = wrappers.perWalletTag(stale)
        _ = try SecureEnclaveKeyWrapper(tag: staleTag).wrap(Data(repeating: 7, count: 32))
        defer { try? SecureEnclaveKeyWrapper(tag: staleTag).deleteKey() }
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        wrappers.failStoredTags(KeychainError(status: errSecInteractionNotAllowed))

        XCTAssertFalse(marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers))
        XCTAssertFalse(marker.isRecorded)
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
        XCTAssertTrue(SecureEnclaveKeyWrapper(tag: staleTag).hasKey)

        // The next launch can see the tags: everything goes, then it records.
        wrappers.failStoredTags(nil)
        XCTAssertTrue(marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers))
        XCTAssertTrue(marker.isRecorded)
        XCTAssertFalse(SecureEnclaveKeyWrapper(tag: staleTag).hasKey)
    }

    /// With no envelope and no legacy key there is nothing a refused tag
    /// lookup could be hiding that matters: a per-wallet key with no
    /// envelope decrypts nothing, and storing a wallet sweeps its own tag.
    /// So the marker records rather than blocking wallet creation (review R2).
    func testARefusedTagLookupOnAnEmptyKeychainStillRecords() {
        wrappers.failStoredTags(KeychainError(status: errSecInteractionNotAllowed))

        XCTAssertFalse(marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers))

        XCTAssertTrue(marker.isRecorded)
        wrappers.failStoredTags(nil)
    }

    /// The key store's retry: a wipe the launch had to defer (the Keychain
    /// could not be read) runs as soon as it can, in the same process.
    func testEnsureRecordedRunsADeferredWipe() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        keychain.failAccounts(errSecInteractionNotAllowed)
        XCTAssertFalse(marker.ensureRecorded(keychain: keychain, wrappers: wrappers))
        XCTAssertFalse(marker.isRecorded)

        keychain.failAccounts(nil)
        XCTAssertTrue(marker.ensureRecorded(keychain: keychain, wrappers: wrappers))
        XCTAssertEqual(try keychain.accounts(), [], "the previous install's wallet is gone")

        // Recorded: later calls never wipe again.
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "ccdd"), for: TestWallet.id)
        XCTAssertTrue(marker.ensureRecorded(keychain: keychain, wrappers: wrappers))
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
    }

    /// No keys at all is the Keychain's "not found", which reads as no tags,
    /// never as a refusal: such a device records at once.
    func testNoKeysAtAllIsAnEmptyTagListAndRecords() throws {
        XCTAssertEqual(try SecureEnclaveKeyWrapperProvider(namespace: wrappers.namespace).storedTags(), [])
        marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)
        XCTAssertTrue(marker.isRecorded)
    }

    /// The sweep deletes only tags the namespace owns, by exact tag.
    func testATagOutsideTheNamespaceIsUntouched() async throws {
        let outside = SecureEnclaveKeyWrapper(tag: "com.rjnr.pocketnode.tests.outside.\(UUID().uuidString)")
        defer { try? outside.deleteKey() }
        _ = try outside.wrap(Data(repeating: 0x01, count: 32))
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)

        XCTAssertTrue(marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers))

        XCTAssertTrue(outside.hasKey)
        XCTAssertFalse(wrappers.perWallet().hasKey)
    }

    /// The marker is a version, not a flag, so a later release can re-run the
    /// wipe deliberately by bumping it.
    func testFreshInstallRecordsTheCurrentMarkerVersion() {
        XCTAssertFalse(marker.isRecorded)
        XCTAssertEqual(marker.storedVersion, 0)

        marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertTrue(marker.isRecorded)
        XCTAssertEqual(marker.storedVersion, InstallMarker.currentVersion)
        XCTAssertEqual(defaults.integer(forKey: InstallMarker.defaultsKey), InstallMarker.currentVersion)
    }

    /// Nothing stored means nothing to delete: the marker is recorded and the
    /// wipe reports that it did not run.
    func testFreshInstallWithNothingStoredDeletesNothing() {
        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertFalse(wiped)
        XCTAssertTrue(marker.isRecorded)
    }

    /// Every launch after the first must leave the wallet alone.
    func testSubsequentLaunchesKeepTheWallet() async throws {
        marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        let store = makeStore()
        let bundle = WalletKeyBundle(privateKeyHex: "aabb", mnemonic: "one two")
        try await store.store(bundle, for: TestWallet.id)

        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertFalse(wiped)
        let loaded = try await store.load(for: TestWallet.id, reason: "Unlock your wallet")
        XCTAssertEqual(loaded, bundle)
    }

    /// A failed wipe must not be recorded as done. Recording it would leave the
    /// previous install's wallet in place with nothing left to clean it up.
    func testFailedWipeDoesNotRecordTheMarker() async throws {
        let store = makeStore()
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        keychain.failDeletes(true)

        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertFalse(wiped)
        XCTAssertFalse(marker.isRecorded)
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
    }

    /// And the retry on the next launch has to work.
    func testWipeIsRetriedAfterAFailure() async throws {
        let store = makeStore()
        try await store.store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        keychain.failDeletes(true)
        marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        keychain.failDeletes(false)
        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertTrue(wiped)
        XCTAssertTrue(marker.isRecorded)
        XCTAssertNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
    }

    /// A wrapping key with no envelope is still someone else's leftover.
    func testWipeRunsWhenOnlyTheWrappingKeyRemains() throws {
        _ = try wrappers.legacy.wrap(Data(repeating: 0x01, count: 32))
        XCTAssertTrue(wrappers.legacy.hasKey)

        let wiped = marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers)

        XCTAssertTrue(wiped)
        XCTAssertFalse(wrappers.legacy.hasKey)
    }

    /// A migrated wallet (only its adopted envelope) is a wallet: a recorded
    /// marker leaves it alone, and an unrecorded one treats it as leftover.
    func testAMigratedWalletIsPresentToTheMarker() throws {
        try plantLegacyWallet()
        let bytes = try XCTUnwrap(keychain.get(account: WalletKeyAccount.legacyEnvelope))
        try keychain.set(bytes, account: WalletKeyAccount.adopted(for: TestWallet.id))
        try keychain.delete(account: WalletKeyAccount.legacyEnvelope)
        XCTAssertEqual(WalletKeyAccount.anyEnvelopePresence(in: keychain), .present)

        XCTAssertTrue(marker.wipeIfFreshInstall(keychain: keychain, wrappers: wrappers))
        XCTAssertNil(try keychain.get(account: WalletKeyAccount.adopted(for: TestWallet.id)))
    }

    // MARK: - The wallet list (signal 3)

    /// `wallet.json` holding a version 2 list is still signal 3: a wallet
    /// lives here, so nothing is wiped.
    func testAWalletListFileStillProvesTheInstallIsNotFresh() async throws {
        try await makeStore().store(WalletKeyBundle(privateKeyHex: "aabb"), for: TestWallet.id)
        let walletStore = WalletStore(directory: directory)
        try walletStore.save(
            WalletRecord(id: "A", name: "A", type: "mnemonic", mainnetAddress: "ckb1", testnetAddress: "ckt1", createdAt: 0)
        )
        try walletStore.mutate { list in
            list.records.append(
                WalletRecord(id: "B", name: "B", type: "mnemonic", mainnetAddress: "ckb1b", testnetAddress: "ckt1b", createdAt: 0)
            )
        }
        let json = try JSONSerialization.jsonObject(with: Data(contentsOf: walletFile)) as? [String: Any]
        XCTAssertEqual(json?["format"] as? Int, 2, "the upgraded list, not a v1 record")

        let result = marker.check(keychain: keychain, wrappers: wrappers)

        XCTAssertEqual(result, .notFresh)
        XCTAssertNotNil(try keychain.get(account: WalletKeyAccount.envelope(for: TestWallet.id)))
    }

    /// The path pin behind hazard 1: the marker and the store look at the
    /// same file.
    func testTheMarkerAndTheWalletStoreNameTheSameFile() {
        XCTAssertEqual(marker.walletFileURL, WalletStore(directory: directory).fileURL)
        XCTAssertEqual(walletFile, WalletStore(directory: directory).fileURL)
    }

    /// The reinstall signal never consults the shared database: it is created
    /// whenever it is opened, so its presence proves nothing.
    func testTheMarkerNeverReadsTheSharedDatabase() throws {
        let source = try String(contentsOf: SourceFiles.app("Services/Keys/InstallMarker.swift"), encoding: .utf8)

        XCTAssertFalse(source.contains("pocket_node.db"))
        XCTAssertFalse(source.contains("PocketNodeCoreDatabase"))
    }
}
