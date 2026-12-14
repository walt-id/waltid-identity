import Foundation

/// Creates, backs up and restores the wallet's signing identity through the shared Kotlin lifecycle.
/// iOS can restore to ordinary Keychain or eligible software storage. Secure Enclave keys cannot be imported.
/// See the [backup and recovery guide](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery).
///
/// Keep setup and recovery in the foreground. One wallet handle at a time can change the identity
/// or erase its storage. A competing handle throws ``WalletError/storageInUse(_:)``. It can still
/// read state. A pending operation may still be running, so wait for it to finish before resuming
/// or cancelling. Read state again after an interruption. Provider callbacks must return before calling this manager again.
@available(macOS 10.15, *)
public actor SigningIdentityManager {
    /// Reopens the selected identity and refreshes credential registration. In an empty wallet this creates
    /// a P-256 identity without recovery and can prompt to prove possession. Read state first and offer
    /// discovery to returning holders. A healthy identity cannot be replaced by selecting a different backup.
    public func initialize() async throws -> SigningIdentityOperationResult { try await core.initialize() }
    /// Reports each configured recovery provider, including unmet prerequisites.
    public func recoveryProviderStatuses() async throws -> [WalletRecoveryProviderStatus] {
        try await core.recoveryProviderStatuses()
    }
    /// Checks P-256 identity requirements without installing a key. Review every choice, including
    /// the recommended one, which may use a configured alternative. Localize failures and check provider
    /// statuses. Refresh choices after reopening the wallet or changing device settings.
    /// - Parameters:
    ///   - intent: Whether the new identity must have a recovery record.
    ///   - attestation: Optional fresh native generation-evidence request.
    public func creationOptions(intent: SigningIdentityIntent = .withoutRecovery, attestation: SigningIdentityAttestationRequest = .none) async throws -> SigningIdentityCreationOptions {
        try await core.creationOptions(intent: intent, attestation: attestation)
    }
    /// Creates the selected key in an empty wallet. Signing a proof of possession can prompt. Before
    /// choosing recovery, show the exact provider ID and protection and obtain consent to send the secret.
    /// Interrupted setup may have sent it. Reread state before retrying.
    /// - Parameter option: An unmodified choice issued by this service.
    public func create(_ option: SigningIdentityCreationOption) async throws -> SigningIdentityOperationResult {
        try await core.create(option)
    }
    /// Reads local state without replacing a key. Call this before automatic setup and after interruptions.
    /// On an active identity, check earlier recovery observations and unverified custody destinations too.
    public func state() async throws -> SigningIdentityState { try await core.state() }
    /// Ask the holder before deleting this exact provider record. The local key remains. Check the receipt.
    /// After interruption, repeat discovery because the provider may already have accepted deletion.
    /// - Throws: A signing identity wallet error for a stale handle or provider failure.
    /// - Parameter candidate: Record reference issued by this service.
    public func deleteRecovery(_ candidate: SigningIdentityRecoveryCandidate) async throws -> WalletRecoveryReceipt {
        try await core.deleteRecovery(candidate)
    }
    /// Review the pending action before resuming. Cleanup rolls back provisional local state and
    /// returns cleanedUp. A backup retry can prompt and send the same secret again. A changed route
    /// blocks submission. Read state again after cleanup, cancellation or a lost reply.
    /// - Parameter identityID: Identifier from a pending lifecycle result.
    public func resumePending(identityID: String) async throws -> SigningIdentityOperationResult {
        try await core.resumePending(identityID: identityID)
    }
    /// Rolls back local setup. Save the destination before cancelling because a lost reply leaves
    /// no local setup record. Discover and separately confirm deletion of any provider copy.
    /// - Parameter identityID: Identifier from a pending lifecycle result.
    /// - Returns: The possible submission destination, or nil when there was no pending submission.
    ///   Keep this reference if discovery is unavailable. Repeated cancellation returns nil.
    @discardableResult
    public func cancelPending(identityID: String) async throws -> IdentityBackupReference? { try await core.cancelPending(identityID: identityID) }
    /// Lists registered destinations that meet the backup minimum. Requires permitted export and a
    /// retained secret, a readable prior backup or an exportable key. Check provider statuses if empty.
    /// - Parameter identityID: Active identity identifier.
    public func backupOptions(identityID: String) async throws -> [SigningIdentityBackupOption] {
        try await core.backupOptions(identityID: identityID)
    }
    /// Sends the signing secret, possibly without another prompt. Match the exact provider ID and obtain
    /// consent first. The wallet checks readback and the required receipt. After failure or cancellation,
    /// inspect the latest and earlier recovery observations and discover possible copies before retrying.
    /// - Parameter option: Backup choice issued by this service.
    public func backup(_ option: SigningIdentityBackupOption) async throws -> SigningIdentityOperationResult {
        try await core.backup(option)
    }
    /// Lists explicitly configured custody destinations compatible with this identity's export policy.
    /// - Parameter identityID: Active identity whose original key would be copied.
    public func custodyOptions(identityID: String) async throws -> [SigningIdentityCustodyOption] {
        try await core.custodyOptions(identityID: identityID)
    }
    /// Sends the private JWK, possibly without a prompt. Confirm the custodian ID first. The wallet
    /// continues signing locally. If interrupted, check the unverified custodian IDs and compare the
    /// destination public key at the original key ID before retrying. Custody alone cannot restore a wallet.
    /// - Parameter option: Unmodified choice issued by this service.
    public func copyToCustody(_ option: SigningIdentityCustodyOption) async throws -> SigningIdentityCustodyResult {
        try await core.copyToCustody(option)
    }
    /// Lists references with current wallet record IDs. Preview backups stay outside discovery
    /// and cannot be selected for restoration or deletion. A provider may read secrets to list IDs.
    /// Authorize provider access before discovery. Inspect failures alongside candidates.
    /// A provider outage can hide records. Discovery grants no authority to overwrite them.
    public func discoverRecovery() async throws -> SigningIdentityRecoveryDiscovery { try await core.discoverRecovery() }
    /// Retrieves the secret, possibly requiring provider interaction. Checks the original key and any associated DID
    /// before offering compatible destinations. Restore rechecks the bytes and local identity.
    /// - Throws: A signing identity wallet error for a stale reference, missing or invalid bytes,
    ///   incompatible policy, or provider failure. Fetch new handles after reopening.
    /// - Parameter candidate: Recovery reference issued by this service.
    public func restorationOptions(_ candidate: SigningIdentityRecoveryCandidate) async throws -> [SigningIdentityRestorationOption] {
        try await core.restorationOptions(candidate)
    }
    /// Restores the original key, key identifier and optional DID to an empty wallet or repairs that same missing
    /// or invalidated key. Signing a possession proof can prompt. Credentials and other keys stay separate.
    /// A successful restore activates the verified key without uploading it. If provider confirmation
    /// is required, a subsequent confirmed backup is needed before automatic disposal of the extra copy.
    /// See [Back Up and Restore](https://docs.walt.id/community-stack/mobile-wallet/backup-and-recovery#back-up-and-restore).
    /// - Parameter option: Restoration choice issued by this service.
    public func restore(_ option: SigningIdentityRestorationOption) async throws -> SigningIdentityOperationResult {
        try await core.restore(option)
    }
    init(core: any SigningIdentityCore) { self.core = core }
    private let core: any SigningIdentityCore
}

@available(macOS 10.15, *)
protocol SigningIdentityCore: Sendable {
    func initialize() async throws -> SigningIdentityOperationResult
    func recoveryProviderStatuses() async throws -> [WalletRecoveryProviderStatus]
    func creationOptions(intent: SigningIdentityIntent, attestation: SigningIdentityAttestationRequest) async throws -> SigningIdentityCreationOptions
    func create(_ option: SigningIdentityCreationOption) async throws -> SigningIdentityOperationResult
    func state() async throws -> SigningIdentityState
    func deleteRecovery(_ candidate: SigningIdentityRecoveryCandidate) async throws -> WalletRecoveryReceipt
    func resumePending(identityID: String) async throws -> SigningIdentityOperationResult
    func cancelPending(identityID: String) async throws -> IdentityBackupReference?
    func backupOptions(identityID: String) async throws -> [SigningIdentityBackupOption]
    func backup(_ option: SigningIdentityBackupOption) async throws -> SigningIdentityOperationResult
    func custodyOptions(identityID: String) async throws -> [SigningIdentityCustodyOption]
    func copyToCustody(_ option: SigningIdentityCustodyOption) async throws -> SigningIdentityCustodyResult
    func discoverRecovery() async throws -> SigningIdentityRecoveryDiscovery
    func restorationOptions(_ candidate: SigningIdentityRecoveryCandidate) async throws -> [SigningIdentityRestorationOption]
    func restore(_ option: SigningIdentityRestorationOption) async throws -> SigningIdentityOperationResult
}

@available(macOS 10.15, *)
struct UnavailableSigningIdentityCore: SigningIdentityCore {
    func initialize() async throws -> SigningIdentityOperationResult { throw unavailable() }
    func recoveryProviderStatuses() async throws -> [WalletRecoveryProviderStatus] { throw unavailable() }
    func creationOptions(intent: SigningIdentityIntent, attestation: SigningIdentityAttestationRequest) async throws -> SigningIdentityCreationOptions { throw unavailable() }
    func create(_ option: SigningIdentityCreationOption) async throws -> SigningIdentityOperationResult { throw unavailable() }
    func state() async throws -> SigningIdentityState { throw unavailable() }
    func deleteRecovery(_ candidate: SigningIdentityRecoveryCandidate) async throws -> WalletRecoveryReceipt { throw unavailable() }
    func resumePending(identityID: String) async throws -> SigningIdentityOperationResult { throw unavailable() }
    func cancelPending(identityID: String) async throws -> IdentityBackupReference? { throw unavailable() }
    func backupOptions(identityID: String) async throws -> [SigningIdentityBackupOption] { throw unavailable() }
    func backup(_ option: SigningIdentityBackupOption) async throws -> SigningIdentityOperationResult { throw unavailable() }
    func custodyOptions(identityID: String) async throws -> [SigningIdentityCustodyOption] { throw unavailable() }
    func copyToCustody(_ option: SigningIdentityCustodyOption) async throws -> SigningIdentityCustodyResult { throw unavailable() }
    func discoverRecovery() async throws -> SigningIdentityRecoveryDiscovery { throw unavailable() }
    func restorationOptions(_ candidate: SigningIdentityRecoveryCandidate) async throws -> [SigningIdentityRestorationOption] { throw unavailable() }
    func restore(_ option: SigningIdentityRestorationOption) async throws -> SigningIdentityOperationResult { throw unavailable() }
    private func unavailable() -> WalletError { .internalFailure("Identity lifecycle requires the iOS wallet core") }
}
