package id.walt.mdoc.readertrust

/**
 * Trust outcome for one mdoc reader authentication statement (ISO/IEC 18013-5 `ReaderAuth`).
 *
 * Verify the COSE signature first. [ReaderTrustEvaluator] then applies the configured trust policy.
 * That policy decides which paths, constraints and status checks are required. The shared
 * [MdocReaderAuthenticationTrustEvaluator] does no revocation lookup.
 *
 * Reject malformed signatures, failed verification and revocation independently of consent.
 * Only identify a trusted reader within the authenticated scope. A whole-request signature can
 * cover multiple documents. Keep distinct signers separate even when their names match.
 * Apply the deployment's coverage policy before seeking approval for the exact disclosure.
 */
enum class ReaderTrustState {
    /**
     * No trust evaluation ran: the request carried no reader authentication, or the statement was
     * malformed or its signature did not verify.
     *
     * Produced by the caller, never by a [ReaderTrustEvaluator], which is only called for statements
     * whose signature has already been verified. Nothing is known about the reader.
     */
    NOT_EVALUATED,

    /**
     * The signature verifies, but no configured trust source vouches for the reader.
     *
     * Covers every case that does not establish trust: no trust policy configured, a reader
     * certificate that violates the ISO/IEC 18013-5 profile or is outside its validity period, a
     * chain that does not reach a configured anchor or RICAL authority, unmet RICAL constraints, an
     * unavailable or invalid trust source, a policy that records evidence without establishing
     * trust, and an evaluator that failed or threw. [ReaderTrustDecision.reason] can explain why.
     *
     * The reader must be treated as anonymous; any [ReaderTrustDecision.displayName] is evidence
     * only and must not be presented as a verified identity.
     */
    VALID_BUT_UNTRUSTED,

    /**
     * A configured trust source reports the reader authentication certificate, or a certificate in
     * its validated path, as revoked.
     *
     * The request must not be answered, regardless of user consent or other statements in the same
     * request.
     */
    REVOKED,

    /**
     * A configured trust source vouches for the reader: its certificate conforms to the ISO/IEC
     * 18013-5 reader authentication profile and its path validates against a trust anchor or RICAL
     * authority the holder configured, with any constraints satisfied.
     *
     * Only this state identifies the reader; [ReaderTrustDecision.displayName], when present, may be
     * shown as the reader's name. It never authorizes disclosure by itself: the holder still decides
     * what to share.
     */
    TRUSTED,
}
