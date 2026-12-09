package id.walt.verifier2.verification2

import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.PresentationRejectionException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import id.walt.crypto.utils.ShaUtils
import kotlin.io.encoding.Base64
import kotlin.test.*
import kotlin.time.Clock

/**
 * A presentation that fails parsing (here an SD-JWT declaring an unsupported `_sd_alg`, RFC 9901 §7.1 step 2.d)
 * is a rejected presentation with its reason recorded, not an internal verification error (WAL-1929).
 */
class UnparseablePresentationTest {

    private val nonce = "nonce-1929"
    private val clientId = "redirect_uri:https://verifier.example/response"
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    private fun session() = Json.decodeFromString<Verification2Session>(
        // language=JSON
        """
        {
          "id": "session-1929",
          "setup": {"flow_type": "cross_device", "core_flow": {"dcql_query": {"credentials": [
            {"id": "pid", "format": "dc+sd-jwt", "meta": {"vct_values": ["urn:example:pid"]}}
          ]}}},
          "creationDate": "2026-12-07T08:00:00Z",
          "status": "IN_USE",
          "authorizationRequestUrl": "openid4vp://authorize",
          "requestMode": "REQUEST_URI_SIGNED",
          "authorizationRequest": {
            "response_type": "vp_token", "client_id": "$clientId", "response_mode": "direct_post",
            "response_uri": "https://verifier.example/response", "nonce": "$nonce",
            "client_metadata": {"vp_formats_supported": {"dc+sd-jwt": {}}},
            "dcql_query": {"credentials": [
              {"id": "pid", "format": "dc+sd-jwt", "meta": {"vct_values": ["urn:example:pid"]}}
            ]}
          }
        }
        """.trimIndent()
    )

    @Test
    fun `unknown credential format omits the submitted value`() = runTest {
        val error = assertFailsWith<IllegalArgumentException> {
            id.walt.credentials.CredentialParser.detectAndParse("private credential value")
        }
        assertEquals("Unsupported credential format", error.message)
    }

    @Test
    fun `an SD-JWT with an unsupported _sd_alg is rejected with its parse reason`() = runTest {
        val issuer = JWKKey.generate(KeyType.secp256r1)
        val holder = JWKKey.generate(KeyType.secp256r1)
        val holderJwk = holder.getPublicKey().exportJWKObject()
        val disclosure = base64Url.encode("""["salt-1929","given_name","Alice"]""".encodeToByteArray())
        val credential = issuer.signJws(
            buildJsonObject {
                put("iss", "https://issuer.example"); put("vct", "urn:example:pid")
                put("_sd_alg", "sha-384")
                putJsonArray("_sd") { add(ShaUtils.calculateSha256Base64Url(disclosure)) }
                putJsonObject("cnf") { put("jwk", holderJwk) }
            }.toString().encodeToByteArray(),
            mapOf("typ" to JsonPrimitive("dc+sd-jwt")),
        )
        val keyBinding = holder.signJws(
            buildJsonObject {
                put("aud", clientId); put("nonce", nonce); put("iat", Clock.System.now().epochSeconds)
                put("sd_hash", "unused")
            }.toString().encodeToByteArray(),
            mapOf("typ" to JsonPrimitive("kb+jwt")),
        )

        val session = session()
        val rejection = assertFailsWith<PresentationRejectionException> {
            PresentationVerificationEngine.executeAllVerification(
                vpTokenContents = mapOf("pid" to listOf("$credential~$disclosure~$keyBinding")),
                session = session,
                updateSessionCallback = { s, _, block -> s.block() },
                failSessionCallback = { s, event, update -> update(s, event) { status = Verification2Session.VerificationSessionStatus.FAILED } },
            )
        }

        assertEquals(Verification2Session.VerificationSessionStatus.FAILED, session.status)
        val failure = assertIs<SessionFailure.PresentationValidation>(session.failure)
        assertTrue(failure.reason.startsWith("Presentation could not be parsed: "), failure.reason)
        assertContains(failure.reason, "_sd_alg")
        assertEquals(failure.reason, rejection.message)
    }
}
