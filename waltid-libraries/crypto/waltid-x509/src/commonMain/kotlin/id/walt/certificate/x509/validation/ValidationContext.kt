package id.walt.certificate.x509.validation

import id.walt.certificate.x509.SignatureValidator
import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateTrustStore
import id.walt.certificate.x509.truststore.CompositeTrustStore
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto2.CryptoRuntime
import kotlinx.io.bytestring.ByteString
import kotlin.time.Clock

/**
 * Mutable state shared by the checks for one certificate chain. Create a fresh context for each validation.
 *
 * @constructor Supply the ordered chain length and initial trust store. An optional signature verifier
 *   helps distinguish issuers that share a name.
 */
class ValidationContext(
    /** Runtime available to the validators for this chain. */
    val cryptoRuntime: CryptoRuntime,
    /** Number of certificates in the ordered chain after duplicates are combined. */
    val chainLength: Int,
    trustStore: X509CertificateTrustStore,
    issuerSignatureValidator: SignatureValidator? = null
) : X509CertificateTrustStore {

    private val internalLog = mutableListOf<ValidationResult.ValidationLogEntry>()
    private val internalChainTrust = InMemoryTrustStore()
    private val internalTrustStore = CompositeTrustStore(
        listOf(
            trustStore,
            internalChainTrust
        )
    )

    private val issuerSelector = IssuerSelector(cryptoRuntime, issuerSignatureValidator)
    private val issuerSelections = mutableMapOf<ByteString, IssuerSelection>()

    internal var verifiedLeafIssuer: X509Certificate? = null

    private val variableMap = mutableMapOf<String, Any>()

    /**
     * Stores a value under the given key and the current validity state. Other validators in that state can
     * read or replace it.
     */
    fun setVariable(key: String, value: Any) {
        variableMap["${valid}:${key}"] = value
    }

    /**
     * Looks up a value in the current validity state. Missing keys return null. Use the same type as the
     * writer. An error switches subsequent lookups to the invalid state.
     */
    fun <T> getVariable(key: String): T? {
        return variableMap["${valid}:${key}"] as? T
    }

    /** True while no validator has recorded an error. More checks may still run. */
    val valid: Boolean
        get() =
            !internalLog.any { it.severity == ValidationResult.Severity.ERROR }

    /** Snapshot of the entries recorded so far, in order. Diagnostics can identify certificate subjects. */
    val log: List<ValidationResult.ValidationLogEntry>
        get() = internalLog.toList()

    /** Identifier of the active check. Requires a current certificate and validator. */
    val validatorId: String
        get() = current.validatorId
    /** Zero-based position of the current certificate in the root-first chain. */
    val certificateIndex: Int
        get() = current.certificateIndex

    /**
     * Every position of the current certificate in the certificate list passed to validation (0 = first
     * element, the leaf for a leaf-first chain), in ascending order: more than one if it was provided more
     * than once, none if it was not part of that list.
     * [certificateIndex], in contrast, is its position in the root-first [X509CertificateChain].
     */
    val certificateIndicesInProvidedChain: List<Int>
        get() = current.certificateIndicesInProvidedChain
    /** Subject name assigned to log entries for the current certificate. */
    val certificateSubjectDn: String
        get() = current.certificateSubjectDn

    /** Whether the current certificate is last in root-first validation order. */
    val isLeaf: Boolean
        get() = certificateIndex == chainLength - 1

    /**
     * Looks in both the configured store and the certificates trusted during this run. Returns each
     * fingerprint once.
     */
    override fun findCertificateBySubjectDn(subjectDn: String): List<X509Certificate> =
        internalTrustStore.findCertificateBySubjectDn(subjectDn)

    /**
     * Selects the trusted issuer of [certificate] among the trusted certificates that share its
     * issuer DN (see [IssuerSelector]).
     *
     * The result is remembered per certificate, so every validator working on the same chain - the
     * signature validator and the path length walk in the basic constraints validator - uses the
     * same issuer, and the signature is verified once per certificate and candidate.
     */
    suspend fun selectIssuer(certificate: X509Certificate): IssuerSelection =
        issuerSelections.getOrPut(certificate.fingerprintSha256) {
            issuerSelector.select(certificate, findCertificateBySubjectDn(certificate.data.issuerDn))
        }

    /**
     * Makes the certificate available to later issuer lookups in this run. Existing cached selections
     * remain unchanged. Only add it after the required checks.
     */
    fun addTrustedCertificate(certificate: X509Certificate) {
        internalChainTrust.addCertificate(certificate)
    }

    /** Records a result for the current check and subject. An error makes the chain result invalid. */
    fun addLogEntry(severity: ValidationResult.Severity, message: String) =
        addLogEntry(severity, null, message)

    /**
     * Records a result under the active validator, appending a nonblank subcheck identifier to its name.
     * Errors persist for the rest of this run.
     */
    fun addLogEntry(severity: ValidationResult.Severity, subValidatorId: String?, message: String) {

        val realValidatorId = subValidatorId
            ?.let {
                it.ifBlank { null }
            }?.let { "${validatorId}.${it}" }
            ?: validatorId
        val now = Clock.System.now()
        internalLog.add(
            ValidationResult.ValidationLogEntry(
                timestamp = now,
                severity = severity,
                validatorId = realValidatorId,
                subjectDn = certificateSubjectDn,
                message = message
            )
        )
    }

    private val current: Current
        get() {
            checkNotNull(internalCurrent) { "Current validator state is not set" }
            return internalCurrent!!
        }

    private var internalCurrent: Current? = null

    /**
     * Selects the check and subject for subsequent lookups and log entries. The chain validator supplies
     * the root-first index and every corresponding input position.
     */
    fun setCurrent(
        validatorId: String,
        certificateIndex: Int,
        certificateIndicesInProvidedChain: List<Int>,
        certificateSubjectDn: String
    ) {
        internalCurrent = Current(
            validatorId,
            certificateIndex,
            certificateIndicesInProvidedChain,
            certificateSubjectDn
        )
    }

    private data class Current(
        val validatorId: String,
        val certificateIndex: Int,
        val certificateIndicesInProvidedChain: List<Int>,
        val certificateSubjectDn: String,
    )
}