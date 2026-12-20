package id.walt.certificate.x509

import id.walt.certificate.x509.PemUtil.normalizePem
import id.walt.certificate.x509.X509SigningAlgorithmInfo.Companion.requireCompatibleWith
import id.walt.certificate.x509.builder.Pkcs10CertificateSigningRequestBuilder
import id.walt.certificate.x509.builder.X509CertificateDataBuilder
import id.walt.certificate.x509.extension.AuthorityKeyIdentifierExtension.Companion.extensionAuthorityKeyIdentifier
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.SubjectKeyIdentifierExtension.Companion.extensionSubjectKeyIdentifier
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.certificate.x509.validation.ValidationResult
import id.walt.certificate.x509.validation.X509CertificateChainValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidator
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.algorithms.EcdsaSignatureEncoding
import id.walt.crypto2.algorithms.SignatureAlgorithm
import id.walt.crypto2.keys.Key
import kotlinx.io.bytestring.ByteString
import id.walt.crypto.keys.Key as Crypt1Key

/**
 * Parses, signs and validates with the selected platform services. Use the default instance for platform
 * defaults. Supply explicit anchors when an application needs a narrower trust policy.
 */
sealed class X509CertificateUtil(
    /** Providers and chain policy used by this instance. */
    val services: X509CertificateServices,
) {

    /**
     * Draws a serial number from the configured generator. The issuing authority owns uniqueness across
     * certificates.
     */
    fun nextSerialNumber(): ByteString = services.serialNumberGenerator.next()

    /** Normalizes and decodes a PEM certification request. Verify the signature before using its fields. */
    fun parseCsrPem(pem: String): Pkcs10CertificateSigningRequest =
        services.csrParser.parseCertificateSigningRequestPem(normalizePem(pem))

    /** Normalizes and decodes a PEM certificate. Parsing can fail and does not establish trust. */
    fun parseCertificatePem(pem: String): X509Certificate =
        services.certificateParser.parseCertificatePem(normalizePem(pem))

    /** Decodes a single DER certificate. Malformed input can throw. Validate the resulting chain separately. */
    fun parseCertificateDerEncoded(derEncoded: ByteString): X509Certificate =
        services.certificateParser.parseCertificateDerEncoded(derEncoded)

    /**
     * Sets up a request and signs it with a compatible holder key. Replace the example subject in the
     * builder and request only the extensions you need. Use DER for ECDSA.
     */
    suspend fun createCsr(
        holderKey: Key,
        signatureAlgorithm: SignatureAlgorithm,
        block: suspend Pkcs10CertificateSigningRequestBuilder.() -> Unit
    ): Pkcs10CertificateSigningRequest {
        signatureAlgorithm.requireCompatibleWith(holderKey)
        val builder = Pkcs10CertificateSigningRequestBuilder("DN=client, O=Walt.id")
        builder.block()
        return services.csrSigner.signCsr(holderKey, signatureAlgorithm, builder)
    }

    /** Builds and signs a request with a legacy holder key. Set the real subject before signing. */
    @Deprecated("Use crypto2 key method instead")
    suspend fun createCsr(
        holderKey: Crypt1Key,
        block: suspend Pkcs10CertificateSigningRequestBuilder.() -> Unit
    ): Pkcs10CertificateSigningRequest {
        val builder = Pkcs10CertificateSigningRequestBuilder("DN=client, O=Walt.id")
        builder.block()
        return services.csrSigner.signCsr(holderKey, builder)
    }

    /**
     * Builds a self-signed certificate. Replace the example subject and review the default CA constraint,
     * validity and key usage. ECDSA requires DER. Trust anchors remain a separate decision.
     */
    suspend fun createSelfSignedCertificate(
        issuerKey: Key,
        signatureAlgorithm: SignatureAlgorithm,
        block: suspend X509CertificateDataBuilder.() -> Unit
    ): X509Certificate {
        signatureAlgorithm.requireCompatibleWith(issuerKey)
        if (signatureAlgorithm is SignatureAlgorithm.Ecdsa) {
            require(signatureAlgorithm.encoding == EcdsaSignatureEncoding.DER) { "Certificates must use signature DER encoding" }
        }
        val builder = X509CertificateDataBuilder(
            serialNumberGenerator = services.serialNumberGenerator,
            issuerDnRaw = ByteString(),
            subjectDn = "OU=CA,DC=test,O=Walt.id"
        )
        builder.extensionBasicConstraints {
            cA = true
        }
        block.invoke(builder)
        builder.issuerDnRaw = ByteString()
        builder.extensionAuthorityKeyIdentifier()
        builder.extensionSubjectKeyIdentifier()
        return services.certificateSigner.signCertificate(issuerKey, signatureAlgorithm, builder)
    }

    /**
     * Uses a legacy signing key. Replace the example subject and review the default CA constraint and
     * validity before signing.
     */
    suspend fun createSelfSignedCertificate(
        issuerKey: Crypt1Key,
        block: suspend X509CertificateDataBuilder.() -> Unit
    ): X509Certificate {
        val builder = X509CertificateDataBuilder(
            serialNumberGenerator = services.serialNumberGenerator,
            issuerDnRaw = ByteString(),
            subjectDn = "OU=CA,DC=test,O=Walt.id",
        )
        builder.extensionBasicConstraints {
            cA = true
        }
        block.invoke(builder)
        builder.issuerDnRaw = ByteString()
        builder.extensionAuthorityKeyIdentifier()
        builder.extensionSubjectKeyIdentifier()
        return services.certificateSigner.signCertificate(issuerKey, builder)
    }

    /**
     * Signs for an explicit subject key or public key information using the issuer certificate’s name. Set
     * the actual subject and extensions. Supply the matching issuer key even if the issuer certificate
     * lacks a key identifier.
     */
    suspend fun createCertificate(
        issuerKey: Key,
        issuerCert: X509Certificate,
        signatureAlgorithm: SignatureAlgorithm,
        block: suspend X509CertificateDataBuilder.() -> Unit
    ): X509Certificate {
        signatureAlgorithm.requireCompatibleWith(issuerKey)
        val builder = X509CertificateDataBuilder(
            serialNumberGenerator = services.serialNumberGenerator,
            issuerDnRaw = issuerCert.data.subjectDnRaw,
            subjectDn = "OU=issuer, DC=test, O=Walt.id",
        )
        block.invoke(builder)
        builder.issuerDnRaw = issuerCert.data.subjectDnRaw

        val subjectPublicKeyInfo =
            builder.subjectPublicKeyInfo as X509CertificateDataBuilder.WaltIdKeySubjectPublicKeyInfoBuilder
        require(subjectPublicKeyInfo.key != null || subjectPublicKeyInfo.spki != null) {
            "Certificate subject public key missing"
        }
        require(subjectPublicKeyInfo.crypto1key == null) { "Certificate subject public key must not mix Crypto1Key with key or SPKI" }
        if (builder.extensionSubjectKeyIdentifier == null) {
            builder.extensionSubjectKeyIdentifier()
        }
        builder.extensionAuthorityKeyIdentifier()
        issuerCert.data.extensionSubjectKeyIdentifier?.let { subjectKeyId ->
            val issuerPublicKeyInfo = services.certificateSigner.convertKeyToPublicKeyInfo(issuerKey)
            require(subjectKeyId.keyIdentifier == issuerPublicKeyInfo.keyId) {
                "Issuer certificate is not signed by issuer key. Subject key identifier does not match issuer public key identifier."
            }
        }
        return services.certificateSigner.signCertificate(issuerKey, signatureAlgorithm, builder)
    }


    /**
     * Signs with a legacy issuer key. Set the subject name and supply either a legacy subject key or its
     * public key information. The issuer name comes from the issuer certificate.
     */
    suspend fun createCertificate(
        issuerKey: Crypt1Key,
        issuerCert: X509Certificate,
        block: suspend X509CertificateDataBuilder.() -> Unit
    ): X509Certificate {
        val builder = X509CertificateDataBuilder(
            serialNumberGenerator = services.serialNumberGenerator,
            issuerDnRaw = issuerCert.data.subjectDnRaw,
            subjectDn = "OU=issuer, DC=test, O=Walt.id",
        )
        block.invoke(builder)
        builder.issuerDnRaw = issuerCert.data.subjectDnRaw
        val subjectPublicKeyInfo =
            builder.subjectPublicKeyInfo as X509CertificateDataBuilder.WaltIdKeySubjectPublicKeyInfoBuilder
        require(subjectPublicKeyInfo.crypto1key != null || subjectPublicKeyInfo.spki != null) {
            "Certificate subject public key missing"
        }
        require(subjectPublicKeyInfo.key == null) { "Certificate subject public key must not mix key with Crypto1Key or SPKI" }
        if (builder.extensionSubjectKeyIdentifier == null) {
            builder.extensionSubjectKeyIdentifier()
        }
        builder.extensionAuthorityKeyIdentifier()
        issuerCert.data.extensionSubjectKeyIdentifier?.let { subjectKeyId ->
            val issuerPublicKeyInfo = services.certificateSigner.convertKeyToPublicKeyInfo(issuerKey)
            require(subjectKeyId.keyIdentifier == issuerPublicKeyInfo.keyId) {
                "Issuer certificate is not signed by issuer key. Subject key identifier does not match issuer public key identifier."
            }
        }
        return services.certificateSigner.signCertificate(issuerKey, builder)
    }

    /**
     * Decodes a PEM chain and runs the configured validators. Parsing or chain construction can throw.
     *
     * @param trustOverride if given, used *instead of* this util's configured trust store for this
     *   call - not merged with it. See [X509CertificateChainValidator.validate].
     */
    suspend fun validatePemCertificateChain(
        certificateChainPem: String,
        trustOverride: X509CertificateTrustStore? = null
    ): ValidationResult {
        val certificates =
            PemUtil.spitPemChain(certificateChainPem)
                .map { services.certificateParser.parseCertificatePem(it) }
                .toList()
        return validateCertificateChain(certificates, trustOverride)
    }

    /**
     * Verifies the request signature with the submitted public key. Independently authorize the subject and
     * each requested extension. Unsupported requests can throw.
     */
    suspend fun validateCsrSignature(csr: Pkcs10CertificateSigningRequest): Boolean =
        services.signatureValidator.validateCsrSignature(services.cryptoRuntime, csr)

    /**
     * Runs the configured chain checks with the supplied certificate as the sole initial trust anchor.
     * Choose that anchor independently of the presented chain. Invalid chain structure can throw.
     */
    suspend fun validateCertificateChain(
        certificateChain: Collection<X509Certificate>,
        trustedRootCert: X509Certificate
    ): ValidationResult =
        validateCertificateChain(certificateChain, InMemoryTrustStore(listOf(trustedRootCert)))

    /**
     * Runs the configured validators on one chain. Inspect the result and handle malformed chains separately.
     *
     * @param trustOverride if given, used *instead of* this util's configured trust store for this
     *   call - not merged with it. See [X509CertificateChainValidator.validate].
     */
    suspend fun validateCertificateChain(
        certificateChain: Collection<X509Certificate>,
        trustOverride: X509CertificateTrustStore? = null
    ): ValidationResult =
        services.certificateChainValidator.validate(services.cryptoRuntime, certificateChain, trustOverride)

    /**
     * Platform defaults for parsing, signing and validation. The Android validator starts with the
     * platform trust store. The iOS validator starts with an empty in-memory store. Supply the anchors
     * your application accepts when validating a chain.
     */
    companion object Default : X509CertificateUtil(platformDefaultServices())

}

expect fun platformDefaultServices(): X509CertificateServices

fun X509CertificateUtil(
    from: X509CertificateUtil = X509CertificateUtil.Default,
    builderAction: X509CertificateUtilBuilder.() -> Unit
): X509CertificateUtil {
    val builder = X509CertificateUtilBuilder(from)
    builderAction.invoke(builder)
    return builder.toUtil()
}

private class UtilImpl(services: X509CertificateServices) : X509CertificateUtil(services)

class X509CertificateUtilBuilder internal constructor(val from: X509CertificateUtil) {

    private var cryptoRuntime: CryptoRuntime = from.services.cryptoRuntime

    //trust
    private var trustStore: X509CertificateTrustStore = from.services.certificateChainValidator.trustStore

    //services
    private var certificateParser: X509CertificateParser = from.services.certificateParser
    private var csrParser: Pkcs10CertificateSigningRequestParser = from.services.csrParser
    private var signatureValidator: SignatureValidator = from.services.signatureValidator
    private var csrSigner: Pkcs10CertificateSigningRequestSigner = from.services.csrSigner
    private var certificateSigner: X509CertificateSigner = from.services.certificateSigner
    private var certificateChainValidator: X509CertificateChainValidator = from.services.certificateChainValidator

    private var servicesChanged: Boolean = false
    private var trustChanged: Boolean = false

    fun setCryptoRuntime(cryptoRuntime: CryptoRuntime) {
        this.cryptoRuntime = cryptoRuntime
    }

    fun addValidators(vararg validators: X509CertificateValidator) {
        val originValidatorIdMap = certificateChainValidator.validators
            .associateBy { it.id }
        val additionalValidatorIdMap = validators.associateBy { it.id }
        val newValidators = originValidatorIdMap + additionalValidatorIdMap
        certificateChainValidator =
            X509CertificateChainValidator(newValidators.values, certificateChainValidator.trustStore)
    }

    fun removeValidator(validatorToRemoveId: String) {
        val newValidators = certificateChainValidator.validators.filter { it.id != validatorToRemoveId }
        certificateChainValidator =
            X509CertificateChainValidator(newValidators, certificateChainValidator.trustStore)
    }

    fun setServices(
        csrParser: Pkcs10CertificateSigningRequestParser,
        csrSigner: Pkcs10CertificateSigningRequestSigner,
        signatureValidator: SignatureValidator,
        certificateParser: X509CertificateParser,
        certificateSigner: X509CertificateSigner,
        certificateChainValidator: X509CertificateChainValidator
    ) {
        this.csrParser = csrParser
        this.csrSigner = csrSigner
        this.certificateParser = certificateParser
        this.certificateSigner = certificateSigner
        this.signatureValidator = signatureValidator
        this.certificateChainValidator = X509CertificateChainValidator(
            certificateChainValidator.validators,
            this.trustStore
        )
        this.servicesChanged = true
        this.trustChanged = false
    }

    fun setTrust(trustStore: X509CertificateTrustStore) {
        this.trustStore = trustStore
        this.trustChanged = true
    }

    internal fun toUtil(): X509CertificateUtil = if (servicesChanged) {
        from.services.copy(
            cryptoRuntime = cryptoRuntime,
            certificateParser = certificateParser,
            csrParser = csrParser,
            csrSigner = csrSigner,
            certificateSigner = certificateSigner,
            certificateChainValidator = evaluateChainValidator()
        )
    } else {
        from.services.copy(
            cryptoRuntime = cryptoRuntime,
            certificateChainValidator = evaluateChainValidator()
        )
    }.let {
        UtilImpl(it)
    }

    private fun evaluateChainValidator(): X509CertificateChainValidator =
        if (trustChanged) {
            X509CertificateChainValidator(
                this.certificateChainValidator.validators,
                trustStore
            )
        } else {
            this.certificateChainValidator
        }
}