@file:Suppress("DEPRECATION")

package id.walt.openid4vci.clientauth.attestation.verifier

import id.walt.openid4vci.attestation.AttestationStatusPolicy
import id.walt.openid4vci.attestation.AttestationStatusResolver

import id.walt.credentials.keyresolver.Crypto2JwtKeyResolver
import id.walt.openid4vci.clientauth.attestation.ClientAttestationConfig
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.trust.decision.TrustDecisionEvaluator
import id.walt.trust.model.TrustedEntityType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

@Serializable
data class ClientAttestationVerifierConfig(
    val verificationMethod: ClientAttestationVerificationMethod,
    val statusPolicy: AttestationStatusPolicy = AttestationStatusPolicy(),
) {
    init {
        require(!statusPolicy.acceptProviderRevocationSigner ||
            verificationMethod is ClientAttestationVerificationMethod.X509TrustRegistry &&
            verificationMethod.expectedEntityTypes == setOf(TrustedEntityType.WALLET_PROVIDER)
        ) {
            "acceptProviderRevocationSigner requires WALLET_PROVIDER x509-trust-registry client attestation verification"
        }
    }
}

@Serializable
sealed class ClientAttestationVerificationMethod {
    @Serializable
    @SerialName("static-jwk")
    data class StaticJwk(
        val jwk: JsonObject,
    ) : ClientAttestationVerificationMethod()

    @Serializable
    @SerialName("x509-chain")
    data class X509Chain(
        val trustedRootCertificatesPem: List<String>,
        /**
         * Optional entity-type name. This library stores it and does not enforce it.
         * A deployment that wraps the verifier, such as Enterprise Issuer2, may require
         * a linked trust registry to trust the leaf and use this name as an extra filter.
         */
        @Deprecated("Use the x509-trust-registry verification method, which enforces entity types itself")
        val expectedEntityType: String? = null,
    ) : ClientAttestationVerificationMethod() {
        init {
            require(trustedRootCertificatesPem.isNotEmpty()) {
                "x509-chain verification requires at least one trusted root certificate"
            }
            expectedEntityType?.let { require(it.isNotBlank()) { "expectedEntityType must not be blank" } }
        }
    }

    /**
     * Trusts the attestation signer when a trust registry lists its x5c chain for one of
     * [expectedEntityTypes], from an accepted source that is fresh. The deployment supplies the
     * registry as a `TrustDecisionEvaluator`; see [X509TrustRegistryClientAttestationVerifier].
     *
     * @property requireAuthenticatedSource also require the trust list's signature to be authenticated.
     */
    @Serializable
    @SerialName("x509-trust-registry")
    data class X509TrustRegistry(
        val expectedEntityTypes: Set<TrustedEntityType>,
        val requireAuthenticatedSource: Boolean = false,
    ) : ClientAttestationVerificationMethod() {
        init {
            require(expectedEntityTypes.isNotEmpty()) {
                "x509-trust-registry verification requires at least one expected entity type"
            }
        }
    }

    @Serializable
    @SerialName("key-reference")
    data class KeyReference(
        val reference: String,
    ) : ClientAttestationVerificationMethod() {
        init {
            require(reference.isNotBlank()) { "key-reference verification requires a non-blank reference" }
        }
    }
}

suspend fun ClientAttestationVerifierConfig.toClientAttestationConfig(
    proofReplayRepository: ProofReplayRepository,
    keyReferenceResolver: ClientAttestationKeyReferenceResolver? = null,
    crypto2KeyReferenceResolver: Crypto2ClientAttestationKeyReferenceResolver? = null,
    statusResolver: AttestationStatusResolver? = null,
    /** Required by [ClientAttestationVerificationMethod.X509TrustRegistry]; checked when an attestation is verified. */
    trustEvaluator: TrustDecisionEvaluator? = null,
): ClientAttestationConfig {
    val verifier = when (val source = verificationMethod) {
        is ClientAttestationVerificationMethod.StaticJwk -> {
            val trustedKey = requireNotNull(
                Crypto2JwtKeyResolver(allowInlineJwk = true).resolveFromJwt(
                    jwtHeader = buildJsonObject { put("jwk", source.jwk) },
                    jwtPayload = JsonObject(emptyMap()),
                )?.key
            ) { "static-jwk client attestation verification key is invalid" }
            Crypto2KeyBasedClientAttestationVerifier { _, _ -> listOf(trustedKey) }
        }

        is ClientAttestationVerificationMethod.X509Chain ->
            X509ChainClientAttestationVerifier(source.trustedRootCertificatesPem)

        is ClientAttestationVerificationMethod.X509TrustRegistry ->
            X509TrustRegistryClientAttestationVerifier(
                evaluator = trustEvaluator,
                expectedEntityTypes = source.expectedEntityTypes,
                requireAuthenticatedSource = source.requireAuthenticatedSource,
                requireWalletService = statusPolicy.acceptProviderRevocationSigner,
            )

        is ClientAttestationVerificationMethod.KeyReference ->
            ReferencedClientAttestationVerifier(
                reference = source.reference,
                crypto2Resolver = crypto2KeyReferenceResolver,
                legacyResolver = keyReferenceResolver,
            )
    }

    return ClientAttestationConfig(
        attestationVerifier = verifier,
        proofReplayRepository = proofReplayRepository,
        statusPolicy = statusPolicy,
        statusResolver = statusResolver,
        statusTrustEvaluator = trustEvaluator,
    )
}
