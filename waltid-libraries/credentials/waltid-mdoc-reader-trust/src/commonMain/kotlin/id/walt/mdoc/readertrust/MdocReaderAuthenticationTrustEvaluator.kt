package id.walt.mdoc.readertrust

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.profile.IsoMdocReaderAuthenticationX509CertificateProfile
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.certificate.x509.validation.validator.X509CertificateAuthorityKeyIdValidator
import id.walt.certificate.x509.validation.validator.X509CertificateSignatureValidator
import id.walt.mdoc.readertrust.MdocReaderAuthenticationCertificateUtil.mdocReaderAuthentication
import kotlinx.coroutines.CancellationException
import kotlin.time.Clock

/**
 * Checks the ISO reader certificate profile, validity and supplied chain order.
 * With independent anchors the evaluator also requires an acceptable path to one of them.
 * Without anchors it still reports profile errors but cannot establish trust. No revocation check runs.
 *
 * @constructor Use `clock` for certificate validity and `trustStore` for independent Reader CA anchors.
 */
open class MdocReaderAuthenticationTrustEvaluator(
    clock: Clock = Clock.System,
    private val trustStore: InMemoryTrustStore? = null,
) : ReaderTrustEvaluator {

    private val mdocReaderAuthenticationX509CertificateUtil = mdocReaderAuthentication(clock)

    /**
     * Evaluates the chain after request verification. Returns untrusted on missing evidence, parse failure or
     * any validation failure. Use [validateReaderCertificateChain] for typed path results. Cancellation
     * propagates.
     */
    override suspend fun evaluate(evidence: ReaderAuthenticationEvidence): ReaderTrustDecision {
        val chainDer = evidence.certificateChainDer
        if (chainDer.isEmpty()) return untrusted(NO_POLICY_REASON)
        val chain = try {
            chainDer.map { X509CertificateUtil.parseCertificateDerEncoded(it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Throwable) {
            return untrusted("$INVALID_CERTIFICATE_REASON: Failed to parse certificate: ${e.message}")
        }
        return when (val validation = validateReaderCertificateChain(chain)) {
            is MdocReaderAuthenticationCertificateValidationResult.InvalidCertificate -> untrusted(validation.reason)
            MdocReaderAuthenticationCertificateValidationResult.NoTrustAnchor -> untrusted(NO_POLICY_REASON)
            is MdocReaderAuthenticationCertificateValidationResult.UntrustedPath -> untrusted(validation.reason)
            MdocReaderAuthenticationCertificateValidationResult.Trusted -> ReaderTrustDecision(ReaderTrustState.TRUSTED)
        }
    }

    /**
     * Validates a parsed reader chain (leaf first) against `trustStore`, which defaults to the one this
     * evaluator was created with. Use a nonempty chain.
     * With no anchors, issuer-dependent failures are excluded and the result cannot be trusted.
     * No network or status check runs. Cancellation propagates.
     */
    suspend fun validateReaderCertificateChain(
        chain: List<X509Certificate>,
        trustStore: InMemoryTrustStore? = this.trustStore,
    ): MdocReaderAuthenticationCertificateValidationResult {
        require(chain.isNotEmpty()) { "Reader certificate chain is empty" }
        val anchors = trustStore?.takeUnless { it.isEmpty() }
        val result = try {
            mdocReaderAuthenticationX509CertificateUtil
                .validateCertificateChain(chain, anchors ?: InMemoryTrustStore())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Throwable) {
            return MdocReaderAuthenticationCertificateValidationResult.InvalidCertificate(
                "Reader authentication certificate chain could not be validated: ${e.message}"
            )
        }
        val errors = result.errorLog
        val profileErrors = errors.filter { it.validatorId !in ISSUER_DEPENDENT_VALIDATOR_IDS }
        return when {
            profileErrors.isNotEmpty() -> MdocReaderAuthenticationCertificateValidationResult.InvalidCertificate(
                "$INVALID_CERTIFICATE_REASON: ${profileErrors.joinToString { it.message }}"
            )

            anchors == null -> MdocReaderAuthenticationCertificateValidationResult.NoTrustAnchor
            result.valid -> MdocReaderAuthenticationCertificateValidationResult.Trusted
            else -> MdocReaderAuthenticationCertificateValidationResult.UntrustedPath(
                "Reader authentication certificate chain does not validate against a configured trust anchor: " +
                        errors.joinToString { it.message }
            )
        }
    }

    private fun untrusted(reason: String) = ReaderTrustDecision(
        state = ReaderTrustState.VALID_BUT_UNTRUSTED,
        reason = reason,
    )

    /** Default instance evaluating certificate validity against [Clock.System]. */
    companion object Default : MdocReaderAuthenticationTrustEvaluator() {
        private const val INVALID_CERTIFICATE_REASON = "Reader authentication certificate is not valid"
        private const val NO_POLICY_REASON =
            "Reader authentication is cryptographically valid, but no reader trust policy is configured"

        // Findings about the issuer side of the path; without a trust anchor they cannot be evaluated, with one
        // they mean the reader does not chain to it rather than that its certificate is malformed.
        private val ISSUER_DEPENDENT_VALIDATOR_IDS = setOf(
            X509CertificateSignatureValidator.ID,
            X509CertificateAuthorityKeyIdValidator.ID,
            "${IsoMdocReaderAuthenticationX509CertificateProfile.ID}.chain-length",
        )
    }
}
