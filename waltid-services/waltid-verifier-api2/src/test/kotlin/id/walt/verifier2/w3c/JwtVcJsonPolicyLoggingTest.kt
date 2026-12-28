package id.walt.verifier2.w3c

import id.walt.credentials.presentations.formats.JwtVcJsonPresentation
import id.walt.credentials.signatures.sdjwt.SdJwtSelectiveDisclosure
import id.walt.credentials.utils.SdJwtUtils
import id.walt.policies2.vp.policies.ExpCheckJwtVcJsonVPPolicy
import id.walt.policies2.vp.policies.NbfCheckJwtVcJsonVPPolicy
import id.walt.verifier2.VerifierLogCapture
import id.walt.verifier2.assertOmits
import io.klogging.Level
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours

class JwtVcJsonPolicyLoggingTest {
    @Test
    fun `accepted W3C presentation keeps selective disclosures out of verifier logs`() = runBlocking {
        val value = "private-disclosed-value"
        val disclosure = SdJwtSelectiveDisclosure("private-disclosure-salt", "privateClaim", JsonPrimitive(value))
        val (_, logs) = VerifierLogCapture.record {
            runW3cPolicyHttpCases(listOf(
                W3cPolicyHttpCase("selective disclosure", accepted = true, disclosure = disclosure),
            ))
        }

        logs.assertOmits(disclosure.encoded, disclosure.salt, "privateClaim", value)
        assertTrue(logs.any {
            it.level == Level.TRACE && it.logger.endsWith("SdJwtUtils") && "count=1" in it.message
        })
    }

    @Test
    fun `skipped key binding token does not expose its prefix`() = runTest {
        val header = "private-token-header"
        val (parsed, logs) = VerifierLogCapture.record {
            SdJwtUtils.parseDisclosureString("$header.payload.signature")
        }

        assertTrue(parsed != null && parsed.isEmpty())
        logs.assertOmits(header)
        assertTrue(logs.any {
            it.level == Level.TRACE && it.logger.endsWith("SdJwtUtils") && "count=0" in it.message
        })
    }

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
