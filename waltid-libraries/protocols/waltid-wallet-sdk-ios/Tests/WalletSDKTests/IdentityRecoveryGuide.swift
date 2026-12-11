#if os(iOS)
// doc-snippet:start swift-keychain
import WalletSDK
import WalletSDKKeychainRecovery

func accountConfig(account: String, group: String) throws -> WalletConfiguration {
    let provider = try KeychainIdentityRecovery(namespace: account, accessGroup: group)
    return WalletConfiguration(
        walletID: account,
        signingIdentity: .init(recoveryProviders: [provider])
    )
}
// doc-snippet:end swift-keychain

// doc-snippet:start swift-create-recoverable
import WalletSDK

func createWithBackup(
    _ manager: SigningIdentityManager,
    choose: ([SigningIdentityCreationOption]) async -> SigningIdentityCreationOption?,
    unavailable: ([SigningIdentityFailure]) -> Void
) async throws -> SigningIdentityOperationResult? {
    switch try await manager.creationOptions(intent: .recoverable) {
    case .available(let recommended, let alternatives):
        guard let selected = await choose([recommended] + alternatives) else { return nil }
        return try await manager.create(selected)
    case .unavailable(let reasons):
        unavailable(reasons)
        return nil
    }
}
// doc-snippet:end swift-create-recoverable

// doc-snippet:start swift-backup-restore
import WalletSDK

func backUp(
    _ manager: SigningIdentityManager,
    identity: SigningIdentity,
    choose: ([SigningIdentityBackupOption]) async -> SigningIdentityBackupOption?
) async throws -> SigningIdentityOperationResult? {
    let options = try await manager.backupOptions(identityID: identity.id)
    guard let selected = await choose(options) else { return nil }
    return try await manager.backup(selected)
}

func restoreKey(
    _ manager: SigningIdentityManager,
    select: (SigningIdentityRecoveryDiscovery) async -> SigningIdentityRecoveryCandidate?,
    choose: ([SigningIdentityRestorationOption]) async -> SigningIdentityRestorationOption?
) async throws -> SigningIdentityOperationResult? {
    let discovery = try await manager.discoverRecovery()
    guard let candidate = await select(discovery) else { return nil }
    let options = try await manager.restorationOptions(candidate)
    guard let selected = await choose(options) else { return nil }
    return try await manager.restore(selected)
}
// doc-snippet:end swift-backup-restore

// doc-snippet:start swift-custodian
import Foundation
import WalletSDKEnterpriseCustody

func custodian(
    resource: URL, accountID: String,
    authorize: @escaping @Sendable (URLRequest) async throws -> URLRequest
) throws -> EnterpriseIdentityKeyCustodian {
    try EnterpriseIdentityKeyCustodian(kmsResourceURL: resource, id: accountID, authorize: authorize)
}
// doc-snippet:end swift-custodian
#endif
