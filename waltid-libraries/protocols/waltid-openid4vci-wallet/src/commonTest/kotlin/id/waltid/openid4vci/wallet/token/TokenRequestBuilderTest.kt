package id.waltid.openid4vci.wallet.token

import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders.CLIENT_ATTESTATION_CHALLENGE
import id.waltid.openid4vci.wallet.attestation.ClientAttestationHeaders
import id.waltid.openid4vci.wallet.oauth.ClientConfiguration
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TokenRequestBuilderTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val clientConfig = ClientConfiguration(
        clientId = "test-client",
        redirectUris = listOf("https://wallet.example.com/callback")
    )
    private val tokenEndpoint = "https://auth.example.com/token"

    @Test
    fun tokenEndpointCannotAddASecondResourceToTheForm() = runTest {
        var requests = 0
        createMockClient { requests++; error("Conflicting endpoint must not receive the code") }.use { client ->
            assertFailsWith<IllegalArgumentException> {
                TokenRequestBuilder(clientConfig, client).exchangePreAuthorizedCode(
                    "$tokenEndpoint?resource=other", "code", additionalParameters = mapOf(
                        "scope" to "identity", "resource" to "https://issuer.example"))
            }
            assertEquals(0, requests)
        }
    }

    private fun createMockClient(handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData): HttpClient {
        return HttpClient(MockEngine) {
            engine { addHandler(handler) }
            install(ContentNegotiation) { json(json) }
        }
    }

    private suspend fun HttpRequestData.formParameters(): Parameters =
        parseQueryString(bodyText())

    private suspend fun HttpRequestData.bodyText(): String =
        body.toByteArray().decodeToString()

    @Test
    fun testExchangeAuthorizationCodeSuccess() = runTest {
        val mockResponse = """
            {
                "access_token": "test-access-token",
                "token_type": "Bearer",
                "expires_in": 3600
            }
        """.trimIndent()

        val client = createMockClient { request ->
            assertEquals(tokenEndpoint, request.url.toString())
            // In some Ktor versions, Content-Type might be in request.body.contentType instead of headers for FormUrlEncoded

            respond(
                content = mockResponse,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val response = builder.exchangeAuthorizationCode(tokenEndpoint, "test-code", "test-verifier")

        assertEquals("test-access-token", response.access_token)
    }

    @Test
    fun testExchangePreAuthorizedCodeSuccess() = runTest {
        val mockResponse = """
            {
                "access_token": "pre-auth-token",
                "token_type": "Bearer"
            }
        """.trimIndent()

        val client = createMockClient { request ->
            val parameters = request.formParameters()
            assertEquals("test-client", parameters["client_id"])
            assertEquals("pre-auth-code", parameters["pre-authorized_code"])

            respond(
                content = mockResponse,
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val response = builder.exchangePreAuthorizedCode(tokenEndpoint, "pre-auth-code", "123456")

        assertEquals("pre-auth-token", response.access_token)
    }

    @Test
    fun testExchangePreAuthorizedCodeAnonymousOmitsClientId() = runTest {
        val client = createMockClient { request ->
            val parameters = request.formParameters()
            assertNull(parameters["client_id"])
            assertEquals("pre-auth-code", parameters["pre-authorized_code"])

            respond(
                content = """{"access_token":"pre-auth-token","token_type":"Bearer"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val response = builder.exchangePreAuthorizedCode(
            tokenEndpoint = tokenEndpoint,
            preAuthorizedCode = "pre-auth-code",
            anonymous = true,
        )

        assertEquals("pre-auth-token", response.access_token)
    }

    @Test
    fun testTokenRequestFailure() = runTest {
        val client = createMockClient { _ ->
            respond(
                content = "private-error-detail",
                status = HttpStatusCode.BadRequest
            )
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val error = assertFailsWith<Exception> {
            builder.exchangeAuthorizationCode(tokenEndpoint, "invalid-code")
        }
        assertFalse(error.message.orEmpty().contains("private-error-detail"))
        assertNull(error.cause)
    }

    @Test
    fun testMalformedSuccessResponseDoesNotEscapeTokenMaterial() = runTest {
        val client = createMockClient {
            respond(
                content = """{"access_token":"private-token"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val error = assertFailsWith<Exception> {
            TokenRequestBuilder(clientConfig, client)
                .exchangeAuthorizationCode(tokenEndpoint, "test-code")
        }

        assertFalse(error.message.orEmpty().contains("private-token"))
        assertNull(error.cause)
    }

    @Test
    fun testSuccessfulTokenResponseBodyReadFailureIsTyped() = runTest {
        val body = ByteChannel()
        body.cancel(IllegalStateException("response stream failed"))

        val client = createMockClient {
            respond(
                content = body,
                status = HttpStatusCode.OK,
                headers = headersOf(
                    HttpHeaders.ContentType,
                    ContentType.Application.Json.toString(),
                ),
            )
        }

        val error = assertFailsWith<TokenRequestException> {
            TokenRequestBuilder(clientConfig, client).exchangeAuthorizationCode(
                tokenEndpoint = tokenEndpoint,
                code = "auth-code",
            )
        }

        assertEquals(0, error.statusCode)
        assertEquals(null, error.oauthError)
        assertNotNull(error.cause)
    }

    @Test
    fun testMalformedSuccessfulTokenResponseIsTyped() = runTest {
        val client = createMockClient {
            respond(
                content = """{"access_token":""",
                status = HttpStatusCode.OK,
                headers = headersOf(
                    HttpHeaders.ContentType,
                    ContentType.Application.Json.toString(),
                ),
            )
        }

        val error = assertFailsWith<TokenRequestException> {
            TokenRequestBuilder(clientConfig, client).exchangeAuthorizationCode(
                tokenEndpoint = tokenEndpoint,
                code = "auth-code",
            )
        }

        assertEquals(HttpStatusCode.OK.value, error.statusCode)
        assertEquals(null, error.oauthError)
    }

    @Test
    fun testOAuthErrorDescriptionIsSurfaced() = runTest {
        val client = createMockClient {
            respond(
                content = """{"error":"invalid_grant","error_description":"Pre-authorized code is invalid or has already been used"}""",
                status = HttpStatusCode.BadRequest,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        val error = assertFailsWith<TokenRequestException> {
            TokenRequestBuilder(clientConfig, client).exchangePreAuthorizedCode(
                tokenEndpoint = tokenEndpoint,
                preAuthorizedCode = "pre-auth-code",
            )
        }

        assertEquals("invalid_grant", error.oauthError)
        // Available to callers that trust their token endpoint...
        assertEquals("Pre-authorized code is invalid or has already been used", error.oauthErrorDescription)
        // ...but never in the message, because for a wallet the token endpoint is a third-party
        // issuer and the message can reach a response we return to our own client.
        assertFalse(error.message.orEmpty().contains("already been used"), error.message.orEmpty())
        assertTrue(error.message.orEmpty().contains("invalid_grant"), error.message.orEmpty())
    }

    /**
     * A 400 that carries no OAuth error means the request failed before the grant was evaluated, and
     * must not be indistinguishable from a refused grant. This is the missing call ID case.
     */
    @Test
    fun testNonOAuthErrorBodyIsNamedWithoutBeingEchoed() = runTest {
        val client = createMockClient {
            respond(
                content = "Missing call ID",
                status = HttpStatusCode.BadRequest,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString()),
            )
        }

        val error = assertFailsWith<TokenRequestException> {
            TokenRequestBuilder(clientConfig, client).exchangePreAuthorizedCode(
                tokenEndpoint = tokenEndpoint,
                preAuthorizedCode = "pre-auth-code",
            )
        }

        assertEquals(HttpStatusCode.BadRequest.value, error.statusCode)
        assertNull(error.oauthError)
        assertTrue(error.nonOAuthErrorBody)
        // Still sanitized: the opaque body itself never reaches the message.
        assertFalse(error.message.orEmpty().contains("Missing call ID"))
        // But the failure is no longer a bare status code that reads like a refused grant. This text
        // is ours, not the server's, so it is safe to surface.
        assertTrue(error.message.orEmpty().contains("not an OAuth error object"), error.message.orEmpty())
    }

    @Test
    fun testExchangePreAuthorizedCodeForwardsAdditionalHeaders() = runTest {
        val client = createMockClient { request ->
            assertEquals("Bearer abc", request.headers[HttpHeaders.Authorization])
            assertEquals("tenant.example.com", request.headers[HttpHeaders.Host])
            respond(
                content = """{"access_token":"pre-auth-token","token_type":"Bearer"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val response = builder.exchangePreAuthorizedCode(
            tokenEndpoint = tokenEndpoint,
            preAuthorizedCode = "pre-auth-code",
            additionalHeaders = mapOf(
                HttpHeaders.Authorization to "Bearer abc",
                HttpHeaders.Host to "tenant.example.com",
            ),
        )

        assertEquals("pre-auth-token", response.access_token)
    }

    @Test
    fun testExchangeAuthorizationCodeForwardsAttestationHeaders() = runTest {
        val client = createMockClient { request ->
            assertEquals(
                "attestation.jwt",
                request.headers[ClientAttestationHeaders.HEADER_ATTESTATION],
            )
            assertEquals(
                "pop.jwt",
                request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP],
            )
            respond(
                content = """{"access_token":"auth-token","token_type":"Bearer"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val response = builder.exchangeAuthorizationCode(
            tokenEndpoint = tokenEndpoint,
            code = "auth-code",
            attestationHeaders = ClientAttestationHeaders(
                attestationJwt = "attestation.jwt",
                popJwt = "pop.jwt",
            ),
        )

        assertEquals("auth-token", response.access_token)
    }

    @Test
    fun testExchangePreAuthorizedCodeForwardsAttestationHeaders() = runTest {
        val client = createMockClient { request ->
            val parameters = request.formParameters()
            assertEquals("test-client", parameters["client_id"])
            assertEquals("pre-auth-code", parameters["pre-authorized_code"])
            assertEquals(
                "attestation.jwt",
                request.headers[ClientAttestationHeaders.HEADER_ATTESTATION],
            )
            assertEquals(
                "pop.jwt",
                request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP],
            )
            respond(
                content = """{"access_token":"pre-auth-token","token_type":"Bearer"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val response = builder.exchangePreAuthorizedCode(
            tokenEndpoint = tokenEndpoint,
            preAuthorizedCode = "pre-auth-code",
            attestationHeaders = ClientAttestationHeaders(
                attestationJwt = "attestation.jwt",
                popJwt = "pop.jwt",
            ),
        )

        assertEquals("pre-auth-token", response.access_token)
    }

    @Test
    fun testExchangePreAuthorizedCodeAnonymousRejectsClientAuthenticationHeaders() = runTest {
        val client = createMockClient {
            error("Request should fail before sending")
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        assertFailsWith<IllegalArgumentException> {
            builder.exchangePreAuthorizedCode(
                tokenEndpoint = tokenEndpoint,
                preAuthorizedCode = "pre-auth-code",
                anonymous = true,
                attestationHeaders = ClientAttestationHeaders(
                    attestationJwt = "attestation.jwt",
                    popJwt = "pop.jwt",
                ),
            )
        }
    }

    @Test
    fun testRefreshAccessTokenForwardsAttestationHeaders() = runTest {
        val client = createMockClient { request ->
            val parameters = request.formParameters()
            assertEquals("refresh_token", parameters["grant_type"])
            assertEquals("refresh-token", parameters["refresh_token"])
            assertEquals("test-client", parameters["client_id"])
            assertEquals(
                "attestation.jwt",
                request.headers[ClientAttestationHeaders.HEADER_ATTESTATION],
            )
            assertEquals(
                "pop.jwt",
                request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP],
            )
            respond(
                content = """{"access_token":"refreshed-token","token_type":"Bearer","refresh_token":"rotated-refresh-token"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val response = builder.refreshAccessToken(
            tokenEndpoint = tokenEndpoint,
            refreshToken = "refresh-token",
            attestationHeaders = ClientAttestationHeaders(
                attestationJwt = "attestation.jwt",
                popJwt = "pop.jwt",
            ),
        )

        assertEquals("refreshed-token", response.access_token)
        assertEquals("rotated-refresh-token", response.refresh_token)
    }

    @Test
    fun testRefreshAccessTokenAnonymousOmitsClientId() = runTest {
        val client = createMockClient { request ->
            val parameters = request.formParameters()
            assertEquals("refresh_token", parameters["grant_type"])
            assertEquals("refresh-token", parameters["refresh_token"])
            assertNull(parameters["client_id"])

            respond(
                content = """{"access_token":"refreshed-token","token_type":"Bearer"}""",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json")
            )
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val response = builder.refreshAccessToken(
            tokenEndpoint = tokenEndpoint,
            refreshToken = "refresh-token",
            anonymous = true,
        )

        assertEquals("refreshed-token", response.access_token)
    }

    @Test
    fun testRefreshAccessTokenAnonymousRejectsClientAuthenticationHeaders() = runTest {
        val client = createMockClient {
            error("Request should fail before sending")
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        assertFailsWith<IllegalArgumentException> {
            builder.refreshAccessToken(
                tokenEndpoint = tokenEndpoint,
                refreshToken = "refresh-token",
                anonymous = true,
                attestationHeaders = ClientAttestationHeaders(
                    attestationJwt = "attestation.jwt",
                    popJwt = "pop.jwt",
                ),
            )
        }
    }

    @Test
    fun testExchangePreAuthorizedCodeRejectsCrossOriginPostPreservingRedirect() = runTest {
        var callCount = 0
        val client = createMockClient { _ ->
            callCount += 1
            when (callCount) {
                1 -> respond(
                    content = "",
                    status = HttpStatusCode.TemporaryRedirect,
                    headers = headersOf(HttpHeaders.Location, "https://other.example.com/token")
                )

                else -> error("Cross-origin redirect should not be followed")
            }
        }

        val builder = TokenRequestBuilder(clientConfig, client)
        val error = assertFailsWith<TokenRequestException> {
            builder.exchangePreAuthorizedCode(
                tokenEndpoint = tokenEndpoint,
                preAuthorizedCode = "pre-auth-code",
            )
        }

        assertEquals("unsafe_redirect", error.oauthError)
        assertEquals(1, callCount)
    }

    @Test
    fun testExchangePreAuthorizedCodeDoesNotRepostAfterSeeOther() = runTest {
        var callCount = 0
        val client = createMockClient {
            callCount += 1
            respond(
                content = "",
                status = HttpStatusCode.SeeOther,
                headers = headersOf(HttpHeaders.Location, "https://auth.example.com/other-token"),
            )
        }

        val error = assertFailsWith<TokenRequestException> {
            TokenRequestBuilder(clientConfig, client).exchangePreAuthorizedCode(
                tokenEndpoint = tokenEndpoint,
                preAuthorizedCode = "pre-auth-code",
            )
        }

        assertEquals(HttpStatusCode.SeeOther.value, error.statusCode)
        assertEquals(1, callCount)
    }

    @Test
    fun callerSignedDpopCannotBeReusedOnRedirectOrAttestationChallenge() = runTest {
        for (status in listOf(HttpStatusCode.TemporaryRedirect, HttpStatusCode.BadRequest)) {
            var sends = 0
            val client = createMockClient {
                sends++
                respond("""{"error":"use_attestation_challenge"}""", status, headersOf(
                    HttpHeaders.Location to listOf("https://auth.example.com/other-token"),
                    CLIENT_ATTESTATION_CHALLENGE to listOf("challenge"),
                ))
            }
            client.use {
                val failure = assertFailsWith<TokenRequestException> {
                    TokenRequestBuilder(clientConfig, client).exchangePreAuthorizedCode(
                        tokenEndpoint = tokenEndpoint, preAuthorizedCode = "once",
                        additionalHeaders = mapOf("dPoP" to "already-signed"),
                        dpopProofFactory = null, onResponseHeaders = {},
                        attestationHeadersFactory = { ClientAttestationHeaders("attestation.jwt", "pop.jwt") },
                    )
                }
                assertEquals(status.value, failure.statusCode)
                assertEquals(1, sends)
            }
        }
    }

    @Test
    fun testExchangePreAuthorizedCodeFollowsSameOriginTemporaryRedirect() = runTest {
        var callCount = 0
        val client = createMockClient { request ->
            callCount += 1
            when (callCount) {
                1 -> respond(
                    content = "",
                    status = HttpStatusCode.TemporaryRedirect,
                    headers = headersOf(HttpHeaders.Location, "https://auth.example.com/other-token"),
                )

                2 -> {
                    assertEquals("https://auth.example.com/other-token", request.url.toString())
                    assertEquals("pre-auth-code", request.formParameters()["pre-authorized_code"])
                    respond(
                        content = """{"access_token":"access","token_type":"Bearer"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Token redirect should only be followed once")
            }
        }

        val response = TokenRequestBuilder(clientConfig, client).exchangePreAuthorizedCode(
            tokenEndpoint = tokenEndpoint,
            preAuthorizedCode = "pre-auth-code",
        )

        assertEquals("access", response.access_token)
        assertEquals(2, callCount)
    }

    @Test
    fun testSameOriginRedirectRegeneratesAttestationPopAfterChallenge() = runTest {
        var callCount = 0
        var challenge: String? = null
        val popValues = mutableListOf<String?>()
        val client = createMockClient { request ->
            callCount += 1
            popValues += request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]
            when (callCount) {
                1 -> respond(
                    content = "",
                    status = HttpStatusCode.TemporaryRedirect,
                    headers = headersOf(
                        HttpHeaders.Location to listOf("https://auth.example.com/other-token"),
                        CLIENT_ATTESTATION_CHALLENGE to listOf("challenge-2"),
                    ),
                )

                2 -> {
                    assertEquals("https://auth.example.com/other-token", request.url.toString())
                    respond(
                        content = """{"access_token":"redirected-token","token_type":"Bearer"}""",
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                    )
                }

                else -> error("Token redirect should only be followed once")
            }
        }

        val response = TokenRequestBuilder(clientConfig, client).exchangeAuthorizationCode(
            tokenEndpoint = tokenEndpoint,
            code = "auth-code",
            attestationHeadersFactory = {
                ClientAttestationHeaders(
                    attestationJwt = "attestation.jwt",
                    popJwt = "pop-${challenge ?: "initial"}",
                )
            },
            dpopProofFactory = null,
            onResponseHeaders = { headers ->
                challenge = headers[CLIENT_ATTESTATION_CHALLENGE]
            },
        )

        assertEquals("redirected-token", response.access_token)
        assertEquals(listOf<String?>("pop-initial", "pop-challenge-2"), popValues)
    }

    @Test
    fun testTransportFailureOnSameOriginRedirectIsTyped() = runTest {
        var callCount = 0
        val client = createMockClient { _ ->
            callCount += 1
            if (callCount == 1) {
                respond(
                    content = "",
                    status = HttpStatusCode.TemporaryRedirect,
                    headers = headersOf(HttpHeaders.Location, "https://auth.example.com/other-token"),
                )
            } else {
                error("redirected transport failure")
            }
        }

        val error = assertFailsWith<TokenRequestException> {
            TokenRequestBuilder(clientConfig, client).exchangePreAuthorizedCode(
                tokenEndpoint = tokenEndpoint,
                preAuthorizedCode = "pre-auth-code",
            )
        }

        assertEquals(0, error.statusCode)
        assertNotNull(error.cause)
        assertEquals(2, callCount)
    }

    @Test
    fun testDpopProofFailureIsNotConvertedIntoTransportFailure() = runTest {
        var callCount = 0
        val client = createMockClient {
            callCount += 1
            error("DPoP proof must fail before HTTP")
        }

        val error = assertFailsWith<IllegalStateException> {
            TokenRequestBuilder(clientConfig, client).exchangePreAuthorizedCode(
                tokenEndpoint = tokenEndpoint,
                preAuthorizedCode = "pre-auth-code",
                dpopProofFactory = { _, _ -> throw IllegalStateException("unsupported DPoP algorithm") },
            )
        }

        assertEquals("unsupported DPoP algorithm", error.message)
        assertEquals(0, callCount)
    }

    @Test
    fun testOAuthErrorParsingPreservesCancellation() = runTest {
        val bodyReady = CompletableDeferred<Unit>()
        val body = ByteChannel()
        val client = createMockClient {
            body.writeString("{\"error\":")
            bodyReady.complete(Unit)
            respond(
                content = body,
                status = HttpStatusCode.BadRequest,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
            )
        }

        val request = async(start = CoroutineStart.UNDISPATCHED) {
            TokenRequestBuilder(clientConfig, client).exchangeAuthorizationCode(
                tokenEndpoint = tokenEndpoint,
                code = "auth-code",
            )
        }
        bodyReady.await()
        request.cancel()

        assertFailsWith<CancellationException> { request.await() }
    }

    @Test
    fun testDpopNonceChallengeRegeneratesProof() = runTest {
        var callCount = 0
        val proofInputs = mutableListOf<Pair<String, String?>>()
        val client = createMockClient { request ->
            callCount += 1
            assertEquals("proof-$callCount", request.headers["DPoP"])
            if (callCount == 1) {
                respond(
                    content = "{}",
                    status = HttpStatusCode.Unauthorized,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        HttpHeaders.WWWAuthenticate to listOf("DPoP error=\"use_dpop_nonce\""),
                        "DPoP-Nonce" to listOf("server-nonce"),
                    ),
                )
            } else {
                respond(
                    content = """{"access_token":"dpop-token","token_type":"DPoP"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }

        val response = TokenRequestBuilder(clientConfig, client).exchangeAuthorizationCode(
            tokenEndpoint = tokenEndpoint,
            code = "auth-code",
            dpopProofFactory = { endpoint, nonce ->
                proofInputs += endpoint to nonce
                "proof-${proofInputs.size}"
            },
        )

        assertEquals("dpop-token", response.access_token)
        assertEquals(
            listOf(tokenEndpoint to null, tokenEndpoint to "server-nonce"),
            proofInputs,
        )
    }

    @Test
    fun testAttestationChallengeErrorRegeneratesPop() = runTest {
        var callCount = 0
        var challenge: String? = null
        val popValues = mutableListOf<String?>()
        val client = createMockClient { request ->
            callCount += 1
            popValues += request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]
            if (callCount == 1) {
                respond(
                    content = """{"error":"use_attestation_challenge"}""",
                    status = HttpStatusCode.BadRequest,
                    headers = headersOf(
                        HttpHeaders.ContentType to listOf("application/json"),
                        CLIENT_ATTESTATION_CHALLENGE to listOf("challenge-2"),
                    ),
                )
            } else {
                respond(
                    content = """{"access_token":"attested-token","token_type":"Bearer"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }

        val response = TokenRequestBuilder(clientConfig, client).exchangeAuthorizationCode(
            tokenEndpoint = tokenEndpoint,
            code = "auth-code",
            attestationHeadersFactory = {
                ClientAttestationHeaders(
                    attestationJwt = "attestation.jwt",
                    popJwt = "pop-${challenge ?: "initial"}",
                )
            },
            dpopProofFactory = null,
            onResponseHeaders = { headers ->
                challenge = headers[CLIENT_ATTESTATION_CHALLENGE]
            },
        )

        assertEquals("attested-token", response.access_token)
        assertEquals(listOf<String?>("pop-initial", "pop-challenge-2"), popValues)
    }

    @Test
    fun testDpopNonceRetryRegeneratesAttestationPopAfterChallenge() = runTest {
        var callCount = 0
        var challenge: String? = null
        val proofInputs = mutableListOf<Pair<String, String?>>()
        val popValues = mutableListOf<String?>()
        val client = createMockClient { request ->
            callCount += 1
            popValues += request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]
            if (callCount == 1) {
                respond(
                    content = "{}",
                    status = HttpStatusCode.Unauthorized,
                    headers = headersOf(
                        HttpHeaders.WWWAuthenticate to listOf("DPoP error=\"use_dpop_nonce\""),
                        "DPoP-Nonce" to listOf("server-nonce"),
                        CLIENT_ATTESTATION_CHALLENGE to listOf("challenge-2"),
                    ),
                )
            } else {
                respond(
                    content = """{"access_token":"attested-dpop-token","token_type":"DPoP"}""",
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
        }

        val response = TokenRequestBuilder(clientConfig, client).exchangeAuthorizationCode(
            tokenEndpoint = tokenEndpoint,
            code = "auth-code",
            attestationHeadersFactory = {
                ClientAttestationHeaders(
                    attestationJwt = "attestation.jwt",
                    popJwt = "pop-${challenge ?: "initial"}",
                )
            },
            dpopProofFactory = { endpoint, nonce ->
                proofInputs += endpoint to nonce
                "proof-${proofInputs.size}"
            },
            onResponseHeaders = { headers ->
                challenge = headers[CLIENT_ATTESTATION_CHALLENGE]
            },
        )

        assertEquals("attested-dpop-token", response.access_token)
        assertEquals(listOf<String?>("pop-initial", "pop-challenge-2"), popValues)
        assertEquals(
            listOf(tokenEndpoint to null, tokenEndpoint to "server-nonce"),
            proofInputs,
        )
    }
    @Test
    fun independentChallengeBudgetsRecoverInEitherOrderAndPreserveTheGrant() = runTest {
        for (errors in listOf(
            listOf("use_attestation_challenge", "use_dpop_nonce"),
            listOf("use_dpop_nonce", "use_attestation_challenge"),
            listOf("use_attestation_challenge", "use_attestation_challenge"),
            listOf("use_dpop_nonce", "use_dpop_nonce"),
        )) {
            val context = id.waltid.openid4vci.wallet.attestation.ClientAttestationChallengeContext()
            val forms = mutableListOf<String>()
            val pops = mutableListOf<String?>()
            val nonces = mutableListOf<String?>()
            val client = createMockClient { request ->
                forms += request.bodyText()
                pops += request.headers[ClientAttestationHeaders.HEADER_ATTESTATION_POP]
                val error = errors.getOrNull(forms.lastIndex)
                if (error == null) respond("""{"access_token":"access","token_type":"DPoP"}""",
                    headers = headersOf(HttpHeaders.ContentType, "application/json"))
                else respond("""{"error":"$error"}""", HttpStatusCode.BadRequest,
                    headersOf(HttpHeaders.ContentType to listOf("application/json"),
                        CLIENT_ATTESTATION_CHALLENGE to listOf("challenge-${forms.size}"),
                        "DPoP-Nonce" to listOf("nonce-${forms.size}")))
            }
            suspend fun exchange() = TokenRequestBuilder(clientConfig, client).exchangeAuthorizationCode(
                tokenEndpoint = tokenEndpoint, code = "single-use-code", codeVerifier = "same-verifier",
                attestationHeadersFactory = {
                    ClientAttestationHeaders("same-attestation", "pop-${forms.size}-${context.challenge}")
                },
                dpopProofFactory = { _, nonce -> nonces += nonce; "dpop-${forms.size}" },
                onResponseHeaders = context::observe,
            )
            if (errors.distinct().size == 2) {
                assertEquals("access", exchange().access_token)
                assertEquals(3, forms.size)
                assertEquals(listOf(null, "nonce-1", "nonce-2"), nonces)
                assertTrue(pops[2]!!.endsWith("challenge-2"))
            } else {
                assertFailsWith<TokenRequestException> { exchange() }
                assertEquals(2, forms.size)
            }
            assertEquals(1, forms.distinct().size)
            assertEquals(forms.size, pops.distinct().size)
            client.close()
        }
    }

}
