package id.walt.wallet2.mobile.proximity

import kotlin.uuid.Uuid

/**
 * Credential and disclosure choice for exactly one reviewed document request.
 *
 * @constructor Use a nonnegative request index, its selected wallet credential ID and at least one approved
 * element from that review.
 */
public data class ProximityDocumentSubmission(
    /**
     * Zero-based index of the document request in the current review. Preserve it when document types repeat.
     */
    public val requestIndex: Int,
    /** Reviewed credential selected for the response. */
    public val credentialId: String,
    /** Non-empty subset of reviewed elements approved for disclosure. */
    public val disclosedElements: Set<ProximityElementReference>,
) {
    init {
        require(requestIndex >= 0 && credentialId.isNotBlank())
        require(disclosedElements.isNotEmpty()) { "A document submission must disclose at least one reviewed element" }
    }
}

/**
 * Complete holder choice for the current review; it is rebound and revalidated before response generation.
 *
 * @constructor Supply at least one document choice, with distinct request indices. By default the session ends
 * after this response.
 */
public data class ProximitySubmission(
    /** One credential and disclosure choice per answered document request. */
    public val documents: List<ProximityDocumentSubmission>,
    /** Whether to remain connected for another request after a successful response. */
    public val continueAfterResponse: Boolean = false,
) {
    init {
        require(documents.isNotEmpty())
        require(documents.distinctBy { it.requestIndex }.size == documents.size)
    }
}

/**
 * Opaque identity issued by the wallet for one consent review.
 *
 * @constructor Use the UUID from the current session review. Parsing a UUID cannot restore an expired or
 * consumed review.
 */
public data class ProximityReviewId(
    /**
     * UUID of one wallet-issued review. Return it unchanged when approving or declining that review in the same
     * session.
     */
    public val value: String,
) {
    init { Uuid.parse(value) }
}
