package id.walt.wallet2.mobile.proximity

import kotlin.time.Instant

/** Current status of a credential at the explicit application status boundary. */
public enum class ProximityCredentialStatus {
    /**
     * The configured evaluator allows this credential. The default checks only the local MSO validity interval.
     */
    Valid,
    /** The evaluator reports revocation. Exclude the credential from sharing. */
    Revoked,
    /** The evaluator could not establish acceptable status for this credential. */
    Indeterminate,
}

/**
 * Metadata-only status input; raw credential values are not handed to network providers.
 *
 * @constructor Supply nonblank wallet ID and document type with the verified validity interval. Its end must be
 * at or after its start.
 */
public data class ProximityCredentialStatusInput(
    /** Stable wallet-local credential identifier. */
    public val credentialId: String,
    /** Credential mdoc document type. */
    public val docType: String,
    /** Display-safe issuer identifier when available. */
    public val issuer: String?,
    /** Start of the locally verified MSO validity interval. */
    public val validFrom: Instant,
    /** End of the locally verified MSO validity interval. */
    public val validUntil: Instant,
) {
    init {
        require(credentialId.isNotBlank() && docType.isNotBlank())
        require(validUntil >= validFrom)
    }
}

/** Explicit, optionally network-backed status boundary. The SDK itself performs no hidden lookup. */
public fun interface ProximityCredentialStatusEvaluator {
    /** Evaluates the current status of [credential] without receiving raw credential values. */
    public suspend fun evaluate(
        credential: ProximityCredentialStatusInput,
    ): ProximityCredentialStatus
}

/** Default status policy relies on the locally verified MSO validity interval only. */
public object UnconfiguredProximityCredentialStatusEvaluator :
    ProximityCredentialStatusEvaluator {
    /** Accepts the credential after the SDK has verified its local MSO validity interval. */
    override suspend fun evaluate(
        credential: ProximityCredentialStatusInput,
    ): ProximityCredentialStatus = ProximityCredentialStatus.Valid
}
