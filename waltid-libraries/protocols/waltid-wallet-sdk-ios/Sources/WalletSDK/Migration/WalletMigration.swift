import Foundation

/// Trusted configuration for portability of one end-user credential type.
public struct MigrationCredentialProfile: Codable, Sendable {
    /// The issuer's legal role in the portability descriptor.
    public enum IssuerType: String, Codable, Sendable {
        /// Issues person identification data.
        case PIDProvider
        /// Issues qualified electronic attestations of attributes.
        case QEAAProvider
        /// Issues non-qualified electronic attestations of attributes.
        case NonQEAAProvider
        /// Issues electronic attestations on behalf of a public-sector authentic source.
        case PubEEAProvider
    }
    private let authority: [String: String]
    /// The signed SD-JWT VC type or mdoc document type.
    public let credentialType: String
    /// The issuer display name established during onboarding.
    public let issuerName: String
    /// The scheme used for the issuer's legal identifier.
    public let identifierScheme: String
    /// The issuer's legal identifier in the configured scheme.
    public let identifier: String
    /// The issuing organization's role.
    public let issuerType: IssuerType
    /// The issuer service where the holder can obtain a fresh credential offer.
    public let supplyPointURL: URL
    /// Whether the holder may include the signed values of an eligible unbound credential.
    public let permitsValueTransfer: Bool
    /// Local display name for the credential type. Never included in the exported document.
    public let credentialName: String?

    /// Registers a credential type and its issuer using information provisioned by the host.
    ///
    /// - Parameters:
    ///   - authority: Receipt authority for verifying the credential's signature, issuer and format.
    ///   - credentialType: Signed SD-JWT VC type or mdoc document type.
    ///   - issuerName: Display name provided by the issuer during onboarding.
    ///   - identifierScheme: Scheme that defines the issuer's legal identifier.
    ///   - identifier: Issuer identifier within that scheme.
    ///   - issuerType: Legal role used in the exported descriptor.
    ///   - supplyPointURL: Issuer service the holder can visit to request a new credential.
    ///   - permitsValueTransfer: Permits the holder to include eligible unbound credential values during export. Defaults to false.
    ///   - credentialName: Optional display name from the local issuer registration.
    public init(authority: CredentialReceiptAuthority, credentialType: String, issuerName: String,
                identifierScheme: String, identifier: String, issuerType: IssuerType,
                supplyPointURL: URL, permitsValueTransfer: Bool = false, credentialName: String? = nil) {
        self.authority = authority.fields
        self.credentialType = credentialType
        self.issuerName = issuerName
        self.identifierScheme = identifierScheme
        self.identifier = identifier
        self.issuerType = issuerType
        self.supplyPointURL = supplyPointURL
        self.permitsValueTransfer = permitsValueTransfer
        self.credentialName = credentialName
    }
}

/// A credential entry that the wallet has classified for export or import review.
public struct MigrationItem: Decodable, Identifiable, Sendable, CustomStringConvertible {
    /// Omits private review and restore details from diagnostics.
    public var description: String { "MigrationItem(<redacted>)" }

    /// How this wallet can handle the reviewed credential.
    public enum Action: String, Decodable, Sendable {
        /// The wallet can transfer the signed credential value with the holder's consent.
        case restoreFromFile = "RestoreFromFile"
        /// The holder can obtain a newly issued credential from a registered issuer.
        case requestFromIssuer = "RequestFromIssuer"
        /// Available metadata or issuer trust is insufficient to transfer or reissue this credential.
        case unavailable = "Unavailable"
    }
    /// The identifier to use when selecting this review entry.
    public let id: String
    /// The signed credential type identifier.
    public let credentialType: String
    /// The local display name, if supplied by this wallet's issuer registration.
    public let credentialName: String?
    /// The issuer shown in review when the wallet has issuer information.
    public let issuer: String?
    /// The operation the host can offer for this item.
    public let action: Action
    /// Verified start or issuance time in Unix seconds, when supplied.
    public let validFrom: Int64?
    /// Verified expiry in Unix seconds, when supplied.
    public let validUntil: Int64?
    /// One-based position among items with the same displayed name or fallback type.
    public let reviewNumber: Int?
}

/// A source-wallet inventory for choosing which eligible credential values to export.
public struct MigrationExportReview: Sendable {
    let data: MigrationReviewData
    let wallet: Wallet
    /// The credentials to display before exporting.
    public var items: [MigrationItem] { data.items }
    /// The number of retained transactions available for export.
    public var historyCount: Int { data.historyCount }

    /// Writes an authenticated, passphrase-encrypted migration document at the chosen destination.
    ///
    /// If the transfer fails with ``WalletError/historyTooLarge``, offer to retry with `includeHistory` set to `false`.
    ///
    /// - Parameters:
    ///   - ids: Identifiers of eligible credentials whose signed values the holder agreed to include.
    ///   - includeHistory: Include all retained transactions. Set to false to leave them on this device only.
    ///   - passphrase: Holder-selected passphrase of 16–128 UTF-8 bytes for the new document.
    ///   - destination: Writable file URL chosen by the holder.
    public func export(includingValuesFor ids: Set<String>, includeHistory: Bool = true, passphrase: String, to destination: URL) async throws {
        try await wallet.publishEncryptedFile(to: destination) { path in
            try await wallet.migration.write(token: data.token, ids: Array(ids), includeHistory: includeHistory,
                                             passphrase: passphrase, path: path)
        }
    }
}

/// An authenticated file review bound to the destination wallet that opened it.
public struct MigrationImportReview: Sendable {
    let data: MigrationReviewData
    let wallet: Wallet
    /// The credentials and available restore actions to show before consent.
    public var items: [MigrationItem] { data.items }
    /// The number of transactions available if the holder chooses to restore history.
    public var historyCount: Int { data.historyCount }
    /// Releases the reviewed document when the holder leaves without applying it.
    public func discard() async { try? await wallet.migration.discard(token: data.token) }

    /// Restores the holder’s selection to the wallet that opened this review.
    ///
    /// - Parameters:
    ///   - itemIDs: Identifiers selected from this review.
    ///   - restoreHistory: Whether to merge the file’s transaction history.
    public func restore(itemIDs: Set<String>, restoreHistory: Bool) async throws -> MigrationRestore {
        try await MigrationRestore(wallet.migration.apply(token: data.token, ids: Array(itemIDs), history: restoreHistory), wallet: wallet)
    }
}

/// A reviewed credential and its outcome in the destination wallet.
public struct MigrationItemResult: Decodable, Sendable {
    /// The outcome recorded for one credential after consent.
    public enum Disposition: String, Decodable, Sendable {
        /// The signed credential from the file was stored locally.
        case restored = "Restored"
        /// The entry was omitted or its signed value was already present.
        case skipped = "Skipped"
        /// A conflicting local credential was preserved.
        case conflict = "Conflict"
        /// A selected issuer request still needs completion.
        case pending = "Pending"
        /// Normal issuance saved a fresh credential for this request.
        case reissued = "Reissued"
    }
    /// The reviewed credential associated with this outcome.
    public let item: MigrationItem
    /// The latest outcome for this item.
    public let disposition: Disposition
}

/// Transaction counts from the committed history merge.
public struct MigrationHistoryResult: Decodable, Sendable {
    /// New transactions stored by this attempt.
    public let added: Int
    /// Identical transactions already present.
    public let alreadyPresent: Int
    /// Entries previously erased from this wallet and therefore skipped.
    public let suppressed: Int
}

/// A receipt for the current selection. Reopening pending work returns only outstanding issuer requests.
public struct MigrationRestore: Identifiable, Sendable, CustomStringConvertible {
    /// Omits private review and restore details from diagnostics.
    public var description: String { "MigrationRestore(<redacted>)" }

    /// The durable restore identifier used to resume issuer work.
    public let id: String
    /// The per-credential outcomes at the time this receipt was read.
    public let items: [MigrationItemResult]
    /// Absent if history was not selected or the caller reopened pending issuer work.
    public let history: MigrationHistoryResult?
    let wallet: Wallet
    init(_ receipt: MigrationReceipt, wallet: Wallet) {
        id = receipt.id
        items = receipt.items
        history = receipt.history
        self.wallet = wallet
    }
    /// Returns the next outstanding request for this document, including earlier selections, PID first.
    public func nextReissuance() async throws -> MigrationReissuanceStep { try await wallet.nextMigrationReissuance(id) }

    /// Set aside the unavailable PID after explicit consent and continue the other requests.
    /// - Parameter itemID: The unavailable PID’s item ID from the current reissuance step.
    public func postponeUnavailable(itemID: String) async throws -> MigrationReissuanceStep {
        try await wallet.migration.postpone(restore: id, item: itemID)
        return try await nextReissuance()
    }
}

/// The next host action for the selected credentials that need an issuer.
public enum MigrationReissuanceStep: Sendable {
    /// Ask the holder to visit the registered issuer service for this item.
    case visitIssuer(MigrationIssuerVisit)
    /// Present the normal issuance review for the matched offer.
    case reviewOffer(IssuanceSession)
    /// Resume the stored deferred issuance identified by this continuation.
    case resumeDeferred(DeferredIssuanceID)
    /// The wallet has an existing issuance session for this item.
    case awaitingIssuance(IssuanceSessionID)
    /// Show the item whose issuer registration is unavailable.
    case unavailable(MigrationItem, canPostpone: Bool)
    /// All selected issuer work in this restore has completed.
    case complete
}

/// The selected issuer request in the wallet that owns the restore.
public struct MigrationIssuerVisit: Sendable, CustomStringConvertible {
    /// Omits private review and restore details from diagnostics.
    public var description: String { "MigrationIssuerVisit(<redacted>)" }

    /// The credential the holder can request from this issuer.
    public let item: MigrationItem
    fileprivate let wallet: Wallet
    fileprivate let restoreID: String

    /// Records this visit and returns the trusted service URL to open for the holder.
    public func begin() async throws -> URL {
        let service = try await wallet.migration.beginVisit(restore: restoreID, item: item.id)
        guard let url = URL(string: service) else { throw WalletError.invalidInput("Issuer service is unavailable") }
        return url
    }

    /// Checks the returned offer against this visit and opens its ordinary issuance session.
    /// - Parameter offer: Credential offer received from the issuer.
    public func reviewOffer(_ offer: IssuanceRequest) async throws -> IssuanceSession {
        let id = try await wallet.migration.submitOffer(restore: restoreID, item: item.id, request: offer)
        guard let sessionID = IssuanceSessionID(rawValue: id), let session = try await wallet.resumeIssuance(sessionID) else {
            throw WalletError.internalFailure("Reopen pending issuer requests")
        }
        return session
    }
}

public extension Wallet {
    /// Reads the wallet's eligible credentials and retained history for the export screen.
    func reviewMigrationExport() async throws -> MigrationExportReview {
        try await MigrationExportReview(data: migration.migrationReview(), wallet: self)
    }

    /// Saves the encrypted transaction log without transferring any credentials.
    /// - Parameters:
    ///   - passphrase: Holder-selected passphrase of 16–128 UTF-8 bytes for the new document.
    ///   - destination: Local file URL selected by the holder.
    func exportTransactionLog(passphrase: String, to destination: URL) async throws {
        try await publishEncryptedFile(to: destination) { path in
            try await migration.writeHistory(passphrase: passphrase, path: path)
        }
    }

    fileprivate func publishEncryptedFile(to destination: URL, write: (String) async throws -> Void) async throws {
        guard destination.isFileURL else { throw WalletError.invalidInput("Choose a local document URL") }
        let manager = FileManager.default
        let staging = destination.deletingLastPathComponent().appendingPathComponent(UUID().uuidString + ".tmp")
        defer { try? manager.removeItem(at: staging) }
        try await write(staging.path)
        try Task.checkCancellation()
        if manager.fileExists(atPath: destination.path) { _ = try manager.replaceItemAt(destination, withItemAt: staging) }
        else { try manager.moveItem(at: staging, to: destination) }
    }

    /// Authenticates the complete document and returns the rows the host can offer for selection.
    ///
    /// - Parameters:
    ///   - source: Readable file URL obtained from the document picker.
    ///   - passphrase: Passphrase used to encrypt the document.
    func previewMigrationImport(from source: URL, passphrase: String) async throws -> MigrationImportReview {
        guard source.isFileURL else { throw WalletError.invalidInput("Choose a local document URL") }
        let core = try migration
        return try await MigrationImportReview(data: core.preview(path: source.path, passphrase: passphrase), wallet: self)
    }

    /// Lists restores with outstanding issuer work in the open wallet.
    func pendingMigrationRestores() async throws -> [MigrationRestore] {
        try await migration.pending().map { MigrationRestore($0, wallet: self) }
    }

    fileprivate func nextMigrationReissuance(_ id: String) async throws -> MigrationReissuanceStep {
        switch try await migration.next(id: id) {
        case .visit(let item): return .visitIssuer(MigrationIssuerVisit(item: item, wallet: self, restoreID: id))
        case .unavailable(let item, let allowed): return .unavailable(item, canPostpone: allowed)
        case .deferred(let id): return .resumeDeferred(id)
        case .awaiting(let id): return .awaitingIssuance(id)
        case .review(let id):
            guard let session = try await resumeIssuance(id) else { throw WalletError.internalFailure("Reopen pending issuer requests") }
            return .reviewOffer(session)
        case .complete: return .complete
        }
    }

    fileprivate var migration: any MigrationCore {
        get throws {
            guard let core = bridge.migrationCore else { throw WalletError.internalFailure("Wallet migration is unavailable") }
            return core
        }
    }
}

struct MigrationReviewData: Decodable, Sendable, CustomStringConvertible {
    var description: String { "MigrationReviewData(<redacted>)" }

    let token: String
    let items: [MigrationItem]
    let historyCount: Int
}

struct MigrationReceipt: Decodable, Sendable { let id: String; let items: [MigrationItemResult]; let history: MigrationHistoryResult? }

enum MigrationStepData: Decodable, Sendable {
    case visit(item: MigrationItem)
    case review(session: IssuanceSessionID)
    case deferred(continuation: DeferredIssuanceID)
    case awaiting(session: IssuanceSessionID)
    case unavailable(item: MigrationItem, canPostpone: Bool)
    case complete
}

protocol MigrationCore: Sendable {
    func writeHistory(passphrase: String, path: String) async throws
    func migrationReview() async throws -> MigrationReviewData
    func write(token: String, ids: [String], includeHistory: Bool, passphrase: String, path: String) async throws
    func preview(path: String, passphrase: String) async throws -> MigrationReviewData
    func discard(token: String) async throws
    func apply(token: String, ids: [String], history: Bool) async throws -> MigrationReceipt
    func pending() async throws -> [MigrationReceipt]
    func next(id: String) async throws -> MigrationStepData
    func postpone(restore: String, item: String) async throws
    func beginVisit(restore: String, item: String) async throws -> String
    func submitOffer(restore: String, item: String, request: IssuanceRequest) async throws -> String
}
