import Foundation

/// Partial request context retained when an OpenID4VP request is invalid.
///
/// A reportable invalid request has a validated, non-blank client identifier.
/// Its nonce remains optional because a missing nonce can itself be the
/// validation error. A ready preview exposes a validated, non-optional nonce
/// through ``PresentationRequest``.
public struct PartialPresentationRequest: Equatable, Sendable, CustomStringConvertible {
    /// Validated OpenID4VP client identifier.
    public let clientID: String

    /// Typed metadata supplied by the OpenID4VP verifier when available.
    public let verifierMetadata: VerifierMetadata?

    /// Authentication established for the authorization request or its Request Object.
    public let requestAuthentication: PresentationRequestAuthentication

    /// Destination of an error response, including a redirect or form submission.
    /// Show this address before asking whether to notify the verifier.
    public let responseURI: URL

    /// OpenID state value when available.
    public let state: String?

    /// OpenID nonce value when available.
    public let nonce: String?

    /// Message protection selected for the error response.
    public let responseEncryption: PresentationResponseEncryption

    /// Creates partial presentation request context.
    ///
    /// - Parameters:
    ///   - clientID: Validated OpenID4VP client identifier from the request.
    ///   - requestAuthentication: Authentication facts established while resolving the request.
    ///   - responseEncryption: Message protection for the error response.
    ///   - responseURI: Destination of the error response.
    ///   - verifierMetadata: Typed metadata supplied by the verifier when available.
    ///   - state: OpenID state value from the request, when provided.
    ///   - nonce: OpenID nonce value from the request, when provided. May be nil if the missing nonce is the validation error.
    public init(
        clientID: String,
        requestAuthentication: PresentationRequestAuthentication,
        responseEncryption: PresentationResponseEncryption,
        responseURI: URL,
        verifierMetadata: VerifierMetadata? = nil,
        state: String? = nil,
        nonce: String? = nil
    ) throws {
        guard Self.hasValidClientID(clientID) else {
            throw WalletError.invalidInput("A reportable presentation request must contain a non-blank client ID.")
        }
        self.clientID = clientID
        self.verifierMetadata = verifierMetadata
        self.requestAuthentication = requestAuthentication
        self.responseURI = responseURI
        self.state = state
        self.nonce = nonce
        self.responseEncryption = responseEncryption
    }

    static func hasValidClientID(_ clientID: String) -> Bool {
        isPresentationIdentifierNonBlank(clientID)
    }

    /// Omits private presentation data from the default textual description.
    public var description: String { "PartialPresentationRequest(<redacted>)" }
}

/// Message protection for a presentation or refusal, independent of transport security and verifier trust.
public enum PresentationResponseEncryption: Equatable, Sendable {
    /// The wallet sends the response without message-level encryption.
    case notRequired

    /// The wallet must encrypt the response, including an error, to the selected verifier key.
    case required(ResponseEncryptionDetails)
}

/// Algorithms and verifier key identity selected for response encryption.
///
/// These values describe response protection and do not establish verifier trust.
public struct ResponseEncryptionDetails: Equatable, Sendable {
    /// JWE `alg` value selected by the protocol implementation.
    public let keyManagementAlgorithm: String

    /// JWE `enc` value selected by the protocol implementation.
    public let contentEncryptionAlgorithm: String

    /// Verifier-provided identifier of the selected encryption key.
    public let verifierKeyID: String?

    /// RFC 7638 thumbprint of the selected verifier encryption key.
    public let verifierKeyThumbprint: String

    /// Creates response-encryption details.
    ///
    /// - Parameters:
    ///   - keyManagementAlgorithm: JWE `alg` value selected for the response.
    ///   - contentEncryptionAlgorithm: JWE `enc` value selected for the response.
    ///   - verifierKeyID: Verifier-provided identifier of the selected public key.
    ///   - verifierKeyThumbprint: RFC 7638 thumbprint of the selected public key.
    public init(
        keyManagementAlgorithm: String,
        contentEncryptionAlgorithm: String,
        verifierKeyID: String?,
        verifierKeyThumbprint: String
    ) {
        self.keyManagementAlgorithm = keyManagementAlgorithm
        self.contentEncryptionAlgorithm = contentEncryptionAlgorithm
        self.verifierKeyID = verifierKeyID
        self.verifierKeyThumbprint = verifierKeyThumbprint
    }
}

/// Authentication established for an OpenID4VP authorization request.
///
/// Apply [your verifier policy](https://docs.walt.id/community-stack/mobile-wallet/security#authenticate-a-remote-verifier) before replying. A verifier can use a [Client Identifier Prefix](https://openid.net/specs/openid-4-verifiable-presentations-1_0.html#section-5.9) or an identifier registered with the wallet.
public enum PresentationRequestAuthentication: Equatable, Sendable, CustomStringConvertible {
    /// No signed Request Object authenticated this request.
    case unauthenticated
    /// The Request Object was authenticated by the OpenID4VP client-ID layer.
    case authenticated(
        compactRequestObject: String,
        algorithm: String,
        keyID: String?,
        clientIdentificationMethod: ClientIdentificationMethod
    )

    /// Omits private presentation data from the default textual description.
    public var description: String { "PresentationRequestAuthentication(<redacted>)" }
}

/// How the wallet identified the verifier that signed an OpenID4VP request.
/// Redirect-bound requests are unsigned. The wallet rejects OpenID Federation requests.
public enum ClientIdentificationMethod: Equatable, Sendable {
    /// The verifier is identified by an exact match to pre-registered metadata, without a Client Identifier Prefix.
    case preRegistered
    /// The verifier is identified by an X.509 SAN DNS name.
    case x509SanDNS
    /// The verifier is identified by an X.509 certificate hash.
    case x509Hash
    /// The verifier is identified by a decentralized identifier.
    case decentralizedIdentifier
    /// The verifier is identified by a verifier attestation.
    case verifierAttestation
}

/// Verifier, transaction, and response-protection metadata extracted from a presentation request.
public struct PresentationRequest: Equatable, Sendable, CustomStringConvertible {
    /// OpenID4VP client identifier.
    public let clientID: String

    /// Typed metadata supplied by the OpenID4VP verifier when available.
    public let verifierMetadata: VerifierMetadata?

    /// Authentication established for the authorization request or its Request Object.
    public let requestAuthentication: PresentationRequestAuthentication

    /// Destination for approval or refusal, including a redirect or form submission.
    /// Show this address before asking the holder to respond.
    public let responseURI: URL

    /// OpenID state value.
    public let state: String?

    /// OpenID nonce value.
    public let nonce: String

    /// Response-encryption state selected for this request.
    public let responseEncryption: PresentationResponseEncryption

    /// Serialized OpenID4VP response mode requested by the verifier.
    public let responseMode: String?

    /// Decoded transaction data attached to the request.
    public let transactionData: [PresentationTransactionData]

    /// Creates presentation request information.
    ///
    /// - Parameters:
    ///   - clientID: OpenID4VP client identifier from the request.
    ///   - requestAuthentication: Authentication facts established while resolving the request.
    ///   - nonce: OpenID nonce value from the request.
    ///   - responseEncryption: Response-encryption state selected for the request.
    ///   - responseURI: Destination for approval or refusal.
    ///   - verifierMetadata: Typed metadata supplied by the verifier.
    ///   - state: OpenID state value from the request.
    ///   - responseMode: Serialized OpenID4VP response mode requested by the verifier.
    ///   - transactionData: Decoded transaction data attached to the request.
    public init(
        clientID: String,
        requestAuthentication: PresentationRequestAuthentication,
        nonce: String,
        responseEncryption: PresentationResponseEncryption,
        responseURI: URL,
        verifierMetadata: VerifierMetadata? = nil,
        state: String? = nil,
        responseMode: String? = nil,
        transactionData: [PresentationTransactionData] = []
    ) throws {
        guard Self.hasRequiredFields(clientID: clientID, nonce: nonce) else {
            throw WalletError.invalidInput("A presentation request must contain non-blank client ID and nonce values.")
        }
        self.clientID = clientID
        self.verifierMetadata = verifierMetadata
        self.requestAuthentication = requestAuthentication
        self.responseURI = responseURI
        self.state = state
        self.nonce = nonce
        self.responseEncryption = responseEncryption
        self.responseMode = responseMode
        self.transactionData = transactionData
    }

    static func hasRequiredFields(clientID: String, nonce: String) -> Bool {
        !clientID.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty &&
            !nonce.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    }

    /// Omits private presentation data from the default textual description.
    public var description: String { "PresentationRequest(<redacted>)" }
}
