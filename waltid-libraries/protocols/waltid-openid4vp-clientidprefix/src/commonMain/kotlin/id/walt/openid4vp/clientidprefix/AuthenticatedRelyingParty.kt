package id.walt.openid4vp.clientidprefix

import id.walt.certificate.x509.X509Certificate
import id.walt.certificate.x509.dn.DistinguishedName
import id.walt.certificate.x509.extension.SubjectAlternativeNameExtension.Companion.extensionSan
import id.walt.certificate.x509.model.GeneralName
import id.walt.certificate.x509.profile.EtsiWrpAcX509CertificateProfile
import id.walt.certificate.x509.validation.X509SingleCertificateValidator

/** Facts from the authenticated, client-bound WRP access certificate for this request. */
@kotlinx.serialization.Serializable
data class AuthenticatedRelyingParty(
    val legalName: String, val identifier: String, val memberState: String, val certificateSha256: String, val contacts: List<String>,
)

internal suspend fun X509Certificate.wrpacIdentity(): AuthenticatedRelyingParty? {
    val profile = X509SingleCertificateValidator(listOf(EtsiWrpAcX509CertificateProfile))
    if (!profile.validate(this).valid) return null
    val subject = DistinguishedName.ofString(data.subjectDn).rdnList.flatMap { it }.groupBy { it.type.name.lowercase() }
    fun one(field: String) = subject[field]?.singleOrNull()?.value?.takeIf { it.isNotBlank() }
    val contacts = data.extensionSan?.alternativeNames.orEmpty().filter {
        it.type == GeneralName.NameType.rfc822Name || it.type == GeneralName.NameType.uniformResourceIdentifier
    }.map { it.value }.distinct()
    return AuthenticatedRelyingParty(one("o") ?: one("cn") ?: return null,
        one("organizationidentifier") ?: one("serialnumber") ?: return null, one("c") ?: return null,
        id.walt.openid4vp.clientidprefix.prefixes.X509Hash.hashOfCertificate( this.encodedDer.toByteArray()), contacts)
}
