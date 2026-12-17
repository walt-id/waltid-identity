package id.walt.certificate.x509.profile

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.builder.X509CertificateDataBuilder
import id.walt.certificate.x509.dn.DistinguishedName
import id.walt.certificate.x509.extension.AuthorityInfoAccessExtension.AccessMethod
import id.walt.certificate.x509.extension.AuthorityInfoAccessExtension.Companion.extensionAuthorityInfoAccess
import id.walt.certificate.x509.extension.AuthorityKeyIdentifierExtension.Companion.extensionAuthorityKeyIdentifier
import id.walt.certificate.x509.extension.BasicConstraintsExtension
import id.walt.certificate.x509.extension.BasicConstraintsExtension.Companion.extensionBasicConstraints
import id.walt.certificate.x509.extension.CertificatePoliciesExtension
import id.walt.certificate.x509.extension.CertificatePoliciesExtension.Companion.extensionCertificatePolicies
import id.walt.certificate.x509.extension.CertificateStatusIndicator
import id.walt.certificate.x509.extension.CrlDistributionPointsExtension.Companion.extensionCrlDistributionPoints
import id.walt.certificate.x509.extension.KeyUsageExtension
import id.walt.certificate.x509.extension.KeyUsageExtension.Companion.extensionKeyUsage
import id.walt.certificate.x509.extension.QcStatementsExtension
import id.walt.certificate.x509.extension.QcStatementsExtension.Companion.extensionQcStatements
import id.walt.certificate.x509.extension.SubjectKeyIdentifierExtension.Companion.extensionSubjectKeyIdentifier
import id.walt.certificate.x509.model.GeneralName
import id.walt.certificate.x509.profile.X509CertificateProfileValidationUtil.validateExtensionsAreNotCritical
import id.walt.certificate.x509.profile.X509CertificateProfileValidationUtil.validatePositiveValidity
import id.walt.certificate.x509.profile.X509CertificateProfileValidationUtil.validateSubjectKeyIdentifierIsPresent
import id.walt.certificate.x509.profile.X509CertificateProfileValidationUtil.validateVersionV3
import id.walt.certificate.x509.validation.ValidationContext
import id.walt.certificate.x509.validation.ValidationResult
import id.walt.crypto2.keys.Key
import kotlin.time.Duration.Companion.hours
import love.forte.plugin.suspendtrans.annotation.JvmBlocking
import org.dexpace.kuri.Uri


/**
 * ETSI Provider Certificates (e.g., PID or Attestation Provider Certificates)
 *
 * Who uses them: Issuing authorities, such as Person Identification Data (PID) Providers,
 * Qualified Electronic Attestation of Attributes (QEAA) providers, or Wallet Providers.
 *
 * Primary Purpose: To cryptographically sign identity attributes, credentials, or wallet outputs.
 * For example, a PID Provider uses its certificate's private key to sign the digital ID stored inside the
 * user's wallet.
 *
 * Ecosystem Role: They act as proof of origin and integrity. When a Relying Party receives data from a wallet, it
 * checks the Provider Certificate to verify that the identity credentials were genuinely issued by a trusted,
 * state-recognized authority.
 *
 * Issuance: Issued by a Qualified Trust Service Provider (QTSP) CA to the organization responsible for generating
 * and managing the digital attributes.
 *
 * Shared builder/validator logic for the ETSI TS 119 412-6 "provider" certificate profiles -
 * PID Provider ([EtsiPidProviderX509CertificateProfile]) and Wallet Provider
 * ([EtsiWalletProviderX509CertificateProfile]). Both profiles are identical except for the
 * QcType statement OID they carry (id-etsi-qct-pid vs id-etsi-qct-wal, ETSI TS 119 412-6 Annex A) - per
 * the reference implementation both use the same issuer/subject DN validation regardless of
 * whether the certificate belongs to a natural or legal person.
 *
 * Only requirements that are normatively mandatory ("shall") are enforced here. Signature
 * algorithm selection (EN 319 412-1 GEN-4.2.2-1) is advisory ("should") and intentionally not
 * validated, matching the reference implementation.
 */
sealed class EtsiProviderX509CertificateProfile {

    companion object {
        // The URI parser preserves raw path characters. GeneralName must contain an encoded RFC 3986 URI.
        private val uriCharacters = Regex("""[A-Za-z0-9._~:/?#\[\]@!$&'()*+,;=%-]+""")
        private val pathCharacters = Regex("""[A-Za-z0-9._~!$&'()*+,;=:@%/-]*""")
        private val queryOrFragmentCharacters = Regex("""[A-Za-z0-9._~!$&'()*+,;=:@%/?-]*""")
        private val personalNameFields = setOf("givenname", "surname", "pseudonym")
        // EN 319 412-2 §§4.3.4, 4.3.8 and 4.3.9 exclude these CA extensions on end entities.
        private val caOnlyExtensions = setOf("2.5.29.33", "2.5.29.30", "2.5.29.36")
        private val criticalExtensions = setOf(
            KeyUsageExtension.OID,
            BasicConstraintsExtension.OID,
            CertificatePoliciesExtension.OID,
        )

        /** RSA >= 2048 bits, EC >= 256 bits (ETSI TS 119 312). */
        private const val RSA_ALGORITHM_OID = "1.2.840.113549.1.1.1"
        private const val EC_ALGORITHM_OID = "1.2.840.10045.2.1"
        private const val MIN_RSA_KEY_LENGTH_BITS = 2048
        private val allowedEcCurveOids = setOf(
            "1.2.840.10045.3.1.7", // P-256
            "1.3.132.0.34",        // P-384
            "1.3.132.0.35",        // P-521
            "1.3.36.3.3.2.8.1.1.7",  // brainpoolP256r1
            "1.3.36.3.3.2.8.1.1.9",  // brainpoolP320r1
            "1.3.36.3.3.2.8.1.1.11", // brainpoolP384r1
            "1.3.36.3.3.2.8.1.1.13", // brainpoolP512r1
        )
    }

    /**
     * @param subjectKey the subject's public key, or `null` when this builder is used inside
     *   [id.walt.certificate.x509.X509CertificateUtil.createSelfSignedCertificate] - in that case
     *   the issuer key passed to that call is used as the subject key too.
     */
    protected fun X509CertificateDataBuilder.applyProviderCertificate(
        subjectKey: Key?,
        subjectDn: String,
        qcTypeOid: String,
        certificatePolicyOids: List<String>,
        caIssuerUri: String? = null,
        ocspResponderUri: String? = null,
    ) {
        require(certificatePolicyOids.isNotEmpty()) { "At least one certificate policy OID is required" }
        applyProviderCertificate(qcTypeOid)
        this.subjectDn = subjectDn
        if (subjectKey != null) {
            subjectPublicKey(subjectKey)
        } else {
            subjectPublicKeySelfSigned()
        }
        extensionCertificatePolicies {
            certificatePolicyOids.forEach { addPolicy(it) }
        }
        extensionQcStatements {
            addQcCompliance()
            addQcType(qcTypeOid)
        }
        if (caIssuerUri != null || ocspResponderUri != null) {
            extensionAuthorityInfoAccess {
                caIssuerUri?.let { addCaIssuerUri(it) }
                ocspResponderUri?.let { addOcspResponderUri(it) }
            }
        }
    }

    protected fun X509CertificateDataBuilder.applyProviderCertificate(
        qcTypeOid: String,
    ) {
        extensionBasicConstraints {
            critical = true
            cA = false
        }
        extensionKeyUsage {
            critical = true
            addKeyUsage(KeyUsageExtension.KeyUsage.digitalSignature)
        }
        extensionSubjectKeyIdentifier()
        extensionQcStatements {
            addQcCompliance()
            addQcType(qcTypeOid)
        }
    }


    @JvmBlocking(baseName = "validateProviderCertificate", suffix = "")
    protected suspend fun validateProviderCertificateAsync(
        context: ValidationContext,
        x509Certificate: X509Certificate,
        qcTypeOid: String,
    ) {
        // GEN-4.2.1-1: certificate version shall be v3.
        validateVersionV3(context, x509Certificate)
        // RFC 5280 §4.1.2.2 constrains the encoded serial, independently of the CA's generation method.
        val serial = x509Certificate.data.serialNumberRaw
        if (serial.size !in 1..20 || serial[0] < 0 || (0 until serial.size).all { serial[it].toInt() == 0 }) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "serialNumber", "Expected a positive serial number of at most 20 octets")
        }
        validatePositiveValidity(context, x509Certificate)

        // RFC 5280 §4.2.1.9 allows an absent or non-critical basicConstraints on an end entity.
        val constraints = x509Certificate.data.extensionBasicConstraints
        if (constraints?.cA == true || constraints?.pathLenConstraint != null) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "basicConstraints", "Provider certificate must be an end entity")
        }

        // PID-4.4.1-01 / WAL-5.1-01: ETSI EN 319 412-2 table 1, types A, B, C or F.
        validateProviderKeyUsage(context, x509Certificate)
        validateSubjectKeyIdentifierIsPresent(context, x509Certificate)
        if ((x509Certificate.data.extensionAuthorityKeyIdentifier?.keyIdentifier?.size ?: 0) == 0) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "authorityKeyIdentifier", "Expected the issuing CA key identifier")
        }
        for (oid in caOnlyExtensions.intersect(x509Certificate.data.extensions.keys)) {
            context.addLogEntry(ValidationResult.Severity.ERROR, oid, "CA-only extension on a provider certificate")
        }
        validateCertificatePoliciesPresent(context, x509Certificate)
        val selfSigned = isSelfSigned(context, x509Certificate)
        if (!selfSigned) validateCaIssuersLocation(context, x509Certificate)
        validateCertificateStatus(context, x509Certificate)
        validateQcStatements(context, x509Certificate, qcTypeOid)
        validatePublicKeyAlgorithm(context, x509Certificate)
        validateIssuerAndSubjectDn(context, x509Certificate, selfSigned)
        validateExtensionsAreNotCritical(context, x509Certificate, criticalExtensions)
    }

    private fun validateProviderKeyUsage(context: ValidationContext, certificate: X509Certificate) {
        val extension = certificate.data.extensionKeyUsage
        val signing = setOf(KeyUsageExtension.KeyUsage.digitalSignature, KeyUsageExtension.KeyUsage.nonRepudiation)
        val allowed = setOf(
            setOf(KeyUsageExtension.KeyUsage.nonRepudiation), // Type A
            signing, // Type B
            setOf(KeyUsageExtension.KeyUsage.digitalSignature), // Type C
            signing + KeyUsageExtension.KeyUsage.keyEncipherment, // Type F
            signing + KeyUsageExtension.KeyUsage.keyAgreement, // Type F
        )
        if (extension == null || extension.keyPurposeIdList !in allowed) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "keyUsage",
                "Provider certificate requires keyUsage of ETSI type A, B, C or F")
        }
    }

    /**
     * EN 319 412-2 4.3.3: certificatePolicies extension shall be present.
     */
    fun validateCertificatePoliciesPresent(context: ValidationContext, x509Certificate: X509Certificate) {
        val extension = x509Certificate.data.extensionCertificatePolicies
        if (extension == null || extension.policyOids.isEmpty()) {
            context.addLogEntry(
                ValidationResult.Severity.ERROR,
                "certificatePolicies",
                "Certificate extension 'certificatePolicies' is not present"
            )
        }
    }

    /**
     * PID-4.4.3-01 / EN 319 412-2 4.4.1: authorityInfoAccess required for CA-issued certificates.
     * Self-signed certificates are exempt; matching names alone do not prove self-signing.
     */
    @JvmBlocking(baseName = "validateAuthorityInfoAccessIfCaIssued", suffix = "")
    suspend fun validateAuthorityInfoAccessIfCaIssuedAsync(context: ValidationContext, x509Certificate: X509Certificate) {
        if (!isSelfSigned(context, x509Certificate)) validateCaIssuersLocation(context, x509Certificate)
    }

    private suspend fun isSelfSigned(context: ValidationContext, cert: X509Certificate): Boolean =
        cert.data.issuerDn == cert.data.subjectDn &&
            X509CertificateUtil.services.signatureValidator.validateCertificateSignature(
                context.cryptoRuntime, cert.data.subjectPublicKeyInfo, cert)

    private fun GeneralName.hasUriScheme(vararg schemes: String): Boolean {
        if (type != GeneralName.NameType.uniformResourceIdentifier || !uriCharacters.matches(value)) return false
        val uri = Uri.parseOrNull(value) ?: return false
        return schemes.any { it.equals(uri.scheme, ignoreCase = true) } &&
            !uri.hostName.isNullOrEmpty() && (uri.port == null || uri.port in 0..65535) &&
            pathCharacters.matches(uri.encodedPath) &&
            queryOrFragmentCharacters.matches(uri.query.orEmpty()) &&
            queryOrFragmentCharacters.matches(uri.fragment.orEmpty())
    }

    private fun validateCaIssuersLocation(context: ValidationContext, certificate: X509Certificate) {
        val access = certificate.data.extensionAuthorityInfoAccess?.accessDescriptions.orEmpty()
        if (access.none { it.accessMethod == AccessMethod.caIssuers && it.accessLocation.hasUriScheme("http", "https") }) {
            context.addLogEntry(
                ValidationResult.Severity.ERROR,
                "authorityInfoAccess",
                "CA-issued certificates require authorityInfoAccess with an HTTP(S) caIssuers URI"
            )
        }
    }

    /** EN 319 412-2 §§4.3.11 and 4.4.1, EN 319 412-1 §5.2.2, and RFC 9608 §3. */
    private fun validateCertificateStatus(context: ValidationContext, certificate: X509Certificate) {
        val data = certificate.data
        val crl = data.extensionCrlDistributionPoints
        val ocsp = data.extensionAuthorityInfoAccess?.accessDescriptions.orEmpty().filter { it.accessMethod == AccessMethod.ocsp }
        val assured = data.extensions[CertificateStatusIndicator.VALIDITY_ASSURED] as? CertificateStatusIndicator
        val unavailable = data.extensions[CertificateStatusIndicator.NO_REVOCATION_AVAILABLE] as? CertificateStatusIndicator

        if (crl != null && crl.distributionPoints.none { point ->
                point.distributionPointFullName.orEmpty().any { it.hasUriScheme("http", "ldap") }
            }) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "crlDistributionPoints", "Expected an HTTP or LDAP CRL distribution point")
        }
        if (ocsp.isNotEmpty() && ocsp.none { it.accessLocation.hasUriScheme("http", "https") }) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "authorityInfoAccess", "Expected an HTTP(S) OCSP responder")
        }
        if (assured != null && (!assured.isDerNull || data.validity.notAfter - data.validity.notBefore > 24.hours)) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "validityAssured", "Expected a NULL validity-assured indicator and at most 24 hours of validity")
        }
        if (unavailable != null && (!unavailable.isDerNull || crl != null || ocsp.isNotEmpty() ||
                    CertificateStatusIndicator.FRESHEST_CRL in data.extensions)) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "noRevAvail", "Expected a NULL noRevAvail indicator without CRL or OCSP references")
        }
        if (crl == null && ocsp.isEmpty() && (assured == null || unavailable == null)) {
            context.addLogEntry(ValidationResult.Severity.ERROR, "certificateStatus", "Expected a CRL distribution point, OCSP responder, or both short-term certificate status indicators")
        }
    }

    /**
     * PID-4.5-01 / WAL-5.2-01: mandatory QcType statement naming
     * [qcTypeOid].
     */
    private fun validateQcStatements(context: ValidationContext, x509Certificate: X509Certificate, qcTypeOid: String) {
        val extension = x509Certificate.data.extensionQcStatements
        if (extension == null) {
            context.addLogEntry(
                ValidationResult.Severity.ERROR,
                "qcStatements",
                "Certificate extension 'qcStatements' is not present"
            )
            return
        }
        val hasQcType = extension.statements.filterIsInstance<QcStatementsExtension.QcStatement.QcType>()
            .any { qcTypeOid in it.typeOids }
        if (!hasQcType) {
            context.addLogEntry(
                ValidationResult.Severity.ERROR,
                "qcStatements",
                "Certificate extension 'qcStatements' is missing a QcType statement naming '$qcTypeOid'"
            )
        }
    }

    /**
     * ETSI TS 119 312: RSA >= 2048 bits, EC >= 256 bits (FIPS 186-4 or RFC 5639 brainpool curves).
     */
    fun validatePublicKeyAlgorithm(context: ValidationContext, x509Certificate: X509Certificate) {
        val subjectPublicKeyInfo = x509Certificate.data.subjectPublicKeyInfo
        when (subjectPublicKeyInfo.algorithmOid) {
            RSA_ALGORITHM_OID -> {
                val bits = subjectPublicKeyInfo.rsaKeyLengthBits
                if (bits == null || bits < MIN_RSA_KEY_LENGTH_BITS) {
                    context.addLogEntry(
                        ValidationResult.Severity.ERROR,
                        "subjectPublicKeyInfo",
                        "RSA key must be at least $MIN_RSA_KEY_LENGTH_BITS bits but was '${bits}'"
                    )
                }
            }

            EC_ALGORITHM_OID -> {
                if (subjectPublicKeyInfo.ellipticCurveOid == null || !allowedEcCurveOids.contains(subjectPublicKeyInfo.ellipticCurveOid)) {
                    context.addLogEntry(
                        ValidationResult.Severity.ERROR,
                        "subjectPublicKeyInfo",
                        "Subject public key parameter elliptic curve OID expected to be one of '${allowedEcCurveOids}' but is '${subjectPublicKeyInfo.ellipticCurveOid}'"
                    )
                }
            }

            else -> context.addLogEntry(
                ValidationResult.Severity.ERROR,
                "subjectPublicKeyInfo",
                "Subject public key algorithm OID expected to be RSA ('$RSA_ALGORITHM_OID') or EC ('$EC_ALGORITHM_OID') but is '${subjectPublicKeyInfo.algorithmOid}' ('${subjectPublicKeyInfo.algorithmName}')"
            )
        }
    }

    /**
     * PID-4.2-01, PID-4.3-01, PID-4.3-02 (also referenced by WAL-5.1-01): issuer and subject DN
     * follow the respective issuer and subject rules. A legal-person CA may have no known
     * registration number (EN 319 412-2 §4.2.3.1).
     */
    private fun validateIssuerAndSubjectDn(context: ValidationContext, x509Certificate: X509Certificate, isSelfSigned: Boolean) {
        validatePersonDn(context, "subject", x509Certificate.data.subjectDn)
        if (!isSelfSigned) {
            validatePersonDn(context, "issuer", x509Certificate.data.issuerDn)
        }
    }

    private fun validatePersonDn(context: ValidationContext, attribute: String, dnString: String) {
        val dn = DistinguishedName.ofString(dnString)
        val fields = dn.rdnList.flatten().groupBy({ it.type.name.lowercase() }, { it.value })
        // A natural person can also name an affiliated organization (NAT-4.2.4-6).
        val isLegalPerson = fields.keys.none { it in personalNameFields } &&
            ("o" in fields || "organizationidentifier" in fields)
        validatePersonFields(context, attribute, fields, isLegalPerson)
    }

    fun validatePersonDnByRole(
        context: ValidationContext,
        attribute: String,
        dnString: String,
        isLegalPerson: Boolean,
    ) {
        val fields = DistinguishedName.ofString(dnString).rdnList.flatten().groupBy({ it.type.name.lowercase() }, { it.value })
        validatePersonFields(context, attribute, fields, isLegalPerson)
    }

    private fun validatePersonFields(
        context: ValidationContext,
        attribute: String,
        fields: Map<String, List<String>>,
        isLegalPerson: Boolean,
    ) {
        fun error(message: String) = context.addLogEntry(ValidationResult.Severity.ERROR, "${attribute}Dn", message)
        fun requireSingle(name: String) {
            if (fields[name]?.singleOrNull().isNullOrBlank()) error("Expected one nonblank $name in $attribute DN")
        }
        requireSingle("c")
        requireSingle("cn")
        val issuer = attribute == "issuer"
        if (issuer && fields.values.any { it.size > 1 }) error("Repeated attribute in issuer DN")

        if (isLegalPerson) {
            requireSingle("o")
            if (!issuer || "organizationidentifier" in fields) {
                requireSingle("organizationidentifier")
                if (fields["organizationidentifier"] == fields["o"]) error("Organization identifier must differ from its name")
            }
        } else {
            val hasName = "givenname" in fields || "surname" in fields
            val hasPseudonym = "pseudonym" in fields
            if (hasName == hasPseudonym || personalNameFields.any { fields[it].orEmpty().any(String::isBlank) }) {
                error("Expected givenName/surname or a pseudonym in $attribute DN")
            }
            // Issuers require a serial number. Subject name collisions are known only to the issuing CA.
            if (issuer) requireSingle("serialnumber")
        }
    }
}
