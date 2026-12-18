package id.walt.openid4vp.conformance

import id.walt.credentials.CredentialParser
import id.walt.credentials.status.MsoStatusTestIssuer
import id.walt.credentials.status.StatusListTestServer
import id.walt.mdoc.objects.mso.Status
import id.walt.mdoc.objects.mso.UniformResourceIdentifier
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.Oid4vpVerifierVariantPlan
import id.walt.openid4vp.conformance.testplans.plans.vp.verifier.VerifierVariantMatrix
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.X509TrustPolicy
import id.walt.verifier2.data.Verification2Session.DefinedVerificationPolicies
import id.walt.verifier2.handlers.vpresponse.Verifier2SessionCredentialPolicyValidation
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import kotlin.test.Test
import kotlin.test.assertEquals

class VerifierMdlTrustTest {
    private val policies = Oid4vpVerifierVariantPlan(
        VerifierVariantMatrix.haip().single { it.isMdoc }, "https://verifier.example", "suite.example", 8443,
        executionMode = ConformanceExecutionMode.FULL_PLAN,
    ).config.verificationSessionSetup.core.policies.let {
        Json.decodeFromString<DefinedVerificationPolicies>(Json.encodeToString(it))
    }

    @Test
    fun `HAIP mDL session pins only the suite public IACA`() {
        val trust = policies.vc_policies!!.policies.filterIsInstance<X509TrustPolicy>().single()
        val certificate = CertificateFactory.getInstance("X.509").generateCertificate(trust.trustRoots.single().byteInputStream())
        // DER SHA-256 of TestKeysAndCerts.IACA_ROOT_CERT_PEM at suite revision 23353b36957d6466010de767c812d2c91ed37638.
        assertEquals(
            "c659676da39504025a013f12c9aeeeac76ce6f1b8be6751d66b1ae67d405cbec",
            MessageDigest.getInstance("SHA-256").digest(certificate.encoded).toHexString(),
        )
    }

    @Test
    @OptIn(ExperimentalSerializationApi::class)
    fun `leaf-only mDL accepts a sibling list signer and rejects revoked status and unrelated roots`() = runTest {
        val issuer = MsoStatusTestIssuer.create()
        val unrelated = MsoStatusTestIssuer.create()
        val checks = policies.vc_policies!!.policies
        val withoutIaca = policies.copy(vc_policies = VCPolicyList(checks.filterNot { it is X509TrustPolicy }))
        // Substitute only the test IACA so both real signatures can be made with fresh, in-memory keys.
        val localPolicies = policies.copy(vc_policies = VCPolicyList(checks.map {
            if (it is X509TrustPolicy) it.copy(trustRoots = listOf(issuer.ca.encodedPem)) else it
        }))
        withStatusListServer { server ->
            val status = Status(statusList = Status.StatusListInfo(0u, UniformResourceIdentifier(server.uri)))
            val mdoc = issuer.credential(status, includeCa = false)
            val credential = CredentialParser.detectAndParse(requireNotNull(mdoc.signed)).second

            suspend fun verify(body: ByteArray, configured: DefinedVerificationPolicies = localPolicies): Map<String, Boolean> {
                server.body = body
                val before = server.requests.get()
                val results = Verifier2SessionCredentialPolicyValidation.validateCredentialPolicies(
                    policies = configured,
                    validatedCredentials = mapOf("my_mdl" to listOf(credential)),
                )
                assertEquals(before + 1, server.requests.get(), "Verifier must fetch the signed list for this case")
                return results.vcPolicies.associate { it.policy.id to it.success }
            }

            val accepted = mapOf("signature" to true, "x509-trust" to true, "credential-status" to true)
            val statusRejected = accepted + ("credential-status" to false)
            val clear = issuer.statusList(server.uri, value = 0u)
            assertEquals(statusRejected - "x509-trust", verify(clear, withoutIaca))
            assertEquals(accepted, verify(clear))
            assertEquals(statusRejected, verify(issuer.statusList(server.uri, value = 1u)))
            assertEquals(statusRejected, verify(unrelated.statusList(server.uri, value = 0u)))
            assertEquals(statusRejected + ("x509-trust" to false), verify(clear, policies))
        }
    }

    private suspend fun withStatusListServer(check: suspend (StatusListTestServer) -> Unit) {
        // The status fetcher requires explicit loopback permission for the local HTTP fixture.
        val previous = PrivateNetworkGuardSettings.allowLoopback
        val explicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        try {
            PrivateNetworkGuardSettings.allowLoopback = true
            StatusListTestServer("application/statuslist+cwt").use { check(it) }
        } finally {
            if (explicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }
}
