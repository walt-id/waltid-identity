package id.walt.mcp

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.modelcontextprotocol.kotlin.sdk.ExperimentalMcpApi
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.testing.ChannelTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.net.ConnectException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

@OptIn(ExperimentalMcpApi::class)
class WaltidMcpServerTest {
    @Test
    fun `lists profile summaries without subject data or keys`() = withClient({ request ->
        assertEquals("http://issuer/issuer2/profiles", request.url.toString())
        respond(
            """[{"profileId":"pid","name":"PID","credentialConfigurationId":"pid_sd","issuerDid":"did:jwk:abc",
                "issuerKey":{"type":"redacted"},"credentialData":{"family_name":"Doe"}}]""",
        )
    }) { client ->
        assertEquals(listOf("issuer_list_profiles"), client.listTools().tools.map { it.name })
        val result = client.listProfiles()
        assertNotEquals(true, result.isError)
        assertEquals(
            """[{"profileId":"pid","name":"PID","credentialConfigurationId":"pid_sd","issuerDid":"did:jwk:abc"}]""",
            result.text(),
        )
    }

    @Test
    fun `reports HTTP errors without the response body`() = withClient({
        respond("internal detail", HttpStatusCode.InternalServerError)
    }) { client ->
        val result = client.listProfiles()
        assertEquals(true, result.isError)
        assertContains(result.text(), "HTTP 500")
        assertFalse("internal detail" in result.text())
    }

    @Test
    fun `reports an unreachable issuer`() = withClient({ throw ConnectException("refused") }) { client ->
        val result = client.listProfiles()
        assertEquals(true, result.isError)
        assertContains(result.text(), "Cannot reach Issuer API 2 at http://issuer")
    }

    @Test
    fun `reports a response that is not a profile list`() = withClient({ respond("<html>") }) { client ->
        val result = client.listProfiles()
        assertEquals(true, result.isError)
        assertContains(result.text(), "unexpected profile list")
        assertFalse("<html>" in result.text())
    }

    private suspend fun Client.listProfiles() = callTool("issuer_list_profiles", emptyMap())

    private fun CallToolResult.text() = (content.single() as TextContent).text

    private fun withClient(handler: MockRequestHandler, block: suspend (Client) -> Unit) = runBlocking<Unit> {
        val server = createMcpServer(IssuerClient(HttpClient(MockEngine(handler)), "http://issuer/"), "test")
        val (clientTransport, serverTransport) = ChannelTransport.createLinkedPair()
        val client = Client(Implementation("test-client", "1"))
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
