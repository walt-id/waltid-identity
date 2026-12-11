package id.walt.policies2.vp.policies

import id.walt.mdoc.issuance.MdlAge
import id.walt.mdoc.testing.mdocCertificateFixture
import id.walt.mdoc.verification.MdocCertificateProfile
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class MdocCertificateProfilePolicyTest {
    @Test
    fun `configured profile args survive serialization and unknown profiles are rejected`() {
        val source = """{"mso_mdoc":[{"policy":"mso_mdoc/certificate_profile","args":{"profile":"etsi-pid"}}]}"""
        val list = Json.decodeFromString<VPPolicyList>(source)
        assertEquals(MdocCertificateProfile.ETSI_PID, assertIs<CertificateProfileMdocVpPolicy>(list.msoMdoc.single()).args.profile)
        val restored = Json.decodeFromString<VPPolicyList>(Json.encodeToString(VPPolicyList.serializer(), list))
        assertEquals(MdocCertificateProfile.ETSI_PID, assertIs<CertificateProfileMdocVpPolicy>(restored.msoMdoc.single()).args.profile)
        assertFailsWith<SerializationException> { Json.decodeFromString<VPPolicyList>(source.replace("etsi-pid", "unknown")) }
        assertTrue(VPVerificationPolicyManager.defaultMsoMdocPolicies.any { it is IssuerAuthMdocVpPolicy })
        assertTrue(VPVerificationPolicyManager.defaultMsoMdocPolicies.any { it is CertificateProfileMdocVpPolicy })
    }

    @Test
    fun `issuer authentication and certificate profile produce independent results`() = runTest {
        val generic = mdocCertificateFixture()
        val mso = generic.document.issuerSigned.decodeMobileSecurityObject()
        assertTrue(IssuerAuthMdocVpPolicy().runPolicy(generic.document, mso, null).success)
        val automatic = CertificateProfileMdocVpPolicy().runPolicy(generic.document, mso, null)
        assertTrue(automatic.success)
        assertEquals(Json.encodeToJsonElement(false), automatic.results["applied"])
        assertFalse(CertificateProfileMdocVpPolicy(CertificateProfileMdocVpPolicy.Args(MdocCertificateProfile.ISO_18013_5))
            .runPolicy(generic.document, mso, null).success)
        val pid = mdocCertificateFixture(MdocCertificateProfile.ETSI_PID)
        assertTrue(CertificateProfileMdocVpPolicy(CertificateProfileMdocVpPolicy.Args(MdocCertificateProfile.ETSI_PID))
            .runPolicy(pid.document, pid.document.issuerSigned.decodeMobileSecurityObject(), null).success)
        val mdl = mdocCertificateFixture(docType = MdlAge.DOC_TYPE)
        assertFalse(CertificateProfileMdocVpPolicy().runPolicy(mdl.document, mdl.document.issuerSigned.decodeMobileSecurityObject(), null).success)
    }
}
