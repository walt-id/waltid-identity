package id.walt.openid4vci.metadata.issuer

import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class IssuerRegistrationMetadataTest {
    @Test
    fun rejectsMalformedCertificatesBeforePublication() {
        fun encode(value: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(value.encodeToByteArray())
        fun compact(alg: String = "ES256", type: String = "rc-wrp+jwt", claims: String = "{}", signature: String = "AQ") =
            encode("""{"alg":"$alg","typ":"$type"}""") + "." + encode(claims) + "." + signature

        for (invalid in listOf(
            "https://registrar.example/certificate", compact(type = "JWT"), compact(alg = "none"),
            compact(alg = "HS256"), compact(alg = "dir"), compact(claims = "[]"),
            compact(signature = ""), compact(signature = "A"), compact(signature = "AQ=="),
        )) {
            val error = assertFailsWith<IllegalArgumentException> { issuerRegistrationMetadata(invalid) }
            assertEquals("issuerRegistrationCertificate must be a compact signed rc-wrp+jwt registration certificate", error.message)
        }
    }
}
