package id.walt.wallet2.mobile.presentation

/**
 * Decoded transaction candidate in a preview. Show [PresentationReview.transactions] for confirmation.
 *
 * @constructor Preserve the decoded item and one or more nonblank credential query IDs to which it applies.
 */
public data class PresentationTransactionData(
    /** Transaction data type value. */
    val type: String,
    /** Human-readable label from the accepted mobile transaction data profile. */
    val displayName: String,
    /** Credential query identifiers to which this transaction data applies. */
    val credentialQueryIds: List<String>,
    /** Decoded JSON for inspection. Its spelling can differ from the original encoded proof input. */
    val rawJson: String,
    /** Decoded transaction data details encoded as JSON. */
    val detailsJson: String,
) {
    init {
        require(credentialQueryIds.isNotEmpty()) {
            "Transaction data must reference at least one credential query ID."
        }
        require(credentialQueryIds.all(String::isNotBlank)) {
            "Transaction data credential query IDs must not be blank."
        }
    }
}
