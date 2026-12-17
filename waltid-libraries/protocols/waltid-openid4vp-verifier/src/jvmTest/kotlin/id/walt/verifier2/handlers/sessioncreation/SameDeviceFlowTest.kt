package id.walt.verifier2.handlers.sessioncreation

import id.walt.policies2.vc.CredentialPolicyResult
import id.walt.policies2.vc.policies.WebhookPolicy
import id.walt.verifier2.verification2.Verifier2PolicyResults
import kotlinx.serialization.json.JsonPrimitive
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.SameDeviceFlowSetup
import id.walt.verifier2.data.UrlConfig
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.Verification2Session.VerificationSessionRedirects
import id.walt.verifier2.data.VerificationSessionSetup
import io.ktor.http.Url
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.serialization.json.jsonObject
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Same-device uses the shared direct-post verifier while preserving its required return configuration. */
class SameDeviceFlowTest {
    private val redirects = VerificationSessionRedirects(
        successRedirectUri = Url("https://example.com/success"),
        errorRedirectUri = Url("https://example.com/error"),
    )

    @Test
    fun `same device creates a direct post session with redirects`() = runTest {
        val setup = SameDeviceFlowSetup(GeneralFlowConfig(), UrlConfig(), redirects = redirects)
        val session = VerificationSessionCreator.createVerificationSession(
            setup, clientId = null,
            urlPrefix = "https://verifier.example/verification-session", urlHost = "openid4vp://authorize",
        )
        assertEquals(OpenID4VPResponseMode.DIRECT_POST, session.authorizationRequest.responseMode)
        assertEquals(redirects, session.redirects)
        assertEquals("https://verifier.example/verification-session/${session.id}/response", session.authorizationRequest.responseUri)
        assertNull(session.authorizationRequest.redirectUri)
        val restored = Json.decodeFromString<Verification2Session>(Json.encodeToString(session))
        assertIs<SameDeviceFlowSetup>(restored.setup)
        assertEquals(session.redirects, restored.redirects)
    }

    @Test
    fun `cross device retains browser redirects and uses direct post`() = runTest {
        val session = VerificationSessionCreator.createVerificationSession(
            CrossDeviceFlowSetup(GeneralFlowConfig(), redirects = redirects), clientId = null,
            urlPrefix = "https://verifier.example/verification-session", urlHost = "openid4vp://authorize",
        )
        assertEquals(redirects, session.redirects)
        assertEquals(OpenID4VPResponseMode.DIRECT_POST, session.authorizationRequest.responseMode)
        assertNotNull(session.authorizationRequest.responseUri)
        assertNull(session.authorizationRequest.redirectUri)
    }

    @Test
    fun `documented JSON names deserialize and URL configuration defaults`() {
        val setup = Json.decodeFromString<VerificationSessionSetup>("""{
            "flow_type":"same_device", "core_flow":{},
            "redirects":{"success_redirect_uri":"https://example.com/success"}
        }""")
        assertIs<SameDeviceFlowSetup>(setup)
        assertEquals(UrlConfig(), setup.urlConfig)
        assertEquals(redirects.successRedirectUri, setup.redirects.successRedirectUri)
        val serialized = Json.encodeToJsonElement(VerificationSessionSetup.serializer(), setup).jsonObject
        assertTrue("core_flow" in serialized)
        assertTrue("core" !in serialized && "urlConfig" !in serialized)
    }

    @Test
    fun `same device requires redirects`() {
        assertFailsWith<SerializationException> {
            Json.decodeFromString<VerificationSessionSetup>("""{"flow_type":"same_device","core_flow":{}}""")
        }
    }

    @Test
    fun `empty and error only redirects cannot create same device sessions`() {
        for (redirects in listOf(VerificationSessionRedirects(), VerificationSessionRedirects(errorRedirectUri = Url("https://example.com/error")))) {
            assertFailsWith<IllegalArgumentException> { SameDeviceFlowSetup(GeneralFlowConfig(), redirects = redirects) }
        }
    }

    @Test
    fun `completion code survives restart and is absent from every public view`() = runTest {
        val session = VerificationSessionCreator.createVerificationSession(
            SameDeviceFlowSetup(GeneralFlowConfig(), redirects = redirects), clientId = null,
            urlPrefix = "https://verifier.example/verification-session", urlHost = "openid4vp://authorize",
        ).apply {
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL
            responseCode = "wallet-browser-secret"
            responseCodeExpiresAt = Clock.System.now() + 5.minutes
            statusReason = "private outcome detail"
        }
        val restored = Json.decodeFromString<Verification2Session>(Json.encodeToString(session))
        assertNull(restored.publicView().responseCode)
        assertNull(restored.publicView().statusReason)
        assertFailsWith<IllegalArgumentException> { restored.completionView(null) }
        assertFailsWith<IllegalArgumentException> { restored.completionView("wrong") }
        val completed = restored.completionView("wallet-browser-secret")
        assertNull(completed.responseCode)
        assertEquals("private outcome detail", completed.statusReason)
        assertEquals("wallet-browser-secret", restored.responseCode)
    }

    @Test
    fun `successful completion redacts nested policy credentials without changing stored results`() = runTest {
        val webhook = WebhookPolicy("https://example.com/policy", "secret-user", "secret-password", "secret-token")
        val result = CredentialPolicyResult(webhook, success = true, result = JsonPrimitive("accepted"))
        val session = VerificationSessionCreator.createVerificationSession(
            SameDeviceFlowSetup(GeneralFlowConfig(), redirects = redirects), clientId = null,
            urlPrefix = "https://verifier.example/verification-session", urlHost = "openid4vp://authorize",
        ).apply {
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL
            responseCode = "completion-code"
            responseCodeExpiresAt = Clock.System.now() + 5.minutes
            policyResults = Verifier2PolicyResults(emptyMap(), listOf(result), mapOf("requested" to listOf(result)))
        }
        val restored = Json.decodeFromString<Verification2Session>(Json.encodeToString(session))
        val completed = restored.completionView("completion-code")
        val serialized = Json.encodeToString(completed)
        for (secret in listOf("secret-user", "secret-password", "secret-token")) {
            assertTrue(secret !in serialized, "Completion contains policy credentials")
        }
        assertTrue(completed.policyResults!!.overallSuccess)
        assertEquals(JsonPrimitive("accepted"), completed.policyResults!!.vcPolicies.single().result)
        assertEquals(JsonPrimitive("accepted"), completed.policyResults!!.specificVcPolicies.getValue("requested").single().result)
        assertEquals(webhook, restored.policyResults!!.vcPolicies.single().policy)
    }

    @Test
    fun `public structured failure redacts policy credentials without changing stored evidence`() = runTest {
        val webhook = WebhookPolicy("https://example.com/policy", "failure-user", "failure-password", "failure-token")
        val denial = JsonPrimitive("private decision")
        val violation = CredentialPolicyResult(webhook, success = false, result = denial, error = "Denied")
        val session = VerificationSessionCreator.createVerificationSession(
            CrossDeviceFlowSetup(GeneralFlowConfig()), clientId = null,
            urlPrefix = "https://verifier.example/verification-session", urlHost = "openid4vp://authorize",
        ).apply {
            status = Verification2Session.VerificationSessionStatus.FAILED
            failure = SessionFailure.VcPolicyViolations("Policy failed", listOf(violation))
        }
        val restored = Json.decodeFromString<Verification2Session>(Json.encodeToString(session))
        val view = restored.publicView()
        for (secret in listOf("failure-user", "failure-password", "failure-token")) {
            assertTrue(secret !in Json.encodeToString(view))
        }
        val publicFailure = assertIs<SessionFailure.VcPolicyViolations>(view.failure)
        assertEquals("Credential did not pass the 'webhook' policy", publicFailure.violations.single().error)
        val relyingParty = restored.relyingPartyView()
        val disclosed = assertIs<SessionFailure.VcPolicyViolations>(relyingParty.failure).violations.single()
        assertEquals(denial, disclosed.result)
        assertEquals("Denied", disclosed.error)
        assertTrue("failure-password" !in Json.encodeToString(relyingParty))
        restored.copyWithWebhookGeneration().apply {
            deletePII()
            val purged = assertIs<SessionFailure.VcPolicyViolations>(relyingPartyView().failure).violations.single()
            assertNull(purged.result)
            assertEquals(publicFailure.violations.single().error, purged.error)
        }
        assertEquals("Denied", violation.error)
        assertEquals(webhook, assertIs<SessionFailure.VcPolicyViolations>(restored.failure).violations.single().policy)
    }

    @Test
    fun `completion expiry survives restart and is independent of record retention`() = runTest {
        val now = Clock.System.now()
        val session = VerificationSessionCreator.createVerificationSession(
            SameDeviceFlowSetup(GeneralFlowConfig(), redirects = redirects), clientId = null,
            urlPrefix = "https://verifier.example/verification-session", urlHost = "openid4vp://authorize",
        ).apply {
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL
            responseCode = "short-lived-code"
            responseCodeExpiresAt = now + 5.minutes
        }
        val restored = Json.decodeFromString<Verification2Session>(Json.encodeToString(session))
        repeat(2) { assertEquals(restored.status, restored.completionView("short-lived-code", now).status) }
        assertFailsWith<IllegalArgumentException> { restored.completionView("short-lived-code", now + 5.minutes) }
        assertFailsWith<IllegalArgumentException> { restored.completionView("short-lived-code", now + 6.minutes) }
        assertNotNull(restored.retentionDate)
        assertNull(restored.publicView().responseCodeExpiresAt)
        assertEquals("short-lived-code", restored.responseCode)
        restored.responseCodeExpiresAt = null
        assertFailsWith<IllegalArgumentException> { restored.completionView("short-lived-code", now) }
        restored.deletePII()
        assertNull(restored.responseCode)
        assertNull(restored.responseCodeExpiresAt)
    }

    @Test
    fun `same device requires a response URL prefix`() = runTest {
        val error = assertFailsWith<IllegalArgumentException> {
            VerificationSessionCreator.createVerificationSession(
                SameDeviceFlowSetup(GeneralFlowConfig(), redirects = redirects), clientId = null,
                urlPrefix = null, urlHost = "openid4vp://authorize",
            )
        }
        assertEquals("urlPrefix is required for same-device and cross-device flows", error.message)
    }

    @Test
    fun `encrypted same device responses use direct post JWT`() = runTest {
        val session = VerificationSessionCreator.createVerificationSession(
            SameDeviceFlowSetup(GeneralFlowConfig(encryptedResponse = true), redirects = redirects), clientId = null,
            urlPrefix = "https://verifier.example/verification-session", urlHost = "openid4vp://authorize",
        )
        assertEquals(OpenID4VPResponseMode.DIRECT_POST_JWT, session.authorizationRequest.responseMode)
        assertEquals(redirects, session.redirects)
    }
}
