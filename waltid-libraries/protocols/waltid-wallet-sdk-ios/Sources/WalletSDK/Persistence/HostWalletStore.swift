import Foundation

/// Opens wallet-scoped connections to application-owned protected storage.
public protocol HostWalletStore: Sendable {
    /// Reopens the same durable records for this wallet ID or throws a storage error.
    /// - Parameter walletID: Stable identifier for this wallet.
    func open(walletID: String) async throws -> any HostWalletConnection
}

/// One independent connection. Conditional writes and erasure must coordinate across all processes.
public protocol HostWalletConnection: Sendable {
    /// Reads the existing records at these keys from one consistent snapshot.
    /// - Parameter keys: Addresses to read from the same snapshot.
    func read(_ keys: [WalletRecordKey]) async throws -> [WalletRecord]

    /// Returns at most `limit` records sorted by unsigned UTF-8 ID, starting strictly after the cursor.
    /// - Parameters:
    ///   - collection: SDK-assigned collection name.
    ///   - afterID: Exclusive ID cursor. Pass nil to start the collection.
    ///   - limit: Maximum number of records to return.
    func page(collection: String, afterID: String?, limit: Int) async throws -> [WalletRecord]

    /// Checks all versions and commits all changes atomically and durably. A lost comparison returns false.
    /// - Parameters:
    ///   - conditions: Versions that must all match the snapshot at commit.
    ///   - changes: Replacements and deletions to publish together.
    func commit(conditions: [WalletRecordCondition], changes: [WalletRecordChange]) async throws -> Bool

    /// Reserves this wallet for exclusive deletion before the SDK removes signing keys.
    func reserveErasure() async throws

    /// Removes the reserved wallet’s durable records and host-owned storage protection. Safe to retry.
    func erase() async throws

    /// Releases the connection and any reservation. Safe to repeat.
    func close() async throws
}

/// Opaque address within one wallet. Equality preserves the exact UTF-8 spelling of each component.
public struct WalletRecordKey: Sendable, Hashable {
    /// SDK-assigned collection.
    public let collection: String
    /// SDK-assigned identifier within the collection.
    public let id: String
    /// Creates an address returned by the store.
    /// - Parameters:
    ///   - collection: Collection returned by the SDK.
    ///   - id: Opaque record identifier within that collection.
    public init(collection: String, id: String) { self.collection = collection; self.id = id }

    /// Compares both address components using the byte ordering of the host contract.
    /// - Parameters:
    ///   - lhs: First wallet-local address.
    ///   - rhs: Second wallet-local address.
    public static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.collection.utf8.elementsEqual(rhs.collection.utf8) && lhs.id.utf8.elementsEqual(rhs.id.utf8)
    }

    /// Hashes the same UTF-8 bytes used to compare record keys.
    /// - Parameter hasher: The hash function for this collection.
    public func hash(into hasher: inout Hasher) {
        hasher.combine(collection.utf8.count)
        for byte in collection.utf8 { hasher.combine(byte) }
        for byte in id.utf8 { hasher.combine(byte) }
    }
}

/// Unique write version and confidential SDK-owned payload. Store the strings exactly.
public struct WalletRecordValue: Sendable, CustomStringConvertible, CustomDebugStringConvertible {
    /// Changes on every committed write.
    public let version: String
    /// Versioned encoded wallet data.
    public let payload: String
    /// Creates a value read from storage.
    /// - Parameters:
    ///   - version: Unique write version preserved in storage.
    ///   - payload: Opaque encoded wallet data.
    public init(version: String, payload: String) { self.version = version; self.payload = payload }
    /// Redacts sensitive wallet state.
    public var description: String { "WalletRecordValue(redacted)" }
    /// Redacts sensitive wallet state in debug output.
    public var debugDescription: String { description }
}

/// Record returned from a read or an ordered page.
public struct WalletRecord: Sendable {
    /// Stored address.
    public let key: WalletRecordKey
    /// Stored payload and version.
    public let value: WalletRecordValue
    /// Creates a stored record.
    /// - Parameters:
    ///   - key: Address at which the record was read.
    ///   - value: Version and payload read together.
    public init(key: WalletRecordKey, value: WalletRecordValue) { self.key = key; self.value = value }
}

/// Compare a record's current version. A nil version requires absence.
public struct WalletRecordCondition: Sendable {
    /// Address to check.
    public let key: WalletRecordKey
    /// Required write version.
    public let version: String?
    /// Creates a version precondition.
    /// - Parameters:
    ///   - key: Address to compare.
    ///   - version: Required current version. Nil requires absence.
    public init(key: WalletRecordKey, version: String?) { self.key = key; self.version = version }
}

/// Replace or remove a record in a conditional transaction.
public struct WalletRecordChange: Sendable {
    /// Address to modify.
    public let key: WalletRecordKey
    /// Replacement value, or nil to remove the record.
    public let value: WalletRecordValue?
    /// Creates a replacement or deletion.
    /// - Parameters:
    ///   - key: Address to change.
    ///   - value: Replacement record, or nil for deletion.
    public init(key: WalletRecordKey, value: WalletRecordValue?) { self.key = key; self.value = value }
}

/// Report an actionable failure from an application-owned wallet store.
public enum HostWalletStorageError: Error, Equatable, Sendable {
    /// The user or OS must unlock protected data.
    case locked
    /// The host cannot currently reach its store.
    case unavailable
    /// The host detected invalid or damaged data.
    case corrupt
    /// Another connection prevents the requested exclusive operation.
    case inUse
}
