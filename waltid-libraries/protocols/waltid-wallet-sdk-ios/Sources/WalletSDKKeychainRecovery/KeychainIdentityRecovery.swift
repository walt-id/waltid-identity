import Foundation
import WalletSDK
#if os(iOS)
import Security

/// Only accessibility classes compatible with synchronizable Keychain records.
public enum SynchronizableKeychainAccessibility: Sendable {
    /// Require an unlocked device to read a record.
    case whenUnlocked

    /// Permit background reads after the first unlock following a restart.
    case afterFirstUnlock
}

/// Optional iOS recovery adapter. Local Keychain acceptance does not prove iCloud delivery.
/// Cloud synchronization still depends on the user's iCloud Keychain configuration.
public actor KeychainIdentityRecovery: IdentityRecoveryProvider {
    /// Stable recovery destination identifier saved with the wallet identity.
    public nonisolated let id: String

    /// User-facing name for the destination in recovery settings.
    public nonisolated let displayName = "iCloud Keychain recovery"

    /// Configure one app user's recovery destination. Use the same values on each device.
    /// - Parameters:
    ///   - namespace: Stable name of 1–64 ASCII letters, digits, dots, hyphens or underscores.
    ///   - accessGroup: Exact entitled Keychain group including its prefix. All operations stay in this group.
    ///   - accessibility: When the device allows reads. Defaults to an unlocked device.
    /// - Throws: An input error for an invalid namespace or a blank group, whitespace or wildcard.
    public init(namespace: String, accessGroup: String,
                accessibility: SynchronizableKeychainAccessibility = .whenUnlocked) throws {
        guard (1...64).contains(namespace.utf8.count),
              namespace.utf8.allSatisfy({ (65...90).contains($0) || (97...122).contains($0)
                  || (48...57).contains($0) || [45, 46, 95].contains($0) }) else {
            throw WalletError.invalidInput("Use 1–64 ASCII letters, digits, dots, hyphens or underscores for the recovery namespace")
        }
        guard !accessGroup.isEmpty, !accessGroup.contains(where: { $0.isWhitespace || $0 == "*" }) else {
            throw WalletError.invalidInput("Specify one entitled Keychain access group")
        }
        self.id = "keychain:\(accessGroup):\(namespace)"
        self.service = "id.walt.wallet.identity.recovery.\(namespace)"
        self.accessGroup = accessGroup
        self.accessPolicy = accessibility == .whenUnlocked ? "whenUnlocked" : "afterFirstUnlock"
        self.accessible = accessibility == .whenUnlocked ? kSecAttrAccessibleWhenUnlocked : kSecAttrAccessibleAfterFirstUnlock
    }

    /// Check local Keychain access without prompting.
    /// - Returns: Availability and the configured access policy, or the reason access failed.
    ///   An empty namespace can be available. Check the destination device separately for delivery.
    public func availability() async throws -> WalletRecoveryAvailability {
        var request = query()
        request[kSecUseAuthenticationUI as String] = kSecUseAuthenticationUIFail
        let status = SecItemCopyMatching(request as CFDictionary, nil)
        if status == errSecSuccess || status == errSecItemNotFound {
            return .available(protection: .operatingSystemEndToEnd, scope: .cloud, accessPolicy: accessPolicy)
        }
        return .unavailable(reason: failure(status))
    }

    /// List record IDs currently visible in this namespace and access group.
    /// - Returns: An empty list if no records are visible locally. Refresh after synchronization.
    /// - Throws: A provider error if Keychain access fails or a record identifier cannot be read.
    public func list() async throws -> [String] {
        var request = query()
        request[kSecMatchLimit as String] = kSecMatchLimitAll
        request[kSecReturnAttributes as String] = true
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return [] }
        try check(status)
        guard let records = result as? [[String: Any]] else { throw IdentityProviderError.rejected }
        return try records.map {
            guard let account = $0[kSecAttrAccount as String] as? String else { throw IdentityProviderError.rejected }
            return account
        }
    }


    /// Save a synchronizable recovery record. An identical existing record is accepted.
    /// - Parameters:
    ///   - recordID: Stable identifier assigned by the wallet.
    ///   - data: Secret recovery bytes. Keep them out of logs and temporary files.
    /// - Returns: Local acceptance. Verify availability separately on the destination device.
    /// - Throws: A conflict for different existing bytes or accessibility, or a provider error for invalid input or failed access.
    public func store(recordID: String, data: Data) async throws -> WalletRecoveryReceipt {
        guard (1...4096).contains(data.count) else { throw IdentityProviderError.rejected }
        var request = try query(recordID: recordID)
        request[kSecAttrAccessible as String] = accessible
        request[kSecValueData as String] = data
        let status = SecItemAdd(request as CFDictionary, nil)
        if status == errSecDuplicateItem {
            guard try read(recordID: recordID, matchAccessibility: true) == data else { throw IdentityProviderError.conflict }
        } else { try check(status) }
        return .acceptedLocally
    }


    /// Read the local copy of a secret recovery record.
    /// - Parameter recordID: Identifier returned by the provider listing.
    /// - Returns: Secret bytes, or nil if the item is absent locally.
    /// - Throws: A provider error if the device cannot read the item.
    public func retrieve(recordID: String) async throws -> Data? { try read(recordID: recordID) }


    /// Remove a synchronizable item. Deletion can propagate to other devices.
    /// - Parameter recordID: Record selected for permanent removal.
    /// - Returns: Local acceptance, including an already absent item.
    /// - Throws: A provider error if Keychain rejects removal.
    public func delete(recordID: String) async throws -> WalletRecoveryReceipt {
        let status = SecItemDelete(try query(recordID: recordID) as CFDictionary)
        if status != errSecItemNotFound { try check(status) }
        return .acceptedLocally
    }

    private let service: String

    private let accessGroup: String

    private let accessPolicy: String

    private let accessible: CFString

    private func read(recordID: String, matchAccessibility: Bool = false) throws -> Data? {
        var request = try query(recordID: recordID)
        if matchAccessibility { request[kSecAttrAccessible as String] = accessible }
        request[kSecReturnData as String] = true
        request[kSecMatchLimit as String] = kSecMatchLimitOne
        var result: CFTypeRef?
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        if status == errSecItemNotFound { return nil }
        try check(status)
        guard let data = result as? Data, (1...4096).contains(data.count) else { throw IdentityProviderError.rejected }
        return data
    }

    private func query() -> [String: Any] {
        [kSecClass as String: kSecClassGenericPassword,
         kSecAttrService as String: service,
         kSecAttrAccessGroup as String: accessGroup,
         kSecAttrSynchronizable as String: true]
    }
    private func query(recordID: String) throws -> [String: Any] {
        guard recordID.range(of: "^[A-Za-z0-9._-]{1,128}\\z", options: .regularExpression) != nil else { throw IdentityProviderError.rejected }
        var result = query()
        result[kSecAttrAccount as String] = recordID
        return result
    }
    private func check(_ status: OSStatus) throws {
        if status != errSecSuccess { throw failure(status) }
    }
    private func failure(_ status: OSStatus) -> IdentityProviderError {
        switch status {
        case errSecInteractionNotAllowed, errSecAuthFailed, errSecUserCanceled: .interactionRequired
        case errSecMissingEntitlement, errSecParam: .rejected
        case errSecDuplicateItem: .conflict
        default: .temporarilyUnavailable
        }
    }
}
#endif
