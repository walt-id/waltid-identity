package id.walt.openid4vci.metadata.issuer

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.util.Base64URL
import id.walt.openid4vci.CredentialFormat
import id.walt.openid4vci.metadata.issuer.signing.CertificateMetadataSigner
import id.walt.openid4vci.metadata.issuer.signing.MetadataCertificateFixture
import kotlinx.coroutines.test.runTest
import java.security.interfaces.ECPrivateKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class IssuerRegistrationMetadataTest {
    private val registrar = MetadataCertificateFixture()
    private val claims = """{"iat":1767225600,"sub":"DE-123","name":"Metadata","entitlements":["https://uri.etsi.org/19475/Entitlement/Non_Q_EAA_Provider"],
        "provides_attestations":[{"format":"dc+sd-jwt","meta":{"vct_values":["urn:example:card"]}},
        {"format":"mso_mdoc","meta":{"doctype_value":"example.id"}}]}"""

    private fun signed(payload: String = claims, includeChain: Boolean = true, type: String = "rc-wrp+jwt"): String {
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType(type))
        if (includeChain) header.x509CertChain(registrar.chain.map { com.nimbusds.jose.util.Base64.encode(it.encoded) })
        return JWSObject(header.build(), Payload(payload)).apply {
            sign(ECDSASigner(registrar.keyPair.private as ECPrivateKey))
        }.serialize()
    }

    @Test
    fun rejectsInvalidRegistrationsEvenWhenTheCompactEncodingIsValid() {
        val jwt = signed()
        val input = jwt.substringBeforeLast('.')
        val damaged = Base64URL(jwt.substringAfterLast('.')).decode()
        damaged[0] = (damaged[0].toInt() xor 1).toByte()
        for (invalid in listOf(
            "https://registrar.example/certificate", signed(type = "JWT"), signed("[]"),
            signed(claims.replace("\"iat\":1767225600,", "")),
            "$input.AQ", "$input.${Base64URL.encode(damaged)}", signed(includeChain = false),
            signed("""{"iat":1767225600,"entitlements":["https://uri.etsi.org/19475/Entitlement/Non_Q_EAA_Provider"]}"""), signed("""{"iat":1767225600,"sub":"DE-123"}"""),
            signed("""{"iat":1767225600,"sub":"DE-123","entitlements":[]}"""), signed("""{"iat":1767225600,"sub":"DE-123","entitlements":[1]}"""),
        )) {
            assertFailsWith<IllegalArgumentException> { IssuerRegistration.parse(invalid) }
        }
    }

    @Test
    fun reportsSignerIdentityAndCoverageSeparately() = runTest {
        val registration = IssuerRegistration.parse(signed())
        val offered = mapOf(
            "card" to CredentialConfiguration(CredentialFormat.SD_JWT_VC, vct = "urn:example:card"),
            "id" to CredentialConfiguration(CredentialFormat.MSO_MDOC, doctype = "example.id"),
        )
        val signer = CertificateMetadataSigner.load(MetadataCertificateFixture(leafSubject = "CN=Metadata,2.5.4.97=DE-123").config())
        assertEquals(emptyList(), registration.warnings(signer, offered))
        assertTrue(registration.warnings(null, offered).single().contains("x5c"))

        val other = IssuerRegistration.parse(signed("""{"iat":1767225600,"sub":"other","name":"Other","entitlements":["https://uri.etsi.org/19475/Entitlement/Non_Q_EAA_Provider"]}"""))
        val warnings = other.warnings(signer, offered)
        assertTrue(warnings.any { "provider identifier" in it })
        assertTrue(warnings.any { "service name" in it })
        assertTrue(warnings.any { "configuration card" in it })
        assertTrue(warnings.any { "configuration id" in it })
    }
}
