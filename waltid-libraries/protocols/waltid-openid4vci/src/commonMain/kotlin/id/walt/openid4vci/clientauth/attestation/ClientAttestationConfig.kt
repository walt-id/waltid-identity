package id.walt.openid4vci.clientauth.attestation

import id.walt.openid4vci.attestation.AttestationStatusPolicy
import id.walt.openid4vci.attestation.AttestationStatusResolver

import id.walt.openid4vci.clientauth.attestation.challenge.AttestationChallengeService
import id.walt.crypto.keys.Key
import id.walt.openid4vci.clientauth.attestation.verifier.ClientAttestationVerifier
import id.walt.openid4vci.clientauth.attestation.verifier.KeyBasedClientAttestationVerifier
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.trust.decision.TrustDecisionEvaluator
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.time.Instant

class ClientAttestationConfig(
    private val attestationVerifier: ClientAttestationVerifier,
    private val proofReplayRepository: ProofReplayRepository,
    private val acceptedAttestationSigningAlgorithms: Set<String> =
        ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
    private val acceptedPopSigningAlgorithms: Set<String> =
        ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
    private val clock: () -> Instant = { Clock.System.now() },
    private val clockSkewSeconds: Long = 60,
    private val popMaxAgeSeconds: Long = 300,
    private val statusPolicy: AttestationStatusPolicy = AttestationStatusPolicy(),
    private val statusResolver: AttestationStatusResolver? = null,
    private val statusTrustEvaluator: TrustDecisionEvaluator? = null,
) {
    constructor(
        trustedAttesterKeys: suspend (
            header: JsonObject,
            payload: JsonObject,
        ) -> List<Key>,
        proofReplayRepository: ProofReplayRepository,
        acceptedAttestationSigningAlgorithms: Set<String> =
            ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
        acceptedPopSigningAlgorithms: Set<String> =
            ClientAttestationSigningAlgorithms.SUPPORTED_JWS_ALGORITHMS,
        clock: () -> Instant = { Clock.System.now() },
        clockSkewSeconds: Long = 60,
        popMaxAgeSeconds: Long = 300,
    ) : this(
        attestationVerifier = KeyBasedClientAttestationVerifier(trustedAttesterKeys),
        proofReplayRepository = proofReplayRepository,
        acceptedAttestationSigningAlgorithms = acceptedAttestationSigningAlgorithms,
        acceptedPopSigningAlgorithms = acceptedPopSigningAlgorithms,
        clock = clock,
        clockSkewSeconds = clockSkewSeconds,
        popMaxAgeSeconds = popMaxAgeSeconds,
    )

    fun toAuthenticationMethod(
        challengeService: AttestationChallengeService? = null,
    ): AttestationBasedClientAuthenticationMethod =
        AttestationBasedClientAuthenticationMethod(
            attestationVerifier = attestationVerifier,
            proofReplayRepository = proofReplayRepository,
            acceptedAttestationSigningAlgorithms = acceptedAttestationSigningAlgorithms,
            acceptedPopSigningAlgorithms = acceptedPopSigningAlgorithms,
            clock = clock,
            clockSkewSeconds = clockSkewSeconds,
            popMaxAgeSeconds = popMaxAgeSeconds,
            challengeService = challengeService,
            statusPolicy = statusPolicy,
            statusResolver = statusResolver,
            statusTrustEvaluator = statusTrustEvaluator,
        )
}
