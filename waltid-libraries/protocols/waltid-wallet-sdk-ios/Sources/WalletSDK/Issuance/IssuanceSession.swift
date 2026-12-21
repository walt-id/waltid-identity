import Foundation

/// Durable reference for cancelling a wallet issuance session.
public struct IssuanceSessionID: RawRepresentable, Hashable, Codable, Sendable, CustomStringConvertible {
    /// Printable form for diagnostics that omits the saved reference.
    public var description: String { "IssuanceSessionID(<redacted>)" }

    /// Persist this value when the app needs to restore the offer.
    public let rawValue: String
    /// Restores a saved session reference.
    /// - Parameter rawValue: Previously saved reference from this wallet.
    public init?(rawValue: String) {
        guard !rawValue.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        self.rawValue = rawValue
    }
}

/// Browser-grant reference. The wallet validates the retained grant, callback and state on use.
public struct IssuanceAuthorizationID: RawRepresentable, Hashable, Codable, Sendable, CustomStringConvertible {
    /// Printable form for diagnostics that omits the saved reference.
    public var description: String { "IssuanceAuthorizationID(<redacted>)" }

    /// Persist this value before opening the browser.
    public let rawValue: String
    /// Restores a saved browser continuation.
    /// - Parameter rawValue: Previously saved reference from this wallet.
    public init?(rawValue: String) {
        guard !rawValue.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        self.rawValue = rawValue
    }

    init(session: IssuanceSessionID) { rawValue = session.rawValue }
}

/// Wallet-local reference for resuming a retained deferred credential.
public struct DeferredIssuanceID: RawRepresentable, Hashable, Codable, Sendable, CustomStringConvertible {
    /// Printable form for diagnostics that omits the saved reference.
    public var description: String { "DeferredIssuanceID(<redacted>)" }

    /// Persist this value when the app needs to resume deferred issuance.
    public let rawValue: String
    /// Restores a saved deferred reference.
    /// - Parameter rawValue: Previously saved reference from this wallet.
    public init?(rawValue: String) {
        guard !rawValue.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        self.rawValue = rawValue
    }
}

/// A browser offer reviewed in this wallet.
public struct AuthorizationCodeOffer: Sendable {
    /// Identifier matched against discovery. Check your issuer and server allowlist independently.
    /// Stop before acceptance if no registration matches the exact identifier.
    public let authorizationServer: String

    /// Accepts the offer and prepares a browser request and its durable callback reference.
    /// A rejected holder choice throws `WalletError.issuanceBinding` before handoff.
    /// Before launching the system browser, save the wallet, session and authorization IDs under
    /// the returned state in protected storage. A shared redirect requires `iss` on success and error.
    /// - Parameters:
    ///   - registration: Client identifier and exact redirect registered at the selected server.
    ///   - credentials: Target and key choices. Omit only for a single configuration with the default holder.
    ///     On retry, pass the resumed session’s ``IssuanceSession/acceptedCredentials`` when present.
    public func beginAuthorization(using registration: IssuanceClientRegistration,
                                   credentials: [IssuanceCredentialSelection]? = nil) async throws -> PendingIssuanceAuthorization {
        try await wallet.beginAuthorization(id, registration: registration, credentials: credentials)
    }

    let id: IssuanceSessionID
    let wallet: Wallet
}

/// A pre-authorized offer and the inputs required by its selected authorization server.
public struct PreAuthorizedOffer: Sendable {
    /// Identifier matched against discovery. Use your own allowlist when choosing a registration.
    public let authorizationServer: String
    /// Whether to supply the wallet OAuth client ID when accepting. Pass the same
    /// credentials as for acceptance, including on retry.
    /// Reopen after a failure to account for an ID the wallet has retained. A Wallet Provider can
    /// need the ID for an attested key even when the token request stays anonymous and the proof omits `iss`.
    ///
    /// The wallet checks your proof-key policy only on acceptance. If it can delegate to a configured
    /// Wallet Provider, supply the ID for selected credentials requiring key attestation. A custom
    /// attester can make the ID unnecessary for that exchange.
    ///
    /// - Parameter credentials: The selections you will pass when accepting. Use nil for the session defaults.
    /// - Returns: Whether a selected operation can still need an app-supplied client ID.
    public func requiresClientID(credentials: [IssuanceCredentialSelection]? = nil) -> Bool {
        credentials?.contains { clientIDRequiredFor.contains($0.configurationID) } ?? !clientIDRequiredFor.isEmpty
    }

    let clientIDRequiredFor: Set<String>
    /// Input requested by the credential issuer when the holder needs a separate code.
    public let transactionCode: IssuanceTransactionCode?

    /// Accepts the offer after the holder reviews the credentials and supplies any requested inputs.
    /// - Parameters:
    ///   - transactionCode: Holder-entered code for an offer with a transaction-code prompt.
    ///   - credentials: Target and key choices. Omit only for a single configuration with the default holder.
    ///     On retry, pass the resumed session’s ``IssuanceSession/acceptedCredentials`` when present.
    ///   - clientID: Wallet OAuth client ID when ``requiresClientID(credentials:)`` returns true.
    /// - Returns: The issuance outcome, including stored IDs and deferred targets even on partial failure.
    ///   Check `bindingFailure` for a rejected holder choice. Protected signing may prompt separately for
    ///   the token, holder proof and credential request. Optional notifications skip interactive signing.
    ///   Authentication never replaces holder consent.
    public func accept(transactionCode: String? = nil, credentials: [IssuanceCredentialSelection]? = nil,
                       clientID: String? = nil) async throws -> IssuanceOutcome {
        try await wallet.accept(id, transactionCode: transactionCode, credentials: credentials, clientID: clientID)
    }

    let id: IssuanceSessionID
    let wallet: Wallet
}

/// The grant selected during discovery and the operation available after review.
public enum IssuanceGrantSession: Sendable {
    /// A reviewed offer ready for browser authorization.
    case authorizationCode(AuthorizationCodeOffer)
    /// A reviewed offer ready for pre-authorized issuance.
    case preAuthorized(PreAuthorizedOffer)
}

/// Issuer and credential preview together with the chosen grant.
public struct IssuanceSession: Sendable {
    /// Save this reference to reopen or cancel the offer.
    public let id: IssuanceSessionID
    /// Issuer and credential information to show before acceptance.
    public let offer: IssuanceOfferPreview
    private let holderBindingRequirements: [String: IssuanceBindingRequirement]

    /// Check the holder requirement before asking for approval.
    /// Acceptance checks the selected key and any required DID again.
    ///
    /// - Parameter credential: A credential preview from this session’s offer.
    /// - Returns: The requirement for its configuration, or nil if that ID is outside this offer.
    public func bindingRequirement(for credential: IssuanceCredentialPreview) -> IssuanceBindingRequirement? {
        holderBindingRequirements[credential.configurationID]
    }

    /// Locked choices when this offer was loaded, or `nil` while choices are still open.
    /// After a retryable failure, resume the offer and pass this list back as `credentials`, even if you
    /// originally omitted it. The wallet reuses the accepted keys, including those created for this offer.
    /// Start a new offer to change choices or request fresh keys.
    public let acceptedCredentials: [IssuanceCredentialSelection]?
    /// The grant selected by discovery and its available operation.
    public let grant: IssuanceGrantSession

    init(_ review: IssuanceOfferReview, wallet: Wallet) throws {
        guard let id = IssuanceSessionID(rawValue: review.id) else {
            throw WalletError.internalFailure("Wallet core returned an invalid issuance session ID")
        }
        self.id = id
        offer = review.offer
        holderBindingRequirements = review.holderBindingRequirements
        acceptedCredentials = review.acceptedCredentials
        switch offer.grant {
        case .authorizationCode:
            grant = .authorizationCode(.init(authorizationServer: review.authorizationServer, id: id, wallet: wallet))
        case .preAuthorizedCode:
            grant = .preAuthorized(.init(authorizationServer: review.authorizationServer, clientIDRequiredFor: review.clientIDRequiredFor,
                                         transactionCode: offer.transactionCode, id: id, wallet: wallet))
        }
    }
}

/// A browser request paired with the callback continuation that created it.
public struct PendingIssuanceAuthorization: Sendable {
    /// Durable callback reference for the original wallet. The return expires ten minutes after preparation.
    public let id: IssuanceAuthorizationID
    /// Browser URL, PKCE challenge and expected redirect.
    public let request: IssuanceAuthorization

    /// Completes this authorization after the browser returns to the app.
    /// - Parameter callback: URI delivered to the host by the browser.
    public func complete(_ callback: URL) async throws -> IssuanceOutcome {
        try await wallet.completeAuthorization(id, callback: callback)
    }

    let wallet: Wallet
}

/// Current retained state, refreshed by listing issuance continuations.
public enum IssuanceContinuationStatus: Equatable, Sendable {
    /// No recognized continuation state has been supplied.
    case unresolved
    /// The issuer is still processing the credential request.
    case awaitingIssuer
    /// Issued credentials are waiting to be saved locally.
    case awaitingLocalSave
    /// The issuer request outcome is uncertain; automatic retry is unsafe.
    case remoteOutcomeUncertain
    /// The local save outcome is uncertain; automatic takeover is unsafe.
    case storageOutcomeUncertain
}

/// Issuance continuation awaiting issuer processing or local credential storage.
public struct DeferredCredential: Equatable, Sendable {
    /// Snapshot from the open wallet when it listed this delivery.
    public struct Retention: Equatable, Sendable {
        /// Original offer for matching the saved review. Isolated requests can have no offer.
        public let sessionID: IssuanceSessionID?

        /// False when the latest progress exists only in memory. Keep this wallet open and retry there.
        public let persisted: Bool

        /// Records the offer owner and whether its current progress reached the wallet store.
        ///
        /// - Parameters:
        ///   - sessionID: Original offer, or nil for a delivery without one.
        ///   - persisted: Whether the configured store accepted the latest progress.
        public init(sessionID: IssuanceSessionID?, persisted: Bool) {
            self.sessionID = sessionID
            self.persisted = persisted
        }
    }

    /// Current owner and checkpoint. Call ``Wallet/listDeferredIssuance()`` to obtain a fresh observation.
    public let retention: Retention?

    /// Opaque identifier used to resume this deferred operation.
    public let id: DeferredIssuanceID

    /// Credential configuration, or nil when an isolated request did not supply one.
    public let credentialConfigurationID: String?

    /// Issuer-granted dataset identifier, when available.
    public let credentialIdentifier: String?

    /// Issuer-recommended minimum polling interval in seconds.
    public let intervalSeconds: Int64?

    /// Current retained state of the continuation.
    public let status: IssuanceContinuationStatus

    /// Issuer display metadata only, without credential values or protocol secrets.
    public let displayMetadataJSON: String?

    /// Creates a deferred credential continuation.
    ///
    /// - Parameters:
    ///   - id: Opaque deferred operation identifier.
    ///   - credentialConfigurationID: Credential configuration, if supplied by the original request.
    ///   - intervalSeconds: Issuer-recommended polling interval.
    ///   - credentialIdentifier: Optional issuer-granted dataset identifier.
    ///   - status: Current retained state of the continuation.
    ///   - retention: Wallet observation from the latest listing, when available.
    ///   - displayMetadataJSON: Optional issuer display metadata, without credential values or protocol secrets.
    public init(id: DeferredIssuanceID, credentialConfigurationID: String? = nil, intervalSeconds: Int64? = nil, credentialIdentifier: String? = nil,
                status: IssuanceContinuationStatus = .unresolved, displayMetadataJSON: String? = nil, retention: Retention? = nil) {
        self.retention = retention
        self.id = id
        self.credentialConfigurationID = credentialConfigurationID
        self.intervalSeconds = intervalSeconds
        self.credentialIdentifier = credentialIdentifier
        self.status = status
        self.displayMetadataJSON = displayMetadataJSON
    }
}

struct IssuanceOfferReview: Sendable {
    let id: String
    let offer: IssuanceOfferPreview
    let authorizationServer: String
    let clientIDRequiredFor: Set<String>
    let holderBindingRequirements: [String: IssuanceBindingRequirement]
    let acceptedCredentials: [IssuanceCredentialSelection]?
}

/// Choices available to the holder after an interrupted issuance review.
public enum IssuanceReviewState: Sendable, Equatable {
    /// Correct the choices and try again.
    case editable
    /// Retry with the same choices and previously accepted keys.
    case accepted
    /// The offer cannot accept a selection now. An exchange may still be in progress.
    /// Check the original issuance and saved credentials before starting another offer.
    case unavailable
}
