import Foundation

/// Selects the database key source and optional credential and DID stores.
///
/// Each open calls each configured factory once with the selected wallet ID.
/// Return a view of that wallet alone. Scope all lookups, lists, writes and removals
/// to that ID, even when accounts share a table. The SDK cannot detect two adapters
/// over an unfiltered table. Deletion can remove every entry a view lists.
///
/// The app owns each view. Keep it usable for deletion after close and select the
/// same durable partition on reopen. Changing stores does not move existing records.
/// The SDK still opens its encrypted database for signing identity, keys and pending issuance.
public struct WalletPersistence: Sendable {
    /// Owner of the encrypted local database key.
    public var databaseKeySource: DatabaseKeySource

    /// Selects the credential store for a wallet ID. `nil` uses the encrypted local database.
    public var credentialStore: (@Sendable (_ walletID: String) -> any WalletCredentialStore)?

    /// Selects the DID store for a wallet ID. `nil` uses the encrypted local database.
    public var didStore: (@Sendable (_ walletID: String) -> any WalletDidStore)?

    /// Creates wallet persistence configuration.
    ///
    /// - Parameters:
    ///   - databaseKeySource: Owner of the encrypted local database key.
    ///   - credentialStore: Optional factory for one wallet's credential view.
    ///   - didStore: Optional factory for one wallet's DID view.
    public init(
        databaseKeySource: DatabaseKeySource = .managed,
        credentialStore: (@Sendable (_ walletID: String) -> any WalletCredentialStore)? = nil,
        didStore: (@Sendable (_ walletID: String) -> any WalletDidStore)? = nil
    ) {
        self.databaseKeySource = databaseKeySource
        self.credentialStore = credentialStore
        self.didStore = didStore
    }
}

/// Database-key ownership supported by the wallet SDK.
public enum DatabaseKeySource: Sendable {
    /// The SDK stores a separate Keychain item for each database and container.
    /// Sandbox items use the app's default Keychain access group, which may be shared by entitlement.
    /// If an earlier build left an unscoped database key, keep the original installation to
    /// access that wallet and choose a new wallet ID for a fresh wallet.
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

    /// Nonempty, high-entropy bytes. iOS passes their lowercase hexadecimal encoding to SQLCipher.
    public let material: Data

    /// Returns a value for a database key provider. Opening a wallet with empty material
    /// throws ``WalletError/invalidInput(_:)`` before opening the database.
    ///
    /// - Parameters:
    ///   - keyID: Stable identifier for the database encryption key.
    ///   - material: Keep the same bytes for every open. For a new database, use a secure
    ///     random source, for example to generate 32 bytes.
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
/// Scope each provider to its storage container if wallet IDs can repeat across containers.
public protocol DatabaseEncryptionKeyProvider: Sendable {
    /// Returns the existing database key. Create a key only for a new database, persist it
    /// before returning, and coordinate concurrent opens so every caller gets the same bytes.
    /// Throw if an existing key is unavailable.
    ///
    /// - Parameters:
    ///   - walletID: Stable wallet identifier from ``WalletConfiguration``.
    ///   - databaseName: Wallet database name derived from the wallet ID.
    /// - Returns: Raw SQLCipher database key material.
    func getOrCreateKey(walletID: String, databaseName: String) async throws -> DatabaseEncryptionKey

    /// Deletes only this database's key. Succeed if already absent and throw if removal fails.
    ///
    /// - Parameters:
    ///   - walletID: Stable wallet identifier from ``WalletConfiguration``.
    ///   - databaseName: Wallet database name derived from the wallet ID.
    func deleteKey(walletID: String, databaseName: String) async throws
}
