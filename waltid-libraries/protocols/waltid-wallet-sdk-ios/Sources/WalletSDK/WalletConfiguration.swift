import Foundation

/// Configuration captured when a wallet opens.
public struct WalletConfiguration: Sendable {
    /// Stable, opaque local ID used in storage names. Persist a distinct ID such as a UUID for each account.
    /// Avoid IDs that differ only in case. Opening rejects blank IDs, path separators and NUL.
    /// Changing this value on a copy retains its providers, callbacks and captured languages.
    public var walletID: String

    /// Wallet-local storage and encryption.
    public var persistence: WalletPersistence

    /// Default key protection and signing prompt.
    public var keyAuthorization: KeyAuthorization

    /// Signing identity lifecycle and optional recovery integrations.
    public var signingIdentity: SigningIdentityConfiguration

    /// Issuer metadata trust and attestation integrations.
    public var issuance: Issuance

    /// Verifier authentication, transaction profiles and trusted payment issuers.
    public var presentation: Presentation

    /// Shared app container and Keychain settings for a provider extension.
    public var crossProcessAccess: WalletCrossProcessAccess?

    /// Opt into saving eligible mdoc identifiers and types in the App Group for the host to publish.
    /// Defaults to false. Shared storage alone leaves registration off. Apple registration uses no artwork.
    /// To remove earlier entries, call ``Wallet/withdrawDigitalCredentialRegistration()`` and reconcile the saved projection.
    public var registersDigitalCredentials: Bool

    /// Required for ISO 18013-7 Annex C presentation. Nil disables this protocol.
    public var annexCReaderPolicy: AnnexCReaderPolicy?

    /// Ordered BCP 47 languages. Defaults to the device preferences. An empty array skips preferred-language lookup.
    public var preferredLocales: [String]

    /// Creates the wallet configuration.
    /// - Parameters:
    ///   - walletID: Stable local wallet identifier used by the underlying store.
    ///   - persistence: Wallet-local storage and encryption.
    ///   - keyAuthorization: Default key protection and signing prompt.
    ///   - signingIdentity: Signing identity lifecycle and optional recovery integrations.
    ///   - issuance: Issuer metadata trust and attestation integrations.
    ///   - presentation: Verifier authentication, transaction profiles and trusted payment issuers.
    ///   - crossProcessAccess: Shared app container and Keychain settings for a provider extension.
    ///   - annexCReaderPolicy: Who may receive Annex C responses after consent. Defaults to nil.
    ///   - registersDigitalCredentials: Whether to save the desired mdoc registrations after changes. Defaults to false.
    ///   - preferredLocales: Ordered BCP 47 languages. Omit to capture the device's current preferences or pass an empty array to skip preferred-language lookup.
    public init(
        walletID: String = "default",
        persistence: WalletPersistence = .init(),
        keyAuthorization: KeyAuthorization = .init(),
        signingIdentity: SigningIdentityConfiguration = .init(),
        issuance: Issuance = .init(),
        presentation: Presentation = .init(),
        crossProcessAccess: WalletCrossProcessAccess? = nil,
        registersDigitalCredentials: Bool = false,
        annexCReaderPolicy: AnnexCReaderPolicy? = nil,
        preferredLocales: [String] = Locale.preferredLanguages
    ) {
        self.walletID = walletID
        self.persistence = persistence
        self.keyAuthorization = keyAuthorization
        self.signingIdentity = signingIdentity
        self.issuance = issuance
        self.presentation = presentation
        self.crossProcessAccess = crossProcessAccess
        self.registersDigitalCredentials = registersDigitalCredentials
        self.annexCReaderPolicy = annexCReaderPolicy
        self.preferredLocales = preferredLocales
    }

    /// Protection for wallet signing keys.
    public struct KeyAuthorization: Sendable {
        /// Default authorization for newly created wallet signing keys.
        public var policy: WalletKeyUseAuthorizationPolicy

        /// Text presented for protected signing operations.
        public var prompt: WalletKeyUseAuthorizationPrompt

        /// Creates these settings.
        /// - Parameters:
        ///   - policy: Default authorization for newly created wallet signing keys.
        ///   - prompt: Text presented for protected signing operations.
        public init(
            policy: WalletKeyUseAuthorizationPolicy = .biometricCurrentSet,
            prompt: WalletKeyUseAuthorizationPrompt = .init()
        ) {
            self.policy = policy
            self.prompt = prompt
        }
    }

    /// Issuer trust and attestation services.
    public struct Issuance: Sendable {
        /// Optional client-attestation service.
        public var attestation: WalletAttestationConfiguration?

        /// Enterprise service supplying wallet-instance or holder-key attestations.
        public var walletProvider: WalletProviderConfiguration?

        /// Verifier for signed Credential Issuer Metadata. The wallet requests signed metadata only when configured.
        /// Unsigned JSON can still arrive. Check offer provenance before acceptance if signatures are required.
        public var metadataTrustResolver: (any IssuerMetadataTrustResolver)?
        /// Issuer keys to require at receipt and system registration. Nil skips this profile.
        /// An empty list denies every receipt. Supply the current keys each time the wallet opens.
        /// A session or delivery requiring verification pauses if this profile is missing. Include both the
        /// old and new keys while rotating a document signer.
        public var receiptAuthorities: [CredentialReceiptAuthority]?

        /// Selects the trusted proof-key attester for each issuer. Returning `nil` rejects required
        /// key attestation even when Enterprise is configured. Supply the resolver again on reopen.
        /// Omit it to use a key-capable Enterprise provider. Instance authentication is independent.
        public var keyAttestationProvider: (any KeyAttestationProviderResolver)?

        /// Exact HTTP origins for controlled local tests, such as `http://127.0.0.1:33334`.
        /// Use only a scheme, host and optional port from your test setup. Never copy an origin
        /// from an offer. Leave empty in production. Repeat any test exceptions when reopening.
        public var developmentHttpOrigins: Set<String>

        /// Creates these settings.
        /// - Parameters:
        ///   - attestation: Optional client-attestation service.
        ///   - walletProvider: Enterprise service supplying wallet-instance or holder-key attestations.
        ///   - metadataTrustResolver: Verifier for signed Credential Issuer Metadata. The wallet requests signed metadata only when configured.
        ///   - receiptAuthorities: Independently provisioned issuer verification keys. Nil uses ordinary receipt.
        ///   - keyAttestationProvider: Runtime attester for issuers requiring holder-key attestation. Supply it again when reopening the wallet.
        ///   - developmentHttpOrigins: Explicit local HTTP exceptions. Empty requires HTTPS for issuer endpoints.
        public init(
            attestation: WalletAttestationConfiguration? = nil,
            walletProvider: WalletProviderConfiguration? = nil,
            metadataTrustResolver: (any IssuerMetadataTrustResolver)? = nil,
            receiptAuthorities: [CredentialReceiptAuthority]? = nil,
            keyAttestationProvider: (any KeyAttestationProviderResolver)? = nil,
            developmentHttpOrigins: Set<String> = []
        ) {
            self.attestation = attestation
            self.walletProvider = walletProvider
            self.metadataTrustResolver = metadataTrustResolver
            self.receiptAuthorities = receiptAuthorities
            self.keyAttestationProvider = keyAttestationProvider
            self.developmentHttpOrigins = developmentHttpOrigins
        }
    }

    /// OpenID4VP rules captured when the wallet opens.
    public struct Presentation: Sendable, Equatable {
        /// Host-controlled anchors and pre-registered verifier metadata.
        public let verifierTrust: WalletClientIDTrustConfiguration
        /// Opt-in transaction profiles. Register each type once. An empty list rejects all transactions.
        public let transactionDataProfiles: [WalletTransactionDataProfile]
        /// Independently trusted SD-JWT payment issuer keys. Configure these separately from receipt and verifier trust.
        public let paymentCredentialIssuers: [WalletPaymentCredentialIssuer]

        /// Creates the presentation section. The wallet validates it before opening storage.
        /// - Parameters:
        ///   - verifierTrust: Trust used to authenticate verifier Request Objects.
        ///   - transactionDataProfiles: Transaction data types the host can explain to the user.
        ///   - paymentCredentialIssuers: Keys that authenticate SD-JWT payment credentials before resolving display instructions.
        public init(
            verifierTrust: WalletClientIDTrustConfiguration = .init(),
            transactionDataProfiles: [WalletTransactionDataProfile] = [],
            paymentCredentialIssuers: [WalletPaymentCredentialIssuer] = []
        ) {
            self.verifierTrust = verifierTrust
            self.transactionDataProfiles = transactionDataProfiles
            self.paymentCredentialIssuers = paymentCredentialIssuers
        }
    }
}
