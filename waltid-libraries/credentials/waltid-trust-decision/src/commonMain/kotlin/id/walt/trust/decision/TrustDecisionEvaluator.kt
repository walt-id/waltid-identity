package id.walt.trust.decision

import id.walt.trust.model.TrustDecision
import id.walt.trust.model.TrustDecisionCode
import id.walt.trust.model.TrustedEntityType
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Instant

/** The question a trust decision answers. Adapters may hold different anchors per purpose. */
@Serializable
enum class TrustPurpose {
    /** Wallet: is the verifier that signed this authorization request trusted? */
    @SerialName("wallet_presentation_auth_request")
    WALLET_PRESENTATION_AUTH_REQUEST,

    /** Wallet: is this registration certificate issued by a trusted registrar? */
    @SerialName("wallet_relying_party_registration")
    WALLET_RELYING_PARTY_REGISTRATION,

    /** Wallet: is the issuer certificate of an offered or received credential trusted? */
    @SerialName("wallet_issuance_issuer_cert")
    WALLET_ISSUANCE_ISSUER_CERT,

    /** Issuer: is the signer of a wallet unit or client attestation trusted? */
    @SerialName("issuer_wua_signer")
    ISSUER_WUA_SIGNER,

    /** Verifier: is the issuer of a presented credential trusted? */
    @SerialName("verifier_credential_issuer")
    VERIFIER_CREDENTIAL_ISSUER,
}

/** What is being judged. */
sealed interface TrustSubject {

    /**
     * A certificate presented for a trust decision, followed by its issuers.
     *
     * @constructor Requires at least one entry. The evaluator parses the certificates and applies its own anchors.
     */
    data class CertificateChain(
        /** Leaf first. Encode each certificate as PEM or Base64 DER. */
        val pemOrDer: List<String>,
    ) : TrustSubject {
        init {
            require(pemOrDer.isNotEmpty()) { "Certificate chain must not be empty" }
        }
    }
}

/**
 * A purpose and subject together with the roles and time the caller wants the evaluator to check.
 *
 * @constructor Choose the expected roles and service from local policy. Never take them from an
 * offer, request object or credential supplied by the party being evaluated.
 */
data class TrustDecisionRequest(
    /** Operation that selects the relevant anchors or registry policy. */
    val purpose: TrustPurpose,
    /** Identity evidence to evaluate. Presentation of a chain alone grants no trust. */
    val subject: TrustSubject,
    /** Any one of these registry roles suffices. An empty set cannot satisfy [TrustRequirement.RegistryFresh]. */
    val expectedEntityTypes: Set<TrustedEntityType> = emptySet(),
    /** Optional service type to ask a registry to match. Static anchors carry no service roles. */
    val expectedServiceType: String? = null,
    /** Requested evaluation time. The static anchor evaluator checks validity against the current clock. */
    val at: Instant = Clock.System.now(),
)

/**
 * Port that decides whether a subject is trusted for a purpose.
 *
 * Contract for implementations:
 * - Answer [TrustDecisionCode.UNKNOWN] when a remote trust source is unreachable or answers with an
 *   error, and [TrustDecisionCode.PROCESSING_ERROR] when the subject cannot be processed. Other
 *   failures (a local store error, a missing permission) propagate.
 * - Rethrow `CancellationException`.
 * - Report only what the source established. Do not claim freshness or source acceptance the source
 *   cannot vouch for, so that [TrustRequirement.RegistryFresh] can tell registry decisions apart.
 *
 * Callers combine the result with a [TrustRequirement] through [check], which fails closed. A denial
 * from one evaluator must never fall through to another, more permissive one.
 */
fun interface TrustDecisionEvaluator {
    /**
     * Reports the evidence for this request. Apply the caller's [TrustRequirement] with [check]
     * before accepting it. An unavailable remote source yields [TrustDecisionCode.UNKNOWN].
     * Propagate cancellation and local infrastructure failures.
     */
    suspend fun evaluate(request: TrustDecisionRequest): TrustDecision
}
