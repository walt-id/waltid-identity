package id.walt.certificate.x509.validation

import kotlin.time.Instant

/**
 * Outcome of the configured certificate checks. Review warnings and ensure the configured checks cover the
 * intended use.
 *
 * @constructor Records the supplied verdict and diagnostics. Construction does not recompute the verdict
 *   from the log.
 */
data class ValidationResult(
    /**
     * The chain validator sets this when no configured check logged an error. An empty validator set can
     * also produce true.
     */
    val valid: Boolean,
    /** Entries in evaluation order. Subject names and failure details can identify participants. */
    val log: List<ValidationLogEntry>
) {

    /** True if the log contains a warning, including on a successful result. */
    val hasWarnings get() = log.any { it.severity == Severity.WARNING }

    /** True if the log contains an error, computed independently of the supplied verdict. */
    val hasErrors get() = log.any { it.severity == Severity.ERROR }

    /** Only the error entries, preserving their order. Empty when no errors were logged. */
    val errorLog: List<ValidationLogEntry> get() = log.filter { it.severity == Severity.ERROR }

    /**
     * One observation during chain validation.
     *
     * @constructor Keep the time, check identifier and subject with the diagnostic so callers can locate
     *   the failing check.
     */
    data class ValidationLogEntry(
        /** Time the observation was recorded. The validity check may use a separate evaluation clock. */
        val timestamp: Instant,
        /** How the observation affects the chain verdict. */
        val severity: Severity,
        /** Name of the check, optionally followed by a dot and a subcheck identifier. */
        val validatorId: String,
        /** Distinguished name of the certificate being checked. This name can match several certificates. */
        val subjectDn: String,
        /** Human-readable diagnostic. Avoid parsing it for policy decisions or logging it without redaction. */
        val message: String
    )

    /** Effect of a log entry on the chain validator’s result. */
    enum class Severity {
        /** Progress or context that leaves the verdict unchanged. */
        INFO,
        /** A condition worth reviewing that does not invalidate the chain by itself. */
        WARNING,
        /** A failed check that makes the chain result invalid. */
        ERROR
    }
}