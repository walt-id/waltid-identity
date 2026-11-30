import Foundation

/// Selects the owner of all durable state for a wallet.
public enum WalletPersistence: Sendable {
    /// The standard SDK opens the encrypted database and delegates each specified override.
    case builtIn(databaseKeySource: DatabaseKeySource, credentialStore: (any WalletCredentialStore)?, didStore: (any WalletDidStore)?)

    /// The SDK persists every durable wallet record in this host store.
    case hostManaged(any HostWalletStore)

    /// Creates the standard encrypted-database configuration. Omit all arguments to use a platform-managed key.
    /// - Parameters:
    ///   - databaseKeySource: Source of the SQLCipher database key.
    ///   - credentialStore: Optional application-owned credential store.
    ///   - didStore: Optional application-owned DID store.
    public init(databaseKeySource: DatabaseKeySource = .managed,
                credentialStore: (any WalletCredentialStore)? = nil, didStore: (any WalletDidStore)? = nil) {
        self = .builtIn(databaseKeySource: databaseKeySource, credentialStore: credentialStore, didStore: didStore)
    }

    /// Owner of the encrypted database key, when using the built-in database.
    public var databaseKeySource: DatabaseKeySource? {
        guard case let .builtIn(source, _, _) = self else { return nil }
        return source
    }

    /// Individually supplied credential-store override on the built-in path.
    public var credentialStore: (any WalletCredentialStore)? {
        guard case let .builtIn(_, store, _) = self else { return nil }
        return store
    }

    /// Individually supplied DID-store override on the built-in path.
    public var didStore: (any WalletDidStore)? {
        guard case let .builtIn(_, _, store) = self else { return nil }
        return store
    }
}

/// Database-key ownership supported by the wallet SDK.
public enum DatabaseKeySource: Sendable {
    /// Platform-managed encrypted local database key.
    case managed

    /// Encrypted local database key material provided by app code.
    case provided(any DatabaseEncryptionKeyProvider)
}

/// Database key material used for wallet-local SQLCipher persistence.
///
/// String and debug descriptions redact the raw bytes. Apps should still avoid
/// logging, serializing, or otherwise exposing ``material``.
public struct DatabaseEncryptionKey: CustomDebugStringConvertible, CustomStringConvertible, Equatable, Sendable {
    /// Stable identifier for the database encryption key.
    public let keyID: String

    /// Raw SQLCipher key material.
    public let material: Data

    /// Creates wallet database key material.
    ///
    /// - Parameters:
    ///   - keyID: Stable identifier for the database encryption key.
    ///   - material: Raw SQLCipher key material.
    public init(keyID: String, material: Data) {
        self.keyID = keyID
        self.material = material
    }

    /// Text representation that redacts raw key material.
    public var description: String {
        "DatabaseEncryptionKey(keyID: \(keyID), material: <redacted>)"
    }

    /// Debug representation that redacts raw key material.
    public var debugDescription: String {
        description
    }
}

/// App-owned provider for wallet database encryption keys.
public protocol DatabaseEncryptionKeyProvider: Sendable {
    /// Returns the existing database encryption key or creates it when absent.
    ///
    /// - Parameters:
    ///   - walletID: Stable wallet identifier from ``WalletConfiguration``.
    ///   - databaseName: Wallet database name derived from the wallet ID.
    /// - Returns: Raw SQLCipher database key material.
    func getOrCreateKey(walletID: String, databaseName: String) async throws -> DatabaseEncryptionKey

    /// Deletes provider-owned key material when local wallet data is deleted.
    ///
    /// - Parameters:
    ///   - walletID: Stable wallet identifier from ``WalletConfiguration``.
    ///   - databaseName: Wallet database name derived from the wallet ID.
    func deleteKey(walletID: String, databaseName: String) async throws
}
