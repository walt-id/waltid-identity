import Foundation

/// Configuration for a wallet SDK instance.
public struct WalletConfiguration: Sendable {
    /// Stable local wallet identifier used by the underlying wallet store.
    public var walletID: String
    /// Signing identity lifecycle and opt-in recovery integrations.
    public var signingIdentity: SigningIdentityConfiguration

    /// Default authorization policy for newly created wallet signing keys.
    public var defaultKeyUseAuthorizationPolicy: WalletKeyUseAuthorizationPolicy

    /// Prompt text used for protected signing operations.
    public var keyUseAuthorizationPrompt: WalletKeyUseAuthorizationPrompt

    /// Optional enterprise attestation configuration.
    public var attestation: WalletAttestationConfiguration?

    /// A fixed Wallet Provider. Leave unset when using `walletProviderSource`.
    public var walletProvider: WalletProviderConfiguration?

    /// Selects a provider when issuance starts. Local signing-key discovery and listing deferred
    /// credentials do not resolve it. Supply either this source or a fixed `walletProvider`.
    /// Return nil to opt out. The wallet retains that decision, including nil, until reopened.
    /// Throw while setup is incomplete so resolution can be retried. The closure may run off the main actor.
    public var walletProviderSource: (@Sendable () throws -> WalletProviderConnection?)?

    /// Trust anchors used to authenticate verifier Request Objects.
    public var clientIDTrustConfiguration: WalletClientIDTrustConfiguration

    /// Optional verifier for signed Credential Issuer Metadata. When `nil`, signed metadata is
    /// neither requested nor accepted.
    public var issuerMetadataTrustResolver: (any IssuerMetadataTrustResolver)?

    /// Fixed provider or issuer-specific resolver for credentials requiring key attestation.
    public var keyAttestationProvider: (any KeyAttestationProviderResolver)?

    /// Wallet-local persistence configuration.
    public var persistence: WalletPersistence

    /// Transaction data profiles this wallet accepts in OpenID4VP requests.
    public var transactionDataProfiles: [WalletTransactionDataProfile]
    /// Independently configured verification keys for payment attestation issuers.
    public var paymentCredentialIssuers: [WalletPaymentCredentialIssuer]

    /// Ordered BCP 47 locale preferences used to select protocol display metadata.
    public var preferredLocales: [String]
    /// Shared app/extension storage and Keychain configuration for IdentityDocumentServices.
    public var crossProcessAccess: WalletCrossProcessAccess?

    /// Creates wallet configuration.
    ///
    /// - Parameters:
    ///   - walletID: Stable local wallet identifier used for database naming
    ///     and persisted wallet state.
    ///   - attestation: Optional wallet attestation configuration for issuers
    ///     that require client attestation.
    ///   - walletProvider: Optional fixed Enterprise Wallet Provider.
    ///     The demo value names a deployment that is not provisioned yet.
    ///   - clientIDTrustConfiguration: Trust anchors used to authenticate verifier
    ///     Request Objects. The default trusts no X.509 verifier by configuration.
    ///   - issuerMetadataTrustResolver: Verifies signed Credential Issuer Metadata
    ///     and establishes the signer's authority. When `nil`, signed metadata is neither
    ///     requested nor accepted.
    ///   - persistence: Local persistence configuration for wallet-owned state.
    ///   - transactionDataProfiles: OpenID4VP transaction data profiles this
    ///     wallet accepts before previewing or submitting a presentation.
    ///   - paymentCredentialIssuers: Independent issuer verification keys for strict payment consent.
    ///   - preferredLocales: Ordered BCP 47 locale preferences used for issuer,
    ///     credential, and verifier display metadata.
    ///   - crossProcessAccess: Optional shared app/extension storage and Keychain configuration
    ///     for IdentityDocumentServices.
    ///   - defaultKeyUseAuthorizationPolicy: Default authorization policy for newly
    ///     created wallet signing keys.
    ///   - keyUseAuthorizationPrompt: Prompt text used for protected signing operations.
    ///   - signingIdentity: Signing identity constraints and optional recovery providers.
    ///   - keyAttestationProvider: Runtime key attester; supply it again when recreating the wallet.
    public init(
        walletID: String = "default",
        attestation: WalletAttestationConfiguration? = nil,
        walletProvider: WalletProviderConfiguration? = nil,
        clientIDTrustConfiguration: WalletClientIDTrustConfiguration = .init(),
        issuerMetadataTrustResolver: (any IssuerMetadataTrustResolver)? = nil,
        persistence: WalletPersistence = WalletPersistence(),
        transactionDataProfiles: [WalletTransactionDataProfile] = [],
        paymentCredentialIssuers: [WalletPaymentCredentialIssuer] = [],
        preferredLocales: [String] = Locale.preferredLanguages,
        crossProcessAccess: WalletCrossProcessAccess? = nil,
        defaultKeyUseAuthorizationPolicy: WalletKeyUseAuthorizationPolicy = .biometricCurrentSet,
        keyUseAuthorizationPrompt: WalletKeyUseAuthorizationPrompt = .init(),
        signingIdentity: SigningIdentityConfiguration = .init(),
        keyAttestationProvider: (any KeyAttestationProviderResolver)? = nil
    ) {
        self.walletID = walletID
        self.signingIdentity = signingIdentity
        self.defaultKeyUseAuthorizationPolicy = defaultKeyUseAuthorizationPolicy
        self.keyUseAuthorizationPrompt = keyUseAuthorizationPrompt
        self.attestation = attestation
        self.walletProvider = walletProvider
        self.clientIDTrustConfiguration = clientIDTrustConfiguration
        self.issuerMetadataTrustResolver = issuerMetadataTrustResolver
        self.keyAttestationProvider = keyAttestationProvider
        self.persistence = persistence
        self.transactionDataProfiles = transactionDataProfiles
        self.paymentCredentialIssuers = paymentCredentialIssuers
        self.preferredLocales = preferredLocales
        self.crossProcessAccess = crossProcessAccess
    }
}

/// Shared storage required when the wallet is opened from an iOS document-provider extension.
public struct WalletCrossProcessAccess: Equatable, Sendable {
    /// App Group identifier shared by the host app and provider extension.
    public let appGroupIdentifier: String
    /// Keychain access group shared by the host app and provider extension.
    public let keychainAccessGroup: String

    /// Creates shared host-app and provider-extension storage configuration.
    ///
    /// - Parameters:
    ///   - appGroupIdentifier: App Group identifier shared by both processes.
    ///   - keychainAccessGroup: Keychain access group shared by both processes.
    public init(appGroupIdentifier: String, keychainAccessGroup: String) {
        precondition(!appGroupIdentifier.isEmpty, "App Group identifier must not be empty")
        precondition(!keychainAccessGroup.isEmpty, "Keychain access group must not be empty")
        self.appGroupIdentifier = appGroupIdentifier
        self.keychainAccessGroup = keychainAccessGroup
    }
}

/// Authorization policy for private-key use selected when a wallet key is created.
public enum WalletKeyUseAuthorizationPolicy: Equatable, Sendable {
    /// Ordinary non-interactive private-key operations.
    case none

    /// Strong biometric authentication for every operation; new biometric enrollment invalidates the key.
    case biometricCurrentSet
    /// Accepts newly enrolled strong biometrics. Protected-key access is deferred while biometrics are unavailable.
    /// This policy does not guarantee key recovery.
    case biometricAny
    /// Uses the device credential; zero means authorization for each use.
    case deviceCredential(timeoutSeconds: Int)
    /// Accepts either a strong biometric or the device credential.
    case biometricOrDeviceCredential(timeoutSeconds: Int)

    ///
    /// Strong biometric authentication reusable for a fixed, non-sliding interval after authorization.
    /// iOS retains a per-key LocalAuthentication context; native Keychain metadata cannot independently
    /// verify the interval. Uses the same biometric availability guard as `biometricAny`.
    /// This is recent authentication, not consent for issuance, presentation, or another wallet action.
    case biometricTimedReuse(timeoutSeconds: Int)
}

/// Prompt text supplied to the operating-system-owned authorization UI.
public struct WalletKeyUseAuthorizationPrompt: Equatable, Sendable {
    /// Human-readable reason shown by the platform authorization UI.
    public var message: String
    /// Action label shown for cancelling the platform authorization UI.
    public var cancelText: String

    /// Creates prompt text for protected signing operations.
    ///
    /// - Parameters:
    ///   - message: Human-readable authorization reason.
    ///   - cancelText: Cancellation action label.
    public init(
        message: String = "Please authorize cryptographic signature",
        cancelText: String = "Cancel"
    ) {
        self.message = message
        self.cancelText = cancelText
    }
}

/// Stable protected-key failure reasons exposed by the wallet SDK.
public enum WalletKeyUseAuthorizationFailure: Equatable, Sendable {
    /// The key type or usage set cannot satisfy the selected policy.
    case unsupportedCombination
    /// The platform cannot provide the required biometric capability.
    case biometricUnavailable
    /// No biometric is enrolled on the device.
    case biometricNotEnrolled
    /// The device has no passcode configured.
    case deviceCredentialNotSet
    /// The host application did not provide a usable interaction context.
    case interactionContextUnavailable
    /// The user cancelled or did not complete authorization.
    case authorizationNotCompleted
    /// The protected native key is missing or invalidated.
    case protectedKeyUnavailable
    /// Persisted key metadata is malformed or inconsistent.
    case invalidStoredKeyMetadata
}

/// Stable reasons a protected-key preflight cannot currently be supported.
public enum WalletKeyUseAuthorizationUnsupportedReason: Equatable, Sendable {
    /// The key type or usage set cannot satisfy the selected protected-key policy.
    case unsupportedCombination
    /// The platform cannot provide the required biometric capability.
    case biometricUnavailable
    /// No biometric is enrolled on the device.
    case biometricNotEnrolled
    /// The device has no passcode configured.
    case deviceCredentialNotSet
}

/// Result of checking whether a protected-key request is supported.
public enum WalletKeyUseAuthorizationPreflight: Equatable, Sendable {
    /// The requested protected-key policy can be created with reported timed-reuse metadata.
    case supported(
        effectivePolicy: WalletKeyUseAuthorizationPolicy,
        reuseEnforcement: WalletKeyUseAuthorizationReuseEnforcement?,
        timeoutValidation: WalletKeyUseAuthorizationReuseTimeoutValidation?
    )
    /// The requested policy cannot currently be supported; the reason explains why.
    case unsupported(WalletKeyUseAuthorizationUnsupportedReason)
}

/// Enforcement boundary reported when timed biometric reuse is supported.
public enum WalletKeyUseAuthorizationReuseEnforcement: Equatable, Sendable {
    /// The native key store enforces the authorization validity interval.
    case platformKeyStore

    /// The platform crypto provider reuses process-local authorization state.
    case providerProcess
}

/// Timeout-validation capability reported when timed biometric reuse is supported.
public enum WalletKeyUseAuthorizationReuseTimeoutValidation: Equatable, Sendable {
    /// Native metadata can be independently read back and compared after creation or restoration.
    case independentReadback

    /// The provider receives the interval, but its effective timeout cannot be independently read back.
    case providerConfigurationOnly
}

/// Trusted signer details returned after verifying signed Credential Issuer Metadata.
public struct IssuerMetadataSigner: Equatable, Sendable {
    /// Identifier of the trusted verification key, as reported by the trust resolver.
    public let keyID: String?
    /// JWS algorithm verified by the trust resolver.
    public let algorithm: String
    /// Authority category established by the trust resolver.
    public let trustType: MetadataTrustType

    /// Creates trusted signer details.
    ///
    /// - Parameters:
    ///   - keyID: Identifier of the trusted verification key, as reported by the trust resolver.
    ///   - algorithm: JWS algorithm verified by the trust resolver.
    ///   - trustType: Authority category established by the trust resolver.
    public init(keyID: String?, algorithm: String, trustType: MetadataTrustType) {
        self.keyID = keyID
        self.algorithm = algorithm
        self.trustType = trustType
    }
}

/// Authority category established for a signer of Credential Issuer Metadata.
public enum MetadataTrustType: Equatable, Sendable {
    /// The signer is the trusted credential issuer.
    case trustedIssuer
    /// The signer is a trusted delegate of the credential issuer.
    case trustedDelegate
}

/// Verifies signed Credential Issuer Metadata before the wallet reads its claims.
public protocol IssuerMetadataTrustResolver: Sendable {
    /// Verifies a compact JWS and establishes that its signer is authorized for the expected issuer.
    ///
    /// - Parameters:
    ///   - compactJWT: Compact JWS returned by the Credential Issuer Metadata endpoint.
    ///   - expectedCredentialIssuer: Credential issuer for which signer authority must be established.
    /// - Returns: Trusted signer details used to retain metadata provenance.
    func verify(compactJWT: String, expectedCredentialIssuer: String) async throws -> IssuerMetadataSigner
}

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

    /// Registrar trust, separate from the verifier's access-certificate trust.
    public var registrationTrustAnchorsPEM: [String]

    /// Authenticated DID/pre-registered client IDs mapped to registered semantic identifiers.
    public var registrationSubjects: [String: String]

    /// Explicit status-list URL to trusted signer PEM certificate.
    public var registrationStatusSignerCertificates: [String: String]

    /// Creates client-ID trust configuration.
    ///
    /// - Parameters:
    ///   - x509TrustAnchorsPEM: PEM-encoded X.509 trust anchors pinned
    ///     by the hosting application. Pass your organisation's CAs. walt.id Verifier2
    ///     `verifier-service.conf` publishes a demo `x5c` for `x509_san_dns:verifier.example.com`
    ///     that apps can copy as a starting PEM.
    ///   - preRegisteredClientMetadataJSON: Client metadata JSON for explicit pre-registered verifiers.
    ///   - registrationTrustAnchorsPEM: Registrar CAs for presented registration certificates.
    ///   - registrationSubjects: Explicit identity bindings for clients without an access certificate.
    ///   - registrationStatusSignerCertificates: Explicit signer PEMs scoped to exact status-list URLs.
    public init(
        x509TrustAnchorsPEM: [String] = [],
        preRegisteredClientMetadataJSON: [String: String] = [:],
        registrationTrustAnchorsPEM: [String] = [],
        registrationSubjects: [String: String] = [:],
        registrationStatusSignerCertificates: [String: String] = [:]
    ) {
        self.x509TrustAnchorsPEM = x509TrustAnchorsPEM
        self.preRegisteredClientMetadataJSON = preRegisteredClientMetadataJSON
        self.registrationTrustAnchorsPEM = registrationTrustAnchorsPEM
        self.registrationSubjects = registrationSubjects
        self.registrationStatusSignerCertificates = registrationStatusSignerCertificates
    }
}

/// OpenID4VP transaction data profile accepted by the wallet.
public struct WalletTransactionDataProfile: Equatable, Sendable {
    /// Collision-resistant OpenID4VP `transaction_data.type` value.
    public let type: String

    /// Human-readable label for consent UI.
    public let displayName: String

    /// Supported transaction type-specific fields.
    public let fields: [String]

    /// Creates a transaction data profile.
    ///
    /// - Parameters:
    ///   - type: Collision-resistant OpenID4VP `transaction_data.type` value.
    ///   - displayName: Human-readable label for consent UI. Defaults to `type`.
    ///   - fields: Supported transaction type-specific fields.
    public init(type: String, displayName: String? = nil, fields: [String] = []) {
        self.type = type
        self.displayName = displayName ?? type
        self.fields = fields
    }

}

/// Wallet-local persistence configuration.
public struct WalletPersistence: Sendable {
    /// Owner of the encrypted local database key.
    public var databaseKey: WalletDatabaseKeyConfiguration

    /// Optional credential-store override. `nil` uses the encrypted local database.
    public var credentialStore: (any WalletCredentialStore)?

    /// Optional DID-store override. `nil` uses the encrypted local database.
    public var didStore: (any WalletDidStore)?

    /// Creates wallet persistence configuration.
    ///
    /// - Parameters:
    ///   - databaseKey: Owner of the encrypted local database key.
    ///   - credentialStore: Optional credential-store override.
    ///   - didStore: Optional DID-store override.
    public init(
        databaseKey: WalletDatabaseKeyConfiguration = .managed,
        credentialStore: (any WalletCredentialStore)? = nil,
        didStore: (any WalletDidStore)? = nil
    ) {
        self.databaseKey = databaseKey
        self.credentialStore = credentialStore
        self.didStore = didStore
    }
}

/// Database-key ownership supported by the wallet SDK.
public enum WalletDatabaseKeyConfiguration: Sendable {
    /// Platform-managed encrypted local database key.
    case managed

    /// Encrypted local database key material provided by app code.
    case provided(any WalletDatabaseKeyProvider)
}

/// Database key material used for wallet-local SQLCipher persistence.
///
/// String and debug descriptions redact the raw bytes. Apps should still avoid
/// logging, serializing, or otherwise exposing ``material``.
public struct WalletDatabaseKey: CustomDebugStringConvertible, CustomStringConvertible, Equatable, Sendable {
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
        "WalletDatabaseKey(keyID: \(keyID), material: <redacted>)"
    }

    /// Debug representation that redacts raw key material.
    public var debugDescription: String {
        description
    }
}

/// App-owned provider for wallet database encryption keys.
public protocol WalletDatabaseKeyProvider: Sendable {
    /// Returns the existing database encryption key or creates it when absent.
    ///
    /// - Parameters:
    ///   - walletID: Stable wallet identifier from ``WalletConfiguration``.
    ///   - databaseName: Wallet database name derived from the wallet ID.
    /// - Returns: Raw SQLCipher database key material.
    func databaseKey(walletID: String, databaseName: String) async throws -> WalletDatabaseKey

    /// Deletes provider-owned key material when local wallet data is deleted.
    ///
    /// - Parameters:
    ///   - walletID: Stable wallet identifier from ``WalletConfiguration``.
    ///   - databaseName: Wallet database name derived from the wallet ID.
    func deleteDatabaseKey(walletID: String, databaseName: String) async throws
}

/// Credential entry used by custom Swift credential stores.
public struct StoredCredential: Equatable, Identifiable, Sendable {
    /// Stable local credential identifier.
    public let id: String

    /// Raw serialized credential, such as a JWT VC, SD-JWT VC, or JSON credential.
    public let serializedCredential: String

    /// Credential format, for example `vc+sd-jwt` or `jwt_vc_json`.
    public let format: String

    /// User-facing credential label when available.
    public let label: String?

    /// Date the credential was added to the wallet when available.
    public let addedAt: Date?

    /// Optional arbitrary metadata as a JSON string.
    public let metadataJSON: String?

    /// Creates a credential entry for custom Swift credential stores.
    ///
    /// - Parameters:
    ///   - id: Stable local credential identifier.
    ///   - serializedCredential: Raw serialized credential, such as a JWT VC,
    ///     SD-JWT VC, or JSON credential.
    ///   - format: Credential format, for example `vc+sd-jwt` or
    ///     `jwt_vc_json`.
    ///   - label: User-facing credential label when available.
    ///   - addedAt: Date the credential was added to the wallet when available.
    ///   - metadataJSON: Optional arbitrary metadata as a JSON string.
    public init(
        id: String,
        serializedCredential: String,
        format: String,
        label: String? = nil,
        addedAt: Date? = nil,
        metadataJSON: String? = nil
    ) {
        self.id = id
        self.serializedCredential = serializedCredential
        self.format = format
        self.label = label
        self.addedAt = addedAt
        self.metadataJSON = metadataJSON
    }
}

/// App-owned credential persistence override.
public protocol WalletCredentialStore: Sendable {
    /// Returns a credential by wallet-local identifier.
    ///
    /// - Parameter id: Stable wallet-local credential identifier.
    /// - Returns: Stored credential when present, or `nil` when absent.
    func credential(id: String) async throws -> StoredCredential?

    /// Lists all credentials in this store.
    ///
    /// - Returns: Stored credentials currently owned by this store.
    func credentials() async throws -> [StoredCredential]

    /// Adds or replaces a credential entry.
    ///
    /// - Parameter credential: Credential entry to persist.
    func addCredential(_ credential: StoredCredential) async throws

    /// Removes a credential by wallet-local identifier.
    ///
    /// - Parameter id: Stable wallet-local credential identifier to remove.
    /// - Returns: `true` when the store removed an existing credential.
    func removeCredential(id: String) async throws -> Bool
}

/// DID document entry used by custom Swift DID stores.
public struct StoredDid: Equatable, Identifiable, Sendable {
    /// Stable DID string.
    public let did: String

    /// Serialized DID document JSON object.
    public let documentJSON: String

    /// Stable identifier for SwiftUI and collection APIs.
    public var id: String { did }

    /// Creates a DID document entry for custom Swift DID stores.
    ///
    /// - Parameters:
    ///   - did: Stable DID string.
    ///   - documentJSON: Serialized DID document JSON object.
    public init(did: String, documentJSON: String) {
        self.did = did
        self.documentJSON = documentJSON
    }
}

/// App-owned DID document persistence override.
public protocol WalletDidStore: Sendable {
    /// Returns a DID document by DID string.
    ///
    /// - Parameter id: Stable DID string.
    /// - Returns: Stored DID document when present, or `nil` when absent.
    func did(id: String) async throws -> StoredDid?

    /// Lists all DID documents in this store.
    ///
    /// - Returns: Stored DID documents currently owned by this store.
    func dids() async throws -> [StoredDid]

    /// Adds or replaces a DID document entry.
    ///
    /// - Parameter did: DID document entry to persist.
    func addDid(_ did: StoredDid) async throws

    /// Removes a DID document by DID string.
    ///
    /// - Parameter id: Stable DID string to remove.
    /// - Returns: `true` when the store removed an existing DID document.
    func removeDid(id: String) async throws -> Bool
}

/// Key algorithms supported by the wallet bridge.
public enum WalletKeyType: Equatable, Sendable {
    /// Ed25519 elliptic curve key.
    case ed25519

    /// secp256k1 elliptic curve key.
    case secp256k1

    /// secp256r1 elliptic curve key.
    case secp256r1

    /// secp384r1 elliptic curve key.
    case secp384r1

    /// secp521r1 elliptic curve key.
    case secp521r1

    /// RSA key with the wallet default size.
    case rsa

    /// RSA key with a 3072-bit modulus.
    case rsa3072

    /// RSA key with a 4096-bit modulus.
    case rsa4096
}

/// Enterprise Wallet Provider used for wallet instance and key attestations.
///
/// ``enterpriseDemo`` addresses the hosted Enterprise Stack demo. That deployment does not yet
/// run the wallet-provider feature, and the service path is not provisioned.
public struct WalletProviderConfiguration: Equatable, Sendable {
    /// Opt-in address for the hosted Enterprise Stack demo.
    /// Keep this aligned with `EnterpriseDemoWalletProvider` in `WalletProviderHttpClient.kt`.
    /// That deployment does not yet run the wallet-provider feature, so sample apps leave it unset.
    public static let enterpriseDemo = WalletProviderConfiguration(
        baseURL: "https://org4.enterprise.demo.walt.id",
        servicePath: "org4.demo.wallet-provider"
    )

    /// Origin of the Enterprise API, without a service path.
    public var baseURL: String
    /// Wallet-provider target, `organization.tenant.service`.
    public var servicePath: String
    /// Bearer token for the wallet-provider API. Empty sends no Authorization header.
    public var bearerToken: String
    /// Optional `Host` header override for tunneled local tests.
    public var hostHeader: String
    /// `wia`, `ka`, or `wia_ka`. Must match a composition that provider is configured to mint.
    public var composition: String

    /// Creates wallet-provider settings.
    ///
    /// - Parameters:
    ///   - baseURL: Origin of the Enterprise API, without a service path.
    ///   - servicePath: Wallet-provider target, `organization.tenant.service`.
    ///   - bearerToken: Bearer token for the wallet-provider API. Empty sends no Authorization header.
    ///   - hostHeader: Optional `Host` header override for tunneled local tests.
    ///   - composition: `wia`, `ka`, or `wia_ka`. Defaults to both.
    public init(
        baseURL: String,
        servicePath: String,
        bearerToken: String = "",
        hostHeader: String = "",
        composition: String = "wia_ka"
    ) {
        self.baseURL = baseURL
        self.servicePath = servicePath
        self.bearerToken = bearerToken
        self.hostHeader = hostHeader
        self.composition = composition
    }
}

/// One provider destination and a request-time credential reader for `WalletConfiguration.walletProviderSource`.
public struct WalletProviderConnection: Sendable {
    let configuration: WalletProviderConfiguration
    let bearerToken: @Sendable () throws -> String?

    /// Creates a connection to one Wallet Provider with request-time authentication.
    ///
    /// - Parameters:
    ///   - baseURL: Wallet Provider API origin without a service path.
    ///   - servicePath: Wallet Provider target in `organization.tenant.service` form.
    ///   - hostHeader: Optional `Host` header override for tunneled local tests.
    ///   - composition: An attestation composition the provider can mint. Use `wia`, `ka`, or `wia_ka` (default).
    ///   - bearerToken: Reads the current token on each provider request. Return `nil` to omit authentication
    ///     or throw on storage failure. Token replacement takes effect without reopening the wallet.
    public init(baseURL: String, servicePath: String, hostHeader: String = "", composition: String = "wia_ka",
                bearerToken: @escaping @Sendable () throws -> String?) {
        self.configuration = WalletProviderConfiguration(baseURL: baseURL, servicePath: servicePath,
                                                         hostHeader: hostHeader, composition: composition)
        self.bearerToken = bearerToken
    }
}

/// Wallet attestation settings.
public struct WalletAttestationConfiguration: Equatable, Sendable {
    /// Attestation API base URL.
    public var baseURL: String

    /// Relative attester endpoint path.
    public var attesterPath: String

    /// Optional bearer token for attestation requests.
    public var bearerToken: String

    /// Optional host header override for attestation requests.
    public var hostHeader: String

    /// Creates wallet attestation settings.
    ///
    /// - Parameters:
    ///   - baseURL: Base URL of the attestation service.
    ///   - attesterPath: Relative attester endpoint path.
    ///   - bearerToken: Optional bearer token used for attestation requests.
    ///   - hostHeader: Optional host header override for attestation requests.
    public init(
        baseURL: String,
        attesterPath: String,
        bearerToken: String = "",
        hostHeader: String = ""
    ) {
        self.baseURL = baseURL
        self.attesterPath = attesterPath
        self.bearerToken = bearerToken
        self.hostHeader = hostHeader
    }
}

/// Display metadata normalized from issuer, credential, or verifier protocol metadata.
///
/// URI values are untrusted protocol input. Rendering them does not establish
/// issuer or verifier trust.
public struct MetadataDisplay: Equatable, Sendable {
    /// Best localized display name.
    public let name: String?
    /// BCP 47 language tag associated with the selected display entry.
    public let locale: String?
    /// Issuer- or verifier-provided logo URI.
    public let logoURI: String?
    /// Accessible alternative text for the logo.
    public let logoAltText: String?
    /// Human-readable description.
    public let description: String?
    /// Suggested credential background color.
    public let backgroundColor: String?
    /// Suggested credential background image URI.
    public let backgroundImageURI: String?
    /// Suggested credential text color.
    public let textColor: String?

    /// Creates normalized protocol display metadata.
    ///
    /// - Parameters:
    ///   - name: Best localized human-readable name.
    ///   - locale: BCP 47 language tag for the selected display entry.
    ///   - logoURI: Issuer- or verifier-provided logo URI.
    ///   - logoAltText: Accessible alternative text for the logo.
    ///   - description: Human-readable credential description.
    ///   - backgroundColor: Suggested credential background color.
    ///   - backgroundImageURI: Suggested credential background image URI.
    ///   - textColor: Suggested credential text color.
    public init(
        name: String?,
        locale: String?,
        logoURI: String?,
        logoAltText: String?,
        description: String? = nil,
        backgroundColor: String? = nil,
        backgroundImageURI: String? = nil,
        textColor: String? = nil
    ) {
        self.name = name
        self.locale = locale
        self.logoURI = logoURI
        self.logoAltText = logoAltText
        self.description = description
        self.backgroundColor = backgroundColor
        self.backgroundImageURI = backgroundImageURI
        self.textColor = textColor
    }
}

/// Typed OpenID4VP verifier metadata shown during presentation review.
public struct VerifierMetadata: Equatable, Sendable {
    /// Best localized verifier display entry.
    public let display: MetadataDisplay?
    /// Verifier information page URI.
    public let clientURI: String?
    /// Verifier privacy policy URI.
    public let policyURI: String?
    /// Verifier terms-of-service URI.
    public let termsOfServiceURI: String?

    /// Creates typed verifier metadata supplied by an OpenID4VP request.
    ///
    /// - Parameters:
    ///   - display: Best localized verifier name and logo.
    ///   - clientURI: Verifier information-page URI.
    ///   - policyURI: Verifier privacy-policy URI.
    ///   - termsOfServiceURI: Verifier terms-of-service URI.
    public init(
        display: MetadataDisplay?,
        clientURI: String?,
        policyURI: String?,
        termsOfServiceURI: String?
    ) {
        self.display = display
        self.clientURI = clientURI
        self.policyURI = policyURI
        self.termsOfServiceURI = termsOfServiceURI
    }
}

/// Credential metadata visible to Swift consumers.
public struct Credential: Equatable, Identifiable, Sendable {
    /// Stable local credential identifier.
    public let id: String

    /// Credential format, for example `vc+sd-jwt` or `jwt_vc_json`.
    public let format: String

    /// Issuer identifier or URL when available.
    public let issuer: String?

    /// Credential subject identifier when available.
    public let subject: String?

    /// User-facing credential label when available.
    public let label: String?

    /// Date the credential was added to the wallet when available.
    public let addedAt: Date?

    /// Parsed credential data encoded as JSON for app-side display.
    public let credentialDataJSON: String

    /// Optional sidecar metadata JSON persisted with the credential (e.g. `issuerDisplay`).
    public let metadataJSON: String?

    /// Local, dated status observation, independent of credential validity and acceptance.
    public let status: CredentialStatus?

    /// Creates credential metadata visible to SDK consumers.
    ///
    /// - Parameters:
    ///   - id: Stable local credential identifier.
    ///   - format: Credential format, for example `vc+sd-jwt` or
    ///     `jwt_vc_json`.
    ///   - issuer: Issuer identifier or URL when available.
    ///   - subject: Credential subject identifier when available.
    ///   - label: User-facing credential label when available.
    ///   - addedAt: Date the credential was added to the wallet when
    ///     available.
    ///   - credentialDataJSON: Parsed credential data encoded as JSON for
    ///     app-side display.
    ///   - metadataJSON: Optional sidecar metadata JSON persisted with the
    ///     credential.
    ///   - status: Optional local dated status observation, independent of credential validity.
    public init(
        id: String,
        format: String,
        issuer: String?,
        subject: String?,
        label: String?,
        addedAt: Date?,
        credentialDataJSON: String,
        metadataJSON: String? = nil,
        status: CredentialStatus? = nil
    ) {
        self.id = id
        self.format = format
        self.issuer = issuer
        self.subject = subject
        self.label = label
        self.addedAt = addedAt
        self.credentialDataJSON = credentialDataJSON
        self.metadataJSON = metadataJSON
        self.status = status
    }
}



/// Input used to start either OpenID4VCI issuance grant.
public struct IssuanceRequest: Equatable, Sendable {
    /// Credential-offer URL to resolve.
    public let offer: URL

    /// OAuth client identifier used for the issuance session.
    public let clientID: String

    /// Exact callback URI registered for authorization-code issuance.
    public let redirectURI: URL

    /// Optional identifier of the holder key used for DPoP and credential proofs.
    public let keyID: String?

    /// Optional holder DID URL used when the credential requires DID binding.
    public let did: String?
    /// Minimum host/issuer policy required of the identity's retained key policy.
    public let keyPolicy: SigningIdentityKeyPolicy

    /// Creates an issuance request.
    ///
    /// - Parameters:
    ///   - offer: Credential-offer URL to resolve.
    ///   - clientID: OAuth client identifier used for the issuance session.
    ///   - redirectURI: Exact registered callback URI.
    ///   - keyID: Optional identifier of the selected holder key.
    ///   - did: Optional holder DID URL identifying the selected key.
    ///   - keyPolicy: Minimum required identity policy; this does not claim ecosystem certification.
    public init(
        offer: URL,
        clientID: String = "eudiw-abca",
        redirectURI: URL,
        keyID: String? = nil,
        did: String? = nil,
        keyPolicy: SigningIdentityKeyPolicy = .generalPurpose
    ) {
        self.offer = offer
        self.clientID = clientID
        self.redirectURI = redirectURI
        self.keyID = keyID
        self.did = did
        self.keyPolicy = keyPolicy
    }

}

/// OAuth grant selected by the resolved credential offer.
public enum IssuanceGrant: Equatable, Sendable {
    /// Issuance using a pre-authorized code and optional transaction code.
    case preAuthorizedCode

    /// Issuance using browser authorization and an authorization code.
    case authorizationCode
}

/// Whether a local review is retained and its holder choices can change.
public enum IssuanceReviewState: Equatable, Sendable {
    /// The wallet retains the offer and can accept updated holder choices.
    case editable

    /// The wallet retains the accepted keys and requires the same choices on retry.
    case accepted

    /// The session can no longer accept this review.
    case unavailable
}

/// Transaction-code input requested by a pre-authorized credential offer.
public struct IssuanceTransactionCode: Equatable, Sendable {
    /// Expected input mode, such as numeric or text.
    public let inputMode: String?

    /// Expected number of characters when specified by the issuer.
    public let length: Int?

    /// Optional user-facing instructions supplied by the issuer.
    public let descriptionText: String?

    /// Creates a transaction-code requirement.
    ///
    /// - Parameters:
    ///   - inputMode: Expected input mode.
    ///   - length: Expected number of characters.
    ///   - descriptionText: Optional user-facing instructions.
    public init(inputMode: String?, length: Int?, descriptionText: String?) {
        self.inputMode = inputMode
        self.length = length
        self.descriptionText = descriptionText
    }
}

/// Display-safe issuer information resolved from credential issuer metadata.
public struct IssuanceIssuerPreview: Equatable, Sendable {
    /// Credential issuer identifier.
    public let identifier: String

    /// Localized issuer name when advertised.
    public let name: String?

    /// Locale associated with the selected display entry.
    public let locale: String?

    /// Issuer logo URL when advertised.
    public let logoURI: URL?

    /// Alternative text for the issuer logo.
    public let logoAltText: String?

    /// Source and verification provenance for this metadata.
    public let metadataProvenance: MetadataProvenance

    /// Creates an issuer preview.
    ///
    /// - Parameters:
    ///   - identifier: Credential issuer identifier.
    ///   - name: Localized issuer name.
    ///   - locale: Locale associated with the display entry.
    ///   - logoURI: Issuer logo URL.
    ///   - logoAltText: Alternative text for the issuer logo.
    ///   - metadataProvenance: Source and verification provenance for this metadata.
    public init(
        identifier: String,
        name: String?,
        locale: String?,
        logoURI: URL?,
        logoAltText: String?,
        metadataProvenance: MetadataProvenance
    ) {
        self.identifier = identifier
        self.name = name
        self.locale = locale
        self.logoURI = logoURI
        self.logoAltText = logoAltText
        self.metadataProvenance = metadataProvenance
    }
}

/// Provenance for Credential Issuer Metadata used by the wallet.
public enum MetadataProvenance: Equatable, Sendable {
    /// Metadata was received as an unsigned JSON document.
    case unsigned
    /// Metadata was received in a JWS verified by the configured trust resolver.
    case signed(SignedMetadataProvenance)
}

/// Verified signed Credential Issuer Metadata provenance.
public struct SignedMetadataProvenance: Equatable, Sendable {
    /// Exact compact JWS returned by the issuer.
    public let compactJWT: String
    /// JWS algorithm verified by the configured trust resolver.
    public let algorithm: String
    /// Identifier of the trusted verification key, as reported by the trust resolver.
    public let keyID: String?
    /// Authority category established by the trust resolver.
    public let trustType: MetadataTrustType

    /// Creates signed metadata provenance.
    ///
    /// - Parameters:
    ///   - compactJWT: Exact compact JWS returned by the issuer.
    ///   - algorithm: JWS algorithm verified by the trust resolver.
    ///   - keyID: Identifier of the trusted verification key, as reported by the trust resolver.
    ///   - trustType: Authority category established by the trust resolver.
    public init(compactJWT: String, algorithm: String, keyID: String?, trustType: MetadataTrustType) {
        self.compactJWT = compactJWT
        self.algorithm = algorithm
        self.keyID = keyID
        self.trustType = trustType
    }
}

/// Display-safe credential configuration offered by an issuer.
public struct IssuanceCredentialPreview: Equatable, Sendable {
    /// Issuer-defined credential configuration identifier.
    public let configurationID: String

    /// OpenID4VCI credential format identifier.
    public let format: String

    /// Localized credential name when advertised.
    public let name: String?

    /// Localized credential description when advertised.
    public let descriptionText: String?

    /// Credential logo URL when advertised.
    public let logoURI: URL?

    /// Accessibility text for the credential logo when advertised.
    public let logoAltText: String?

    /// Suggested credential background color from OpenID4VCI display metadata.
    public let backgroundColor: String?

    /// Suggested credential background image URI from OpenID4VCI display metadata.
    public let backgroundImageURI: URL?

    /// Suggested credential text color from OpenID4VCI display metadata.
    public let textColor: String?

    /// SD-JWT VC type from the offered credential configuration, when present.
    public let vct: String?

    /// mdoc document type from the offered credential configuration, when present.
    public let doctype: String?

    /// Issuer display metadata in the same locale-preserving shape as a stored credential sidecar.
    /// Claim definitions are advertised metadata, not received values or proof of issuer trust.
    public let metadataJSON: String?

    /// Creates a credential preview.
    ///
    /// - Parameters:
    ///   - configurationID: Issuer-defined credential configuration identifier.
    ///   - format: OpenID4VCI credential format identifier.
    ///   - name: Localized credential name.
    ///   - descriptionText: Localized credential description.
    ///   - logoURI: Credential logo URL.
    ///   - logoAltText: Accessibility text for the credential logo.
    ///   - backgroundColor: Suggested credential background color.
    ///   - backgroundImageURI: Suggested credential background image URI.
    ///   - textColor: Suggested credential text color.
    ///   - vct: SD-JWT VC type from the offered configuration.
    ///   - doctype: mdoc document type from the offered configuration.
    ///   - metadataJSON: Optional issuer display metadata and claim definitions.
    public init(
        configurationID: String,
        format: String,
        name: String?,
        descriptionText: String?,
        logoURI: URL?,
        logoAltText: String? = nil,
        backgroundColor: String? = nil,
        backgroundImageURI: URL? = nil,
        textColor: String? = nil,
        vct: String? = nil,
        doctype: String? = nil,
        metadataJSON: String? = nil
    ) {
        self.configurationID = configurationID
        self.format = format
        self.name = name
        self.descriptionText = descriptionText
        self.logoURI = logoURI
        self.logoAltText = logoAltText
        self.backgroundColor = backgroundColor
        self.backgroundImageURI = backgroundImageURI
        self.textColor = textColor
        self.vct = vct
        self.doctype = doctype
        self.metadataJSON = metadataJSON
    }

    /// Minimal payload so `CredentialTitles` can resolve a friendly type when display omits a name.
    public var typePayloadJSON: String? {
        var fields: [String] = []
        if let vct, !vct.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            fields.append(#""vct":\#(Self.jsonString(vct))"#)
        }
        if let doctype, !doctype.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            fields.append(#""docType":\#(Self.jsonString(doctype))"#)
        }
        guard !fields.isEmpty else { return nil }
        return "{\(fields.joined(separator: ","))}"
    }

    private static func jsonString(_ value: String) -> String {
        let escaped = value
            .replacingOccurrences(of: "\\", with: "\\\\")
            .replacingOccurrences(of: "\"", with: "\\\"")
        return "\"\(escaped)\""
    }
}

/// Typed preview of a resolved OpenID4VCI credential offer.
public struct IssuanceOfferPreview: Equatable, Sendable {
    /// OAuth grant selected by the offer.
    public let grant: IssuanceGrant

    /// Issuer information suitable for review UI.
    public let issuer: IssuanceIssuerPreview

    /// Credential configurations included in the offer.
    public let credentials: [IssuanceCredentialPreview]

    /// Maximum copies per credential request advertised by the issuer; absence means one copy.
    public let batchSize: Int?

    /// Transaction-code requirement for pre-authorized issuance, if any.
    public let transactionCode: IssuanceTransactionCode?

    /// Creates an offer preview.
    ///
    /// - Parameters:
    ///   - grant: OAuth grant selected by the offer.
    ///   - issuer: Issuer information suitable for review UI.
    ///   - credentials: Credential configurations included in the offer.
    ///   - transactionCode: Optional transaction-code requirement.
    ///   - batchSize: Optional advertised copy limit; never an automatic requested count.
    public init(
        grant: IssuanceGrant,
        issuer: IssuanceIssuerPreview,
        credentials: [IssuanceCredentialPreview],
        transactionCode: IssuanceTransactionCode?,
        batchSize: Int? = nil
    ) {
        self.grant = grant
        self.issuer = issuer
        self.credentials = credentials
        self.transactionCode = transactionCode
        self.batchSize = batchSize
    }
}

/// Non-secret PKCE metadata bound to the authorization request.
public struct IssuancePKCEState: Equatable, Sendable {
    /// S256 challenge sent in the authorization request.
    public let codeChallenge: String

    /// PKCE challenge method, normally `S256`.
    public let codeChallengeMethod: String

    /// Creates PKCE continuation material.
    ///
    /// - Parameters:
    ///   - codeChallenge: Challenge sent in the authorization request.
    ///   - codeChallengeMethod: PKCE challenge method.
    public init(codeChallenge: String, codeChallengeMethod: String) {
        self.codeChallenge = codeChallenge
        self.codeChallengeMethod = codeChallengeMethod
    }

}

/// Browser authorization request and callback binding for an issuance session.
public struct IssuanceAuthorization: Equatable, Sendable {
    /// Authorization URL to open in the system browser.
    public let url: URL

    /// OAuth state value bound to this issuance session.
    public let state: String

    /// Exact redirect URI expected for the callback.
    public let redirectURI: URL

    /// PKCE material bound to the authorization request.
    public let pkce: IssuancePKCEState

    /// Indicates whether the request was submitted through PAR.
    public let pushedAuthorizationRequestUsed: Bool

    /// Absolute expiry of the PAR request URI, when PAR was used.
    public let requestURIExpiresAt: Date?

    /// Creates browser authorization continuation data.
    ///
    /// - Parameters:
    ///   - url: Authorization URL to open in the system browser.
    ///   - state: OAuth state value bound to the session.
    ///   - redirectURI: Exact redirect URI expected for the callback.
    ///   - pkce: PKCE material bound to the request.
    ///   - pushedAuthorizationRequestUsed: Whether PAR was used.
    ///   - requestURIExpiresAt: Absolute expiry of the PAR request URI, when present.
    public init(
        url: URL,
        state: String,
        redirectURI: URL,
        pkce: IssuancePKCEState,
        pushedAuthorizationRequestUsed: Bool,
        requestURIExpiresAt: Date? = nil
    ) {
        self.url = url
        self.state = state
        self.redirectURI = redirectURI
        self.pkce = pkce
        self.pushedAuthorizationRequestUsed = pushedAuthorizationRequestUsed
        self.requestURIExpiresAt = requestURIExpiresAt
    }

}

/// Durable issuance session returned after resolving and validating an offer.
public struct IssuanceSession: Equatable, Sendable {
    /// Opaque identifier used to continue or cancel this session.
    public let id: String

    /// Typed offer preview for application review UI.
    public let offer: IssuanceOfferPreview

    /// Creates an issuance session.
    ///
    /// - Parameters:
    ///   - id: Opaque session identifier.
    ///   - offer: Typed offer preview.
    public init(id: String, offer: IssuanceOfferPreview) {
        self.id = id
        self.offer = offer
    }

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
    /// Opaque identifier used to resume this deferred operation.
    public let id: String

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
    ///   - displayMetadataJSON: Optional issuer display metadata, without credential values or protocol secrets.
    public init(id: String, credentialConfigurationID: String?, intervalSeconds: Int64?, credentialIdentifier: String? = nil,
                status: IssuanceContinuationStatus = .unresolved, displayMetadataJSON: String? = nil) {
        self.id = id
        self.credentialConfigurationID = credentialConfigurationID
        self.intervalSeconds = intervalSeconds
        self.credentialIdentifier = credentialIdentifier
        self.status = status
        self.displayMetadataJSON = displayMetadataJSON
    }
}

/// Stable category for a sanitized issuance failure.
public enum IssuanceErrorCode: Equatable, Sendable {
    /// The session identifier is unknown, expired, or already consumed.
    case invalidSession

    /// The authorization callback failed session or redirect validation.
    case invalidCallback

    /// Required application input is missing or invalid.
    case invalidInput

    /// The authorization server returned an OAuth authorization error.
    case authorizationFailed

    /// Issuer or authorization server metadata is invalid or unsupported.
    case issuerMetadata

    /// The issuer or authorization server rejected a protocol request.
    case issuerResponse

    /// A transport failure prevented issuer communication.
    case network

    /// A remote request is running or its response was lost; automatic retry is unsafe.
    case remoteOutcomeUncertain

    /// A local save is running or stopped without releasing ownership; automatic takeover is unsafe.
    case storageOutcomeUncertain

    /// Key selection, signing, or proof generation failed.
    case crypto

    /// Credential parsing or local persistence failed.
    case storage

    /// A protocol response was structurally invalid or inconsistent.
    case `protocol`

    /// The wallet's issuance trust refused the issuer. No credentials from this issuer response were stored.
    case issuerNotTrusted

    /// The wallet's issuance trust could not judge the issuer: its trust source is not configured, failed or gave
    /// no answer. No credentials from this issuer response were stored.
    case issuerTrustUnavailable
}

/// Sanitized error returned by a typed issuance transition.
public struct IssuanceFailure: Equatable, Sendable {
    /// Stable error category suitable for application control flow.
    public let code: IssuanceErrorCode

    /// Public error description that excludes protocol secrets.
    public let message: String

    /// Failed target and unattempted targets, when failure occurred during credential processing.
    public let targetFailure: IssuanceTargetFailure?

    /// Whether the caller may submit the same reviewed offer again after this transition.
    public let canRetryOffer: Bool

    /// The holder can retry signing using the same session ID. A read failure can leave this
    /// available without new target details.
    public let signingApprovalRequired: Bool

    /// Creates a sanitized issuance failure.
    ///
    /// - Parameters:
    ///   - code: Stable error category.
    ///   - message: Public error description.
    ///   - targetFailure: Optional target-level failure details.
    public init(code: IssuanceErrorCode, message: String, targetFailure: IssuanceTargetFailure? = nil) {
        self.init(code: code, message: message, targetFailure: targetFailure, canRetryOffer: false)
    }

    /// Creates a failure with the session's explicit offer retry decision.
    ///
    /// - Parameters:
    ///   - code: The category of the failed issuance transition.
    ///   - message: A public description that excludes protocol secrets.
    ///   - targetFailure: The failed credential target and any unattempted targets, when available.
    ///   - canRetryOffer: Whether the caller may submit the same reviewed offer again.
    public init(code: IssuanceErrorCode, message: String, targetFailure: IssuanceTargetFailure? = nil, canRetryOffer: Bool) {
        self.code = code
        self.message = message
        self.targetFailure = targetFailure
        self.canRetryOffer = canRetryOffer
        self.signingApprovalRequired = false
    }

    /// Creates a failure with the wallet's decision about resuming the accepted proof.
    ///
    /// - Parameters:
    ///   - code: Stable category of the failed issuance transition.
    ///   - message: Public description that excludes protocol secrets.
    ///   - targetFailure: The failed credential target and any unattempted targets, when available.
    ///   - signingApprovalRequired: Whether the holder can retry signing on the original session ID.
    public init(code: IssuanceErrorCode, message: String, targetFailure: IssuanceTargetFailure? = nil, signingApprovalRequired: Bool) {
        self.code = code
        self.message = message
        self.targetFailure = targetFailure
        self.canRetryOffer = false
        self.signingApprovalRequired = signingApprovalRequired
    }
}

/// Immediate, deferred, cancelled, or failed result of one issuance transition.
public enum IssuanceOutcome: Equatable, Sendable {
    /// All returned credentials were stored successfully.
    case stored(sessionID: String, credentialIDs: [String])

    /// At least one credential is awaiting issuer processing.
    case deferred(sessionID: String, storedCredentialIDs: [String], credentials: [DeferredCredential])

    /// The user or authorization server cancelled the issuance session.
    case cancelled(sessionID: String)

    /// The transition failed with a sanitized error and any credentials stored before the failure.
    case failed(sessionID: String, error: IssuanceFailure, storedCredentialIDs: [String], deferredCredentials: [DeferredCredential])
}

/// Result of responding to an OpenID4VP presentation request.
///
/// Each case represents the next action required from the host app.
public enum PresentationResult: Equatable, Sendable {
    /// A protocol response that still requires a host-app delivery action.
    public enum Prepared: Equatable, Sendable {
        /// The host app must open the URL to deliver the protocol response.
        case openURL(URL)

        /// The host app must render the HTML so its self-submitting form can deliver the protocol response.
        case submitForm(html: String)
    }

    /// A protocol response that was transmitted and received a JSON verifier response.
    public enum Transmitted: Equatable, Sendable {
        /// The verifier accepted the protocol response.
        case succeeded(verifierResponseJSON: String, redirectURL: URL? = nil)

        /// The verifier rejected or could not process the protocol response.
        case failed(verifierResponseJSON: String)
    }

    /// The host app still needs to deliver the prepared response.
    case prepared(Prepared)

    /// The verifier returned a response after protocol transmission.
    case transmitted(Transmitted)

}

/// Result of resolving and validating an OpenID4VP request for presentation preview.
public enum PresentationPreviewResult: Equatable, Sendable {
    /// The request is valid and can be reviewed, submitted, or declined.
    case ready(PresentationPreview)

    /// The request cannot be fulfilled, but its protocol error can be returned after user interaction.
    case invalid(PresentationPreviewError)
}

/// Protocol error detected while previewing a presentation request.
public struct PresentationPreviewError: Equatable, Sendable {
    /// Opaque handle required to reject or discard this reviewed request.
    public let previewHandle: PresentationPreviewHandle

    /// Validated response destination and partial request context to show before returning the error.
    public let request: PresentationRequestContext

    /// OpenID4VP or OAuth authorization error code selected by the wallet.
    public let code: PresentationErrorCode

    /// Local diagnostic intended for wallet UI; it is not sent to the verifier automatically.
    public let message: String

    /// Creates a presentation preview error.
    ///
    /// - Parameters:
    ///   - previewHandle: Opaque handle required to reject or discard this reviewed request.
    ///   - request: Validated response destination and request context shown before responding.
    ///   - code: OpenID4VP or OAuth authorization error code selected by the wallet.
    ///   - message: Local diagnostic that is not sent to the verifier automatically.
    public init(
        previewHandle: PresentationPreviewHandle,
        request: PresentationRequestContext,
        code: PresentationErrorCode,
        message: String
    ) {
        self.previewHandle = previewHandle
        self.request = request
        self.code = code
        self.message = message
    }
}

/// Opaque handle for one reviewed OpenID4VP presentation request.
public struct PresentationPreviewHandle: Equatable, Sendable, CustomStringConvertible {
    let value: String

    /// Creates a handle for bridge adapters and test fixtures. Production handles come from preview operations.
    ///
    /// - Parameter value: Nonempty opaque handle value supplied by wallet core.
    public init(value: String) {
        precondition(!value.isEmpty, "Presentation preview handle must not be empty.")
        self.value = value
    }

    /// Redacted representation that does not expose the opaque handle value.
    public var description: String { "PresentationPreviewHandle(<redacted>)" }
}

/// Reviewed OpenID4VP request metadata bound to an opaque presentation handle.
public struct PresentationPreview: Equatable, Sendable {
    /// Opaque handle required to submit, reject, or discard this reviewed request.
    public let previewHandle: PresentationPreviewHandle

    /// Verifier/request information shown to the user.
    public let request: PresentationRequestInfo

    /// Credentials that satisfy the request's DCQL queries.
    public let credentialOptions: [PresentationCredentialOption]

    /// Required DCQL credential query combinations that must be satisfied before submission.
    public let credentialRequirements: [PresentationCredentialRequirement]

    /// Creates a presentation preview.
    ///
    /// - Parameters:
    ///   - previewHandle: Opaque handle required to act on this reviewed request.
    ///   - request: Verifier and request metadata extracted from the
    ///     presentation request.
    ///   - credentialOptions: Wallet credentials that can satisfy the
    ///     requested credential queries.
    ///   - credentialRequirements: Required DCQL credential query combinations
    ///     that must be satisfied before submission.
    public init(
        previewHandle: PresentationPreviewHandle,
        request: PresentationRequestInfo,
        credentialOptions: [PresentationCredentialOption],
        credentialRequirements: [PresentationCredentialRequirement] = []
    ) {
        self.previewHandle = previewHandle
        self.request = request
        self.credentialOptions = credentialOptions
        self.credentialRequirements = credentialRequirements
    }
}

/// A required presentation credential-query combination.
public struct PresentationCredentialRequirement: Equatable, Sendable {
    /// Alternative query-id combinations that can satisfy this requirement.
    ///
    /// All query IDs in one option must be selected together. At least one option
    /// must be satisfied for the requirement to be complete.
    public let options: [[String]]

    /// Creates a required presentation credential-query combination.
    ///
    /// - Parameter options: Alternative query-id combinations that can satisfy
    ///   this requirement.
    public init(options: [[String]]) {
        precondition(
            Self.hasValidOptions(options),
            "A presentation credential requirement must contain non-empty options with non-blank query IDs."
        )
        self.options = options
    }

    static func hasValidOptions(_ options: [[String]]) -> Bool {
        !options.isEmpty && options.allSatisfy { option in
            !option.isEmpty && option.allSatisfy(isNonBlank)
        }
    }
}

/// Partial request context retained when an OpenID4VP request is invalid.
///
/// A reportable invalid request has a validated, non-blank client identifier.
/// Its nonce remains optional because a missing nonce can itself be the
/// validation error. A ready preview exposes a validated, non-optional nonce
/// through ``PresentationRequestInfo``.
public struct PresentationRequestContext: Equatable, Sendable {
    /// Validated OpenID4VP client identifier.
    public let clientID: String

    /// Typed metadata supplied by the OpenID4VP verifier when available.
    public let verifierMetadata: VerifierMetadata?

    /// Authentication established for the authorization request or its Request Object.
    public let requestAuthentication: PresentationRequestAuthentication

    /// Response URI used for direct-post responses when available.
    public let responseURI: URL?

    /// OpenID state value when available.
    public let state: String?

    /// OpenID nonce value when available.
    public let nonce: String?

    /// Response-encryption state selected for the request when available.
    public let responseEncryption: PresentationResponseEncryption

    /// Creates partial presentation request context.
    ///
    /// - Parameters:
    ///   - clientID: Validated OpenID4VP client identifier from the request.
    ///   - verifierMetadata: Typed metadata supplied by the verifier when available.
    ///   - requestAuthentication: Authentication facts established while resolving the request.
    ///   - responseURI: Response URI to which the wallet would submit the presentation or error, when provided.
    ///   - state: OpenID state value from the request, when provided.
    ///   - nonce: OpenID nonce value from the request, when provided. May be nil if the missing nonce is the validation error.
    ///   - responseEncryption: Response-encryption state selected for the request.
    public init(
        clientID: String,
        verifierMetadata: VerifierMetadata? = nil,
        requestAuthentication: PresentationRequestAuthentication,
        responseURI: URL? = nil,
        state: String? = nil,
        nonce: String? = nil,
        responseEncryption: PresentationResponseEncryption = .notRequired
    ) {
        precondition(
            Self.hasValidClientID(clientID),
            "A reportable presentation request must contain a non-blank client ID."
        )
        self.clientID = clientID
        self.verifierMetadata = verifierMetadata
        self.requestAuthentication = requestAuthentication
        self.responseURI = responseURI
        self.state = state
        self.nonce = nonce
        self.responseEncryption = responseEncryption
    }

    static func hasValidClientID(_ clientID: String) -> Bool {
        isNonBlank(clientID)
    }
}

/// Response encryption selected for an OpenID4VP presentation request.
public enum PresentationResponseEncryption: Equatable, Sendable {
    /// The reviewed request does not require an encrypted authorization response.
    case notRequired

    /// The reviewed request requires an encrypted authorization response.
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
public enum PresentationRequestAuthentication: Equatable, Sendable {
    /// No signed Request Object authenticated this request.
    case unauthenticated
    /// The Request Object was authenticated by the OpenID4VP client-ID layer.
    case authenticated(
        compactRequestObject: String,
        algorithm: String,
        keyID: String?,
        clientIDScheme: PresentationClientIDScheme
    )
}

/// Client identifier scheme established while authenticating a Request Object.
public enum PresentationClientIDScheme: Equatable, Sendable {
    /// The verifier is identified through pre-registered metadata.
    case preRegistered
    /// The verifier is identified by a redirect URI.
    case redirectURI
    /// The verifier is identified by an X.509 SAN DNS name.
    case x509SanDNS
    /// The verifier is identified by an X.509 certificate hash.
    case x509Hash
    /// The verifier is identified by a decentralized identifier.
    case decentralizedIdentifier
    /// The verifier is identified by a verifier attestation.
    case verifierAttestation
    /// The verifier is identified through OpenID Federation.
    case openIDFederation
}

/// Verifier, transaction, and response-protection metadata extracted from a presentation request.
public struct PresentationRequestInfo: Equatable, Sendable {
    /// OpenID4VP client identifier.
    public let clientID: String

    /// Typed metadata supplied by the OpenID4VP verifier when available.
    public let verifierMetadata: VerifierMetadata?

    /// Authentication established for the authorization request or its Request Object.
    public let requestAuthentication: PresentationRequestAuthentication

    /// Response URI used for direct-post responses when available.
    public let responseURI: URL?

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
    ///   - verifierMetadata: Typed metadata supplied by the verifier.
    ///   - requestAuthentication: Authentication facts established while resolving the request.
    ///   - responseURI: Direct-post response URI when available.
    ///   - state: OpenID state value from the request.
    ///   - nonce: OpenID nonce value from the request.
    ///   - responseEncryption: Response-encryption state selected for the request.
    ///   - responseMode: Serialized OpenID4VP response mode requested by the verifier.
    ///   - transactionData: Decoded transaction data attached to the request.
    public init(
        clientID: String,
        verifierMetadata: VerifierMetadata? = nil,
        requestAuthentication: PresentationRequestAuthentication,
        responseURI: URL? = nil,
        state: String? = nil,
        nonce: String,
        responseEncryption: PresentationResponseEncryption,
        responseMode: String? = nil,
        transactionData: [PresentationTransactionData] = []
    ) {
        precondition(
            Self.hasRequiredFields(clientID: clientID, nonce: nonce),
            "A presentation request must contain non-blank client ID and nonce values."
        )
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
}

/// A wallet credential that satisfies one presentation credential query.
public struct PresentationCredentialOption: Equatable, Identifiable, Sendable {
    /// Stable UI identifier made from query and credential IDs.
    public var id: String { selection.id }

    /// Selection value to pass back when this option is shared.
    public var selection: PresentationCredentialSelection {
        PresentationCredentialSelection(queryID: queryID, credentialID: credentialID)
    }

    /// DCQL credential query identifier.
    public let queryID: String

    /// Wallet-local credential identifier.
    public let credentialID: String

    /// Whether the DCQL credential query allows sharing multiple matching credentials.
    public let multiple: Bool

    /// Credential format.
    public let format: String

    /// Issuer identifier when available.
    public let issuer: String?

    /// Subject identifier when available.
    public let subject: String?

    /// User-facing label when available.
    public let label: String?

    /// Parsed credential data encoded as JSON.
    public let credentialDataJSON: String

    /// Requested credential values shown for informed consent.
    public let disclosures: [PresentationDisclosure]

    /// Optional stored display metadata encoded as JSON, including issuer and credential card art.
    public let metadataJSON: String?

    /// Creates a presentation credential option.
    ///
    /// - Parameters:
    ///   - queryID: DCQL credential query identifier this option satisfies.
    ///   - credentialID: Wallet-local credential identifier.
    ///   - multiple: Whether the request allows multiple credentials for this query.
    ///   - format: Credential format.
    ///   - issuer: Issuer identifier when available.
    ///   - subject: Subject identifier when available.
    ///   - label: User-facing credential label when available.
    ///   - credentialDataJSON: Parsed credential data encoded as JSON.
    ///   - disclosures: Credential values requested from this credential.
    ///   - metadataJSON: Optional stored display metadata encoded as JSON.
    public init(
        queryID: String,
        credentialID: String,
        multiple: Bool = false,
        format: String,
        issuer: String?,
        subject: String?,
        label: String?,
        credentialDataJSON: String,
        disclosures: [PresentationDisclosure] = [],
        metadataJSON: String? = nil
    ) {
        precondition(
            isNonBlank(queryID),
            "A presentation credential option must contain a non-blank query ID."
        )
        self.queryID = queryID
        self.credentialID = credentialID
        self.multiple = multiple
        self.format = format
        self.issuer = issuer
        self.subject = subject
        self.label = label
        self.credentialDataJSON = credentialDataJSON
        self.disclosures = disclosures
        self.metadataJSON = metadataJSON
    }
}

/// A selected presentation credential option.
public struct PresentationCredentialSelection: Equatable, Hashable, Identifiable, Sendable {
    /// Stable UI identifier made from query and credential IDs.
    public var id: String { "\(queryID.count):\(queryID)\(credentialID.count):\(credentialID)" }

    /// DCQL credential query identifier.
    public let queryID: String

    /// Wallet-local credential identifier.
    public let credentialID: String

    /// Creates a selected presentation credential option.
    ///
    /// - Parameters:
    ///   - queryID: DCQL credential query identifier from the preview option.
    ///   - credentialID: Wallet-local credential identifier from the preview option.
    public init(queryID: String, credentialID: String) {
        self.queryID = queryID
        self.credentialID = credentialID
    }
}

/// A selected selectively disclosable presentation claim.
public struct PresentationDisclosureSelection: Equatable, Hashable, Identifiable, Sendable {
    /// Stable UI identifier made from query, credential, and disclosure path.
    public var id: String { "\(queryID.count):\(queryID)\(credentialID.count):\(credentialID)\(path.count):\(path)" }

    /// DCQL credential query identifier.
    public let queryID: String

    /// Wallet-local credential identifier.
    public let credentialID: String

    /// Opaque disclosure path token from ``PresentationDisclosure/path``.
    public let path: String

    /// Creates a selected presentation disclosure.
    ///
    /// - Parameters:
    ///   - queryID: DCQL credential query identifier from the preview option.
    ///   - credentialID: Wallet-local credential identifier from the preview option.
    ///   - path: Opaque disclosure path token from the preview disclosure.
    public init(queryID: String, credentialID: String, path: String) {
        self.queryID = queryID
        self.credentialID = credentialID
        self.path = path
    }
}

/// Credential value that may be shared.
public struct PresentationDisclosure: Equatable, Identifiable, Sendable {
    /// Stable display identifier.
    public var id: String { path }

    /// Opaque claim path token supplied by the presentation engine.
    public let path: String

    /// Claim name when known.
    public let name: String?

    /// Raw claim value encoded as JSON.
    public let valueJSON: String

    /// Human-readable value when trivially available.
    public let displayValue: String?

    /// Whether this value comes from a selectively disclosable claim.
    public let selectivelyDisclosable: Bool

    /// Whether the presentation request requires this claim for the matched query.
    public let required: Bool

    /// Whether apps may let the user toggle this claim for submission.
    public let selectable: Bool

    /// False for additional clear-text data the credential must transmit even when not requested.
    public let requested: Bool

    /// Creates a presentation disclosure.
    ///
    /// - Parameters:
    ///   - path: Opaque claim path token supplied by the presentation engine.
    ///   - name: Claim name when known.
    ///   - valueJSON: Raw claim value encoded as JSON.
    ///   - displayValue: Human-readable value when trivially available.
    ///   - selectivelyDisclosable: Whether the credential format can selectively
    ///     disclose this claim.
    ///   - required: Whether the request requires this claim.
    ///   - selectable: Whether apps may let the user toggle this claim.
    ///   - requested: Whether the presentation request asks for this claim, rather than additional clear-text data.
    public init(
        path: String,
        name: String?,
        valueJSON: String,
        displayValue: String?,
        selectivelyDisclosable: Bool,
        required: Bool? = nil,
        selectable: Bool? = nil,
        requested: Bool = true
    ) {
        self.path = path
        self.name = name
        self.valueJSON = valueJSON
        self.displayValue = displayValue
        self.selectivelyDisclosable = selectivelyDisclosable
        let resolvedRequired = required ?? !selectivelyDisclosable
        let resolvedSelectable = selectable ?? (selectivelyDisclosable && !resolvedRequired)
        precondition(requested || (!selectivelyDisclosable && !resolvedRequired && !resolvedSelectable),
            "Additional shared data must be immutable and independent of request requirements.")
        self.requested = requested
        precondition(
            Self.hasValidSelectionState(
                selectivelyDisclosable: selectivelyDisclosable,
                required: resolvedRequired,
                selectable: resolvedSelectable
            ),
            "A selectable disclosure must be selectively disclosable and optional."
        )
        self.required = resolvedRequired
        self.selectable = resolvedSelectable
    }

    static func hasValidSelectionState(
        selectivelyDisclosable: Bool,
        required: Bool,
        selectable: Bool
    ) -> Bool {
        !selectable || (selectivelyDisclosable && !required)
    }
}

/// Decoded transaction_data item from an OpenID4VP presentation request.
public struct PresentationTransactionData: Equatable, Sendable {
    /// Transaction data type.
    public let type: String

    /// Human-readable label from the accepted wallet profile.
    public let displayName: String

    /// Related DCQL credential query identifiers.
    public let credentialQueryIDs: [String]

    /// Profile-declared transaction-data fields the wallet accepts.
    public let supportedFields: [String]

    /// Decoded raw transaction data JSON.
    public let rawJSON: String

    /// Transaction type-specific details encoded as JSON.
    public let detailsJSON: String

    /// Creates transaction data for display.
    ///
    /// - Parameters:
    ///   - type: Transaction data type.
    ///   - displayName: Human-readable label from the accepted wallet profile.
    ///   - credentialQueryIDs: Related DCQL credential query identifiers.
    ///   - supportedFields: Profile-declared transaction-data fields.
    ///   - rawJSON: Decoded raw transaction data JSON.
    ///   - detailsJSON: Transaction type-specific details encoded as JSON.
    public init(
        type: String,
        displayName: String,
        credentialQueryIDs: [String],
        supportedFields: [String],
        rawJSON: String,
        detailsJSON: String
    ) {
        precondition(
            !credentialQueryIDs.isEmpty,
            "Transaction data must reference at least one credential query ID."
        )
        precondition(
            credentialQueryIDs.allSatisfy(isNonBlank),
            "Transaction data must contain non-blank credential query IDs."
        )
        self.type = type
        self.displayName = displayName
        self.credentialQueryIDs = credentialQueryIDs
        self.supportedFields = supportedFields
        self.rawJSON = rawJSON
        self.detailsJSON = detailsJSON
    }
}

/// OAuth 2.0 and OpenID4VP 1.0 authorization error codes supported by the wallet.
///
/// Use ``accessDenied`` when the user declines, the wallet has no requested
/// credential, or user authentication fails. Other cases describe protocol or
/// availability failures and should not be presented as end-user choices.
public enum PresentationErrorCode: String, Equatable, Sendable {
    /// The user or wallet denied the presentation request.
    case accessDenied = "access_denied"

    /// The authorization request is malformed or missing a required parameter.
    case invalidRequest = "invalid_request"

    /// The request's client identification is invalid.
    case invalidClient = "invalid_client"

    /// The requested scope is invalid, unknown, or unsupported.
    case invalidScope = "invalid_scope"

    /// The client is not authorized to make this presentation request.
    case unauthorizedClient = "unauthorized_client"

    /// The wallet does not support the requested response type.
    case unsupportedResponseType = "unsupported_response_type"

    /// The wallet cannot fulfill the request because of an unexpected error.
    case serverError = "server_error"

    /// The wallet cannot fulfill the request because it is temporarily unavailable.
    case temporarilyUnavailable = "temporarily_unavailable"

    /// The wallet does not support any requested verifiable-presentation format.
    case vpFormatsNotSupported = "vp_formats_not_supported"

    /// The wallet does not support the request's `request_uri_method`.
    case invalidRequestURIMethod = "invalid_request_uri_method"

    /// The request contains invalid or unsupported transaction data.
    case invalidTransactionData = "invalid_transaction_data"

    /// The requested wallet is unavailable.
    case walletUnavailable = "wallet_unavailable"

    /// OpenID4VP error code sent for this reason.
    public var errorCode: String { rawValue }
}

/// Lifecycle event emitted while issuance or presentation work is running.
public enum WalletEvent: CaseIterable, Equatable, Sendable {
    /// Credential offer resolution completed.
    case issuanceOfferResolved
    /// Wallet attestation was obtained.
    case issuanceAttestationObtained
    /// Issuance token was obtained.
    case issuanceTokenObtained
    /// Credential proof was signed.
    case issuanceProofSigned
    /// Credential was received from the issuer.
    case issuanceCredentialReceived
    /// Issuance was deferred by the issuer.
    case issuanceDeferred
    /// Credential was stored locally.
    case issuanceCredentialStored
    /// Issuance completed successfully.
    case issuanceCompleted
    /// Issuance failed.
    case issuanceFailed
    /// Presentation request was parsed.
    case presentationRequestParsed
    /// Presentation credentials were selected.
    case presentationCredentialsSelected
    /// Presentation was signed.
    case presentationSigned
    /// Presentation protocol response was prepared for delivery.
    case presentationResponsePrepared
    /// Presentation was submitted.
    case presentationSubmitted
    /// Presentation completed successfully.
    case presentationCompleted
    /// Presentation failed.
    case presentationFailed

    /// Creates an event from its stable wallet-core name.
    ///
    /// - Parameter name: Stable event name emitted by the wallet core.
    public init?(name: String) {
        guard let event = Self.allCases.first(where: { $0.name == name }) else {
            return nil
        }
        self = event
    }

    /// Stable event name emitted by the wallet core.
    public var name: String {
        switch self {
        case .issuanceOfferResolved: return "issuance_offer_resolved"
        case .issuanceAttestationObtained: return "issuance_attestation_obtained"
        case .issuanceTokenObtained: return "issuance_token_obtained"
        case .issuanceProofSigned: return "issuance_proof_signed"
        case .issuanceCredentialReceived: return "issuance_credential_received"
        case .issuanceDeferred: return "issuance_deferred"
        case .issuanceCredentialStored: return "issuance_credential_stored"
        case .issuanceCompleted: return "issuance_completed"
        case .issuanceFailed: return "issuance_failed"
        case .presentationRequestParsed: return "presentation_request_parsed"
        case .presentationCredentialsSelected: return "presentation_credentials_selected"
        case .presentationSigned: return "presentation_signed"
        case .presentationResponsePrepared: return "presentation_response_prepared"
        case .presentationSubmitted: return "presentation_submitted"
        case .presentationCompleted: return "presentation_completed"
        case .presentationFailed: return "presentation_failed"
        }
    }

    /// High-level workflow phase for the event.
    public var phase: WalletEventPhase {
        switch self {
        case .issuanceOfferResolved,
             .issuanceAttestationObtained,
             .issuanceTokenObtained,
             .issuanceProofSigned,
             .issuanceCredentialReceived,
             .issuanceDeferred,
             .issuanceCredentialStored,
             .issuanceCompleted,
             .issuanceFailed:
            return .issuance
        case .presentationRequestParsed,
             .presentationCredentialsSelected,
             .presentationSigned,
             .presentationResponsePrepared,
             .presentationSubmitted,
             .presentationCompleted,
             .presentationFailed:
            return .presentation
        }
    }

    /// High-level status for the event.
    public var status: WalletEventStatus {
        switch self {
        case .issuanceCompleted, .presentationCompleted:
            return .completed
        case .issuanceFailed, .presentationFailed:
            return .failed
        default:
            return .progress
        }
    }
}

/// High-level workflow phase for a wallet event.
public enum WalletEventPhase: Equatable, Sendable {
    /// Credential issuance workflow.
    case issuance

    /// Credential presentation workflow.
    case presentation
}

/// High-level status for a wallet event.
public enum WalletEventStatus: Equatable, Sendable {
    /// The operation is still running.
    case progress

    /// The operation completed successfully.
    case completed

    /// The operation failed.
    case failed
}

private func isNonBlank(_ value: String) -> Bool {
    !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
}


/// Independent issuer verification material, configured outside the credential and its metadata.
public struct WalletPaymentCredentialIssuer: Equatable, Sendable {
    /// Expected signed issuer identifier.
    public let issuer: String
    /// Public asymmetric JWK encoded as JSON.
    public let publicJWKJSON: String
    /// Allowed JWS algorithm identifier for this key.
    public let algorithm: String
    /// Creates a pinned issuer key. A key rollover can be configured with multiple entries.
    /// - Parameters:
    ///   - issuer: Expected issuer identifier in the signed credential.
    ///   - publicJWKJSON: Independently trusted public key encoded as JWK JSON.
    ///   - algorithm: Allowed JWS algorithm identifier for this key.
    public init(issuer: String, publicJWKJSON: String, algorithm: String = "ES256") {
        self.issuer = issuer; self.publicJWKJSON = publicJWKJSON; self.algorithm = algorithm
    }
}

/// One immutable, localized payment review prepared and validated by the shared wallet core.
public struct PaymentConsent: Equatable, Sendable {
    /// Opaque acknowledgment to pass only after displaying this review.
    public let revision: String
    /// Coherent language selected for all instructions.
    public let locale: String
    /// Issuer title; use wallet-owned wording when absent.
    public let title: String?
    /// Optional issuer security hint. It never replaces wallet-owned warnings.
    public let securityHint: String?
    /// Prescribed affirmative action.
    public let affirmativeAction: String
    /// Prescribed denial action; use wallet-owned wording when absent.
    public let denialAction: String?
    /// Show an unsigned-request warning alongside explicit confirmation.
    public let requiresUnsignedRequestWarning: Bool
    /// All validated fields, including fields intentionally omitted from display.
    public let fields: [PaymentConsentField]
}

/// Resolved plain-text payment value and issuer-provided display instructions.
public struct PaymentConsentField: Equatable, Sendable {
    /// Localized label, preserved without truncation.
    public let label: String
    /// Optional localized description.
    public let description: String?
    /// Exact decimal or string value; never rounded through floating point.
    public let value: String
    /// Placement resolved in shared code.
    public let placement: PaymentConsentFieldPlacement
    /// Payload-relative semantic path. Interpret known field types by path, never by localized labels.
    public let path: [String]

    init(label: String, description: String?, value: String, placement: PaymentConsentFieldPlacement, path: [String] = []) {
        self.label = label
        self.description = description
        self.value = value
        self.placement = placement
        self.path = path
    }
}

/// Display placement, already resolved from attestation metadata by shared code.
public enum PaymentConsentFieldPlacement: Sendable {
    /// Prominent on the main screen.
    case prominent
    /// Visible on the main screen.
    case main
    /// Available in accessible additional details.
    case details
    /// Not displayed, but still included in the signed transaction bytes.
    case omitted
}
