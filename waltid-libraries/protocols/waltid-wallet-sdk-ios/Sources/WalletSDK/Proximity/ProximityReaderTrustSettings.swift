import Foundation

/// Reader policy selected by the holder. Swift's generated `init(rawValue:)` accepts these case names
/// and returns nil for unknown input. Use the settings codec for the versioned storage format.
public enum ProximityStoredReaderPolicy: String, Sendable, CaseIterable, Equatable {
    /// Permit absent or untrusted reader authentication to reach holder review.
    case allowAnonymousOrUntrusted
    /// Permit only readers accepted by the configured trust material to reach holder review.
    case requireTrusted
}

/// One stored Reader CA retained in holder-owned settings.
public struct ProximityStoredReaderTrustAnchor: Sendable, Equatable, Identifiable {
    /// Stable identity derived from the canonical certificate bytes.
    public var id: String { certificateDERBase64URL }
    /// DER certificate encoded as unpadded Base64URL.
    public let certificateDERBase64URL: String
    /// Holder-visible authority label.
    public let displayName: String

    fileprivate init(certificateDERBase64URL: String, displayName: String) {
        self.certificateDERBase64URL = certificateDERBase64URL
        self.displayName = displayName
    }
}

/// One static RICAL provider retained in holder-owned settings.
public struct ProximityStoredRICALProvider: Sendable, Equatable, Identifiable {
    /// Stable provider identifier.
    public var id: String { providerID }
    /// Identifier asserted by the RICAL provider configuration.
    public let providerID: String
    /// RICAL entry types accepted from this provider.
    public let acceptedTypes: Set<String>
    /// Provider trust anchors encoded as unpadded Base64URL DER certificates.
    public let providerTrustAnchorsDERBase64URL: [String]
    /// Certificate-policy object identifiers accepted for the RICAL signer.
    public let acceptedSignerCertificatePolicyOIDs: Set<String>
    /// Whether a valid entry from this provider can establish reader trust.
    public let establishesReaderTrust: Bool
    /// Exact untagged COSE_Sign1 bytes encoded as unpadded Base64URL.
    public let signedRICALBase64URL: String

    fileprivate init(
        providerID: String,
        acceptedTypes: Set<String>,
        providerTrustAnchorsDERBase64URL: [String],
        acceptedSignerCertificatePolicyOIDs: Set<String>,
        establishesReaderTrust: Bool,
        signedRICALBase64URL: String
    ) {
        self.providerID = providerID
        self.acceptedTypes = acceptedTypes
        self.providerTrustAnchorsDERBase64URL = providerTrustAnchorsDERBase64URL
        self.acceptedSignerCertificatePolicyOIDs = acceptedSignerCertificatePolicyOIDs
        self.establishesReaderTrust = establishesReaderTrust
        self.signedRICALBase64URL = signedRICALBase64URL
    }
}

/// Complete immutable Reader Authentication settings snapshot.
public struct ProximityReaderTrustSettings: Sendable, Equatable {
    /// Policy applied when evaluating reader authentication.
    public let readerPolicy: ProximityStoredReaderPolicy
    /// Reader CA certificates trusted by the holder.
    public let trustAnchors: [ProximityStoredReaderTrustAnchor]
    /// Static RICAL providers configured by the holder.
    public let ricalProviders: [ProximityStoredRICALProvider]

    /// Creates empty settings with the selected reader policy.
    /// - Parameter readerPolicy: Policy to apply when evaluating reader authentication.
    public init(readerPolicy: ProximityStoredReaderPolicy = .allowAnonymousOrUntrusted) {
        self.readerPolicy = readerPolicy
        trustAnchors = []
        ricalProviders = []
    }

    /// Returns a new snapshot with the selected reader policy.
    /// - Parameter policy: Policy to use in the returned settings snapshot.
    public func updatingReaderPolicy(_ policy: ProximityStoredReaderPolicy) -> Self {
        .init(readerPolicy: policy, trustAnchors: trustAnchors, ricalProviders: ricalProviders)
    }

    /// Returns a new snapshot without the selected Reader CA.
    /// - Parameter id: Stable identifier of the Reader CA to remove.
    public func removingReaderTrustAnchor(id: String) -> Self {
        .init(
            readerPolicy: readerPolicy,
            trustAnchors: trustAnchors.filter { $0.id != id },
            ricalProviders: ricalProviders
        )
    }

    /// Returns a new snapshot without the selected RICAL provider.
    /// - Parameter id: Stable identifier of the RICAL provider to remove.
    public func removingRICALProvider(id: String) -> Self {
        .init(
            readerPolicy: readerPolicy,
            trustAnchors: trustAnchors,
            ricalProviders: ricalProviders.filter { $0.id != id }
        )
    }

    /// Uses only the stored threshold, direct anchors and static lists for a new session.
    /// No status checks or issuer pin are installed. Empty settings leave every reader untrusted.
    /// - Parameters:
    ///   - configuration: Session configuration to update.
    ///   - replaceReaderPolicy: Explicitly discard the existing evaluator and threshold, including
    ///     deployment checks. Managed wallets can instead build a policy with
    ///     ``trustConfiguration(revocationPolicy:signerRevocationPolicy:requiredIACAIssuerCertificateDER:)``.
    /// - Throws: An input error for an implicit override or incompatible profile, or a codec error
    ///   when stored material cannot be used. Nonempty sources need WalletCore on iOS.
    public func applying(
        to configuration: ProximityConfiguration = .init(),
        replaceReaderPolicy: Bool = false
    ) throws -> ProximityConfiguration {
        let weakensPolicy = configuration.readerPolicy == .requireTrusted && readerPolicy != .requireTrusted
        try requireProximityInput(
            replaceReaderPolicy || (configuration.readerTrustEvaluator == nil && !weakensPolicy),
            "Applying these settings would replace deployment reader policy"
        )
        let evaluator: (any ProximityReaderTrustEvaluator)?
        if let policy = try trustConfiguration() {
            #if canImport(WalletCore) && os(iOS)
            evaluator = ProximityConfiguredReaderTrustEvaluator(configuration: policy)
            #else
            throw ProximityReaderTrustSettingsCodecError.walletCoreUnavailable
            #endif
        } else {
            evaluator = nil
        }

        return try ProximityConfiguration(
            profile: configuration.profile,
            session: configuration.session,
            readerPolicy: readerPolicy.presentationPolicy,
            deviceAuthenticationPolicy: configuration.deviceAuthenticationPolicy,
            readerTrustEvaluator: evaluator,
            credentialStatusEvaluator: configuration.credentialStatusEvaluator,
            applicationProfiles: configuration.applicationProfiles,
            maximumMessageBytes: configuration.maximumMessageBytes,
            approval: configuration.approval
        )
    }

    /// Builds one configuration from the selected sources, or returns nil for empty settings.
    /// Use only sources your deployment permits. Set the session threshold explicitly when installing the evaluator.
    /// - Parameters:
    ///   - revocationPolicy: Reader status check for direct and list-derived paths.
    ///   - signerRevocationPolicy: Separate status check for each static list signer.
    ///   - requiredIACAIssuerCertificateDER: Optional exact direct issuer and contact restriction.
    /// - Throws: An input or codec error for malformed stored material.
    public func trustConfiguration(
        revocationPolicy: ProximityReaderRevocationPolicy = .notChecked,
        signerRevocationPolicy: ProximityRICALSignerRevocationPolicy = .notChecked,
        requiredIACAIssuerCertificateDER: Data? = nil
    ) throws -> ProximityReaderTrustConfiguration? {
        guard !trustAnchors.isEmpty || !ricalProviders.isEmpty else { return nil }
        return try ProximityReaderTrustConfiguration(
            trustAnchors: trustAnchors.map {
                try ProximityReaderTrustAnchor(
                    certificateDER: try validatedBase64URL($0.certificateDERBase64URL),
                    displayName: $0.displayName
                )
            },
            ricalProviders: ricalProviders.map { provider in
                try ProximityRICALConfiguration(
                    providerID: provider.providerID,
                    provider: StaticProximityRICALProvider(
                        signedRICAL: try validatedBase64URL(provider.signedRICALBase64URL)
                    ),
                    acceptedTypes: provider.acceptedTypes,
                    providerTrustAnchors: try provider.providerTrustAnchorsDERBase64URL.map {
                        try ProximityRICALProviderTrustAnchor(certificateDER: try validatedBase64URL($0))
                    },
                    acceptedSignerCertificatePolicyOIDs: provider.acceptedSignerCertificatePolicyOIDs,
                    signerRevocationPolicy: signerRevocationPolicy,
                    establishReaderTrust: provider.establishesReaderTrust
                )
            },
            revocationPolicy: revocationPolicy,
            requiredIACAIssuerCertificateDER: requiredIACAIssuerCertificateDER
        )
    }

    fileprivate init(
        readerPolicy: ProximityStoredReaderPolicy,
        trustAnchors: [ProximityStoredReaderTrustAnchor],
        ricalProviders: [ProximityStoredRICALProvider]
    ) {
        self.readerPolicy = readerPolicy
        self.trustAnchors = trustAnchors
        self.ricalProviders = ricalProviders
    }
}

/// Kind of validated reader-trust material awaiting confirmation.
public enum ProximityReaderTrustImportKind: Sendable, Equatable {
    /// One or more public Reader CA certificates.
    case readerCA
    /// A versioned walt.id reader-trust bundle.
    case trustBundle
}

/// Display-safe preview of one imported Reader CA.
public struct ProximityReaderTrustAnchorImportPreview: Sendable, Equatable, Identifiable {
    /// Stable preview identity derived from the certificate fingerprint.
    public var id: String { sha256Fingerprint }
    /// Holder-visible label for the Reader CA.
    public let displayName: String
    /// Distinguished name of the certificate subject.
    public let subject: String
    /// Distinguished name of the certificate issuer.
    public let issuer: String
    /// SHA-256 fingerprint of the canonical DER certificate.
    public let sha256Fingerprint: String
    /// Beginning of the certificate validity interval.
    public let validFrom: Date
    /// End of the certificate validity interval.
    public let validUntil: Date
    /// CA type. Import checks current validity and CA basic constraints.
    public let profile: String
}

/// Proposed static RICAL provider. Import checks the signature against roots from the same file.
/// Verify those roots, accepted types and signer policies independently before confirmation.
public struct ProximityRICALImportPreview: Sendable, Equatable, Identifiable {
    /// Stable preview identity derived from the provider identifier.
    public var id: String { providerID }
    /// Identifier asserted by the RICAL provider configuration.
    public let providerID: String
    /// Holder-visible provider name.
    public let providerName: String
    /// Signed list type matched against the bundle's proposed accepted types.
    public let type: String
    /// Time at which the RICAL was issued.
    public let issuedAt: Date
    /// Optional time at which the provider expects to publish an update.
    public let nextUpdate: Date?
    /// Optional end of the RICAL validity interval.
    public let validUntil: Date?
    /// Whether the imported provider can establish reader trust.
    public let establishesReaderTrust: Bool
    /// SHA-256 fingerprints of all proposed provider roots. Verify each through an independent channel.
    public let providerRootFingerprints: [String]
    /// Proposed certificate-policy OIDs for the list signer.
    public let acceptedSignerCertificatePolicyOIDs: Set<String>
    /// All list types the proposed configuration permits.
    public let acceptedTypes: Set<String>
}

/// Immutable import review which must be explicitly confirmed before persistence.
public struct ProximityReaderTrustImportPreview: Sendable, Equatable {
    /// Kind of trust material represented by the preview.
    public let kind: ProximityReaderTrustImportKind
    /// File name or other holder-visible import source.
    public let sourceName: String
    /// Proposed Reader CA certificates awaiting independent fingerprint verification.
    public let readerAuthorities: [ProximityReaderTrustAnchorImportPreview]
    /// Proposed RICAL providers awaiting independent root and policy verification.
    public let ricalProviders: [ProximityRICALImportPreview]
    /// Display-safe description of the resulting policy effect.
    public let policyEffect: String
    /// After confirmation, atomically compare the current account and settings revision with the reviewed
    /// base before persisting this proposal. Start a fresh review if either changed.
    public let resultingSettings: ProximityReaderTrustSettings
}

/// Settings codec and importer. Each operation requires WalletCore on iOS and throws
/// ``ProximityReaderTrustSettingsCodecError/walletCoreUnavailable`` elsewhere.
public enum ProximityReaderTrustSettingsCodec {
    /// Maximum number of bytes accepted from one imported file.
    public static let maximumImportBytes = 1_048_576

    /// Encodes settings using the shared versioned persistence schema.
    /// - Throws: A codec error when WalletCore is unavailable. Requires iOS.
    /// - Parameter settings: Stored fields. Encoding performs no fresh trust checks or writes.
    public static func encode(_ settings: ProximityReaderTrustSettings) throws -> String {
        #if canImport(WalletCore) && os(iOS)
        WalletCoreRuntime.initializeIfNeeded()
        return WalletCore.ProximityReaderTrustSettingsCodec.shared.encode(
            settings: settings.toKMPSettings()
        )
        #else
        throw ProximityReaderTrustSettingsCodecError.walletCoreUnavailable
        #endif
    }

    /// Checks schema, version, required policy and parseability. Expired material can reopen.
    /// Bound aggregate size in storage. Block sharing on failure until recovery or confirmed reset.
    /// - Throws: An error for malformed or unsupported records, or when WalletCore is unavailable. Requires iOS.
    /// - Parameter encoded: Versioned reader-trust settings document.
    public static func decode(_ encoded: String) throws -> ProximityReaderTrustSettings {
        #if canImport(WalletCore) && os(iOS)
        WalletCoreRuntime.initializeIfNeeded()
        return try WalletCore.ProximityReaderTrustSettingsCodec.shared
            .decode(encoded: encoded)
            .toSwiftSettings()
        #else
        throw ProximityReaderTrustSettingsCodecError.walletCoreUnavailable
        #endif
    }

    /// Checks one file, including current CA validity and basic constraints. A new static list must
    /// match its proposed roots, signer policy, signature, type and dates, including next update.
    /// Verify proposed roots independently. Existing settings carry forward without revalidation.
    /// No network, status check or write occurs.
    /// - Throws: An error for invalid, duplicate or unsupported material, cancellation or unavailable WalletCore. Requires iOS.
    /// - Parameters:
    ///   - sourceName: File name or other holder-visible import source.
    ///   - data: Reader CA or trust-bundle bytes to validate.
    ///   - existing: Existing settings to which the imported material would be applied.
    ///   - now: Reference time used for validity checks.
    public static func prepareImport(
        sourceName: String,
        data: Data,
        existing: ProximityReaderTrustSettings,
        now: Date = Date()
    ) async throws -> ProximityReaderTrustImportPreview {
        #if canImport(WalletCore) && os(iOS)
        WalletCoreRuntime.initializeIfNeeded()
        try Task.checkCancellation()
        do {
            let preview = try await WalletCore.ProximityReaderTrustSettingsCodec.shared.prepareImport(
                sourceName: sourceName,
                bytes: data.toKotlinByteArray(),
                existing: existing.toKMPSettings(),
                clock: ReaderTrustImportClock(date: now)
            )
            try Task.checkCancellation()
            return try preview.toSwiftPreview()
        } catch {
            try Task.checkCancellation()
            throw error
        }
        #else
        throw ProximityReaderTrustSettingsCodecError.walletCoreUnavailable
        #endif
    }
}

/// Errors produced by the Swift reader-trust settings facade.
public enum ProximityReaderTrustSettingsCodecError: LocalizedError, Sendable {
    /// The operation requires WalletCore on a supported iOS target.
    case walletCoreUnavailable
    /// WalletCore returned reader-trust data that could not be represented safely.
    case invalidCoreData

    /// A localized, user-readable description of the codec error.
    public var errorDescription: String? {
        switch self {
        case .walletCoreUnavailable:
            return "WalletCore is unavailable"
        case .invalidCoreData:
            return "WalletCore returned invalid reader trust data"
        }
    }

    /// A localized explanation of why the codec error occurred.
    public var failureReason: String? {
        nil
    }

    /// A localized recovery suggestion for the codec error.
    public var recoverySuggestion: String? {
        nil
    }

    /// A localized help anchor for documentation related to the codec error.
    public var helpAnchor: String? {
        nil
    }
}

private struct StaticProximityRICALProvider: ProximityRICALProvider {
    let signedRICAL: Data

    func current() async throws -> ProximityRICALProviderResult {
        try .available(signedRICAL: signedRICAL)
    }
}

private extension ProximityStoredReaderPolicy {
    var presentationPolicy: ProximityReaderPolicy {
        switch self {
        case .allowAnonymousOrUntrusted: return .allowAnonymousOrUntrusted
        case .requireTrusted: return .requireTrusted
        }
    }
}

private func decodedReaderTrustBase64URL(_ encoded: String) -> Data? {
    var base64 = encoded.replacingOccurrences(of: "-", with: "+")
        .replacingOccurrences(of: "_", with: "/")
    base64.append(String(repeating: "=", count: (4 - base64.count % 4) % 4))
    return Data(base64Encoded: base64)
}

private func validatedBase64URL(_ encoded: String) throws -> Data {
    guard let data = decodedReaderTrustBase64URL(encoded), !data.isEmpty else {
        throw ProximityReaderTrustSettingsCodecError.invalidCoreData
    }
    return data
}

#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

private final class ReaderTrustImportClock: NSObject, KotlinClock {
    init(date: Date) {
        let seconds = date.timeIntervalSince1970
        let wholeSeconds = Int64(seconds.rounded(.down))
        instant = KotlinInstant.companion.fromEpochSeconds(
            epochSeconds: wholeSeconds,
            nanosecondAdjustment: Int32(((seconds - Double(wholeSeconds)) * 1_000_000_000).rounded())
        )
    }

    func now() -> KotlinInstant { instant }

    private let instant: KotlinInstant
}

private extension ProximityStoredReaderPolicy {
    var kmpPolicy: WalletCore.ProximityReaderPolicy {
        switch self {
        case .allowAnonymousOrUntrusted: return .allowAnonymousOrUntrusted
        case .requireTrusted: return .requireTrusted
        }
    }
}

private extension WalletCore.ProximityReaderPolicy {
    var storedPolicy: ProximityStoredReaderPolicy {
        switch self {
        case .allowAnonymousOrUntrusted: return .allowAnonymousOrUntrusted
        case .requireTrusted: return .requireTrusted
        }
    }
}

private extension ProximityReaderTrustSettings {
    func toKMPSettings() -> WalletCore.ProximityReaderTrustSettings {
        WalletCore.ProximityReaderTrustSettings(
            readerPolicy: readerPolicy.kmpPolicy,
            trustAnchors: trustAnchors.map {
                WalletCore.ProximityStoredReaderTrustAnchor(
                    certificateDerBase64Url: $0.certificateDERBase64URL,
                    displayName: $0.displayName
                )
            },
            ricalProviders: ricalProviders.map {
                WalletCore.ProximityStoredRicalProvider(
                    providerId: $0.providerID,
                    acceptedTypes: $0.acceptedTypes,
                    providerTrustAnchorsDerBase64Url: $0.providerTrustAnchorsDERBase64URL,
                    acceptedSignerCertificatePolicyOids: $0.acceptedSignerCertificatePolicyOIDs,
                    establishReaderTrust: $0.establishesReaderTrust,
                    signedRicalBase64Url: $0.signedRICALBase64URL
                )
            }
        )
    }
}

private extension WalletCore.ProximityReaderTrustSettings {
    func toSwiftSettings() throws -> ProximityReaderTrustSettings {
        ProximityReaderTrustSettings(
            readerPolicy: readerPolicy.storedPolicy,
            trustAnchors: trustAnchors.map {
                ProximityStoredReaderTrustAnchor(
                    certificateDERBase64URL: $0.certificateDerBase64Url,
                    displayName: $0.displayName
                )
            },
            ricalProviders: ricalProviders.map {
                ProximityStoredRICALProvider(
                    providerID: $0.providerId,
                    acceptedTypes: $0.acceptedTypes,
                    providerTrustAnchorsDERBase64URL: $0.providerTrustAnchorsDerBase64Url,
                    acceptedSignerCertificatePolicyOIDs:
                        $0.acceptedSignerCertificatePolicyOids,
                    establishesReaderTrust: $0.establishReaderTrust,
                    signedRICALBase64URL: $0.signedRicalBase64Url
                )
            }
        )
    }
}

private extension WalletCore.ProximityReaderTrustImportPreview {
    func toSwiftPreview() throws -> ProximityReaderTrustImportPreview {
        ProximityReaderTrustImportPreview(
            kind: kind == .readerCa ? .readerCA : .trustBundle,
            sourceName: sourceName,
            readerAuthorities: readerAuthorities.map {
                ProximityReaderTrustAnchorImportPreview(
                    displayName: $0.displayName,
                    subject: $0.subject,
                    issuer: $0.issuer,
                    sha256Fingerprint: $0.sha256Fingerprint,
                    validFrom: $0.validFrom.toDate(),
                    validUntil: $0.validUntil.toDate(),
                    profile: $0.profile
                )
            },
            ricalProviders: ricalProviders.map {
                ProximityRICALImportPreview(
                    providerID: $0.providerId,
                    providerName: $0.providerName,
                    type: $0.type,
                    issuedAt: $0.issuedAt.toDate(),
                    nextUpdate: $0.nextUpdate?.toDate(),
                    validUntil: $0.validUntil?.toDate(),
                    establishesReaderTrust: $0.establishesReaderTrust,
                    providerRootFingerprints: $0.providerRootFingerprints,
                    acceptedSignerCertificatePolicyOIDs: $0.acceptedSignerCertificatePolicyOids,
                    acceptedTypes: $0.acceptedTypes
                )
            },
            policyEffect: policyEffect,
            resultingSettings: try resultingSettings.toSwiftSettings()
        )
    }
}
#endif
