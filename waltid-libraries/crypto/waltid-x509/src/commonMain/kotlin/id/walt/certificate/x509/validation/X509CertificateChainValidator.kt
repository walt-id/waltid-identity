package id.walt.certificate.x509.validation

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateTrustStore
import id.walt.certificate.x509.validation.validator.X509CertificateSignatureValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidator
import id.walt.crypto2.CryptoRuntime

/**
 * Runs the selected checks for one certificate path. The result covers only those checks.
 *
 * @constructor Supply all required validators, including signature and validity checks, and the initial
 *   trust anchors.
 */
class X509CertificateChainValidator(
    /** Checks in execution order for each certificate. An empty collection performs no trust checks. */
    val validators: Collection<X509CertificateValidator>,
    /** Initial anchors used when the caller supplies no per-call replacement. */
    val trustStore: X509CertificateTrustStore
) {

    /**
     * Orders a single chain root first, then runs each applicable check on each certificate.
     * An error in the log makes the verdict invalid. An empty or ambiguous chain can throw
     * before a verdict is available. Exceptions from validators propagate.
     *
     * @param trustOverride if given, used *instead of* [trustStore] for this call - not merged with it.
     *   A caller passing its own curated anchors here gets exactly that trust boundary, with no
     *   implicit fallback to this validator's configured [trustStore] (e.g. the platform's system CA
     *   store on JVM/Android). To trust both, compose them explicitly before calling, e.g.
     *   `CompositeTrustStore(listOf(myAnchors, trustStore))`.
     */
    suspend fun validate(
        cryptoRuntime: CryptoRuntime,
        certificateChain: Collection<X509Certificate>,
        trustOverride: X509CertificateTrustStore? = null
    ): ValidationResult = validateWithLeafIssuer(cryptoRuntime, certificateChain, trustOverride) {}

    /** Supplies the cryptographically verified direct leaf issuer after successful chain validation. */
    suspend fun validateWithLeafIssuer(
        cryptoRuntime: CryptoRuntime,
        certificateChain: Collection<X509Certificate>,
        trustOverride: X509CertificateTrustStore?,
        onVerifiedLeafIssuer: (X509Certificate) -> Unit,
    ): ValidationResult {
        val trustStoreToUse = trustOverride ?: trustStore
        val chain = X509CertificateChain.of(certificateChain)
        // Lets validators select the issuer by key when several trusted CAs share a subject DN.
        val issuerSignatureValidator = validators
            .filterIsInstance<X509CertificateSignatureValidator>()
            .firstOrNull()
            ?.signatureValidator
        val context = ValidationContext(cryptoRuntime, chain.size, trustStoreToUse, issuerSignatureValidator)
        for (i in 0..<chain.size) {
            validators.forEach { validator ->
                val chainEntry = chain.getEntry(i)
                context.setCurrent(
                    validator.id,
                    i,
                    chainEntry.indicesInProvidedChain,
                    chainEntry.entry.data.subjectDn
                )
                if (validator.accepts(context, chainEntry.entry)) {
                    validator.validate(context, chainEntry.entry)
                    context.addLogEntry(ValidationResult.Severity.INFO, "DONE")
                }
            }
        }
        if (context.valid) context.verifiedLeafIssuer?.let(onVerifiedLeafIssuer)
        return ValidationResult(
            context.valid,
            context.log
        )
    }
}