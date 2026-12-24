import Foundation
#if canImport(WalletCore) && os(iOS)
@preconcurrency import WalletCore

extension WalletConfiguration {
    func toKMPConfiguration() throws -> WalletBridgeConfiguration {
        guard !keyAuthorization.prompt.message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              !keyAuthorization.prompt.cancelText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw WalletError.invalidInput("Key authorization prompt and cancellation text must be nonblank")
        }
        return try WalletBridgeConfiguration(
            walletId: walletID,
            persistence: persistence.toKMPPersistence(),
            defaultKeyUseAuthorizationPolicy: keyAuthorization.policy.toKMPAuthorizationPolicy(),
            keyUseAuthorizationPrompt: .init(
                reason: keyAuthorization.prompt.message,
                cancelText: keyAuthorization.prompt.cancelText
            ),
            signingIdentity: signingIdentity.toKMPSigningIdentityConfiguration(),
            issuance: WalletBridgeIssuanceConfiguration(
                attestation: issuance.attestation?.toKMPAttestationConfiguration(),
                walletProvider: issuance.walletProvider.map(KMPProviderSource.init),
                issuerMetadataTrustResolver: issuance.metadataTrustResolver.map { KMPIssuerMetadataTrustResolverAdapter(resolver: $0) },
                receiptAuthoritiesJson: try issuance.receiptAuthorities.map {
                    String(decoding: try JSONEncoder().encode($0.map(\.fields)), as: UTF8.self)
                },
                keyAttestationProviderResolver: issuance.keyAttestation.map(KMPKeyAttestationProviderResolverAdapter.init),
                developmentHttpOrigins: issuance.developmentHttpOrigins.sorted(),
                migrationProfilesJson: String(decoding: try JSONEncoder().encode(issuance.migrationProfiles), as: UTF8.self)
            ),
            presentation: WalletBridgePresentationConfiguration(
                clientIdTrustConfiguration: presentation.verifierTrust.toKMPClientIDTrustConfiguration(),
                transactionDataProfiles: presentation.transactionDataProfiles.map { $0.toKMPTransactionDataProfile() },
                paymentCredentialIssuers: presentation.paymentCredentialIssuers.map {
                    WalletBridgePaymentCredentialIssuer(issuer: $0.issuer, publicJwkJson: $0.publicJWKJSON, algorithm: $0.algorithm)
                }
            ),
            registersDigitalCredentials: registersDigitalCredentials,
            annexCReaderPolicy: annexCReaderPolicy?.toKMP(),
            crossProcessAccess: crossProcessAccess?.toKMP(),
            preferredLocales: preferredLocales
        )
    }
}

extension WalletCrossProcessAccess {
    func toKMP() -> WalletAppGroupAccess {
        WalletAppGroupAccess(appGroupIdentifier: appGroupIdentifier, keychainAccessGroup: keychainAccessGroup)
    }
}

final class KMPKeyAttestationProviderResolverAdapter: WalletBridgeKeyAttestationProviderResolver, Sendable {
    private let select: @Sendable (String) async throws -> KeyAttestationDecision

    init(_ select: @escaping @Sendable (String) async throws -> KeyAttestationDecision) { self.select = select }

    func __resolve(credentialIssuer: String) async throws -> WalletBridgeKeyAttestation {
        try Task.checkCancellation()
        let decision = try await select(credentialIssuer)
        try Task.checkCancellation()
        switch decision {
        case .custom(let provider):
            return WalletBridgeKeyAttestation.Custom(provider: KMPKeyAttestationProviderAdapter(provider: provider))
        case .walletProvider:
            return WalletBridgeKeyAttestation.WalletProvider.shared
        case .reject:
            return WalletBridgeKeyAttestation.Reject.shared
        }
    }
}

final class KMPKeyAttestationProviderAdapter: WalletBridgeKeyAttestationProvider, Sendable {
    init(provider: any KeyAttestationProvider) {
        self.provider = provider
    }

    var verificationPublicJwk: String { provider.verificationPublicJWK }

    func __attest(request: WalletBridgeKeyAttestationRequest) async throws -> String {
        try await provider.attest(KeyAttestationRequest(
            credentialIssuer: request.credentialIssuer,
            proofKeyJWK: request.proofKeyJwk,
            nonce: request.nonce,
            requiredKeyStorage: request.requiredKeyStorage,
            requiredUserAuthentication: request.requiredUserAuthentication
        ))
    }

    private let provider: any KeyAttestationProvider
}

private final class KMPIssuerMetadataTrustResolverAdapter: WalletBridgeIssuerMetadataTrustResolver, @unchecked Sendable {
    init(resolver: any IssuerMetadataTrustResolver) {
        self.resolver = resolver
    }

    func __verify(compactJwt: String, expectedCredentialIssuer: String) async throws -> WalletBridgeIssuerMetadataSigner {
        let signer = try await resolver.verify(
            compactJWT: compactJwt,
            expectedCredentialIssuer: expectedCredentialIssuer
        )
        return WalletBridgeIssuerMetadataSigner(
            keyId: signer.keyID,
            algorithm: signer.algorithm,
            trustType: signer.trustType.toKMPTrustType()
        )
    }

    private let resolver: any IssuerMetadataTrustResolver
}

private extension MetadataTrustType {
    func toKMPTrustType() -> WalletBridgeIssuerMetadataSignerTrustType {
        switch self {
        case .trustedIssuer:
            return .trustedIssuer
        case .trustedDelegate:
            return .trustedDelegate
        }
    }
}

private extension WalletClientIDTrustConfiguration {
    func toKMPClientIDTrustConfiguration() -> WalletBridgeClientIdTrustConfiguration {
        WalletBridgeClientIdTrustConfiguration(
            x509TrustAnchorsPem: x509TrustAnchorsPEM,
            preRegisteredClientMetadataJson: preRegisteredClientMetadataJSON,
            registrationTrustAnchorsPem: registrationTrustAnchorsPEM,
            registrationSubjects: registrationSubjects,
            registrationStatusSignerCertificates: registrationStatusSignerCertificates
        )
    }
}

private extension WalletTransactionDataProfile {
    func toKMPTransactionDataProfile() -> WalletCore.TransactionDataProfile {
        switch self {
        case let .payment(allowMdoc):
            WalletCore.TransactionDataProfile.companion.payment(allowMdoc: allowMdoc)
        case let .custom(type, schema, name):
            WalletCore.TransactionDataProfile(type: type, detailsSchemaJson: schema, displayName: name ?? type)
        }
    }
}
#endif
