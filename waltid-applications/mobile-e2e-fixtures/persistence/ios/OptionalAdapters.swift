import Foundation
import WalletSDKShared
import WalletSDKEnterpriseCustody
import WalletSDKKeychainRecovery

/// Both optional products must implement the protocols used by the shared runtime.
func checkOptionalProducts() throws {
    let recovery: any IdentityRecoveryProvider = try KeychainIdentityRecovery(namespace: "synthetic")
    let custody: any IdentityKeyCustodian = try EnterpriseIdentityKeyCustodian(
        kmsResourceURL: URL(string: "https://example.invalid/kms")!, authorize: { $0 })
    guard recovery.id == "keychain:synthetic", custody.id == "enterprise-kms" else {
        throw HostWalletStorageError.corrupt
    }
}
