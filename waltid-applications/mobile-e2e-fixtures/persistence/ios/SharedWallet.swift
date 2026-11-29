import Foundation
import CryptoKit
import WalletSDKShared

enum SharedWallet {
    static let group = "group.id.walt.persistence.consumer"

    /// Only the synthetic verifier value is shared outside the wallet.
    static func receipt() throws -> URL {
        guard let directory = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) else {
            throw HostWalletStorageError.unavailable
        }
        return directory.appendingPathComponent("persistence-extension-result")
    }

    static func verification(_ wallet: Wallet) async throws -> Data {
        guard case let .active(identity) = try await wallet.signingIdentity.state() else { throw HostWalletStorageError.corrupt }
        let binding = try await wallet.credentialStatusMaintenanceEnrollment()?.binding
        #if HOST_STORAGE
        guard binding == nil else { throw HostWalletStorageError.corrupt }
        #else
        guard binding != nil else { throw HostWalletStorageError.corrupt }
        #endif
        return Data(SHA256.hash(data: Data((identity.id + "|" + identity.did + "|" + (binding ?? "host")).utf8)))
    }

    static func configuration() throws -> WalletConfiguration {
        guard let directory = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group),
              let accessGroup = Bundle.main.object(forInfoDictionaryKey: "WalletKeychainAccessGroup") as? String,
              !accessGroup.isEmpty else { throw HostWalletStorageError.unavailable }
        #if HOST_STORAGE
        let persistence = WalletPersistence.hostManaged(HostDiskStore(directory: directory.appendingPathComponent("records")))
        #else
        let persistence = WalletPersistence()
        #endif
        return WalletConfiguration(walletID: "shared-qa", persistence: persistence, keyAuthorization: .init(policy: .none),
            crossProcessAccess: .init(appGroupIdentifier: group, keychainAccessGroup: accessGroup),
            registersDigitalCredentials: false)
    }
}
