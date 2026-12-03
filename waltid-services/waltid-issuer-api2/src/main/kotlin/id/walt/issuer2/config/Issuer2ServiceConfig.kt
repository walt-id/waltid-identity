package id.walt.issuer2.config

import id.walt.openid4vci.core.AuthorizationCodeConfig
import id.walt.openid4vci.metadata.issuer.signing.SignedMetadataConfig

import id.walt.openid4vci.proofs.attestation.KeyAttestationConfig
import id.walt.commons.config.WaltConfig
import id.walt.crypto.keys.KeySerialization
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.mdoc.issuance.MdocValidityPolicy
import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeConfig
import id.walt.openid4vci.clientauth.ClientAuthenticationConfig
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerifierConfig
import id.walt.openid4vci.metadata.issuer.BatchCredentialIssuance
import kotlinx.coroutines.runBlocking

internal val issuer2MdocValidityPolicy = MdocValidityPolicy(roundTimestampFunctions = true)

data class Issuer2ServiceConfig(
    val baseUrl: String,
    /** Legacy token key retained as the validation sidecar and in-memory migration source. */
    val ciTokenKey: String = runBlocking { KeySerialization.serializeKey(JWKKey.generate(KeyType.secp256r1)) },
    val credentialEncryptionKey: String? = null,
    val enforcePushedAuthorizationRequests: Boolean = false,
    val clientAuthenticationConfig: ClientAuthenticationConfig? = null,
    /** Preferred encoded crypto2 StoredKey. Invalid or mismatched values fail startup. */
    val ciTokenStoredKey: String? = null,
    /** Enables batch credential issuance and defines the maximum accepted batch size. */
    val batchCredentialIssuance: BatchCredentialIssuance? = null,
    val keyAttestationConfig: KeyAttestationConfig? = null,
    /** Optional dedicated metadata signer, separate from token and credential signing. */
    val signedMetadata: SignedMetadataConfig? = null,
    val deferredIssuance: id.walt.openid4vci.deferred.DeferredIssuanceConfig = id.walt.openid4vci.deferred.DeferredIssuanceConfig(),
    /** Requires PKCE for authorization-code requests; supplied PKCE is always verified. */
    val requirePkce: Boolean = false,
    /** Required when client or key attestation uses the `x509-trust-registry` verification method. */
    val attestationTrustResolver: TrustDecisionResolverConfig? = null,
    val authorizationCodeLifetimeSeconds: Long = AuthorizationCodeConfig.DEFAULT_LIFETIME_SECONDS,
    /** Public distribution points for complete, CA-signed certificate revocation lists. */
    val crlDistribution: CrlDistributionConfig? = null,
) : WaltConfig() {
    /** Retains the full JVM constructors from before CRL distribution and configurable code lifetimes. */
    @JvmOverloads
    constructor(
        baseUrl: String,
        ciTokenKey: String,
        credentialEncryptionKey: String?,
        enforcePushedAuthorizationRequests: Boolean,
        clientAuthenticationConfig: ClientAuthenticationConfig?,
        ciTokenStoredKey: String?,
        batchCredentialIssuance: BatchCredentialIssuance?,
        keyAttestationConfig: KeyAttestationConfig?,
        signedMetadata: SignedMetadataConfig?,
        deferredIssuance: id.walt.openid4vci.deferred.DeferredIssuanceConfig,
        requirePkce: Boolean,
        attestationTrustResolver: TrustDecisionResolverConfig?,
        authorizationCodeLifetimeSeconds: Long = AuthorizationCodeConfig.DEFAULT_LIFETIME_SECONDS,
    ) : this(
        baseUrl, ciTokenKey, credentialEncryptionKey, enforcePushedAuthorizationRequests, clientAuthenticationConfig,
        ciTokenStoredKey, batchCredentialIssuance, keyAttestationConfig, signedMetadata, deferredIssuance,
        requirePkce, attestationTrustResolver, authorizationCodeLifetimeSeconds, crlDistribution = null,
    )

    /** Preserves the full JVM constructor from before metadata signing configuration. */
    constructor(
        baseUrl: String,
        ciTokenKey: String,
        credentialEncryptionKey: String?,
        enforcePushedAuthorizationRequests: Boolean,
        clientAuthenticationConfig: ClientAuthenticationConfig?,
        ciTokenStoredKey: String?,
        batchCredentialIssuance: BatchCredentialIssuance?,
        keyAttestationConfig: KeyAttestationConfig?,
    ) : this(
        baseUrl, ciTokenKey, credentialEncryptionKey, enforcePushedAuthorizationRequests,
        clientAuthenticationConfig, ciTokenStoredKey, batchCredentialIssuance, keyAttestationConfig, null,
    )

    /** Preserves the JVM constructor descriptor from before the StoredKey field was added. */
    constructor(
        baseUrl: String,
        ciTokenKey: String,
        credentialEncryptionKey: String?,
        enforcePushedAuthorizationRequests: Boolean,
        clientAuthenticationConfig: ClientAuthenticationConfig?,
    ) : this(
        baseUrl,
        ciTokenKey,
        credentialEncryptionKey,
        enforcePushedAuthorizationRequests,
        clientAuthenticationConfig,
        null,
        null,
    )

    init {
        AuthorizationCodeConfig.requireValidLifetime(authorizationCodeLifetimeSeconds)
        credentialEncryptionKey?.let(CredentialEncryptionKeyConfig::validate)
    }

    fun openId4VciBaseUrl(): String = baseUrl.trimEnd('/') + "/openid4vci"

    fun clientAttestationConfig(): ClientAttestationVerifierConfig? =
        clientAuthenticationConfig?.clientAttestationMethod()?.config

    fun attestationChallengeConfig(): AttestationChallengeConfig? =
        clientAuthenticationConfig?.clientAttestationMethod()?.challenge

    fun supportsPreAuthAnonymous(): Boolean =
        clientAuthenticationConfig?.supportsPreAuthAnonymous() == true
}
