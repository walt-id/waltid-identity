package id.waltid.openid4vci.wallet.metadata

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException
import kotlinx.serialization.json.Json
import kotlin.test.*

class IssuerMetadataResolverTest {

    private val json = Json {
        ignoreUnknownKeys = true
    }

    private fun createMockClient(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): HttpClient {
        return HttpClient(MockEngine) {
            engine {
                addHandler(handler)
            }
            install(ContentNegotiation) {
                json(json)
            }
        }
    }

    @Test
    fun testResolveCredentialIssuerMetadataSuccess() = runTest {
        val issuerUrl = "https://example.com"
        val mockResponse = """
            {
                "credential_issuer": "$issuerUrl",
                "credential_endpoint": "$issuerUrl/credential",
                "credential_configurations_supported": {
                    "test_id": {
                        "format": "jwt_vc_json",
                        "credential_definition": {
                            "type": ["VerifiableCredential", "TestCredential"]
                        }
                    }
                }
            }
        """.trimIndent()

        val client = createMockClient { request ->
            if (request.url.toString() == "$issuerUrl/.well-known/openid-credential-issuer") {
                respond(
                    content = mockResponse,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else {
                respondError(HttpStatusCode.NotFound)
            }
        }

        val resolver = IssuerMetadataResolver(client)
        val metadata = resolver.resolveCredentialIssuerMetadata(issuerUrl)

        assertEquals(issuerUrl, metadata.metadata.credentialIssuer)
        assertEquals(1, metadata.metadata.credentialConfigurationsSupported.size)
    }

    @Test
    fun `credential issuer metadata request sends normalized Accept-Language only when configured`() = runTest {
        val issuerUrl = "https://example.com"
        val client = createMockClient { request ->
            assertEquals("de-AT, en;q=0.9", request.headers[HttpHeaders.AcceptLanguage])
            respond(
                content = """
                    {"credential_issuer":"$issuerUrl","credential_endpoint":"$issuerUrl/credential",
                    "credential_configurations_supported":{"mdl":{"format":"mso_mdoc",
                    "doctype":"org.iso.18013.5.1.mDL","credential_metadata":{"display":[
                    {"name":"Mobile Driving Licence","locale":"en"},
                    {"name":"Mobiler Fuehrerschein","locale":"de"}]}}}}
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }

        val metadata = IssuerMetadataResolver(client).resolveCredentialIssuerMetadata(
            credentialIssuerUrl = issuerUrl,
            preferredLocales = listOf(" de-AT ", "DE-at", "invalid tag", "en"),
        )

        assertEquals(1, metadata.metadata.credentialConfigurationsSupported.size)
    }

    @Test
    fun `credential issuer metadata request omits Accept-Language for unusable preferences`() = runTest {
        val issuerUrl = "https://example.com"
        val client = createMockClient { request ->
            assertEquals(null, request.headers[HttpHeaders.AcceptLanguage])
            respond(
                content = """
                    {"credential_issuer":"$issuerUrl","credential_endpoint":"$issuerUrl/credential",
                    "credential_configurations_supported":{"test":{"format":"jwt_vc_json",
                    "credential_definition":{"type":["VerifiableCredential","TestCredential"]}}}}
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }

        IssuerMetadataResolver(client).resolveCredentialIssuerMetadata(
            credentialIssuerUrl = issuerUrl,
            preferredLocales = listOf(" ", "invalid tag", "en_US"),
        )
    }

    @Test
    fun testResolveCredentialIssuerMetadataWithIssuerPath() = runTest {
        val issuerUrl = "https://example.com/openid4vci"
        val mockResponse = """
            {
                "credential_issuer": "$issuerUrl",
                "credential_endpoint": "$issuerUrl/credential",
                "credential_configurations_supported": {
                    "test_id": {
                        "format": "jwt_vc_json",
                        "credential_definition": {
                            "type": ["VerifiableCredential", "TestCredential"]
                        }
                    }
                }
            }
        """.trimIndent()

        val client = createMockClient { request ->
            if (request.url.toString() == "https://example.com/.well-known/openid-credential-issuer/openid4vci") {
                respond(
                    content = mockResponse,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else {
                respondError(HttpStatusCode.NotFound)
            }
        }

        val resolver = IssuerMetadataResolver(client)
        val metadata = resolver.resolveCredentialIssuerMetadata(issuerUrl)

        assertEquals(issuerUrl, metadata.metadata.credentialIssuer)
        assertEquals("$issuerUrl/credential", metadata.metadata.credentialEndpoint)
    }

    @Test
    fun testResolveCredentialIssuerMetadataNotFound() = runTest {
        val client = createMockClient { _ ->
            respondError(HttpStatusCode.NotFound)
        }

        val resolver = IssuerMetadataResolver(client)
        assertFailsWith<Exception> {
            resolver.resolveCredentialIssuerMetadata("https://example.com")
        }
    }

    @Test
    fun testResolveAuthorizationServerMetadataSuccess() = runTest {
        val asUrl = "https://auth.example.com"
        val mockResponse = """
            {
                "issuer": "$asUrl",
                "authorization_endpoint": "$asUrl/authorize",
                "token_endpoint": "$asUrl/token",
                "response_types_supported": ["code"]
            }
        """.trimIndent()

        val client = createMockClient { request ->
            if (request.url.toString() == "$asUrl/.well-known/oauth-authorization-server") {
                respond(
                    content = mockResponse,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else {
                respondError(HttpStatusCode.NotFound)
            }
        }

        val resolver = IssuerMetadataResolver(client)
        val metadata = resolver.resolveAuthorizationServerMetadata(asUrl)

        assertEquals(asUrl, metadata.issuer)
        assertEquals("$asUrl/token", metadata.tokenEndpoint)
    }

    @Test
    fun testResolveAuthorizationServerMetadataWithAsPath() = runTest {
        val asUrl = "https://auth.example.com/as"
        val mockResponse = """
            {
                "issuer": "$asUrl",
                "authorization_endpoint": "$asUrl/authorize",
                "token_endpoint": "$asUrl/token",
                "response_types_supported": ["code"]
            }
        """.trimIndent()

        val client = createMockClient { request ->
            if (request.url.toString() == "https://auth.example.com/.well-known/oauth-authorization-server/as") {
                respond(
                    content = mockResponse,
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json")
                )
            } else {
                respondError(HttpStatusCode.NotFound)
            }
        }

        val resolver = IssuerMetadataResolver(client)
        val metadata = resolver.resolveAuthorizationServerMetadata(asUrl)

        assertEquals(asUrl, metadata.issuer)
        assertEquals("$asUrl/token", metadata.tokenEndpoint)
    }

    @Test
    fun `does not append the default HTTPS port to the well-known URL`() {
        val resolver = IssuerMetadataResolver(createMockClient { respondError(HttpStatusCode.NotFound) })

        assertEquals(
            "https://issuer.example.org/.well-known/oauth-authorization-server/issuer",
            resolver.buildMetadataUrl("https://issuer.example.org/issuer", "/.well-known/oauth-authorization-server"),
        )
        assertEquals(
            "http://issuer.example.org/.well-known/oauth-authorization-server",
            resolver.buildMetadataUrl("http://issuer.example.org", "/.well-known/oauth-authorization-server"),
        )
    }

    @Test
    fun `preserves an explicit non-default port on the well-known URL`() {
        val resolver = IssuerMetadataResolver(createMockClient { respondError(HttpStatusCode.NotFound) })

        assertEquals(
            "https://issuer.example.org:8443/.well-known/oauth-authorization-server/issuer",
            resolver.buildMetadataUrl("https://issuer.example.org:8443/issuer", "/.well-known/oauth-authorization-server"),
        )
        assertEquals(
            "http://issuer.example.org:8080/.well-known/openid-credential-issuer",
            resolver.buildMetadataUrl("http://issuer.example.org:8080", "/.well-known/openid-credential-issuer"),
        )
    }

    @Test
    fun `falls back to openid-configuration when oauth-authorization-server is absent`() = runTest {
        val requested = mutableListOf<String>()
        val resolver = IssuerMetadataResolver(
            createMockClient { request ->
                requested += request.url.toString()
                if (request.url.encodedPath.contains("oauth-authorization-server")) {
                    respondError(HttpStatusCode.NotFound)
                } else {
                    // An OpenID Connect Discovery document: a superset of RFC 8414 metadata.
                    respond(
                        content = """
                            {
                              "issuer": "https://issuer.example.org",
                              "authorization_endpoint": "https://issuer.example.org/authorize",
                              "token_endpoint": "https://issuer.example.org/token",
                              "response_types_supported": ["code"],
                              "id_token_signing_alg_values_supported": ["ES256"]
                            }
                        """.trimIndent(),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            },
        )

        val metadata = resolver.resolveAuthorizationServerMetadata("https://issuer.example.org")

        assertEquals("https://issuer.example.org/token", metadata.tokenEndpoint)
        assertEquals(2, requested.size, "both well-known endpoints should be attempted, in order")
        assertTrue(requested[0].contains("oauth-authorization-server"))
        assertTrue(requested[1].contains("openid-configuration"))
    }

    @Test
    fun `fallback retains independent freshness and uses the latest nonblank headers`() = runTest {
        val issuer = "https://issuer.example.org"
        val challengeHeader = "OAuth-Client-Attestation-Challenge"
        for (firstStatus in listOf(HttpStatusCode.NotFound, HttpStatusCode.ServiceUnavailable)) {
            for ((nextChallenge, nextNonce) in listOf(null to null, "new-challenge" to null,
                null to "new-nonce", "new-challenge" to "new-nonce", " " to " ")) {
                val requested = mutableListOf<String>()
                val client = HttpClient(MockEngine) {
                    expectSuccess = true
                    install(ContentNegotiation) { json(json) }
                    install(HttpRequestRetry) { retryOnServerErrors(maxRetries = 2); delayMillis { 0L } }
                    engine { addHandler { request ->
                        requested += request.url.encodedPath
                        when (request.url.encodedPath) {
                            "/.well-known/oauth-authorization-server" -> respond("{}", firstStatus, Headers.build {
                                append(challengeHeader, "first-challenge")
                                append("DPoP-Nonce", "first-nonce")
                                append("X-Error-Only", "do-not-forward")
                            })
                            "/.well-known/openid-configuration" -> respond(
                                """{"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token","response_types_supported":["code"]}""",
                                HttpStatusCode.OK, Headers.build {
                                    append(HttpHeaders.ContentType, "application/json")
                                    append("X-Metadata", "retained")
                                    nextChallenge?.let { append(challengeHeader, it) }
                                    nextNonce?.let { append("DPoP-Nonce", it) }
                                })
                            else -> error("Unexpected metadata request ${request.url}")
                        }
                    } }
                }
                try {
                    val resolved = IssuerMetadataResolver(client).resolveAuthorizationServerMetadataDetailed(issuer)
                    assertEquals(issuer, resolved.metadata.issuer)
                    assertEquals(nextChallenge?.takeIf(String::isNotBlank) ?: "first-challenge", resolved.headers[challengeHeader])
                    assertEquals(nextNonce?.takeIf(String::isNotBlank) ?: "first-nonce", resolved.headers["DPoP-Nonce"])
                    assertEquals("retained", resolved.headers["X-Metadata"])
                    assertNull(resolved.headers["X-Error-Only"])
                    assertEquals(listOf("/.well-known/oauth-authorization-server", "/.well-known/openid-configuration"), requested)
                } finally { client.close() }
            }
        }
    }

    @Test
    fun `fallback freshness is not returned for mismatched issuer metadata`() = runTest {
        val client = createMockClient { request ->
            if (request.url.encodedPath.contains("oauth-authorization-server")) {
                respond("{}", HttpStatusCode.NotFound, headersOf("OAuth-Client-Attestation-Challenge", "challenge"))
            } else {
                respond("""{"issuer":"https://other.example","authorization_endpoint":"https://other.example/authorize","token_endpoint":"https://other.example/token","response_types_supported":["code"]}""",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
        }
        try {
            assertFailsWith<Exception> {
                IssuerMetadataResolver(client).resolveAuthorizationServerMetadataDetailed("https://issuer.example.org")
            }
        } finally { client.close() }
    }

    @Test
    fun `an empty authorization_servers array is rejected by the issuer metadata itself`() = runTest {
        // resolveAuthorizationServerMetadataWithFallback uses firstOrNull rather than first so an
        // empty array would fall back to the credential issuer instead of raising
        // NoSuchElementException. This asserts why that is only defence in depth: the metadata model
        // refuses to deserialize the empty array at all, so the state is unreachable in practice.
        val resolver = IssuerMetadataResolver(
            createMockClient {
                respond(
                    content = """
                        {
                          "credential_issuer": "https://issuer.example.org",
                          "credential_endpoint": "https://issuer.example.org/credential",
                          "authorization_servers": [],
                          "credential_configurations_supported": {
                            "test_id": {
                              "format": "jwt_vc_json",
                              "credential_definition": {
                                "type": ["VerifiableCredential", "TestCredential"]
                              }
                            }
                          }
                        }
                    """.trimIndent(),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            },
        )

        assertFailsWith<Exception> { resolver.resolveCredentialIssuerMetadata("https://issuer.example.org") }
    }

    @Test
    fun `strips the issuer's trailing slash for authorization server metadata`() {
        val resolver = IssuerMetadataResolver(createMockClient { respondError(HttpStatusCode.NotFound) })

        // RFC 8414 §3.1 requires the terminating "/" of the issuer identifier to be removed before
        // inserting the well-known segment; a request that retains it is non-compliant.
        assertEquals(
            "https://issuer.example.org/.well-known/oauth-authorization-server/test/a/alias",
            resolver.buildMetadataUrl(
                "https://issuer.example.org/test/a/alias/",
                "/.well-known/oauth-authorization-server",
            ),
        )
    }

    @Test
    fun `keeps the issuer's trailing slash for credential issuer metadata`() {
        val resolver = IssuerMetadataResolver(createMockClient { respondError(HttpStatusCode.NotFound) })

        // OpenID4VCI 1.0 §12.2.2 appends the Credential Issuer Identifier's path verbatim, so unlike
        // RFC 8414 the trailing slash survives. The two rules are deliberately different.
        assertEquals(
            "https://issuer.example.org/.well-known/openid-credential-issuer/test/a/alias/",
            resolver.buildMetadataUrl(
                "https://issuer.example.org/test/a/alias/",
                "/.well-known/openid-credential-issuer",
                preserveTrailingSlash = true,
            ),
        )
    }

    @Test
    fun `a root issuer yields no path suffix under either rule`() {
        val resolver = IssuerMetadataResolver(createMockClient { respondError(HttpStatusCode.NotFound) })

        assertEquals(
            "https://issuer.example.org/.well-known/openid-credential-issuer",
            resolver.buildMetadataUrl(
                "https://issuer.example.org/",
                "/.well-known/openid-credential-issuer",
                preserveTrailingSlash = true,
            ),
        )
        assertEquals(
            "https://issuer.example.org/.well-known/oauth-authorization-server",
            resolver.buildMetadataUrl("https://issuer.example.org/", "/.well-known/oauth-authorization-server"),
        )
    }

    @Test
    fun `parse failure surfaces the underlying exception message and cause`() = runTest {
        val issuerUrl = "https://issuer.example.org"
        val metadataUrl = "https://issuer.example.org/.well-known/openid-credential-issuer"
        // Emit an OID4VCI 1.0 metadata document whose only defect is a spec-violating
        // `batch_credential_issuance.batch_size: 1` (the spec requires >= 2). This is exactly
        // the shape shipped by several externally-deployed EU pilot issuers, and is what
        // previously produced a generic "Failed to resolve ... from any of" error.
        val body = """
            {
              "credential_issuer": "$issuerUrl",
              "credential_endpoint": "$issuerUrl/credential",
              "batch_credential_issuance": { "batch_size": 1 },
              "credential_configurations_supported": {
                "test": {
                  "format": "jwt_vc_json",
                  "credential_definition": { "type": ["VerifiableCredential", "TestCredential"] }
                }
              }
            }
        """.trimIndent()

        val client = createMockClient { request ->
            if (request.url.toString() == metadataUrl) {
                respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respondError(HttpStatusCode.NotFound)
            }
        }

        val failure = assertFailsWith<Exception> {
            IssuerMetadataResolver(client).resolveCredentialIssuerMetadata(issuerUrl)
        }

        assertFalse(failure.message.orEmpty().contains(metadataUrl))
        assertContains(failure.message ?: "", "parse error", message = "Failure kind must be surfaced")
        assertContains(failure.cause?.message.orEmpty(), "batch_size")
        assertNotNull(failure.cause, "First underlying failure must be chained as cause")
    }

    @Test
    fun mixedDiscoveryFailuresKeepTheFirstSubstantiveCauseAndTheOtherAttempt() = runTest {
        for (primaryStatus in listOf(HttpStatusCode.NotFound, HttpStatusCode.Forbidden)) {
            var reads = 0
            val network = IOException("private transport diagnostic")
            val client = createMockClient {
                if (++reads == 1) respond("private body", primaryStatus) else throw network
            }
            val error = assertFailsWith<Exception> {
                IssuerMetadataResolver(client).resolveAuthorizationServerMetadata("https://issuer.example/private-tenant")
            }
            if (primaryStatus == HttpStatusCode.NotFound) {
                assertEquals(network.message, assertIs<IOException>(assertIs<IOException>(error).cause).message)
                assertEquals(primaryStatus, assertIs<ResponseException>(error.suppressedExceptions.single()).response.status)
            } else {
                assertEquals(primaryStatus, assertIs<ResponseException>(error).response.status)
                assertEquals(network.message, assertIs<IOException>(error.suppressedExceptions.single().cause).message)
            }
            assertFalse(error.message.orEmpty().contains("private"))
            assertEquals(2, reads)
            client.close()
        }
    }

    @Test
    fun `HTTP status failure surfaces status code but not the response body`() = runTest {
        val issuerUrl = "https://issuer.example.org"
        val client = createMockClient {
            respond("issuer temporarily unavailable", HttpStatusCode.ServiceUnavailable)
        }

        val failure = assertFailsWith<Exception> {
            IssuerMetadataResolver(client).resolveCredentialIssuerMetadata(issuerUrl)
        }

        val message = failure.message ?: ""
        assertContains(message, "HTTP 503", message = "Status code must be surfaced")
        assertTrue(
            "issuer temporarily unavailable" !in message,
            "issuerUrl is caller-controlled input, so its response body must not be echoed into a message " +
                "that reaches a client-facing exception - see ResolveFailure.HttpStatus.describe()",
        )
    }

    @Test
    fun `network failure surfaces the underlying exception message`() = runTest {
        val client = createMockClient { throw RuntimeException("connect refused: target down") }

        val failure = assertFailsWith<Exception> {
            IssuerMetadataResolver(client).resolveCredentialIssuerMetadata("https://issuer.example.org")
        }

        val message = failure.message ?: ""
        assertContains(message, "network error", message = "Failure kind must be surfaced")
        assertFalse(message.contains("connect refused: target down"))
        assertNotNull(failure.cause, "Network error must be chained as cause")
        assertTrue(
            failure.cause!!.message?.contains("connect refused") == true,
            "Cause must expose the original transport exception",
        )
    }


    @Test fun `issuer mismatches are terminal for legacy and detailed discovery`() = runTest {
        for (method in 0..3) for (returnedIssuer in listOf("https://other.example", "https://issuer.example.org/")) {
            var requests = 0
            val http = createMockClient {
                requests++
                respond("""{"issuer":"$returnedIssuer","authorization_endpoint":"https://issuer.example.org/authorize","token_endpoint":"https://issuer.example.org/token","response_types_supported":["code"]}""",
                    HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
            }
            try {
                val resolver = IssuerMetadataResolver(http)
                val issuerMetadata = kotlinx.serialization.json.Json.decodeFromString<id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadata>(
                    """{"credential_issuer":"https://issuer.example.org","credential_endpoint":"https://issuer.example.org/credential","credential_configurations_supported":{}}""")
                assertFailsWith<AuthorizationServerIssuerMismatchException> {
                    when (method) {
                        0 -> resolver.resolveAuthorizationServerMetadata("https://issuer.example.org")
                        1 -> resolver.resolveAuthorizationServerMetadataDetailed("https://issuer.example.org")
                        2 -> resolver.resolveAuthorizationServerMetadataWithFallback(issuerMetadata)
                        else -> resolver.resolveAuthorizationServerMetadataWithFallbackDetailed(issuerMetadata)
                    }
                }
                assertEquals(1, requests)
            } finally { http.close() }
        }
    }
}
