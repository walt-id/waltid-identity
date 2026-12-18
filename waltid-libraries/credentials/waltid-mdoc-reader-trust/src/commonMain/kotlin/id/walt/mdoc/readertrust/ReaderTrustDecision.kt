package id.walt.mdoc.readertrust

/**
 * Policy result for one verified statement. Use it only for the corresponding scope and request.
 *
 * @constructor Report only the checks performed by your policy. Keep the explanation safe and omit the
 * reader name if identity is unknown.
 */
data class ReaderTrustDecision(
    /** Trust outcome for a reader whose authentication signature has already been verified. */
    val state: ReaderTrustState,
    /** Optional diagnostic. Sanitize provider and certificate errors before display or logging. */
    val reason: String? = null,
    /**
     * Optional name for the signing reader. Never substitute the issuing authority's name.
     * Treat a supplied name as identity only when the corresponding decision is trusted.
     */
    val displayName: String? = null,
)
