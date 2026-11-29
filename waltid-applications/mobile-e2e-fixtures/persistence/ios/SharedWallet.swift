import Foundation
import WalletSDKShared

enum SharedWallet {
    static let group = "group.id.walt.persistence.consumer"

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
