import Foundation

/// A wallet-issued disclosure decision. Show the claims, status advisories and every transaction before submitting.
public final class PresentationReview: Sendable {
    /// The credential disclosures and any additional Self-Issued ID Token identity.
    public let claims: ReviewedPresentationClaims
    /// The local advisories captured for the selected credentials.
    public let statuses: [CredentialStatusRecord]
    /// All transactions in request order, each paired with the selected authorizing credential.
    /// Show every item alongside the disclosures and submit this same review after approval.
    public let transactions: [ReviewedTransaction]
    let owner: Wallet
    let submit: @Sendable () async throws -> PresentationResult

    init(claims: ReviewedPresentationClaims, statuses: [CredentialStatusRecord], transactions: [ReviewedTransaction],
         owner: Wallet, submit: @escaping @Sendable () async throws -> PresentationResult) {
        self.claims = claims
        self.statuses = statuses
        self.transactions = transactions
        self.owner = owner
        self.submit = submit
    }
}

/// One transaction bound by the selected credential. The wallet hashes the received base64url string.
public struct ReviewedTransaction: Equatable, Sendable {
    /// Registered wire type. Use it to select the renderer for custom details.
    public let type: String
    /// Wallet-configured title. For issuer-directed payments use the authenticated instructions.
    public let displayName: String
    /// The one selected option that authorizes this item. Match both IDs to the displayed credential.
    public let authorizer: PresentationCredentialSelection
    /// Validated type-specific fields. Display every detail for a custom transaction. Keep exact
    /// numeric values. For issuer-directed payments, use the placements in ``payment`` instead.
    public let detailsJSON: String
    /// Authenticated instructions for an SD-JWT payment. Show the mandatory warning and ask for
    /// explicit confirmation when the request is unsigned. Other transactions have no such instructions.
    public let payment: PaymentConsent?
    /// True for an explicitly enabled mdoc payment. Show every detail with wallet-owned labels.
    /// The verifier can verify the device-signed hash. Fresh biometrics are enforced locally and
    /// the mdoc carries no authentication-method evidence or SD-JWT issuer instructions.
    public let isMdocPayment: Bool
    /// For either payment format, warn about the unsigned request and obtain explicit confirmation.
    public let requiresUnsignedRequestWarning: Bool
}

/// Effective disclosures across the selected queries, prepared without signing or transport.
public struct ReviewedPresentationClaims: Equatable, Sendable {
    /// Effective contributions kept separate for each selected query and credential.
    public let credentials: [PresentationCredentialClaims]

    /// Additional identity sent alongside the credentials, or `nil` for a presentation alone.
    /// Show the identifier and key information before consent. Reuse can link presentations.
    public let idTokenSubject: SelfIssuedIDTokenSubject?

    /// Creates a read-only description of the disclosures.
    /// - Parameters:
    ///   - credentials: Effective claims and provenance for each contribution.
    ///   - idTokenSubject: Identity disclosed by a combined presentation and Self-Issued ID Token.
    public init(credentials: [PresentationCredentialClaims], idTokenSubject: SelfIssuedIDTokenSubject? = nil) {
        self.credentials = credentials
        self.idTokenSubject = idTokenSubject
    }
}

/// Identity the verifier receives in a Self-Issued ID Token.
///
/// In both cases, `subject` is the exact identifier sent as issuer (`iss`) and subject (`sub`).
/// The verifier can use the identifier or signing key to recognize the holder across presentations.
/// Read the associated values for display. The diagnostic description hides them.
///
/// ```swift
/// switch review.claims.idTokenSubject {
/// case let .did(subject, keyID):
///     showIdentifier(subject, signingKeyID: keyID)
/// case let .jwkThumbprint(subject, publicJWK):
///     showIdentifier(subject, publicKeyJSON: publicJWK)
/// case nil:
///     break
/// }
/// ```
public enum SelfIssuedIDTokenSubject: Equatable, Sendable, CustomStringConvertible {
    /// The holder DID and the signing key reference sent in the `kid` header.
    /// Some DIDs, including `did:jwk`, also encode the public key.
    case did(subject: String, keyID: String)

    /// The SHA-256 JWK thumbprint URI and the public key JSON sent in `sub_jwk`.
    case jwkThumbprint(subject: String, publicJWK: String)

    /// Omits identifying values from diagnostics.
    public var description: String { "SelfIssuedIDTokenSubject(<redacted>)" }
}

/// Keep query contributions separate: received array positions are not stored claim identities.
public struct PresentationCredentialClaims: Equatable, Sendable, CustomStringConvertible {
    /// Identifier of the DCQL credential query fulfilled by this contribution.
    public let queryID: String
    /// Identifier of the stored credential supplying this contribution.
    public let credentialID: String
    /// Credential format identifier used by the presenter.
    public let format: String
    /// JSON object containing the effective claims, including unavoidable additional values.
    /// Locations marked `isBinary` identify unpadded base64url strings.
    public let claimsJSON: String
    /// Whether the presenter sends the credential in full instead of selectively disclosing claims.
    public let wholeCredential: Bool
    /// Original and received claim paths together with the reasons each value is included.
    public let locations: [PresentationClaimLocation]

    /// Creates one query's effective credential contribution.
    /// - Parameters:
    ///   - queryID: Identifier of the fulfilled DCQL credential query.
    ///   - credentialID: Identifier of the selected stored credential.
    ///   - format: Credential format identifier used for presentation.
    ///   - claimsJSON: JSON object containing the claims carried by this contribution.
    ///   - wholeCredential: Whether the credential is shared in full.
    ///   - locations: Source/received path mappings and sharing provenance for the claims.
    public init(queryID: String, credentialID: String, format: String, claimsJSON: String,
                wholeCredential: Bool, locations: [PresentationClaimLocation]) {
        self.queryID = queryID; self.credentialID = credentialID; self.format = format
        self.claimsJSON = claimsJSON; self.wholeCredential = wholeCredential; self.locations = locations
    }

    /// Omits private presentation data from the default textual description.
    public var description: String { "PresentationCredentialClaims(<redacted>)" }
}

/// Typed JSON-array paths retain object keys and original versus compacted array positions.
public struct PresentationClaimLocation: Equatable, Sendable {
    /// JSON-array path in the stored credential, preserving string keys and integer indexes.
    public let sourcePathJSON: String
    /// JSON-array path in the effective claims; array indexes may be compacted after disclosure.
    public let receivedPathJSON: String
    /// Original SDK selection identifiers whose disclosures or selected elements carry this value.
    public let sharedBy: [String]
    /// Whether the value is outside selectively disclosed ancestors or belongs to a credential shared in full.
    public let alwaysCarried: Bool
    /// Whether this value is an mdoc CBOR byte string, represented by one base64url string in the review.
    public let isBinary: Bool
    /// The verifier's stated intention to retain the mdoc element containing this value.
    /// `false` means the verifier says it does not intend to keep it. `nil` means no intention
    /// was supplied or the claim is outside an mdoc element. The wallet cannot enforce this statement.
    /// Show the intention once per element, including when the element contains nested values.
    public let intentToRetain: Bool?

    /// Creates the provenance mapping for one effective claim value.
    /// - Parameters:
    ///   - sourcePathJSON: JSON-array path identifying the original stored claim.
    ///   - receivedPathJSON: JSON-array path locating the value in the effective claims.
    ///   - sharedBy: Original selection identifiers carrying the value, rather than received paths.
    ///   - alwaysCarried: Whether the value is carried independently of selective-disclosure choices.
    ///   - isBinary: Whether the received path identifies one binary value.
    ///   - intentToRetain: The verifier's stated retention intent for this mdoc element, if supplied.
    public init(sourcePathJSON: String, receivedPathJSON: String, sharedBy: [String], alwaysCarried: Bool,
                isBinary: Bool = false, intentToRetain: Bool? = nil) {
        self.sourcePathJSON = sourcePathJSON; self.receivedPathJSON = receivedPathJSON
        self.sharedBy = sharedBy; self.alwaysCarried = alwaysCarried; self.isBinary = isBinary
        self.intentToRetain = intentToRetain
    }
}
