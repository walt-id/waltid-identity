package id.walt.openid4vp.conformance

import id.walt.credentials.status.StatusTestIssuer
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.RevocationCheck.STATUS_LIST
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierVariantMatrix
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierStatusEvidence
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection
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
import kotlin.test.assertNotNull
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
            val observed = mutableListOf<AuthenticatedStatusRejection>()
            val accepted = verify(issuer, observed = observed)
            assertEquals(emptyList(), observed)
            assertEquals(SUCCESSFUL, accepted.status)
            assertNull(accepted.failure)
            assertEquals(1, server.requests.get())

            suspend fun redactedViolation(uri: String = server.uri, expectRevoked: Boolean = false): String {
                observed.clear()
                val session = verify(issuer, uri, observed = observed)
                if (expectRevoked) {
                    assertNull(STATUS_LIST.failureReason(session, session.id, "pid", observed.single()))
                } else {
                    assertEquals(emptyList(), observed)
                }
                assertEquals(FAILED, session.status)
                val violation = assertIs<SessionFailure.VcPolicyViolations>(session.failure).violations.single()
                assertEquals("credential-status", violation.policy.id)
                assertNull(violation.result)
                assertContains(assertNotNull(STATUS_LIST.failureReason(session, session.id, "pid")), "without evidence")
                return Json.encodeToString(violation)
            }

            server.body = revoked.encodeToByteArray()
            val rejection = redactedViolation(expectRevoked = true)
            // Same revoked payload with a signature over the clear list.
            server.body = (revoked.substringBeforeLast('.') + "." + valid.substringAfterLast('.')).encodeToByteArray()
            assertEquals(rejection, redactedViolation())
            assertEquals(3, server.requests.get())
            assertEquals(rejection, redactedViolation(server.uri.substringBeforeLast('/') + "/missing"))
        }
    }

    @Test
    fun `a different session, credential or nonce denial cannot establish revocation`() = runTest {
        withStatusListServer("application/statuslist+jwt") { server ->
            val issuer = StatusTestIssuer.create(server.uri)
            server.body = issuer.list(value = 1u).encodeToByteArray()
            val session = verify(issuer)
            assertContains(assertNotNull(STATUS_LIST.failureReason(session, "another-session", "pid")), "this session")
            assertContains(assertNotNull(STATUS_LIST.failureReason(session, session.id, "another-query")), "requested credential")
            val failure = assertIs<SessionFailure.VcPolicyViolations>(session.failure)
            val other = failure.violations.single().copy(credentialIndex = 1)
            val mixed = session.copy(failure = failure.copy(violations = listOf(other)))
            assertContains(assertNotNull(STATUS_LIST.failureReason(mixed, session.id, "pid")), "requested credential")
            val denied = verify(issuer, wrongNonce = true)
            assertIs<SessionFailure.PresentationValidation>(denied.failure)
            assertContains(assertNotNull(STATUS_LIST.failureReason(denied, denied.id, "pid")), "requested credential")
            assertEquals(1, server.requests.get())
        }
    }

    @Test
    fun `only the authenticated revocation for this submission and mechanism can confirm rejection`() = runTest {
        withStatusListServer("application/statuslist+jwt") { server ->
            val issuer = StatusTestIssuer.create(server.uri)
            server.body = issuer.list(value = 1u).encodeToByteArray()
            val observed = mutableListOf<AuthenticatedStatusRejection>()
            val session = verify(issuer, observed = observed)
            val decision = observed.single()
            assertNull(STATUS_LIST.failureReason(session, session.id, "pid", decision))
            for (other in listOf(
                decision.copy(sessionId = "another-session"),
                decision.copy(presentationId = "other"),
                decision.copy(presentationId = ""),
                decision.copy(queryId = "other"),
                decision.copy(credentialIndex = 1),
                decision.copy(mechanism = AuthenticatedStatusRejection.Mechanism.IDENTIFIER_LIST),
            )) {
                assertNotNull(STATUS_LIST.failureReason(session, session.id, "pid", other))
            }
            assertNotNull(STATUS_LIST.failureReason(session.copy(presentationId = null), session.id, "pid", decision))
        }
    }

    @Test
    fun `the runner discards late duplicate and unrelated status decisions`() {
        val evidence = VerifierStatusEvidence()
        val decision = AuthenticatedStatusRejection(
            "session", "presentation", "pid", 0, AuthenticatedStatusRejection.Mechanism.STATUS_LIST,
        )
        assertNull(evidence.observer())
        evidence.begin("cancelled", "session")
        val stale = assertNotNull(evidence.observer())
        assertNull(evidence.finish("cancelled"))
        evidence.begin("retry", "session")
        stale.onRejected(decision)
        val current = assertNotNull(evidence.observer())
        current.onRejected(decision.copy(sessionId = "other"))
        assertNull(evidence.finish("retry"))
        evidence.begin("ambiguous", "session")
        repeat(2) { assertNotNull(evidence.observer()).onRejected(decision) }
        assertNull(evidence.finish("ambiguous"))
        evidence.begin("next", "session")
        assertNotNull(evidence.observer()).onRejected(decision)
        assertNull(evidence.finish("wrong"))
        assertEquals(decision, evidence.finish("next"))
        assertNull(evidence.finish("next"))
        assertNull(evidence.observer())
    }

    @Suppress("DEPRECATION") // The runner supplies its request signing key inline, like OSSVerifier2Manager.
    private suspend fun verify(
        issuer: StatusTestIssuer,
        uri: String = issuer.uri,
        wrongNonce: Boolean = false,
        observed: MutableList<AuthenticatedStatusRejection>? = null,
    ): Verification2Session {
        val session = VerificationSessionCreator.createVerificationSession(
            setup, clientId = setup.core.clientId, key = setup.core.key?.key, x5c = setup.core.x5c,
            urlPrefix = "https://verifier.example", urlHost = "https://suite.example/authorize",
        )
        session.presentationId = "submission"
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
        } catch (e: PresentationRejectionException) {
            observed?.addAll(e.statusRejections)
            assertEquals(FAILED, session.status)
        }
        return Json.decodeFromString(Json.encodeToString(session.publicView()))
    }
}
