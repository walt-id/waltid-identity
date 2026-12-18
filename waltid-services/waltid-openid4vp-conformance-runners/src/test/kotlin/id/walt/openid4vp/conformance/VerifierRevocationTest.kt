package id.walt.openid4vp.conformance

import id.walt.credentials.status.StatusTestIssuer
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.ConformanceVerifierPolicies.revocationFailureReason
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierVariantMatrix
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus.FAILED
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus.SUCCESSFUL
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreator
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.PresentationRejectionException
import id.walt.verifier2.verification2.PresentationVerificationEngine
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Clock

class VerifierRevocationTest {
    private val setup = Oid4vpVerifierVariantPlan(
        VerifierVariantMatrix.haip().single { !it.isMdoc }, "https://verifier.example", "suite.example", 8443,
        executionMode = ConformanceExecutionMode.FULL_PLAN,
    ).config.verificationSessionSetup

    @Test
    fun `revoked entry, bad list signature and unavailable list yield indistinguishable redacted violations`() = runTest {
        withStatusListServer("application/statuslist+jwt") { server ->
            val issuer = StatusTestIssuer.create(server.uri)
            val valid = issuer.list(value = 0u)
            val revoked = issuer.list(value = 1u)
            server.body = valid.encodeToByteArray()
            val accepted = verify(issuer)
            assertEquals(SUCCESSFUL, accepted.status)
            assertNull(accepted.failure)
            assertEquals(1, server.requests.get())

            suspend fun unresolved(uri: String = server.uri): String {
                val session = verify(issuer, uri)
                assertEquals(FAILED, session.status)
                val violation = assertIs<SessionFailure.VcPolicyViolations>(session.failure).violations.single()
                assertEquals("credential-status", violation.policy.id)
                assertNull(violation.result)
                assertContains(revocationFailureReason(session, session.id, "pid"), "without evidence")
                return Json.encodeToString(violation)
            }

            server.body = revoked.encodeToByteArray()
            val rejection = unresolved()
            // Same revoked payload with a signature over the clear list.
            server.body = (revoked.substringBeforeLast('.') + "." + valid.substringAfterLast('.')).encodeToByteArray()
            assertEquals(rejection, unresolved())
            assertEquals(3, server.requests.get())
            assertEquals(rejection, unresolved(server.uri.substringBeforeLast('/') + "/missing"))
        }
    }

    @Test
    fun `a different session, credential or nonce denial cannot establish revocation`() = runTest {
        withStatusListServer("application/statuslist+jwt") { server ->
            val issuer = StatusTestIssuer.create(server.uri)
            server.body = issuer.list(value = 1u).encodeToByteArray()
            val session = verify(issuer)
            assertContains(revocationFailureReason(session, "another-session", "pid"), "this session")
            assertContains(revocationFailureReason(session, session.id, "another-query"), "requested credential")
            val failure = assertIs<SessionFailure.VcPolicyViolations>(session.failure)
            val other = failure.violations.single().copy(credentialIndex = 1)
            val mixed = session.copy(failure = failure.copy(violations = listOf(other)))
            assertContains(revocationFailureReason(mixed, session.id, "pid"), "requested credential")
            val denied = verify(issuer, wrongNonce = true)
            assertIs<SessionFailure.PresentationValidation>(denied.failure)
            assertContains(revocationFailureReason(denied, denied.id, "pid"), "requested credential")
            assertEquals(1, server.requests.get())
        }
    }

    @Suppress("DEPRECATION") // The runner supplies its request signing key inline, like OSSVerifier2Manager.
    private suspend fun verify(
        issuer: StatusTestIssuer,
        uri: String = issuer.uri,
        wrongNonce: Boolean = false,
    ): Verification2Session {
        val session = VerificationSessionCreator.createVerificationSession(
            setup, clientId = setup.core.clientId, key = setup.core.key?.key, x5c = setup.core.x5c,
            urlPrefix = "https://verifier.example", urlHost = "https://suite.example/authorize",
        )
        val holder = JWKKey.generate(KeyType.secp256r1)
        val holderJwk = holder.getPublicKey().exportJWKObject()
        val credential = issuer.sign(buildJsonObject {
            put("iss", issuer.did)
            put("vct", "urn:eudi:pid:1")
            put("given_name", "Example")
            put("family_name", "Example")
            put("birthdate", "1990-01-01")
            putJsonObject("cnf") { put("jwk", holderJwk) }
            putJsonObject("status") {
                putJsonObject("status_list") {
                    put("idx", 0)
                    put("uri", uri)
                }
            }
        }, "dc+sd-jwt") + "~"
        val binding = holder.signJws(
            buildJsonObject {
                put("aud", session.authorizationRequest.clientId)
                put("nonce", if (wrongNonce) "wrong" else session.authorizationRequest.nonce)
                put("iat", Clock.System.now().epochSeconds)
                put("sd_hash", ShaUtils.calculateSha256Base64Url(credential))
            }.toString().encodeToByteArray(),
            mapOf("typ" to JsonPrimitive("kb+jwt")),
        )
        try {
            PresentationVerificationEngine.executeAllVerification(
                vpTokenContents = mapOf("pid" to listOf(credential + binding)),
                session = session,
                updateSessionCallback = { s, _, block -> s.block() },
                failSessionCallback = { s, event, update -> update(s, event) { status = FAILED } },
            )
        } catch (_: PresentationRejectionException) {
            assertEquals(FAILED, session.status)
        }
        return Json.decodeFromString(Json.encodeToString(session.publicView()))
    }
}
