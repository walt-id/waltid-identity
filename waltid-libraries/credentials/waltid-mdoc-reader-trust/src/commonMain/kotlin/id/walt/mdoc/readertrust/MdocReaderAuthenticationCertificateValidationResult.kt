package id.walt.mdoc.readertrust

/** Outcome of [MdocReaderAuthenticationTrustEvaluator.validateReaderCertificateChain]. */
sealed interface MdocReaderAuthenticationCertificateValidationResult {
    /**
     * The reader certificate violates the ISO/IEC 18013-5 profile or validity, or could not be validated.
     *
     * @constructor Supply a diagnostic describing the certificate or validation failure.
     */
    data class InvalidCertificate(
        /** Diagnostic from certificate validation. Avoid displaying or logging unfiltered input. */
        val reason: String,
    ) : MdocReaderAuthenticationCertificateValidationResult

    /** The reader certificate conforms, but no trust anchor was available to validate its path against. */
    data object NoTrustAnchor : MdocReaderAuthenticationCertificateValidationResult

    /**
     * The reader certificate conforms, but its chain does not validate against any of the trust anchors.
     *
     * @constructor Explain why the supplied path failed to reach an accepted anchor.
     */
    data class UntrustedPath(
        /** Diagnostic from certificate validation. Avoid displaying or logging unfiltered input. */
        val reason: String,
    ) : MdocReaderAuthenticationCertificateValidationResult

    /** The reader chain validates against one of the trust anchors. */
    data object Trusted : MdocReaderAuthenticationCertificateValidationResult
}
