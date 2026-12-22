package id.walt.verifier2.w3c

import id.walt.credentials.presentations.formats.JwtVcJsonPresentation
import id.walt.policies2.vp.policies.ExpCheckJwtVcJsonVPPolicy
import id.walt.policies2.vp.policies.NbfCheckJwtVcJsonVPPolicy
import id.walt.verifier2.VerifierLogCapture
import id.walt.verifier2.assertOmits
import io.klogging.Level
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

class JwtVcJsonPolicyLoggingTest {
    @Test
    fun `JWT VC JSON time checks log success without the presentation timestamps`() = runTest {
        val now = Clock.System.now()
        val nbf = (now - 1.hours).epochSeconds
        val exp = (now + 1.hours).epochSeconds
        val presentation = JwtVcJsonPresentation(
            jwt = "unused",
            payload = buildJsonObject {
                put("nbf", nbf)
                put("exp", exp)
            },
            issuer = null, audience = null, nonce = null, vp = null, credentials = null,
        )

        val (_, logs) = VerifierLogCapture.record {
            assertTrue(NbfCheckJwtVcJsonVPPolicy().runPolicy(presentation, null).success)
            assertTrue(ExpCheckJwtVcJsonVPPolicy().runPolicy(presentation, null).success)
        }

        logs.assertOmits(nbf.toString(), exp.toString())
        assertTrue(logs.any { it.level == Level.TRACE && it.message == "VP JWT nbf check passed" })
        assertTrue(logs.any { it.level == Level.TRACE && it.message == "VP JWT exp check passed" })
    }
}
