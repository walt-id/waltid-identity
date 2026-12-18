package id.walt.certificate.x509.validation

import id.walt.certificate.x509.SignatureValidator
import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateTrustStore
import id.walt.certificate.x509.truststore.CompositeTrustStore
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto2.CryptoRuntime
import kotlinx.io.bytestring.ByteString
import kotlin.time.Clock

class ValidationContext(
    val cryptoRuntime: CryptoRuntime,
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

    fun setVariable(key: String, value: Any) {
        variableMap["${valid}:${key}"] = value
    }

    fun <T> getVariable(key: String): T? {
        return variableMap["${valid}:${key}"] as? T
    }

    val valid: Boolean
        get() =
            !internalLog.any { it.severity == ValidationResult.Severity.ERROR }

    val log: List<ValidationResult.ValidationLogEntry>
        get() = internalLog.toList()

    val validatorId: String
        get() = current.validatorId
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
    val certificateSubjectDn: String
        get() = current.certificateSubjectDn

    val isLeaf: Boolean
        get() = certificateIndex == chainLength - 1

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

    fun addTrustedCertificate(certificate: X509Certificate) {
        internalChainTrust.addCertificate(certificate)
    }

    fun addLogEntry(severity: ValidationResult.Severity, message: String) =
        addLogEntry(severity, null, message)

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