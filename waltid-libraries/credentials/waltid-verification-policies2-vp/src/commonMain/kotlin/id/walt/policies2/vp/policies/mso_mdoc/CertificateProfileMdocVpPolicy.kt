@file:Suppress("PackageDirectoryMismatch")

package id.walt.policies2.vp.policies

import id.walt.mdoc.objects.document.Document
import id.walt.mdoc.objects.mso.MobileSecurityObject
import id.walt.mdoc.verification.MdocCertificateProfile
import id.walt.mdoc.verification.verifyMdocCertificateProfile
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement

/** Separates document-specific signer profiles from baseline issuer authentication. */
@Serializable
@SerialName("mso_mdoc/certificate_profile")
class CertificateProfileMdocVpPolicy(val args: Args = Args()) : MdocVPPolicy() {
    @Serializable
    data class Args(val profile: MdocCertificateProfile = MdocCertificateProfile.AUTO)

    override val id = "mso_mdoc/certificate_profile"
    override val description = "Verify the selected mdoc signing certificate profile; automatically enforce ISO 18013-5 for mDLs and ETSI PID for the signed standard PID namespace"

    override suspend fun VPPolicyRunContext.verifyMdocPolicy(
        document: Document,
        mso: MobileSecurityObject,
        verificationContext: VerificationSessionContext?,
    ): Result<Unit> {
        val applied = verifyMdocCertificateProfile(document, args.profile)
        addResult("applied", applied != null)
        addResult("profile", Json.encodeToJsonElement(applied))
        return success()
    }
}
