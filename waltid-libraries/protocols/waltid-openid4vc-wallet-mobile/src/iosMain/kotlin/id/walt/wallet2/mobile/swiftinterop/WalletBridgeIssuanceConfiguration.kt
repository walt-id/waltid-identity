package id.walt.wallet2.mobile.swiftinterop

import id.walt.wallet2.issuance.CredentialReceiptAuthority
import id.walt.wallet2.issuance.CredentialReceiptTrust
import id.walt.wallet2.mobile.issuance.IssuanceConfiguration
import id.walt.wallet2.mobile.issuance.WalletAttestationConfig
import id.walt.wallet2.mobile.issuance.WalletProviderConfig
import id.waltid.openid4vci.wallet.metadata.CredentialIssuerMetadataTrustResolver
import id.waltid.openid4vci.wallet.metadata.MetadataSigner
import id.waltid.openid4vci.wallet.metadata.MetadataSignerTrustType
import kotlinx.serialization.json.Json

/**
 * Issuance integrations supplied by a native Swift wallet.
 *
 * @property attestation Optional client-attestation configuration.
 * @property walletProvider Deferred provider decision for instance and key attestation.
 * @property issuerMetadataTrustResolver Host verifier for signed credential issuer metadata.
 * @property receiptAuthoritiesJson Encoded receipt authorities. An absent profile uses ordinary storage.
 */
public data class WalletBridgeIssuanceConfiguration(
    public val attestation: WalletAttestationConfig? = null,
    public val walletProvider: WalletBridgeProviderSource? = null,
    public val issuerMetadataTrustResolver: WalletBridgeIssuerMetadataTrustResolver? = null,
    public val receiptAuthoritiesJson: String? = null,
    /** Native host resolver for issuer-specific key attestations. */
    public val keyAttestationProviderResolver: WalletBridgeKeyAttestationProviderResolver? = null,
    /** Exact HTTP origins for controlled local tests. Empty requires HTTPS. */
    public val developmentHttpOrigins: List<String> = emptyList(),
    /** Trusted migration profiles supplied by the native host. */
    public val migrationProfilesJson: String? = null,
)

/** Trusted signer details returned after Swift verifies signed Credential Issuer Metadata. */
public data class WalletBridgeIssuerMetadataSigner(
    /** Identifier of the trusted verification key, as reported by the trust resolver. */
    public val keyId: String?,
    /** JWS algorithm verified by the trust resolver. */
    public val algorithm: String,
    /** Authority category established by the trust resolver. */
    public val trustType: WalletBridgeIssuerMetadataSignerTrustType,
)

/** Authority category assigned by Swift after it verifies the signed metadata JWS. */
public enum class WalletBridgeIssuerMetadataSignerTrustType {
    /** The signer is the trusted credential issuer. */
    TrustedIssuer,
    /** The signer is a trusted delegate of the credential issuer. */
    TrustedDelegate,
}

/**
 * Swift-facing trust boundary for signed Credential Issuer Metadata.
 *
 * Implementations must verify the JWS and establish that its signer is authorized for the requested issuer.
 * Returning normally authorizes the metadata for wallet use.
 */
public interface WalletBridgeIssuerMetadataTrustResolver {
    /**
     * @param compactJwt Compact JWS returned by the Credential Issuer Metadata endpoint.
     * @param expectedCredentialIssuer Credential issuer for which signer authority must be established.
     * @return Trusted signer details used to retain metadata provenance.
     */
    public suspend fun verify(
        compactJwt: String,
        expectedCredentialIssuer: String,
    ): WalletBridgeIssuerMetadataSigner
}

internal fun WalletBridgeIssuanceConfiguration.toIssuanceConfiguration(): IssuanceConfiguration = IssuanceConfiguration(
    attestation = attestation,
    developmentHttpOrigins = developmentHttpOrigins.toSet(),
    keyAttestation = keyAttestationProviderResolver?.let { resolver -> { issuer -> resolver.resolve(issuer).toKeyAttestation() } },
    walletProvider = walletProvider?.let { source ->
        {
            val provider = source.resolve()
            provider.configuration?.let { config ->
                WalletProviderConfig(
                    baseUrl = config.baseUrl,
                    servicePath = config.servicePath,
                    hostHeader = config.hostHeader,
                    composition = config.composition,
                    bearerToken = { provider.bearerToken() },
                )
            }
        }
    },
    migrationProfiles = migrationProfilesJson?.let { Json.decodeFromString<List<id.walt.wallet2.mobile.migration.MigrationCredentialProfile>>(it) }.orEmpty(),
    receiptTrust = receiptAuthoritiesJson?.let { CredentialReceiptTrust(Json.decodeFromString<List<CredentialReceiptAuthority>>(it)) },
    metadataTrustResolver = issuerMetadataTrustResolver?.let { bridgeResolver ->
        CredentialIssuerMetadataTrustResolver { compactJwt, expectedCredentialIssuer ->
            bridgeResolver.verify(compactJwt, expectedCredentialIssuer).toMetadataSigner()
        }
    },
)

private fun WalletBridgeIssuerMetadataSigner.toMetadataSigner(): MetadataSigner = MetadataSigner(
    keyId = keyId,
    algorithm = algorithm,
    trustType = when (trustType) {
        WalletBridgeIssuerMetadataSignerTrustType.TrustedIssuer -> MetadataSignerTrustType.TRUSTED_ISSUER
        WalletBridgeIssuerMetadataSignerTrustType.TrustedDelegate -> MetadataSignerTrustType.TRUSTED_DELEGATE
    },
)

/** Swift adapter for deferred provider selection. A thrown error leaves the decision unresolved. */
public interface WalletBridgeProviderSource {
    /** Returns a decision. A non-null result keeps Swift throwing methods representable in Objective-C. */
    @Throws(Exception::class)
    public fun resolve(): WalletBridgeProvider
}

/** A stable route with a replaceable credential. */
public interface WalletBridgeProvider {
    /** Public route and attestation composition, or null for explicit opt-out. */
    public val configuration: WalletBridgeProviderConfiguration?

    /** Reads the current session, returning an empty string only for an intentionally unauthenticated request. */
    @Throws(Exception::class)
    public fun bearerToken(): String
}

/** Fixed destination and attestation capabilities selected by Swift. */
public class WalletBridgeProviderConfiguration(
    /** Enterprise deployment origin. */
    public val baseUrl: String,
    /** Service path within the deployment. */
    public val servicePath: String,
    /** Optional host override for controlled tests. */
    public val hostHeader: String,
    /** Attestations supplied by this service. */
    public val composition: WalletProviderConfig.Composition,
)
