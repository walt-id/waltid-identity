@file:Suppress("DEPRECATION")

package id.walt.openid4vci.clientauth

import id.walt.openid4vci.attestation.AttestationStatusResolver

import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeConfig
import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeService
import id.walt.openid4vci.GrantType
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationKeyReferenceResolver
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerifierConfig
import id.walt.openid4vci.clientauth.attestation.verifier.Crypto2ClientAttestationKeyReferenceResolver
import id.walt.openid4vci.clientauth.attestation.verifier.toClientAttestationConfig
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.trust.decision.TrustDecisionEvaluator
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ClientAuthenticationConfig(
    val supportedMethods: List<ClientAuthenticationMethodConfig> = emptyList(),
) {
    init {
        require(supportedMethods.filterIsInstance<ClientAuthenticationMethodConfig.ClientAttestation>().size <= 1) {
            "Only one client-attestation method configuration is supported"
        }
        require(supportedMethods.filterIsInstance<ClientAuthenticationMethodConfig.PreAuthAnonymous>().size <= 1) {
            "Only one preauth-anonymous method configuration is supported"
        }
    }

    fun clientAttestationMethod(): ClientAuthenticationMethodConfig.ClientAttestation? =
        supportedMethods.filterIsInstance<ClientAuthenticationMethodConfig.ClientAttestation>().singleOrNull()

    fun supportsPreAuthAnonymous(): Boolean =
        supportedMethods.any { it is ClientAuthenticationMethodConfig.PreAuthAnonymous }

    fun allowsAnonymousPreAuthorizedCodeTokenRequest(
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>>,
    ): Boolean =
        supportsPreAuthAnonymous() &&
                isAnonymousPreAuthorizedCodeTokenRequest(parameters, headers)

    suspend fun toClientAuthenticationServiceConfig(
        keyReferenceResolver: ClientAttestationKeyReferenceResolver? = null,
        crypto2KeyReferenceResolver: Crypto2ClientAttestationKeyReferenceResolver? = null,
        challengeService: AttestationChallengeService? = null,
        statusResolver: AttestationStatusResolver? = null,
        /** Required by the `x509-trust-registry` client attestation method; checked when an attestation is verified. */
        trustEvaluator: TrustDecisionEvaluator? = null,
    ): ClientAuthenticationServiceConfig = toClientAuthenticationServiceConfig(
        proofReplayRepository = null,
        keyReferenceResolver = keyReferenceResolver,
        crypto2KeyReferenceResolver = crypto2KeyReferenceResolver,
        challengeService = challengeService,
        statusResolver = statusResolver,
        trustEvaluator = trustEvaluator,
    )

    suspend fun toClientAuthenticationServiceConfig(
        keyReferenceResolver: ClientAttestationKeyReferenceResolver? = null,
        crypto2KeyReferenceResolver: Crypto2ClientAttestationKeyReferenceResolver? = null,
        challengeService: AttestationChallengeService? = null,
        statusResolver: AttestationStatusResolver? = null,
        /** Required by the `x509-trust-registry` client attestation method; checked when an attestation is verified. */
        trustEvaluator: TrustDecisionEvaluator? = null,
        proofReplayRepository: ProofReplayRepository?,
    ): ClientAuthenticationServiceConfig {
        val methodConfig = clientAttestationMethod()
        require((methodConfig?.challenge != null) == (challengeService != null)) {
            "Client attestation challenge configuration and service must both be present or both be absent"
        }
        if (methodConfig == null) return ClientAuthenticationServiceConfig()
        val attestationMethod = methodConfig.config
            .toClientAttestationConfig(keyReferenceResolver, crypto2KeyReferenceResolver, statusResolver, trustEvaluator)
            .toAuthenticationMethod(
                challengeService = challengeService,
                proofReplayRepository = proofReplayRepository,
            )

        return ClientAuthenticationServiceConfig(
            methods = listOf(attestationMethod),
        ).withDefaultMethodsByEndpoint(
            mapOf(
                ClientAuthenticationEndpoint.PUSHED_AUTHORIZATION to setOf(ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH),
                ClientAuthenticationEndpoint.TOKEN to setOf(ClientAuthenticationMethods.ATTEST_JWT_CLIENT_AUTH),
            )
        )
    }

    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    suspend fun toClientAuthenticationServiceConfig(
        keyReferenceResolver: ClientAttestationKeyReferenceResolver? = null,
    ): ClientAuthenticationServiceConfig = toClientAuthenticationServiceConfig(
        keyReferenceResolver = keyReferenceResolver,
        crypto2KeyReferenceResolver = null,
    )
}

@Serializable
sealed class ClientAuthenticationMethodConfig {
    @Serializable
    @SerialName("preauth-anonymous")
    data object PreAuthAnonymous : ClientAuthenticationMethodConfig()

    @Serializable
    @SerialName("client-attestation")
    data class ClientAttestation(
        val config: ClientAttestationVerifierConfig,
        val challenge: AttestationChallengeConfig? = null,
    ) : ClientAuthenticationMethodConfig()
}

fun isAnonymousPreAuthorizedCodeTokenRequest(
    parameters: Map<String, List<String>>,
    headers: Map<String, List<String>>,
): Boolean =
    parameters.singleNonBlankValue("grant_type") == GrantType.PreAuthorizedCode.value &&
            parameters.hasNoClientId() &&
            !ClientAuthenticationMethodDetector.hasClientAuthenticationInput(parameters, headers)

private fun Map<String, List<String>>.singleNonBlankValue(name: String): String? =
    this[name].orEmpty().singleOrNull { it.isNotBlank() }

private fun Map<String, List<String>>.hasNoClientId(): Boolean =
    this["client_id"].orEmpty().none { it.isNotBlank() }
