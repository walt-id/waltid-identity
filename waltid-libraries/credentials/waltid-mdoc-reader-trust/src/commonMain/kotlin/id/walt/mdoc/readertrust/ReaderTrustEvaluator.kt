package id.walt.mdoc.readertrust

/**
 * Trust policy that decides whether a reader with a verified authentication signature is trusted.
 *
 * Signature verification is not this interface's job: it runs only for statements whose signature has
 * already been verified with the leaf key of the reader-supplied chain. Everything that makes the
 * reader trusted belongs here instead — certification path validation against configured trust
 * anchors or lists, certificate profile checks, revocation and authorization. The reader's chain must
 * never become a trust anchor by itself.
 */
fun interface ReaderTrustEvaluator {
    /**
     * Evaluates one verified reader authentication statement.
     *
     * A request can carry several statements and be checked again before disclosure.
     * Bound any I/O, minimize exposed metadata and propagate cancellation. Return
     * [ReaderTrustState.VALID_BUT_UNTRUSTED] with a safe reason when trust cannot be established.
     * A direct caller must handle exceptions. No exception grants trust.
     */
    suspend fun evaluate(evidence: ReaderAuthenticationEvidence): ReaderTrustDecision
}
