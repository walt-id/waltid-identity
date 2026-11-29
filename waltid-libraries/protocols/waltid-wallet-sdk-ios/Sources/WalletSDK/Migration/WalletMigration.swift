import Foundation

/// Trusted configuration for portability of one end-user credential type.
public struct MigrationCredentialProfile: Codable, Sendable {
    /// Category of the issuer named by the trusted profile.
    public enum IssuerType: String, Codable, Sendable {
        /// A provider of person identification data.
        case PIDProvider
        /// A qualified electronic attestation of attributes provider.
        case QEAAProvider
        /// A provider of non-qualified electronic attestations of attributes.
        case NonQEAAProvider
        /// A public-sector electronic attestation of attributes provider.
        case PubEEAProvider
    }
    private let authority: [String: String]
    /// Credential type used to match the trusted issuer profile.
    public let credentialType: String
    /// Display name for the issuing organization.
    public let issuerName: String
    /// Scheme used to interpret the organization identifier.
    public let identifierScheme: String
    /// Organization identifier in the declared scheme.
    public let identifier: String
    /// Classification of the issuing organization.
    public let issuerType: IssuerType
    /// Trusted service URL for an issuer visit.
    public let supplyPointURL: URL
    /// Whether this profile permits transfer of an eligible signed credential value.
    public let permitsValueTransfer: Bool

    /// Creates a trusted issuer profile for credential portability.
    /// - Parameters:
    ///   - authority: Authority used to authenticate the originating receipt.
    ///   - credentialType: Credential type covered by this profile.
    ///   - issuerName: Display name of the organization.
    ///   - identifierScheme: Scheme for the organization identifier.
    ///   - identifier: Organization identifier within that scheme.
    ///   - issuerType: Classification of the issuing organization.
    ///   - supplyPointURL: Trusted endpoint for issuer visits.
    ///   - permitsValueTransfer: Whether eligible signed values may be carried in a portable document.
    public init(authority: CredentialReceiptAuthority, credentialType: String, issuerName: String,
                identifierScheme: String, identifier: String, issuerType: IssuerType,
                supplyPointURL: URL, permitsValueTransfer: Bool = false) {
        self.authority = authority.fields
        self.credentialType = credentialType
        self.issuerName = issuerName
        self.identifierScheme = identifierScheme
        self.identifier = identifier
        self.issuerType = issuerType
        self.supplyPointURL = supplyPointURL
        self.permitsValueTransfer = permitsValueTransfer
    }
}

/// A credential entry displayed for selection during export or import.
public struct MigrationItem: Decodable, Identifiable, Sendable {
    /// Available migration operation for the reviewed credential.
    public enum Action: String, Decodable, Sendable {
        /// The destination can import the authenticated credential value.
        case restoreFromFile = "RestoreFromFile"
        /// The destination must obtain a fresh credential from the issuer.
        case requestFromIssuer = "RequestFromIssuer"
        /// This item has no supported restore path in the current wallet.
        case unavailable = "Unavailable"
    }
    /// Identifier of the reviewed credential entry.
    public let id: String
    /// Credential type used to match the trusted issuer profile.
    public let credentialType: String
    /// Issuer shown on the reviewed item when known.
    public let issuer: String?
    /// Operation available for this credential at the destination.
    public let action: Action
}

struct MigrationReviewData: Decodable, Sendable {
    let token: String
    let items: [MigrationItem]
    let historyCount: Int
    let historyStartsAfterUpgrade: Bool?
}

/// Wallet inventory presented to the user before writing a portable file.
public struct MigrationExportReview: Sendable {
    let data: MigrationReviewData
    /// Credential entries included in this review.
    public var items: [MigrationItem] { data.items }
    /// Number of transaction history entries included in the review.
    public var historyCount: Int { data.historyCount }
    /// Whether recorded transaction history begins with a wallet upgrade.
    public var historyStartsAfterUpgrade: Bool { data.historyStartsAfterUpgrade ?? false }
}

/// Decrypted document preview retained until the user accepts or discards it.
public struct MigrationImportReview: Sendable {
    let data: MigrationReviewData
    let core: any MigrationCore
    /// Credential entries included in this review.
    public var items: [MigrationItem] { data.items }
    /// Number of transaction history entries included in the review.
    public var historyCount: Int { data.historyCount }
    /// Releases the preview and its staged data when the user declines import.
    public func discard() async { try? await core.discard(token: data.token) }
}

/// The credential entries and history the user authorizes for import.
public struct MigrationImportSelection: Sendable {
    /// Identifiers selected from the reviewed document.
    public let itemIDs: Set<String>
    /// Whether the destination may import the document’s transaction history.
    public let restoreHistory: Bool
    /// Captures the selections accepted by the user.
    /// - Parameters:
    ///   - itemIDs: Reviewed item identifiers the user chose.
    ///   - restoreHistory: Whether to restore transaction history from this document.
    public init(itemIDs: Set<String>, restoreHistory: Bool) {
        self.itemIDs = itemIDs
        self.restoreHistory = restoreHistory
    }
}

/// Recorded outcome for one entry in a restore.
public struct MigrationItemResult: Decodable, Sendable {
    /// Latest durable outcome for the item.
    public enum Disposition: String, Decodable, Sendable {
        /// The selected value was restored directly.
        case restored = "Restored"
        /// The import skipped this item.
        case skipped = "Skipped"
        /// Existing destination state conflicts with this item.
        case conflict = "Conflict"
        /// A selected item still requires issuer work.
        case pending = "Pending"
        /// The wallet stored the issuer's replacement credential.
        case reissued = "Reissued"
    }
    /// Reviewed credential to which the result applies.
    public let item: MigrationItem
    /// Current outcome in the destination wallet.
    public let disposition: Disposition
}

struct MigrationReceipt: Decodable, Sendable { let id: String; let items: [MigrationItemResult] }

/// A wallet-scoped restore receipt that exposes remaining issuer work.
public struct MigrationRestore: Identifiable, Sendable {
    /// Wallet-scoped identifier used to resume this restore.
    public let id: String
    /// Latest recorded outcomes in the restore.
    public let items: [MigrationItemResult]
    let wallet: Wallet
    init(_ receipt: MigrationReceipt, wallet: Wallet) {
        id = receipt.id
        items = receipt.items
        self.wallet = wallet
    }
    /// Returns the next outstanding issuer step for this restore.
    public func nextReissuance() async throws -> MigrationReissuanceStep { try await wallet.nextMigrationReissuance(id) }
}

/// The next action for an item requiring issuer reissuance.
public enum MigrationReissuanceStep: Sendable {
    /// Open the trusted issuer URL for the selected item.
    case visitIssuer(MigrationItem, URL)
    /// Review the linked issuance session before accepting it.
    case reviewOffer(IssuanceSession)
    /// Resume the deferred request with its existing identifier.
    case resumeDeferred(DeferredIssuanceID)
    /// Wait for the previously linked issuance session.
    case awaitingIssuance(IssuanceSessionID)
    /// Report an item whose issuer workflow cannot currently continue.
    case unavailable(MigrationItem)
    /// The restore has no outstanding issuer steps.
    case complete
}

struct MigrationStepData: Decodable, Sendable {
    let kind: String
    let continuation: String?
    let item: MigrationItem?
    let url: URL?
    let session: String?
}

protocol MigrationCore: Sendable {
    func writeHistory(passphrase: String, path: String) async throws
    func migrationReview() async throws -> MigrationReviewData
    func write(token: String, ids: [String], passphrase: String, path: String) async throws
    func preview(path: String, passphrase: String) async throws -> MigrationReviewData
    func discard(token: String) async throws
    func apply(token: String, ids: [String], history: Bool) async throws -> MigrationReceipt
    func pending() async throws -> [MigrationReceipt]
    func next(id: String) async throws -> MigrationStepData
    func beginVisit(restore: String, item: String) async throws -> String
    func submitOffer(restore: String, item: String, request: IssuanceRequest) async throws -> String
}

public extension Wallet {
    private var migration: any MigrationCore {
        get throws {
            guard let core = bridge.migrationCore else { throw WalletError.internalFailure("Wallet migration is unavailable") }
            return core
        }
    }

    /// Loads the wallet inventory for user review before export.
    func reviewMigrationExport() async throws -> MigrationExportReview {
        try await MigrationExportReview(data: migration.migrationReview())
    }

    /// Writes a complete encrypted file and then publishes it to the chosen destination.
    /// - Parameters:
    ///   - review: Export review from this wallet.
    ///   - ids: Reviewed entries whose eligible signed values the user authorized.
    ///   - passphrase: Passphrase that protects the portable document.
    ///   - destination: Local file URL chosen for the finished document.
    func exportMigration(_ review: MigrationExportReview, includingValuesFor ids: Set<String>,
                         passphrase: String, to destination: URL) async throws {
        try await publishEncryptedFile(to: destination) { path in
            try await migration.write(token: review.data.token, ids: Array(ids), passphrase: passphrase, path: path)
        }
    }

    /// Exports the encrypted TS10 transaction log to the holder's chosen local file.
    func exportTransactionLog(passphrase: String, to destination: URL) async throws {
        try await publishEncryptedFile(to: destination) { path in
            try await migration.writeHistory(passphrase: passphrase, path: path)
        }
    }

    private func publishEncryptedFile(to destination: URL, write: (String) async throws -> Void) async throws {
        guard destination.isFileURL else { throw WalletError.invalidInput("Choose a local document URL") }
        let manager = FileManager.default
        let staging = destination.deletingLastPathComponent().appendingPathComponent(UUID().uuidString + ".tmp")
        defer { try? manager.removeItem(at: staging) }
        try await write(staging.path)
        try Task.checkCancellation()
        if manager.fileExists(atPath: destination.path) { _ = try manager.replaceItemAt(destination, withItemAt: staging) }
        else { try manager.moveItem(at: staging, to: destination) }
    }

    /// Opens an encrypted file for review before changing wallet records.
    /// - Parameters:
    ///   - source: Local URL of the portable file.
    ///   - passphrase: Passphrase supplied to decrypt the file.
    func previewMigrationImport(from source: URL, passphrase: String) async throws -> MigrationImportReview {
        guard source.isFileURL else { throw WalletError.invalidInput("Choose a local document URL") }
        let core = try migration
        return try await MigrationImportReview(data: core.preview(path: source.path, passphrase: passphrase), core: core)
    }

    /// Commits the selected records and returns a durable receipt for remaining issuer work.
    /// - Parameters:
    ///   - review: Live preview from this wallet.
    ///   - selection: Credential entries and history approved by the user.
    func applyMigrationImport(_ review: MigrationImportReview, selection: MigrationImportSelection) async throws -> MigrationRestore {
        try await MigrationRestore(migration.apply(token: review.data.token, ids: Array(selection.itemIDs),
                                                   history: selection.restoreHistory), wallet: self)
    }

    /// Returns persisted restores with outstanding work after reopening the wallet.
    func pendingMigrationRestores() async throws -> [MigrationRestore] {
        try await migration.pending().map { MigrationRestore($0, wallet: self) }
    }

    internal func nextMigrationReissuance(_ id: String) async throws -> MigrationReissuanceStep {
        let step = try await migration.next(id: id)
        switch step.kind {
        case "complete": return .complete
        case "visit": if let item = step.item, let url = step.url { return .visitIssuer(item, url) }
        case "unavailable": if let item = step.item { return .unavailable(item) }
        case "deferred": if let id = step.continuation.flatMap(DeferredIssuanceID.init(rawValue:)) { return .resumeDeferred(id) }
        case "awaiting": if let id = step.session.flatMap(IssuanceSessionID.init(rawValue:)) { return .awaitingIssuance(id) }
        case "review": if let id = step.session.flatMap(IssuanceSessionID.init(rawValue:)), let session = try await resumeIssuance(id) { return .reviewOffer(session) }
        default: break
        }
        throw WalletError.internalFailure("Reopen pending issuer requests")
    }

    /// Retains the destination item before a browser visit so its returned offer can resume normal issuance.
    /// - Parameters:
    ///   - restoreID: Identifier of the destination restore receipt.
    ///   - itemID: Reviewed item selected for a visit.
    func beginMigrationIssuerVisit(restoreID: String, itemID: String) async throws -> URL {
        let service = try await migration.beginVisit(restore: restoreID, item: itemID)
        guard let url = URL(string: service) else { throw WalletError.invalidInput("Issuer service is unavailable") }
        return url
    }

    /// Links the issuer’s returned offer to the selected item and resumes its issuance session.
    /// - Parameters:
    ///   - restoreID: Identifier of the destination restore receipt.
    ///   - itemID: Item associated with the issuer visit.
    ///   - request: Incoming credential offer to review.
    func submitMigrationOffer(restoreID: String, itemID: String, request: IssuanceRequest) async throws -> IssuanceSession {
        let id = try await migration.submitOffer(restore: restoreID, item: itemID, request: request)
        guard let sessionID = IssuanceSessionID(rawValue: id), let session = try await resumeIssuance(sessionID) else { throw WalletError.internalFailure("Reopen pending issuer requests") }
        return session
    }
}
