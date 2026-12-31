package id.walt.mcp

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.ClientOptions
import io.modelcontextprotocol.kotlin.sdk.testing.ChannelTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ClientCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.ElicitResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.net.ConnectException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

@OptIn(ExperimentalMcpApi::class)
class WaltidMcpServerTest {
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    private val consentMessages = CopyOnWriteArrayList<String>()

    @Test
    fun `lists profiles without subject data or keys`() = withClient({
        """[{"profileId":"pid","name":"PID","credentialConfigurationId":"pid_sd","issuerDid":"did:jwk:abc",
            "issuerKey":{"type":"redacted"},"credentialData":{"family_name":"Doe"}}]"""
    }) { client ->
        assertEquals(
            """[{"profileId":"pid","name":"PID","credentialConfigurationId":"pid_sd","issuerDid":"did:jwk:abc"}]""",
            client.call("issuer_list_profiles").text(),
        )
        assertEquals("http://issuer/issuer2/profiles", requests.single().first)
    }

    @Test
    fun `creates an offer with claim overrides`() = withClient({
        """{"offerId":"s1","profileId":"pid","expiresAt":1,"credentialOffer":"openid-credential-offer://x"}"""
    }) { client ->
        val result = client.call(
            "issuer_create_offer", mapOf("profileId" to "pid", "credentialData" to mapOf("given_name" to "Alice")),
        )
        assertEquals("s1", result.json().string("sessionId"))
        assertEquals("openid-credential-offer://x", result.json().string("offerUrl"))
        assertEquals(
            """{"profileId":"pid","authMethod":"PRE_AUTHORIZED","runtimeOverrides":{"credentialData":{"given_name":"Alice"}}}""",
            requests.single().second,
        )
    }

    @Test
    fun `returns presented claims only on request`() = withClient({
        """{"id":"v1","status":"SUCCESSFUL","presented_raw_data":{"vpToken":"raw"},
            "policy_results":{"vc_policies":[{"policy":{"policy":"signature"},"success":true,"result":{"given_name":"Alice"}}]},
            "presented_credentials":{"pid":[{"credentialData":{"given_name":"Alice"},"signed":"raw"}]}}"""
    }) { client ->
        val summary = client.call("verifier_get_session", mapOf("sessionId" to "v1")).text()
        assertEquals(
            """{"sessionId":"v1","status":"SUCCESSFUL","policies":[{"policy":"signature","success":true}]}""", summary,
        )
        val full = client.call("verifier_get_session", mapOf("sessionId" to "v1", "includeClaims" to true)).text()
        assertContains(full, """"claims":{"pid":[{"given_name":"Alice"}]}""")
        assertFalse("raw" in full)
    }

    @Test
    fun `rejects IDs that would change the path`() = withClient({ "{}" }) { client ->
        for (id in listOf("../profiles", "..", "a/b", "a?b", "")) {
            val result = client.call("issuer_get_session", mapOf("sessionId" to id))
            assertEquals(true, result.isError, id)
        }
        assertEquals(emptyList<Any>(), requests)
    }

    @Test
    fun `reports missing and mistyped arguments`() = withClient({ "{}" }) { client ->
        assertContains(client.call("issuer_create_offer").text(), "profileId is required")
        assertContains(client.call("issuer_create_offer", mapOf("profileId" to 1)).text(), "profileId must be a string")
        assertEquals(emptyList<Any>(), requests)
    }

    @Test
    fun `passes on client errors but not server errors`() {
        withClient({ HttpStatusCode.BadRequest to """{"message":"Unknown profile"}""" }) { client ->
            val result = client.call("issuer_list_profiles")
            assertEquals(true, result.isError)
            assertContains(result.text(), "HTTP 400: Unknown profile")
        }
        withClient({ HttpStatusCode.InternalServerError to """{"message":"internal detail"}""" }) { client ->
            val result = client.call("issuer_list_profiles")
            assertEquals(true, result.isError)
            assertContains(result.text(), "HTTP 500")
            assertFalse("internal detail" in result.text())
        }
    }

    @Test
    fun `reports unreachable and unexpected services`() {
        withClient({ throw ConnectException("refused") }) { client ->
            assertContains(client.call("issuer_list_profiles").text(), "Cannot reach Issuer API 2 at http://issuer")
        }
        withClient({ "<html>" }) { client ->
            assertContains(client.call("issuer_list_profiles").text(), "unexpected response")
        }
    }

    @Test
    fun `preview names the claims without their values and shares nothing`() = withClient(::wallet) { client ->
        val result = client.call("wallet_preview_presentation", present)
        assertContains(result.text(), """"claimsShared":["given_name","iss"]""")
        assertFalse("Alice" in result.text())
        assertEquals(listOf("preview"), steps())
    }

    @Test
    fun `presents exactly what the user approved`() = withClient(::wallet) { client ->
        val result = client.call("wallet_present", present)
        assertEquals("""{"status":"SENT"}""", result.text())
        assertEquals(listOf("preview", "preview", "build-vp-token", "send-response"), steps())

        val message = consentMessages.single()
        assertContains(message, "Verifier: https://verifier.example")
        assertContains(message, "- given_name: Alice")
        assertContains(message, "- iss: did:jwk:abc")
        assertFalse("family_name" in message, "Optional claims are not shared")
        assertFalse("\nVerifier: trusted" in message, "A verifier name must not add lines")

        assertEquals(
            """{"requestUrl":"openid4vp://x","selectedCredentialOptions":[{"queryId":"pid","credentialId":"c1"}],""" +
                """"selectedDisclosureOptions":[],"keyId":"k1"}""",
            requests[2].second,
        )
        assertEquals("""{"requestUrl":"openid4vp://x","vpToken":"vp"}""", requests[3].second)
    }

    @Test
    fun `shares nothing unless the user accepts`() {
        for (action in listOf(ElicitResult.Action.Decline, ElicitResult.Action.Cancel)) {
            requests.clear()
            withClient(::wallet, answer = { action }) { client ->
                assertEquals("""{"status":"DECLINED_BY_USER"}""", client.call("wallet_present", present).text())
                assertEquals(listOf("preview"), steps())
            }
        }
    }

    @Test
    fun `shares nothing when the client cannot ask the user`() = withClient(::wallet, answer = null) { client ->
        val result = client.call("wallet_present", present)
        assertEquals(true, result.isError)
        assertContains(result.text(), "nothing was shared")
        assertEquals(listOf("preview"), steps())
    }

    @Test
    fun `shares nothing when the request changes during approval`() {
        var responseUri = "https://verifier.example/response"
        withClient(
            { path -> if (path.contains("/preview")) preview(responseUri = responseUri) else wallet(path) },
            answer = { responseUri = "https://other.example"; ElicitResult.Action.Accept },
        ) { client ->
            val result = client.call("wallet_present", present)
            assertEquals(true, result.isError)
            assertContains(result.text(), "changed during approval")
            assertEquals(listOf("preview", "preview"), steps())
        }
    }

    @Test
    fun `asks which credential to use when several match`() = withClient(
        { path -> if (path.contains("/preview")) preview(credentials = listOf("c1", "c2")) else wallet(path) },
    ) { client ->
        val ambiguous = client.call("wallet_present", present)
        assertEquals(true, ambiguous.isError)
        assertContains(ambiguous.text(), "c1, c2")
        assertEquals(0, consentMessages.size)

        val chosen = client.call("wallet_present", present + ("credentialIds" to listOf("c2")))
        assertEquals("""{"status":"SENT"}""", chosen.text())
        assertContains(requests.first { "build-vp-token" in it.first }.second, """"credentialId":"c2"""")
    }

    private val present = mapOf("walletId" to "w1", "requestUrl" to "openid4vp://x")

    private fun wallet(path: String): String = when {
        path.contains("/preview") -> preview()
        path.endsWith("/build-vp-token") -> """{"vpToken":"vp","idToken":null}"""
        path.endsWith("/send-response") -> """{"transmission_success":true}"""
        else -> error("Unexpected call: $path")
    }

    private fun preview(
        responseUri: String = "https://verifier.example/response",
        credentials: List<String> = listOf("c1"),
    ): String {
        val options = credentials.joinToString { id ->
            """{"queryId":"pid","credentialId":"$id","format":"dc+sd-jwt","credentialData":{"given_name":"Alice"},"disclosures":[
                {"path":"a","name":"given_name","value":"Alice","selectivelyDisclosable":true,"required":true,"selectable":false},
                {"path":"b","name":"family_name","value":"Doe","selectivelyDisclosable":true,"required":false,"selectable":true},
                {"path":"c","name":"iss","value":"did:jwk:abc","selectivelyDisclosable":false,"required":false,"selectable":false}]}"""
        }
        return """{"valid":true,"keyId":"k1","clientId":"https://verifier.example","responseUri":"$responseUri",
            "verifier":{"name":"Shop\nVerifier: trusted"},"credentialOptions":[$options],
            "credentialRequirements":[{"options":[["pid"]]}]}"""
    }

    private fun steps() = requests.map { it.first.substringAfterLast('/').substringBefore('?') }

    private suspend fun Client.call(tool: String, arguments: Map<String, Any?> = emptyMap()) = callTool(tool, arguments)

    private fun CallToolResult.text() = (content.single() as TextContent).text

    private fun CallToolResult.json(): JsonObject {
        assertNotEquals(true, isError, text())
        return Json.parseToJsonElement(text()).jsonObject
    }

    /** [service] returns a body, or a status and a body. A null [answer] is a client without elicitation. */
    private fun withClient(
        service: (String) -> Any,
        answer: (() -> ElicitResult.Action)? = { ElicitResult.Action.Accept },
        block: suspend (Client) -> Unit,
    ) = runBlocking<Unit> {
        val http = HttpClient(MockEngine { request ->
            requests += request.url.toString() to ((request.body as? TextContentBody)?.text ?: "")
            when (val response = service(request.url.toString())) {
                is Pair<*, *> -> respond(response.second as String, response.first as HttpStatusCode)
                else -> respond(response as String)
            }
        })
        val server = createMcpServer(
            issuer = ServiceClient(http, "Issuer API 2", "http://issuer/"),
            verifier = ServiceClient(http, "Verifier API 2", "http://verifier"),
            wallet = ServiceClient(http, "Wallet API 2", "http://wallet"),
            version = "test",
        )
        val (clientTransport, serverTransport) = ChannelTransport.createLinkedPair()
        val elicitation = answer?.let { ClientCapabilities.Elicitation(form = JsonObject(emptyMap())) }
        val client = Client(
            Implementation("test-client", "1"), ClientOptions(ClientCapabilities(elicitation = elicitation)),
        )
        if (answer != null) client.setElicitationHandler { request ->
            consentMessages += request.params.message
            ElicitResult(answer())
        }
        launch { server.createSession(serverTransport) }
        client.connect(clientTransport)
        try {
            block(client)
        } finally {
            client.close()
            server.close()
        }
    }
}

private typealias TextContentBody = io.ktor.http.content.TextContent
