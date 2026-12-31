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
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierVariantMatrix
import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.AuthenticatedStatusRejection
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.PolicyServiceKey
import id.walt.policies2.vc.policies.StatusDecisionObserver
import id.walt.policies2.vc.policies.StatusPolicy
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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*

class VerifierIdentifierListTest {
    @TempDir lateinit var root: Path
    private val variant = VerifierVariantMatrix.haip().single { it.isMdoc }
    private val plan = Oid4vpVerifierVariantPlan(
        variant, "https://verifier.example", "suite.example", 443, executionMode = FULL_PLAN,
    )

    @Test
    fun `a listed identifier and an unauthorized signer produce indistinguishable verifier failures`() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        val trust = X509TrustPolicy(listOf(issuer.ca.encodedPem))
        val policies = plan.config.verificationSessionSetup.core.policies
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
            val context = PolicyExecutionContext(mapOf(
                PolicyServiceKey.STATUS_LIST_SIGNER_AUTHORIZER to trust.statusListSignerAuthorizer(),
            ))
            val policy = assertIs<StatusPolicy>(violation.policy)
            checkRunner(violation) { observer, authorized ->
                server.body = if (authorized) listed else unauthorized
                val result = policy.verifyAndReportRevocation(credential, context, emptyList()) { mechanism ->
                    observer.onRejected(AuthenticatedStatusRejection("session", "submission", "my_mdl", 0, mechanism))
                }
                assertTrue(result.isFailure)
            }
        }
    }

    // The offline HTTP fixture carries the actual policy violation through the public session view.
    private suspend fun checkRunner(
        violation: CredentialPolicyResult,
        evaluate: suspend (StatusDecisionObserver, Boolean) -> Unit,
    ) {
        val module = "oid4vp-1final-verifier-present-credential-on-identifier-list"
        val session = Verification2Session(
            id = "session", setup = plan.config.verificationSessionSetup, status = FAILED,
            presentationId = "submission",
            authorizationRequest = AuthorizationRequest(dcqlQuery = plan.config.verificationSessionSetup.core.dcqlQuery),
            authorizationRequestUrl = null,
            requestMode = Verification2Session.RequestMode.REQUEST_URI_SIGNED,
            failure = SessionFailure.VcPolicyViolations("", listOf(violation)),
        )
        val result = plan.runWithPassingSuite(root, module, session)
        assertEquals(FAILED, result.verifierStatus)
        assertNull(result.blockerReason)
        assertNull(result.skipReason)
        assertContains(assertNotNull(result.errorMessage), "authenticated identifier-list membership")
        assertFalse(result.isAccepted(mode = FULL_PLAN))

        for (authorized in listOf(false, true)) {
            val observed = plan.runWithPassingSuite(root.resolve("authorized-$authorized"), module, session) { evidence ->
                evaluate(assertNotNull(evidence.observer()), authorized)
            }
            assertEquals(authorized, observed.isAccepted(mode = FULL_PLAN))
            assertEquals(if (authorized) "IDENTIFIER_LIST" else null, observed.confirmedVerifierRejection)
        }
    }
}
