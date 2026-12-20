import Foundation

/// Trust configuration used to authenticate verifier Request Objects.
public struct WalletClientIDTrustConfiguration: Sendable, Equatable {
    /// PEM-encoded X.509 trust anchors pinned by the hosting application.
    ///
    /// Required for OpenID4VP `x509_san_dns` and `x509_hash` clients; an empty list fails those
    /// prefixes closed. Append additional PEMs to trust more verifiers. `decentralized_identifier`
    /// clients still authenticate through DID resolution.
    public var x509TrustAnchorsPEM: [String]

    /// Explicit pre-registered client metadata JSON, keyed by client ID.
    public var preRegisteredClientMetadataJSON: [String: String]

    /// Creates client-ID trust configuration.
    ///
    /// - Parameters:
    ///   - x509TrustAnchorsPEM: PEM-encoded X.509 trust anchors pinned
    ///     by the hosting application. Supply the trust anchors for the verifier deployment.
    ///   - preRegisteredClientMetadataJSON: Client metadata JSON for explicit pre-registered verifiers.
    public init(
        x509TrustAnchorsPEM: [String] = [],
        preRegisteredClientMetadataJSON: [String: String] = [:]
    ) {
        self.x509TrustAnchorsPEM = x509TrustAnchorsPEM
        self.preRegisteredClientMetadataJSON = preRegisteredClientMetadataJSON
    }
}

/// A transaction type the app can validate and explain at confirmation.
/// The wallet rejects unregistered types, including when just one item is unsupported.
public enum WalletTransactionDataProfile: Equatable, Sendable {
    /// Enable issuer-directed SD-JWT payment consent for `urn:eudi:sca:payment:1`.
    /// Supply independent verification keys in ``WalletConfiguration/Presentation/paymentCredentialIssuers``.
    /// Set `allowMdoc` only for a verifier supporting the mdoc device-signed hash convention.
    /// Both routes need fresh local biometrics. Only SD-JWT uses authenticated issuer instructions
    /// and returns a Key Binding JWT with authentication methods. The default accepts SD-JWT alone.
    /// Both require a generated, non-exportable hardware P-256 key. Choose the current biometric
    /// set for operating-system authorization on every use. For timed keys the wallet requires
    /// a fresh biometric prompt and limits the signer to the approved payment operation.
    /// Missing issuer trust, invalid instructions or incomplete translations block SD-JWT review.
    case payment(allowMdoc: Bool = false)

    /// Validate every type-specific field against a trusted, self-contained JSON Schema.
    ///
    /// Use a schema that rejects unknown instructions, requires the necessary fields, and constrains
    /// their types and values. Render every accepted detail with the authorizing credential.
    /// Only register profiles that use the wallet's OpenID4VP transaction hash binding.
    /// - Parameters:
    ///   - type: The profile's wire identifier. The built-in payment identifier is reserved.
    ///   - detailsSchemaJSON: Local schema for the details object after protocol fields are removed.
    ///   - displayName: Wallet-owned title for review. Defaults to the type identifier.
    case custom(type: String, detailsSchemaJSON: String, displayName: String? = nil)
}
