package id.walt.verifier2.w3c

import id.walt.credentials.formats.DigitalCredential
import id.walt.policies2.vc.VCPolicyList
import id.walt.policies2.vc.policies.WebhookPolicy
import id.walt.verifier2.data.SessionEvent
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.events.Verifier2WebhookRecorder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WebhookPolicyHttpTest {
    private data class Reply(val status: Int, val body: String, val error: String?)

    @Test
    fun fixedPolicyEndpointReceivesSessionIdAndReportsJsonDenialsToCallback() {
        val genericError = "Credential did not pass the 'webhook' policy"
        val replies = listOf(
            Reply(200, """{"decision":"denied"}""", null),
            Reply(403, """{"reason":"pending","message":"needs review","error":"later","details":{"ref":7}}""", "pending"),
            Reply(409, """{"reason":" ","message":"needs review","error":"later"}""", "needs review"),
            Reply(422, """{"reason":17,"message":null,"error":"invalid"}""", "invalid"),
            Reply(403, """["denied",{"ref":7}]""", genericError),
            Reply(503, "unreadable upstream response", genericError),
        )
        val pending = ConcurrentLinkedQueue(replies)
        val requests = ConcurrentLinkedQueue<Pair<List<String>?, String>>()
        Verifier2WebhookRecorder().start().use { callback ->
            val url = callback.policyEndpoint { call ->
                call.use {
                    requests.add(it.requestHeaders["X-Verification-Session-Id"] to it.requestBody.reader().readText())
                    val reply = pending.remove()
                    val bytes = reply.body.encodeToByteArray()
                    it.responseHeaders.set("Content-Type", "application/json")
                    it.sendResponseHeaders(reply.status, bytes.size.toLong())
                    it.responseBody.write(bytes)
                }
            }
            val policy = WebhookPolicy(url)
            val policies = Verification2Session.DefinedVerificationPolicies(vc_policies = VCPolicyList(listOf(policy)))
            runW3cPolicyHttpCases(replies.map { reply ->
                W3cPolicyHttpCase("HTTP ${reply.status}: ${reply.error}", reply.error == null, policies) { public ->
                    val (ids, credential) = requests.remove()
                    assertEquals(listOf(public.id), ids)
                    assertNotNull(Json.decodeFromString<DigitalCredential>(credential).signed)
                    val terminal = SessionEvent.credential_policy_results_available
                    val update = callback.awaitEvents(public.id, event = terminal).single { it.event == terminal.name }
                    val notified = Json.decodeFromJsonElement<Verification2Session>(update.session)
                    val entry = notified.policyResults!!.vcPolicies.single { it.policy is WebhookPolicy }
                    assertEquals(reply.error == null, entry.success)
                    assertEquals(reply.error, entry.error)
                    val expected = if (reply.status == 503) null else Json.parseToJsonElement(reply.body)
                    assertEquals(expected, entry.result)
                    if (!entry.success) {
                        val violation = (notified.failure as SessionFailure.VcPolicyViolations).violations.single()
                        assertEquals(entry, violation)
                        val publicEntry = public.policyResults!!.vcPolicies.single { it.policy is WebhookPolicy }
                        assertFalse(publicEntry.success)
                        assertNull(publicEntry.result)
                        assertEquals(genericError, publicEntry.error)
                    }
                }
            }, webhook = callback)
        }
    }
}
