@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.openid4vp.conformance

import id.walt.credentials.CredentialParser
import id.walt.credentials.formats.MdocsCredential
import id.walt.credentials.status.CheckFailure
import id.walt.credentials.status.CredentialStatusException
import id.walt.credentials.status.MsoStatusTestIssuer
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode.FULL_PLAN
import id.walt.openid4vp.conformance.report.isAccepted
import id.walt.openid4vp.conformance.testplans.http.ConformanceInterface
import id.walt.openid4vp.conformance.testplans.httpdata.CreateTestPlanResponse.Module
import id.walt.openid4vp.conformance.testplans.httpdata.TestRunInfo
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierVariantMatrix
import id.walt.openid4vp.conformance.testplans.runner.TestPlanRunner
import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.X509TrustPolicy
import id.walt.policies2.vc.policies.status.CredentialFetcher
import id.walt.policies2.vc.policies.status.StatusListContent
import id.walt.policies2.vc.policies.status.entry.MDocEntryExtractor
import id.walt.policies2.vc.policies.status.validator.MsoIdentifierListValidator
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus.FAILED
import id.walt.verifier2.handlers.vpresponse.Verifier2SessionCredentialPolicyValidation
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*
import kotlin.time.Instant

class VerifierIdentifierListTest {
    @TempDir lateinit var root: Path
    private val variant = VerifierVariantMatrix.haip().single { it.isMdoc }
    private val config = Oid4vpVerifierVariantPlan(
        variant, "https://verifier.example", "suite.example", 443, executionMode = FULL_PLAN,
    ).config

    @Test
    fun `a listed identifier and an unauthorized signer produce indistinguishable verifier failures`() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        val trust = X509TrustPolicy(listOf(issuer.ca.encodedPem))
        val policies = config.verificationSessionSetup.core.policies
        val local = policies.copy(vc_policies = VCPolicyList(policies.vc_policies!!.policies.map {
            if (it is X509TrustPolicy) trust else it
        }))
        withStatusListServer("application/identifierlist+cwt") { server ->
            val id = byteArrayOf(0, 1, 2, -1)
            val other = byteArrayOf(0, 1, 2, -2)
            val status = Status(identifierList = Status.IdentifierListInfo(id, UniformResourceIdentifier(server.uri)))
            val mdoc = issuer.credential(status, includeCa = false)
            val credential = assertIs<MdocsCredential>(CredentialParser.detectAndParse(requireNotNull(mdoc.signed)).second)
            val clear = issuer.identifierList(server.uri, listOf(other))
            val listed = issuer.identifierList(server.uri, listOf(other, id))
            val unauthorized = issuer.identifierList(server.uri, listOf(other), certificate = issuer.unrelatedCertificate())

            // Establish the fixtures independently. These values cannot stand in for the verifier's decision.
            val entry = requireNotNull(MDocEntryExtractor().extractIdentifierList(credential))
            HttpClient(MockEngine { error("Expected the supplied list bytes") }).use { client ->
                CredentialFetcher(client).use { fetcher ->
                    val validator = MsoIdentifierListValidator(fetcher)
                    suspend fun evaluate(body: ByteArray) = validator.evaluate(
                        entry, credential, trust.statusListSignerAuthorizer(), StatusListContent.Binary(body),
                    )
                    assertEquals(0u, evaluate(clear).getOrThrow().value)
                    assertEquals(1u, evaluate(listed).getOrThrow().value)
                    val failure = assertIs<CredentialStatusException>(evaluate(unauthorized).exceptionOrNull())
                    assertEquals(CheckFailure.Reason.UNAUTHORIZED_SIGNER, failure.reason)
                }
            }

            suspend fun verify(body: ByteArray): CredentialPolicyResult {
                server.body = body
                val before = server.requests.get()
                val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                    local, mapOf("my_mdl" to listOf(credential)),
                ).vcPolicies
                assertEquals(before + 1, server.requests.get())
                val otherChecks = results.filter { it.policy.id != "credential-status" }
                assertEquals(listOf("signature", "x509-trust"), otherChecks.map { it.policy.id })
                assertTrue(otherChecks.all { it.success })
                return results.single { it.policy.id == "credential-status" }
            }
            assertTrue(verify(clear).success)
            val violation = verify(listed)
            assertFalse(violation.success)
            assertNull(violation.result)
            assertEquals(Json.encodeToString(violation), Json.encodeToString(verify(unauthorized)))
            checkRunner(violation)
        }
    }

    // The offline HTTP fixture carries the actual policy violation through the public session view.
    private suspend fun checkRunner(violation: CredentialPolicyResult) {
        val module = "oid4vp-1final-verifier-present-credential-on-identifier-list"
        val info = TestRunInfo(
            id = "instance", testId = "instance", testName = module, variant = variant.testPlanCreationVariant(),
            started = Instant.parse("2026-01-01T00:00:00Z"), config = JsonObject(emptyMap()),
            owner = TestRunInfo.Owner("local", "test"), planId = "plan", status = "WAITING", result = null, version = "5.3.4",
        )
        val session = Verification2Session(
            id = "session", setup = config.verificationSessionSetup, status = FAILED,
            authorizationRequest = AuthorizationRequest(), authorizationRequestUrl = null,
            requestMode = Verification2Session.RequestMode.REQUEST_URI_SIGNED,
            failure = SessionFailure.VcPolicyViolations("", listOf(violation)),
        )
        var presented = false
        HttpClient(MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/api/runner" -> {
                    assertEquals(module, request.url.parameters["test"])
                    """{"id":"instance","name":"$module","url":"https://suite.example/test"}"""
                }
                "/api/info/instance" -> Json.encodeToString(
                    if (presented) info.copy(status = "FINISHED", result = "PASSED") else info,
                )
                "/api/runner/instance" -> """{"id":"instance","name":"$module","created":"${info.started}","updated":"${info.started}",
                    "owner":{"iss":"local","sub":"test"},"browser":{"show_qr_code":false},
                    "exposed":{"authorization_endpoint":"https://suite.example/authorize"}}"""
                "/verification-session/create" ->
                    """{"sessionId":"session","bootstrapAuthorizationRequestUrl":"https://suite.example/present"}"""
                "/present" -> {
                    presented = true
                    "{}"
                }
                "/verification-session/session/info" -> Json.encodeToString(session.publicView())
                else -> error("Unexpected request")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) {
            install(ContentNegotiation) { json() }
            defaultRequest { contentType(ContentType.Application.Json) }
        }.use { client ->
            val runner = TestPlanRunner(
                config, client, "suite.example", 443,
                conformance = ConformanceInterface("suite.example", 443, client), conformanceHttp = client,
            )
            val result = runner.runModuleRetryingTransport(
                info.planId, 0, Module(module, variant = info.variant), FULL_PLAN, root.toString(),
            )
            assertTrue(presented)
            assertEquals("instance", result.conformanceTestId)
            assertEquals("FINISHED", result.conformanceStatus)
            assertEquals("PASSED", result.conformanceResult)
            assertEquals(FAILED, result.verifierStatus)
            assertNull(result.blockerReason)
            assertNull(result.skipReason)
            assertContains(assertNotNull(result.errorMessage), "authenticated identifier-list membership")
            assertFalse(result.isAccepted(mode = FULL_PLAN))
        }
    }
}
