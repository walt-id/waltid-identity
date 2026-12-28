package id.walt.mdoc.verification

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.profile.EtsiPidProviderX509CertificateProfile
import id.walt.certificate.x509.profile.IsoDocumentSignerX509CertificateProfile
import id.walt.certificate.x509.validation.X509SingleCertificateValidator
import id.walt.certificate.x509.validation.validator.X509CertificateValidator
import id.walt.certificate.x509.validation.validator.X509CertificateBasicConstraintsValidator
import id.walt.mdoc.issuance.MdlAge
import id.walt.mdoc.objects.document.Document
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64

/** AUTO selects ISO for mDLs and ETSI PID for the signed standard PID namespace. */
@Serializable
enum class MdocCertificateProfile {
    @SerialName("auto") AUTO,
    @SerialName("iso-18013-5") ISO_18013_5,
    @SerialName("etsi-pid") ETSI_PID,
}

/**
 * Profile rules only. Issuer authentication and trust anchoring remain separate checks.
 * Throws [DocumentSignerCertificateException] naming the failed rules when the signer breaks the profile.
 */
suspend fun verifyMdocCertificateProfile(
    document: Document,
    profile: MdocCertificateProfile = MdocCertificateProfile.AUTO,
): MdocCertificateProfile? {
    val mso = document.issuerSigned.decodeMobileSecurityObject()
    val signedDocType = mso.docType
    require(document.docType == signedDocType) { "Document docType differs from the signed MSO docType" }
    val applied = when (profile) {
        MdocCertificateProfile.AUTO -> when {
            signedDocType == MdlAge.DOC_TYPE -> MdocCertificateProfile.ISO_18013_5
            // Use signed namespaces, including those omitted from the selective disclosure.
            "eu.europa.ec.eudi.pid.1" in mso.valueDigests -> MdocCertificateProfile.ETSI_PID
            else -> return null
        }
        else -> profile
    }
    val validator: X509CertificateValidator = when (applied) {
        MdocCertificateProfile.ISO_18013_5 -> IsoDocumentSignerX509CertificateProfile
        MdocCertificateProfile.ETSI_PID -> EtsiPidProviderX509CertificateProfile
        MdocCertificateProfile.AUTO -> error("Automatic profile must be resolved before validation")
    }
    val leaf = document.issuerSigned.getParsedIssuerAuthCrypto2().x5c.first()
        .let { X509CertificateUtil.parseCertificateDerEncoded(ByteString(Base64.decode(it))) }
    val result = X509SingleCertificateValidator(listOf(X509CertificateBasicConstraintsValidator(), validator)).validate(leaf)
    if (!result.valid) {
        throw DocumentSignerCertificateException(
            checks = result.errorLog.map { it.validatorId }.distinct().sorted(),
            message = "mdoc certificate profile $applied failed: ${result.errorLog.joinToString("; ") { it.message }}",
        )
    }
    return applied
}
