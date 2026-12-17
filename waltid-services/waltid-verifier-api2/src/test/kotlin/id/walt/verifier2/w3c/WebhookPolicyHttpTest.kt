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
import java.net.URLDecoder
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WebhookPolicyHttpTest {
    private data class Reply(
        val status: Int,
        val body: String,
        val error: String?,
        val expectedBody: String? = body,
    )

    @Test
    fun providerRecoversCustomSessionIdsFromFixedEndpoint() {
        val examples = mapOf(
            "ref-12" to "ref-12",
            "審査-6" to "%E5%AF%A9%E6%9F%BB-6",
            " ref-12" to "%20ref-12",
            "ref+12" to "ref%2B12",
        )
        Verifier2WebhookRecorder().start().use { recorder ->
            val received = ConcurrentLinkedQueue<String>()
            val url = recorder.policyEndpoint { exchange ->
                exchange.use {
                    received.add(it.requestHeaders.getValue("X-Verification-Session-Id").single())
                    it.responseHeaders.set("Content-Type", "application/json")
                    it.sendResponseHeaders(200, 2)
                    it.responseBody.write("{}".encodeToByteArray())
                }
            }
            val policies = Verification2Session.DefinedVerificationPolicies(vc_policies = VCPolicyList(listOf(WebhookPolicy(url))))
            runW3cPolicyHttpCases(examples.map { (id, expectedHeader) ->
                W3cPolicyHttpCase("session ID '$id'", true, policies, sessionId = id) { session ->
                    val header = received.remove()
                    assertEquals(expectedHeader, header)
                    assertEquals(id, URLDecoder.decode(header, Charsets.UTF_8))
                    assertEquals(id, session.id)
                }
            })
        }
    }

    @Test
    fun fixedPolicyEndpointReceivesSessionIdAndReportsJsonDenialsToCallback() {
        val genericError = "Credential did not pass the 'webhook' policy"
        val prefix = "a".repeat(1023)
        val exact = "b".repeat(1022) + "🧭"
        val descriptor = """{"type":"string","length":1026,"truncated":true,"prefix":"$prefix"}"""
        val replies = listOf(
            Reply(200, """{"decision":"denied"}""", null),
            Reply(403, """{"reason":"pending","message":"needs review","error":"later","details":{"ref":7}}""", "pending"),
            Reply(409, """{"reason":" ","message":"needs review","error":"later"}""", "needs review"),
            Reply(422, """{"reason":17,"message":null,"error":"invalid"}""", "invalid"),
            Reply(403, """["denied",{"ref":7}]""", genericError),
            Reply(503, "unreadable upstream response", genericError, expectedBody = null),
            Reply(
                403, """{"reason":"${prefix}🧭!"}""", prefix,
                expectedBody = """{"reason":$descriptor}""",
            ),
            Reply(
                403, """{"reason":"pending","details":{"note":"${prefix}🧭!","label":"$exact"}}""", "pending",
                expectedBody = """{"reason":"pending","details":{"note":$descriptor,"label":"$exact"}}""",
            ),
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
            runW3cPolicyHttpCases(replies.mapIndexed { index, reply ->
                W3cPolicyHttpCase("HTTP ${reply.status} response ${index + 1}", reply.error == null, policies) { public ->
                    val (ids, credential) = requests.remove()
                    assertEquals(listOf(public.id), ids)
                    assertNotNull(Json.decodeFromString<DigitalCredential>(credential).signed)
                    val terminal = SessionEvent.credential_policy_results_available
                    val update = callback.awaitEvents(public.id, event = terminal).single { it.event == terminal.name }
                    val notified = Json.decodeFromJsonElement<Verification2Session>(update.session)
                    val entry = notified.policyResults!!.vcPolicies.single { it.policy is WebhookPolicy }
                    assertEquals(reply.error == null, entry.success)
                    assertEquals(reply.error, entry.error)
                    val expected = reply.expectedBody?.let(Json::parseToJsonElement)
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
