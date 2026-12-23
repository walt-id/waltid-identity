package id.walt.openid4vci.attestation

import id.walt.errors.ClientRequestException
import id.walt.openid4vci.errors.ensureClientInput
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.jose.Jwk
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.errors.CredentialErrorCodes
import id.walt.openid4vci.clientauth.attestation.verifier.leafKeyRuntime
import id.walt.openid4vci.proofs.attestation.leafFirstX5cChain
import id.walt.openid4vci.proofs.attestation.restoreAttestedKey
import id.walt.openid4vci.requests.credential.AcceptedCredentialRequest
import id.walt.statuslist.token.IetfStatusListToken
import id.walt.trust.decision.TrustCheck
import id.walt.trust.decision.TrustDecisionEvaluator
import id.walt.trust.decision.TrustDecisionRequest
import id.walt.trust.decision.TrustPurpose
import id.walt.trust.decision.TrustRequirement
import id.walt.trust.decision.TrustSubject
import id.walt.trust.decision.check
import id.walt.trust.model.AuthenticityState
import id.walt.trust.model.TrustDecisionCode
import id.walt.trust.model.TrustedEntityType
import io.ktor.http.Url
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant

// Match the attestation verifiers' allowance for provider clocks ahead of the issuer.
private const val STATUS_LIST_CLOCK_SKEW_SECONDS = 60L

// ETSI TS 119 602 V1.1.1, Annex E, Table E.3.
internal const val WALLET_REVOCATION_SERVICE = "http://uri.etsi.org/19602/SvcType/WalletSolution/Revocation"

/** Status requirements are independent of the requirement to present an attestation. */
@Serializable
data class AttestationStatusPolicy(
    val requireStatusReference: Boolean = false,
    /** Optional extra age bound from signed iat; signed validity checks apply with either setting. */
    val maximumListAgeSeconds: Long? = null,
    /**
     * Also accept a status list signed by a certificate which the trust registry lists for the revocation service of
     * the wallet provider that signed the attestation. Requires `x509-trust-registry` verification. When false, only
     * the key that signed the attestation may sign its status list.
     */
    val acceptProviderRevocationSigner: Boolean = false,
) {
    init {
        require(maximumListAgeSeconds == null || maximumListAgeSeconds > 0) {
            "maximumListAgeSeconds must be positive when configured"
        }
    }
}

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class AttestationStatusReference(val uri: String, val index: Int)

/**
 * Private, verified evidence with the policy captured at verification.
 * A null reference records a known optional omission, not missing evidence.
 */
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class VerifiedAttestationStatus(
    val capturedAt: Long,
    val policy: AttestationStatusPolicy,
    val reference: AttestationStatusReference? = null,
    val attesterIssuer: String? = null,
    val attesterPublicJwk: JsonObject? = null,
    /** The registry entry of the attester, kept only when the policy accepts its provider's revocation signer. */
    val attesterTrust: AttestationTrustMatch? = null,
)

/** Returns the signed JWT, never a previously computed VALID decision. */
fun interface AttestationStatusResolver {
    suspend fun resolve(uri: String): String
}

enum class AttestationStatusOutcome { VALID, INVALID, SUSPENDED, UNVERIFIABLE, MISSING_EVIDENCE }

data class AttestationStatusResult(val outcome: AttestationStatusOutcome) {
    val permanentlyDenied: Boolean
        get() = outcome == AttestationStatusOutcome.INVALID || outcome == AttestationStatusOutcome.MISSING_EVIDENCE

    fun error(): CredentialError? = when (outcome) {
        AttestationStatusOutcome.VALID -> null
        AttestationStatusOutcome.INVALID -> CredentialError(CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, "Accepted attestation has been revoked")
        AttestationStatusOutcome.MISSING_EVIDENCE -> CredentialError(CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, "Required attestation status evidence is missing")
        AttestationStatusOutcome.SUSPENDED -> CredentialError(CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, "Attestation is suspended", retryAfterSeconds = 1)
        AttestationStatusOutcome.UNVERIFIABLE -> CredentialError(CredentialErrorCodes.CREDENTIAL_REQUEST_DENIED, "Attestation status could not be verified", retryAfterSeconds = 1)
    }
}

/** Only call with payload and signer returned by successful attestation verification. */
internal fun captureAttestationStatus(
    payload: JsonObject,
    signer: JsonObject?,
    policy: AttestationStatusPolicy,
    now: Instant,
    trust: AttestationTrustMatch? = null,
): VerifiedAttestationStatus {
    val reference = payload["status"]?.let { status ->
        val objectValue = status as? JsonObject ?: throw ClientRequestException("Attestation status must be an object")
        val list = objectValue["status_list"] as? JsonObject ?: throw ClientRequestException("Unsupported attestation status mechanism")
        val index = (list["idx"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            ?.takeIf { it >= 0 } ?: throw ClientRequestException("Attestation status idx must be a non-negative integer")
        val uri = (list["uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotBlank() } ?: throw ClientRequestException("Attestation status uri must be a string")
        parseAttestationStatusListUrl(uri)
        AttestationStatusReference(uri, index)
    }
    ensureClientInput(!policy.requireStatusReference || reference != null) { "Attestation status reference is required" }
    require(signer == null || !Jwk.containsPrivateMaterial(signer)) { "Attester context must contain only public material" }
    return VerifiedAttestationStatus(
        capturedAt = now.epochSeconds, policy = policy, reference = reference,
        attesterIssuer = (payload["iss"] as? JsonPrimitive)?.takeIf { it.isString }?.content,
        attesterPublicJwk = signer,
        attesterTrust = trust?.takeIf { policy.acceptProviderRevocationSigner },
    )
}

internal fun parseAttestationStatusListUrl(uri: String): Url {
    // Ktor supplies a localhost origin for relative references. Check the signed raw value first.
    val schemeEnd = uri.indexOf("://")
    ensureClientInput(schemeEnd > 0 && uri.substring(0, schemeEnd).lowercase() in setOf("http", "https")) {
        "Attestation status requires an absolute HTTP(S) URI"
    }
    val authority = uri.substring(schemeEnd + 3).takeWhile { it != '/' && it != '?' && it != '#' }
    ensureClientInput(authority.isNotBlank() && uri.none { it.isWhitespace() || it == '\\' || it == '#' }) {
        "Attestation status requires an authority and no whitespace, backslashes or fragment"
    }
    return Url(uri).also { url ->
        ensureClientInput(url.protocol.name in setOf("http", "https") && url.host.isNotBlank()) {
            "Attestation status requires an absolute HTTP(S) URI"
        }
    }
}

/** One invocation is one checkpoint. Lists are fetched afresh and deduplicated only within it. */
class AttestationStatusValidator(
    private val resolver: AttestationStatusResolver?,
    private val now: () -> Instant = { Clock.System.now() },
    /** Asked only for evidence whose policy accepts the provider's revocation signer. */
    private val trustEvaluator: TrustDecisionEvaluator? = null,
) {
    private val logger = KotlinLogging.logger {}

    suspend fun validate(
        evidence: List<VerifiedAttestationStatus>,
    ): AttestationStatusResult {
        val lists = mutableMapOf<String, Result<ResolvedList>>()
        val revocationSigners = mutableMapOf<Pair<String, Boolean>, Result<AttestationTrustMatch>>()
        val validityChecks = mutableListOf<ListValidity>()
        val logged = mutableSetOf<Pair<String, AttestationStatusFailureReason>>()
        fun logFailure(uri: String, reason: AttestationStatusFailureReason) {
            if (logged.add(uri to reason)) {
                // Exception messages, JWTs and complete URLs may contain sensitive evidence.
                logger.warn { "Attestation status validation failed reason=$reason host=${statusListHost(uri)}" }
            }
        }
        var outcome = AttestationStatusOutcome.VALID
        for (accepted in evidence) {
            val next = if (accepted.reference == null) {
                if (accepted.policy.requireStatusReference) AttestationStatusOutcome.MISSING_EVIDENCE else AttestationStatusOutcome.VALID
            } else {
                val uri = accepted.reference.uri
                try {
                    if (accepted.attesterPublicJwk == null) {
                        throw AttestationStatusValidationException(AttestationStatusFailureReason.SIGNER)
                    }
                    val jwt = lists.getOrPut(uri) {
                        try {
                            Result.success(attestationStatusCheck(AttestationStatusFailureReason.LOOKUP) {
                                parseAttestationStatusListUrl(uri)
                                val jwt = requireNotNull(resolver) { "Attestation status resolver is not configured" }.resolve(uri)
                                ResolvedList(jwt, now())
                            })
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (cause: AttestationStatusValidationException) { Result.failure(cause) }
                    }
                    validateList(jwt.getOrThrow(), accepted, revocationSigners).also { validityChecks += it.validity }.outcome
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (cause: AttestationStatusValidationException) {
                    logFailure(uri, cause.reason)
                    AttestationStatusOutcome.UNVERIFIABLE
                }
            }
            // A confirmed revocation wins even when another list is temporarily unavailable.
            if (priority(next) > priority(outcome)) outcome = next
        }
        // Earlier lists may have expired while later lookups or signature checks were suspended.
        val checkedAt = now()
        val expired = validityChecks.filter { !it.isValidAt(checkedAt) }
        expired.forEach { logFailure(it.uri, AttestationStatusFailureReason.FRESHNESS) }
        if (expired.isNotEmpty() && priority(AttestationStatusOutcome.UNVERIFIABLE) > priority(outcome)) {
            outcome = AttestationStatusOutcome.UNVERIFIABLE
        }
        return AttestationStatusResult(outcome)
    }

    private data class ResolvedList(val jwt: String, val resolvedAt: Instant)
    private data class ValidatedList(val outcome: AttestationStatusOutcome, val validity: ListValidity)
    private data class ListValidity(
        val uri: String,
        val claims: IetfStatusListToken.Validity,
        val resolvedAt: Instant,
        val maximumAgeSeconds: Long?,
    ) {
        fun isValidAt(current: Instant): Boolean = claims.isValidAt(
            current, resolvedAt, maximumAgeSeconds, clockSkewSeconds = STATUS_LIST_CLOCK_SKEW_SECONDS,
        )
    }

    private suspend fun validateList(
        resolved: ResolvedList,
        evidence: VerifiedAttestationStatus,
        revocationSigners: MutableMap<Pair<String, Boolean>, Result<AttestationTrustMatch>>,
    ): ValidatedList {
        val jwt = resolved.jwt
        val decoded = attestationStatusCheck(AttestationStatusFailureReason.FORMAT) {
            require(jwt.length <= 2 * 1024 * 1024) { "Status-list JWT is too large" }
            CompactJws.decodeUnverified(jwt)
        }
        val signer = attestationStatusCheck(AttestationStatusFailureReason.SIGNER) {
            restoreAttestedKey(requireNotNull(evidence.attesterPublicJwk) { "Verified attester signer context is unavailable" })
        }
        val algorithm = attestationStatusCheck(AttestationStatusFailureReason.FORMAT) {
            JwsAlgorithm.parse(requireNotNull(decoded.protectedHeader["alg"]?.jsonPrimitive?.content))
        }
        // Status-response jwk/kid/x5c never authorize a different key by themselves. Only the trust registry can,
        // and only when the accepted policy allows it.
        try {
            attestationStatusCheck(AttestationStatusFailureReason.SIGNATURE) { CompactJws.verify(jwt, signer, algorithm) }
        } catch (notSignedByAttester: AttestationStatusValidationException) {
            if (!evidence.policy.acceptProviderRevocationSigner || "x5c" !in decoded.protectedHeader) throw notSignedByAttester
            requireProviderRevocationSigner(jwt, decoded.protectedHeader, algorithm, evidence.attesterTrust, revocationSigners)
        }
        val reference = requireNotNull(evidence.reference)
        val list = attestationStatusCheck(AttestationStatusFailureReason.FORMAT) {
            val payload = Json.parseToJsonElement(decoded.payload.decodeToString()).jsonObject
            IetfStatusListToken.fromJwt(decoded.protectedHeader, payload, reference.uri)
        }
        val validity = ListValidity(reference.uri, list.validity, resolved.resolvedAt, evidence.policy.maximumListAgeSeconds)
        if (!validity.isValidAt(now())) throw AttestationStatusValidationException(AttestationStatusFailureReason.FRESHNESS)
        val outcome = attestationStatusCheck(AttestationStatusFailureReason.FORMAT) {
            when (list.readStatus(reference.index)) {
                0u -> AttestationStatusOutcome.VALID
                1u -> AttestationStatusOutcome.INVALID
                2u -> AttestationStatusOutcome.SUSPENDED
                else -> throw AttestationStatusValidationException(AttestationStatusFailureReason.FORMAT)
            }
        }
        return ValidatedList(outcome, validity)
    }

    /**
     * Accepts [jwt] only when the registry lists its signer for the revocation service of the provider in [attester].
     * A revocation certificate of another provider is not enough, or providers could revoke each other's wallets.
     */
    private suspend fun requireProviderRevocationSigner(
        jwt: String,
        header: JsonObject,
        algorithm: JwsAlgorithm,
        attester: AttestationTrustMatch?,
        decisions: MutableMap<Pair<String, Boolean>, Result<AttestationTrustMatch>>,
    ) {
        if (attester?.providerEntry == null || attester.sourceId == null || attester.entityId == null) {
            throw AttestationStatusValidationException(AttestationStatusFailureReason.SIGNER)
        }
        // The revocation signer needs a list at least as well authenticated as the one that admitted the attester.
        val requireAuthenticated = attester.sourceAuthenticity == AuthenticityState.AUTHENTICATED.name
        val signer = decisions.getOrPut(jwt to requireAuthenticated) {
            try {
                Result.success(resolveRevocationSigner(jwt, header, algorithm, requireAuthenticated))
            } catch (cause: AttestationStatusValidationException) { Result.failure(cause) }
        }.getOrThrow()
        if (signer.sourceId != attester.sourceId || signer.entityId != attester.entityId) {
            throw AttestationStatusValidationException(AttestationStatusFailureReason.SIGNER)
        }
    }

    private suspend fun resolveRevocationSigner(
        jwt: String,
        header: JsonObject,
        algorithm: JwsAlgorithm,
        requireAuthenticated: Boolean,
    ): AttestationTrustMatch {
        val chain = attestationStatusCheck(AttestationStatusFailureReason.SIGNER) { leafFirstX5cChain(header) }
        // Before the registry is asked, so a forged list never reaches it.
        attestationStatusCheck(AttestationStatusFailureReason.SIGNATURE) {
            CompactJws.verify(jwt, chain.first().restoreSubjectPublicKey(leafKeyRuntime), algorithm)
        }
        val request = TrustDecisionRequest(
            purpose = TrustPurpose.ISSUER_WUA_SIGNER,
            subject = TrustSubject.CertificateChain(chain.map { Base64.encode(it.encodedDer.toByteArray()) }),
            expectedEntityTypes = setOf(TrustedEntityType.WALLET_PROVIDER),
            expectedServiceType = WALLET_REVOCATION_SERVICE,
            at = now(),
        )
        val check = attestationStatusCheck(AttestationStatusFailureReason.LOOKUP) {
            trustEvaluator.check(request, TrustRequirement.RegistryFresh(requireAuthenticated))
        }
        val decision = when (check) {
            is TrustCheck.Accepted -> check.decision
            is TrustCheck.Rejected -> throw AttestationStatusValidationException(
                if (check.decision?.decision == TrustDecisionCode.UNKNOWN) AttestationStatusFailureReason.LOOKUP
                else AttestationStatusFailureReason.SIGNER,
            )
            TrustCheck.Skipped -> throw AttestationStatusValidationException(AttestationStatusFailureReason.SIGNER)
        }
        // A resolver may ignore the requested service type, so check the one it matched.
        return AttestationTrustMatch.from(decision)
            .takeIf { it.providerEntry != null && decision.matchedService?.serviceType == WALLET_REVOCATION_SERVICE }
            ?: throw AttestationStatusValidationException(AttestationStatusFailureReason.SIGNER)
    }

    private fun statusListHost(uri: String): String = try {
        parseAttestationStatusListUrl(uri).host.takeIf { host ->
            host.length <= 255 && host.all { it.isLetterOrDigit() || it in ".:-[]" }
        } ?: "unavailable"
    } catch (_: IllegalArgumentException) {
        "unavailable"
    }

    private fun priority(outcome: AttestationStatusOutcome): Int = when (outcome) {
        AttestationStatusOutcome.VALID -> 0
        AttestationStatusOutcome.SUSPENDED -> 1
        AttestationStatusOutcome.UNVERIFIABLE -> 2
        AttestationStatusOutcome.MISSING_EVIDENCE -> 3
        AttestationStatusOutcome.INVALID -> 4
    }
}

internal fun AcceptedCredentialRequest.statusEvidence(): List<VerifiedAttestationStatus> = buildList {
    clientAttestation?.let { add(requireNotNull(it.status) { "Verified client attestation is missing captured status evidence" }) }
    proofs.orEmpty().forEach { proof ->
        proof.keyAttestation?.let { add(requireNotNull(it.status) { "Verified key attestation is missing captured status evidence" }) }
    }
}
