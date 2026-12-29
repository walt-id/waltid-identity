@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.waltid.openid4vp.wallet.request

import id.walt.certificate.x509.X509CertificateUtil
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto.keys.Key
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.openid4vp.clientidprefix.ClientIdError
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.ClientIdX509TrustRegistry
import id.walt.trust.decision.TrustDecisionEvaluator
import id.walt.trust.model.TrustDecision
import id.walt.trust.model.TrustDecisionCode
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.authorization.RequestUriHttpMethod
import id.walt.webdatafetching.WebDataFetcher
import id.walt.webdatafetching.WebDataFetchingConfiguration
import id.walt.webdatafetching.config.RequestConfiguration
import id.waltid.openid4vp.wallet.PresentationRequestValidator
import id.waltid.openid4vp.wallet.response.ResponseEncryption
import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock

class AuthorizationRequestResolverJvmTest {

    @Test
    fun `legacy resolver keeps unprefixed plain client ids compatible`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "legacy-verifier")
            parameters.append("response_type", "vp_token")
            parameters.append("response_mode", "fragment")
            parameters.append("redirect_uri", "https://verifier.example/callback")
            parameters.append("nonce", "legacy-nonce")
        }.build()

        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = requestUrl,
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            enforceFinalRequestObject = false,
        ) { _, _ -> error("request_uri fetch should not be called") }

        assertEquals("legacy-verifier", resolved.authorizationRequest.clientId)
    }

    @Test
    fun `strict resolver rejects the legacy unprefixed plain client id`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "legacy-verifier")
            parameters.append("response_type", "vp_token")
            parameters.append("response_mode", "fragment")
            parameters.append("redirect_uri", "https://verifier.example/callback")
            parameters.append("nonce", "strict-nonce")
        }.build()

        assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
            ) { _, _ -> error("request_uri fetch should not be called") }
        }
    }

    @Test
    fun `POST rejects unsigned JSON even when legacy validation is requested`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "legacy-verifier")
            parameters.append("request_uri", "https://verifier.example/request")
            parameters.append("request_uri_method", "post")
        }.build()
        assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(requestUrl, enforceFinalRequestObject = false) { _, _ ->
                AuthorizationRequestResolver.RequestUriFetchResponse(
                    status = HttpStatusCode.OK,
                    contentType = ContentType.Application.Json,
                    body = "{}",
                    walletNonce = "sent-nonce",
                )
            }
        }
    }

    @Test
    fun `strict resolver requires a nonce-bound signed POST response`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
            parameters.append("request_uri", "https://verifier.example/request")
            parameters.append("request_uri_method", "post")
        }.build()

        val error = assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ ->
                AuthorizationRequestResolver.RequestUriFetchResponse(
                    status = io.ktor.http.HttpStatusCode.OK,
                    contentType = ContentType.Application.Json,
                    body = "{}",
                    walletNonce = null,
                )
            }
        }

        assertEquals("request_uri_method=post response is missing the wallet_nonce binding", error.message)
    }

    @Test
    fun `strict resolver rejects request and request uri together`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "verifier2")
            parameters.append("request", unsignedJwt("{\"client_id\":\"verifier2\",\"nonce\":\"n\"}"))
            parameters.append("request_uri", "https://verifier.example/request")
        }.build()

        val error = assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ -> error("request_uri fetch must not be called") }
        }
        assertEquals("Authorization Request must not contain both request and request_uri", error.message)
    }

    @Test
    fun `strict resolver rejects request uri method without request uri`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
            parameters.append("request_uri_method", "post")
        }.build()

        val error = assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ -> error("request_uri fetch must not be called") }
        }
        assertEquals("request_uri_method must not be present without request_uri", error.message)
    }

    @Test
    fun `unsigned redirect uri query is accepted only when unsigned requests are allowed`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
            parameters.append("response_type", "vp_token")
            parameters.append("response_mode", "fragment")
            parameters.append("redirect_uri", "https://verifier.example/callback")
            parameters.append("nonce", "nonce")
        }.build()

        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
            ) { _, _ -> error("request_uri fetch should not be called") }
        }

        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = requestUrl,
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        ) { _, _ -> error("request_uri fetch should not be called") }
        assertEquals("https://verifier.example/callback", resolved.authorizationRequest.redirectUri)
    }

    @Test
    fun `strict plain request rejects redirect uri mismatch`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
            parameters.append("response_type", "vp_token")
            parameters.append("response_mode", "fragment")
            parameters.append("redirect_uri", "https://attacker.example/callback")
            parameters.append("nonce", "nonce")
        }.build()

        assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ -> error("request_uri fetch should not be called") }
        }
    }

    @Test
    fun `strict plain request rejects non redirect client identifier prefixes`() = runBlocking {
        listOf("did:jwk:verifier", "did:key:z6Mkverifier").forEach { clientId ->
            val requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", clientId)
                parameters.append("response_type", "vp_token")
                parameters.append("response_mode", "fragment")
                parameters.append("redirect_uri", "https://verifier.example/callback")
                parameters.append("nonce", "nonce")
            }.build()

            assertFailsWith<IllegalArgumentException>("plain $clientId request must be rejected") {
                AuthorizationRequestResolver.resolve(
                    requestUrl = requestUrl,
                    unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
                ) { _, _ -> error("request_uri fetch should not be called") }
            }
        }
    }

    @Test
    fun `unsigned request object does not require aud`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
            parameters.append("request_uri", "https://verifier.example/request")
        }.build()
        val payload = """{"client_id":"redirect_uri:https://verifier.example/callback","nonce":"n","response_type":"vp_token","response_mode":"direct_post","response_uri":"https://verifier.example/callback"}"""
        val b64 = { value: String ->
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.encodeToByteArray())
        }
        val unsignedWithoutAud = "${b64("""{"alg":"none"}""")}.${b64(payload)}."

        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = requestUrl,
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        ) { _, _ ->
            AuthorizationRequestResolver.RequestUriFetchResponse(
                status = io.ktor.http.HttpStatusCode.OK,
                contentType = ContentType("application", "oauth-authz-req+jwt"),
                body = unsignedWithoutAud,
            )
        }

        assertEquals(
            "redirect_uri:https://verifier.example/callback",
            resolved.authorizationRequest.clientId,
        )
        assertEquals("https://verifier.example/callback", resolved.authorizationRequest.responseUri)
    }

    @Test
    fun `signed request object still requires aud`() = runBlocking {
        val trustedKey = JWKKey.generate(KeyType.Ed25519)
        val requestObject = trustedKey.signJws(
            buildJsonObject {
                put("client_id", "verifier2")
                put("nonce", "nonce-123")
            }.toString().encodeToByteArray(),
            mapOf(
                "typ" to JsonPrimitive("oauth-authz-req+jwt"),
                "kid" to JsonPrimitive(trustedKey.getKeyId()),
            ),
        )
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "verifier2")
            parameters.append("request", requestObject)
        }.build()

        val error = assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
                fetchRequestUri = { _, _ -> error("request_uri fetch should not be called") },
                trustConfiguration = ClientIdTrustConfiguration(
                    preRegisteredClients = mapOf(
                        "verifier2" to ClientMetadata(
                            jwks = ClientMetadata.Jwks(listOf(trustedKey.getPublicKey().exportJWKObject())),
                        )
                    ),
                ),
            )
        }
        assertTrue(
            "aud must contain" in (error.message ?: ""),
            "signed Request Objects still require aud, was: ${error.message}",
        )
    }

    @Test
    fun `request object audience and temporal claims are enforced`() = runBlocking {
        val now = Clock.System.now().epochSeconds
        val cases = listOf(
            "expired" to "{\"client_id\":\"verifier2\",\"nonce\":\"n\",\"aud\":\"https://self-issued.me/v2\",\"exp\":${now - 3600}}",
            "future nbf" to "{\"client_id\":\"verifier2\",\"nonce\":\"n\",\"aud\":\"https://self-issued.me/v2\",\"nbf\":${now + 3600}}",
            "malformed exp" to "{\"client_id\":\"verifier2\",\"nonce\":\"n\",\"aud\":\"https://self-issued.me/v2\",\"exp\":\"soon\"}",
        )
        cases.forEach { (_, payload) ->
            val requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
                parameters.append("request", unsignedJwt(payload.replace("\"client_id\":\"verifier2\"", "\"client_id\":\"redirect_uri:https://verifier.example/callback\"")))
            }.build()
            assertFailsWith<IllegalArgumentException> {
                AuthorizationRequestResolver.resolve(
                    requestUrl = requestUrl,
                    unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
                ) { _, _ -> error("request_uri fetch should not be called") }
            }
        }
    }

    @Test
    fun `request object accepts a configured audience`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
            parameters.append(
                "request",
                unsignedJwt("{\"client_id\":\"redirect_uri:https://verifier.example/callback\",\"nonce\":\"n\",\"aud\":\"https://audience.example\"}"),
            )
        }.build()

        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = requestUrl,
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            expectedRequestObjectAudience = "https://audience.example",
            fetchRequestUri = { _, _ -> error("request_uri fetch should not be called") },
            trustConfiguration = ClientIdTrustConfiguration(),
        )
        assertEquals("redirect_uri:https://verifier.example/callback", resolved.authorizationRequest.clientId)
    }

    @Test
    fun `strict POST rejects unsigned JSON response and mismatched wallet nonce`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "verifier2")
            parameters.append("request_uri", "https://verifier.example/request")
            parameters.append("request_uri_method", "post")
        }.build()

        val unsignedJsonError = assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ ->
                AuthorizationRequestResolver.RequestUriFetchResponse(
                    status = io.ktor.http.HttpStatusCode.OK,
                    contentType = ContentType.Application.Json,
                    body = "{\"client_id\":\"verifier2\",\"nonce\":\"n\"}",
                    walletNonce = "wallet-nonce",
                )
            }
        }
        assertEquals("request_uri_method=post requires application/oauth-authz-req+jwt", unsignedJsonError.message)

        val nonceRequestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
            parameters.append("request_uri", "https://verifier.example/request")
            parameters.append("request_uri_method", "post")
        }.build()

        val nonceError = assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = nonceRequestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ ->
                AuthorizationRequestResolver.RequestUriFetchResponse(
                    status = io.ktor.http.HttpStatusCode.OK,
                    contentType = ContentType.parse("application/oauth-authz-req+jwt"),
                    body = unsignedJwt("{\"client_id\":\"redirect_uri:https://verifier.example/callback\",\"nonce\":\"n\",\"aud\":\"https://self-issued.me/v2\",\"wallet_nonce\":\"other\"}"),
                    walletNonce = "wallet-nonce",
                )
            }
        }
        assertEquals("AuthorizationRequest object wallet_nonce mismatch for request_uri_method=post", nonceError.message)
    }

    @Test
    fun `request uri post wallet metadata declares supported response and client id capabilities`() {
        val metadata = Json.parseToJsonElement(
            AuthorizationRequestResolver.buildRequestUriPostWalletMetadata(
                vpFormatsSupported = jsonObjectOf("dc+sd-jwt" to jsonObjectOf()),
            ),
        ).jsonObject

        assertEquals(
            AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE,
            metadata.getValue("issuer").jsonPrimitive.content,
        )
        assertEquals(
            listOf("vp_token", "vp_token id_token"),
            metadata.getValue("response_types_supported").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            listOf("fragment", "query", "direct_post", "direct_post.jwt", "form_post"),
            metadata.getValue("response_modes_supported").jsonArray.map { it.jsonPrimitive.content },
        )
        val expectedClientIdPrefixes =
            listOf(
                "redirect_uri",
                "decentralized_identifier",
            )
        assertFalse("client_id_schemes_supported" in metadata)
        assertEquals(
            expectedClientIdPrefixes,
            metadata.getValue("client_id_prefixes_supported").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            JwsAlgorithm.entries.filterNot { it == JwsAlgorithm.ED448 }.map { it.identifier },
            metadata.getValue("request_object_signing_alg_values_supported").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            jsonObjectOf("dc+sd-jwt" to jsonObjectOf()),
            metadata.getValue("vp_formats_supported").jsonObject,
        )
    }

    @Test
    fun `wallet metadata advertises trust-dependent client id schemes only when configured`() {
        val metadata = Json.parseToJsonElement(
            AuthorizationRequestResolver.buildRequestUriPostWalletMetadata(
                vpFormatsSupported = jsonObjectOf(),
                trustConfiguration = ClientIdTrustConfiguration(
                    x509TrustAnchors = InMemoryTrustStore(listOf(X509CertificateUtil.parseCertificatePem(ANCHOR_PEM))),
                    trustedVerifierAttestationIssuers = setOf("did:example:attester"),
                ),
            )
        ).jsonObject

        assertEquals(
            listOf("redirect_uri", "x509_san_dns", "x509_hash", "decentralized_identifier", "verifier_attestation"),
            metadata.getValue("client_id_prefixes_supported").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `wallet metadata advertises x509 client id prefixes with a trust registry and no anchors`() {
        val metadata = Json.parseToJsonElement(
            AuthorizationRequestResolver.buildRequestUriPostWalletMetadata(
                vpFormatsSupported = jsonObjectOf(),
                trustConfiguration = ClientIdTrustConfiguration(
                    x509TrustRegistry = ClientIdX509TrustRegistry(
                        TrustDecisionEvaluator { TrustDecision(TrustDecisionCode.NOT_TRUSTED) }
                    ),
                ),
            )
        ).jsonObject

        assertEquals(
            listOf("redirect_uri", "x509_san_dns", "x509_hash", "decentralized_identifier"),
            metadata.getValue("client_id_prefixes_supported").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `wallet metadata does not advertise x509 client id prefixes with an empty trust store`() {
        val metadata = Json.parseToJsonElement(
            AuthorizationRequestResolver.buildRequestUriPostWalletMetadata(
                vpFormatsSupported = jsonObjectOf(),
                trustConfiguration = ClientIdTrustConfiguration(x509TrustAnchors = InMemoryTrustStore()),
            )
        ).jsonObject

        assertEquals(
            listOf("redirect_uri", "decentralized_identifier"),
            metadata.getValue("client_id_prefixes_supported").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `without local PKIX only a trust registry enables the x509 client id prefixes`() {
        val registry = ClientIdX509TrustRegistry(TrustDecisionEvaluator { TrustDecision(TrustDecisionCode.NOT_TRUSTED) })
        val anchors = InMemoryTrustStore(listOf(X509CertificateUtil.parseCertificatePem(ANCHOR_PEM)))

        assertTrue(ClientIdTrustConfiguration(x509TrustRegistry = registry).supportsX509ClientIdPrefixes(pkixAvailable = false))
        assertTrue(
            ClientIdTrustConfiguration(x509TrustAnchors = anchors, x509TrustRegistry = registry)
                .supportsX509ClientIdPrefixes(pkixAvailable = false)
        )
        assertFalse(ClientIdTrustConfiguration(x509TrustAnchors = anchors).supportsX509ClientIdPrefixes(pkixAvailable = false))
        assertFalse(ClientIdTrustConfiguration().supportsX509ClientIdPrefixes(pkixAvailable = false))
        assertTrue(ClientIdTrustConfiguration(x509TrustAnchors = anchors).supportsX509ClientIdPrefixes(pkixAvailable = true))
    }

    @Test
    fun `an unavailable trust source answers 503 temporarily_unavailable, a rejection 400`() {
        val unavailable = AuthorizationRequestResolver.SignedAuthorizationRequestValidationException(ClientIdError.X509TrustSourceUnavailable)
        assertEquals(503, unavailable.status)
        assertEquals("temporarily_unavailable", unavailable.errorCode)

        val rejected = AuthorizationRequestResolver.SignedAuthorizationRequestValidationException(
            ClientIdError.X509TrustRegistryRejected("Trust decision is NOT_TRUSTED")
        )
        assertEquals(400, rejected.status)
        assertEquals("invalid_request", rejected.errorCode)

        val invalidClient = AuthorizationRequestResolver.SignedAuthorizationRequestValidationException(ClientIdError.InvalidClient)
        assertEquals(400, invalidClient.status)
        assertEquals("invalid_client", invalidClient.errorCode)
    }

    @Test
    fun `signed-only wallet metadata does not advertise redirect uri`() {
        val metadata = Json.parseToJsonElement(
            AuthorizationRequestResolver.buildRequestUriPostWalletMetadata(
                vpFormatsSupported = jsonObjectOf(),
                trustConfiguration = ClientIdTrustConfiguration(
                    preRegisteredClients = mapOf("verifier2" to ClientMetadata()),
                ),
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
            )
        ).jsonObject

        assertEquals(
            listOf("pre-registered", "decentralized_identifier"),
            metadata.getValue("client_id_prefixes_supported").jsonArray.map { it.jsonPrimitive.content },
        )
        assertEquals(
            JwsAlgorithm.entries.filterNot { it == JwsAlgorithm.ED448 }.map { it.identifier },
            metadata.getValue("request_object_signing_alg_values_supported").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test
    fun `request URI negotiation advertises only the representations supported by each policy`() = runBlocking {
        val jwt = "application/oauth-authz-req+jwt"
        val configuration = WebDataFetchingConfiguration(
            request = RequestConfiguration(headers = mapOf(HttpHeaders.Accept to "application/json")),
        )
        val requests = mutableListOf<Pair<HttpMethod, List<String>?>>()
        HttpClient(MockEngine { request ->
            requests += request.method to request.headers.getAll(HttpHeaders.Accept)
            respond("request-object", headers = headersOf(HttpHeaders.ContentType, jwt))
        }) { configuration.applyConfigurationToHttpClient(this) }.use { client ->
            val fetcher = WebDataFetcher.wrapping(client, "negotiation-test", configuration)
            for (method in listOf(null, RequestUriHttpMethod.GET, RequestUriHttpMethod.POST)) {
                for (policy in AuthorizationRequestResolver.UnsignedRequestObjectPolicy.entries) {
                    AuthorizationRequestResolver.fetchRequestUriWithWebDataFetcher(
                        fetcher, "https://verifier.example/request", method,
                        sendWalletMetadata = false, unsignedRequestObjectPolicy = policy,
                    )
                    val post = method == RequestUriHttpMethod.POST
                    val accept = if (post || policy == AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED)
                        jwt else "$jwt, application/json;q=0.9"
                    assertEquals((if (post) HttpMethod.Post else HttpMethod.Get) to listOf(accept), requests.single())
                    requests.clear()
                }
            }
        }
    }

    @Test
    fun `request uri post fetch sends wallet metadata and wallet nonce as form fields`() = runBlocking {
        var capturedRequest: HttpRequestData? = null
        val client = HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    capturedRequest = request
                    respond(
                        content = "signed-request-object",
                        headers = headersOf(HttpHeaders.ContentType, "application/oauth-authz-req+jwt"),
                    )
                }
            }
        }
        val fetcher = WebDataFetcher.wrapping(client, id = "authorization-request-resolver-test")
        val walletMetadata = AuthorizationRequestResolver.buildRequestUriPostWalletMetadata(
            vpFormatsSupported = jsonObjectOf("dc+sd-jwt" to jsonObjectOf()),
        )

        val response = AuthorizationRequestResolver.fetchRequestUriWithWebDataFetcher(
            webResolveAuthReq = fetcher,
            requestUri = "https://verifier.example/request.jwt",
            requestUriMethod = RequestUriHttpMethod.POST,
            requestUriPostWalletMetadata = walletMetadata,
        )
        val request = requireNotNull(capturedRequest)
        val form = parseQueryString(request.bodyText())

        assertEquals(HttpMethod.Post, request.method)
        assertEquals(ContentType.Application.FormUrlEncoded, request.body.contentType)
        val sentMetadata = Json.parseToJsonElement(requireNotNull(form["wallet_metadata"])).jsonObject
        Json.parseToJsonElement(walletMetadata).jsonObject.forEach { (name, value) ->
            assertEquals(value, sentMetadata[name])
        }
        val encryptionKey = sentMetadata.getValue("jwks").jsonObject.getValue("keys").jsonArray.single().jsonObject
        assertEquals("enc", encryptionKey.getValue("use").jsonPrimitive.content)
        assertFalse("d" in encryptionKey)
        assertEquals(response.walletNonce, form["wallet_nonce"])
        assertFalse(response.walletNonce.isNullOrBlank())
        assertEquals("signed-request-object", response.body)
    }

    @Test
    fun `legacy request uri post fetch preserves supplied issuer and defaults only when absent`() = runBlocking {
        val defaultIssuer = AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE
        for ((metadata, expectedIssuer) in listOf(
            null to defaultIssuer,
            "{}" to defaultIssuer,
            """{"issuer":"https://wallet.example"}""" to "https://wallet.example",
        )) {
            HttpClient(MockEngine { request ->
                val form = parseQueryString(request.bodyText())
                val sentMetadata = Json.parseToJsonElement(requireNotNull(form["wallet_metadata"])).jsonObject
                assertEquals(expectedIssuer, sentMetadata.getValue("issuer").jsonPrimitive.content)
                respond("request-object")
            }).use { client ->
                AuthorizationRequestResolver.fetchRequestUriWithWebDataFetcher(
                    WebDataFetcher.wrapping(client, id = "legacy-wallet-metadata-test"),
                    "https://verifier.example/request", RequestUriHttpMethod.POST,
                    requestUriPostWalletMetadata = metadata,
                )
            }
        }
    }

    @Test
    fun `unsigned request object is rejected when policy requires signed request objects`() {
        val requestObject = unsignedJwt(
            """
            {
              "client_id":"verifier2",
              "nonce":"nonce-123",
              "aud":"https://self-issued.me/v2"
            }
            """.trimIndent(),
        )
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "verifier2")
            parameters.append("request", requestObject)
        }.build()

        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            runBlocking {
                AuthorizationRequestResolver.resolve(
                    requestUrl = requestUrl,
                    unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
                ) { _, _ ->
                    error("request_uri fetch should not be called for inline request objects")
                }
            }
        }
    }

    @Test
    fun `unsigned request object is accepted when policy explicitly allows unsigned request objects`() {
        val requestObject = unsignedJwt(
            """
            {
              "client_id":"redirect_uri:https://verifier.example/callback",
              "nonce":"nonce-123",
              "aud":"https://self-issued.me/v2"
            }
            """.trimIndent(),
        )
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
            parameters.append("request", requestObject)
        }.build()

        val resolved = runBlocking {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ ->
                error("request_uri fetch should not be called for inline request objects")
            }
        }

        assertIs<ResolvedAuthorizationRequest.UnsignedRequestObject>(resolved)
        assertEquals("redirect_uri:https://verifier.example/callback", resolved.authorizationRequest.clientId)
        assertEquals(requestObject, resolved.requestObject)
    }

    @Test
    fun `request object with wrong typ is rejected`() {
        val requestObject = unsignedJwt(
            payloadJson = """{"client_id":"redirect_uri:https://verifier.example/callback","nonce":"nonce-123"}""",
            type = "JWT",
        )
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
            parameters.append("request", requestObject)
        }.build()

        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                AuthorizationRequestResolver.resolve(
                    requestUrl,
                    AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
                ) { _, _ -> error("request_uri fetch should not be called") }
            }
        }
    }

    @Test
    fun `outer and request object client ids must match`() {
        val requestObject = unsignedJwt("""{"client_id":"redirect_uri:https://inner.example/callback","nonce":"nonce-123"}""")
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://outer.example/callback")
            parameters.append("request", requestObject)
        }.build()

        assertFailsWith<IllegalArgumentException> {
            runBlocking {
                AuthorizationRequestResolver.resolve(
                    requestUrl,
                    AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
                ) { _, _ -> error("request_uri fetch should not be called") }
            }
        }
    }

    @Test
    fun `signed request object failures distinguish the type, client binding and unsupported prefix`() = runBlocking {
        val key = JWKKey.generate(KeyType.Ed25519)
        suspend fun resolve(
            typ: String?,
            inner: JsonPrimitive? = JsonPrimitive("verifier2"),
            outer: String = "verifier2",
        ) {
            val jwt = key.signJws(
                buildJsonObject {
                    if (inner != null) put("client_id", inner)
                    put("aud", "https://self-issued.me/v2")
                }.toString().encodeToByteArray(),
                if (typ == null) emptyMap() else mapOf("typ" to JsonPrimitive(typ)),
            )
            AuthorizationRequestResolver.resolveInlineRequestObject(
                jwt, ClientIdTrustConfiguration(), requireOuterClientId = true, outerClientId = outer,
            )
        }

        for (typ in listOf(null, "JWT")) {
            val error = assertFailsWith<AuthorizationRequestResolver.InvalidRequestObjectTypeException> { resolve(typ) }
            assertEquals(typ == null, error.missing)
        }
        val validType = "oauth-authz-req+jwt"
        assertFailsWith<AuthorizationRequestResolver.RequestObjectClientIdMismatchException> {
            resolve(validType, inner = JsonPrimitive("other"))
        }
        for (invalid in listOf(null, JsonPrimitive(" "), JsonPrimitive(123))) {
            val error = assertFailsWith<IllegalArgumentException> { resolve(validType, inner = invalid) }
            assertFalse(error is AuthorizationRequestResolver.RequestObjectClientIdMismatchException)
            assertEquals("Authorization Request Object client_id is required", error.message)
        }
        val unsupported = assertFailsWith<AuthorizationRequestResolver.SignedAuthorizationRequestValidationException> {
            resolve(validType, inner = JsonPrimitive("unknown:id"), outer = "unknown:id")
        }
        assertIs<ClientIdError.UnsupportedPrefix>(unsupported.clientIdError)
        assertEquals(400, unsupported.status)
    }

    @Test
    fun `pre-registered request object verifies against trusted metadata JWK`() = runBlocking {
        val trustedKey = JWKKey.generate(KeyType.Ed25519)
        val requestObject = signedRequestObject(trustedKey)
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "verifier2")
            parameters.append("request", requestObject)
        }.build()

        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = requestUrl,
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
            fetchRequestUri = { _, _ -> error("request_uri fetch should not be called") },
            trustConfiguration = ClientIdTrustConfiguration(
                preRegisteredClients = mapOf(
                    "verifier2" to ClientMetadata(
                        jwks = ClientMetadata.Jwks(listOf(trustedKey.getPublicKey().exportJWKObject())),
                    )
                ),
            ),
        )

        val authenticated = assertIs<ResolvedAuthorizationRequest.AuthenticatedRequestObject>(resolved)
        assertEquals(requestObject, authenticated.requestObject)
        assertEquals("EdDSA", authenticated.authentication.algorithm)
        assertEquals(trustedKey.getKeyId(), authenticated.authentication.keyId)
        assertIs<id.walt.openid4vp.clientidprefix.prefixes.PreRegistered>(authenticated.authentication.clientId)
    }

    @Test
    fun `pre-registered request object rejects invalid signature`() = runBlocking {
        val trustedKey = JWKKey.generate(KeyType.Ed25519)
        val attackerKey = JWKKey.generate(KeyType.Ed25519)
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "verifier2")
            parameters.append("request", signedRequestObject(attackerKey))
        }.build()

        val error = assertFailsWith<AuthorizationRequestResolver.SignedAuthorizationRequestValidationException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
                fetchRequestUri = { _, _ -> error("request_uri fetch should not be called") },
                trustConfiguration = ClientIdTrustConfiguration(
                    preRegisteredClients = mapOf(
                        "verifier2" to ClientMetadata(
                            jwks = ClientMetadata.Jwks(listOf(trustedKey.getPublicKey().exportJWKObject())),
                        )
                    ),
                ),
            )
        }

        assertEquals(ClientIdError.InvalidSignature, error.clientIdError)
    }

    @Test
    fun `unsigned pre-registered JSON is accepted when redirect_uris match`() = runBlocking {
        val destination = "https://verifier.example/callback"
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "verifier2")
            parameters.append("request_uri", "https://verifier.example/request")
        }.build()
        val trust = ClientIdTrustConfiguration(
            preRegisteredClients = mapOf(
                "verifier2" to ClientMetadata(redirectUris = listOf(destination)),
            ),
        )
        val fetchJson = { _: String, _: RequestUriHttpMethod? ->
            AuthorizationRequestResolver.RequestUriFetchResponse(
                status = io.ktor.http.HttpStatusCode.OK,
                contentType = ContentType.Application.Json,
                body = """{"client_id":"verifier2","response_type":"vp_token","response_mode":"direct_post","response_uri":"$destination","nonce":"nonce-123"}""",
            )
        }

        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
                fetchRequestUri = fetchJson,
                trustConfiguration = trust,
            )
        }

        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = requestUrl,
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            fetchRequestUri = fetchJson,
            trustConfiguration = trust,
        )
        assertIs<ResolvedAuthorizationRequest.Plain>(resolved)
        assertEquals("verifier2", resolved.authorizationRequest.clientId)
        assertEquals(destination, resolved.authorizationRequest.responseUri)
    }

    @Test
    fun `unsigned pre-registered JSON rejects client_metadata and mismatched redirect_uris`() = runBlocking {
        val destination = "https://verifier.example/callback"
        val trust = ClientIdTrustConfiguration(
            preRegisteredClients = mapOf(
                "verifier2" to ClientMetadata(redirectUris = listOf(destination)),
            ),
        )

        suspend fun resolveBody(body: String) = AuthorizationRequestResolver.resolve(
            requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", "verifier2")
                parameters.append("request_uri", "https://verifier.example/request")
            }.build(),
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            fetchRequestUri = { _, _ ->
                AuthorizationRequestResolver.RequestUriFetchResponse(
                    status = io.ktor.http.HttpStatusCode.OK,
                    contentType = ContentType.Application.Json,
                    body = body,
                )
            },
            trustConfiguration = trust,
        )

        val metadataError = assertFailsWith<AuthorizationRequestResolver.SignedAuthorizationRequestValidationException> {
            resolveBody(
                """{"client_id":"verifier2","response_type":"vp_token","response_mode":"direct_post","response_uri":"$destination","nonce":"n","client_metadata":{"client_name":"spoof"}}""",
            )
        }
        assertEquals(ClientIdError.InvalidClient, metadataError.clientIdError)
        assertEquals("invalid_client", metadataError.errorCode)

        val uriError = assertFailsWith<AuthorizationRequestResolver.SignedAuthorizationRequestValidationException> {
            resolveBody(
                """{"client_id":"verifier2","response_type":"vp_token","response_mode":"direct_post","response_uri":"https://attacker.example/collect","nonce":"n"}""",
            )
        }
        assertIs<ClientIdError.UnregisteredRedirectUri>(uriError.clientIdError)

        val urlClientId = "https://verifier.example.com"
        val urlTrust = ClientIdTrustConfiguration(
            preRegisteredClients = mapOf(
                urlClientId to ClientMetadata(redirectUris = listOf(destination)),
            ),
        )
        val urlResolved = AuthorizationRequestResolver.resolve(
            requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", urlClientId)
                parameters.append("request_uri", "https://verifier.example/request")
            }.build(),
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            fetchRequestUri = { _, _ ->
                AuthorizationRequestResolver.RequestUriFetchResponse(
                    status = io.ktor.http.HttpStatusCode.OK,
                    contentType = ContentType.Application.Json,
                    body = """{"client_id":"$urlClientId","response_type":"vp_token","response_mode":"direct_post","response_uri":"$destination","nonce":"n"}""",
                )
            },
            trustConfiguration = urlTrust,
        )
        assertEquals(urlClientId, urlResolved.authorizationRequest.clientId)
    }

    @Test
    fun `unsigned query pre-registered is accepted when redirect_uris match`() = runBlocking {
        val destination = "https://verifier.example/callback"
        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", "verifier2")
                parameters.append("response_type", "vp_token")
                parameters.append("response_mode", "direct_post")
                parameters.append("response_uri", destination)
                parameters.append("nonce", "nonce-123")
            }.build(),
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            fetchRequestUri = { _, _ -> error("request_uri fetch should not be called") },
            trustConfiguration = ClientIdTrustConfiguration(
                preRegisteredClients = mapOf(
                    "verifier2" to ClientMetadata(redirectUris = listOf(destination)),
                ),
            ),
        )
        assertIs<ResolvedAuthorizationRequest.Plain>(resolved)
        assertEquals("verifier2", resolved.authorizationRequest.clientId)
    }

    @Test
    fun `request uri post can omit optional wallet metadata`() {
        val parameters = parseQueryString(
            AuthorizationRequestResolver.buildRequestUriPostBody(
                walletNonce = "nonce",
                walletMetadata = "{\"vp_formats_supported\":{}}",
                sendWalletMetadata = false,
            )
        )

        assertEquals("nonce", parameters["wallet_nonce"])
        assertEquals(null, parameters["wallet_metadata"])
    }

    private fun unsignedJwt(payloadJson: String, type: String = "oauth-authz-req+jwt"): String {
        val header = """{"alg":"none","typ":"$type"}"""
        return listOf(header, payloadJson)
            .joinToString(".") { segment ->
                Base64.getUrlEncoder().withoutPadding().encodeToString(segment.toByteArray())
            } + "."
    }

    private suspend fun signedRequestObject(key: Key): String = key.signJws(
        buildJsonObject {
            put("client_id", "verifier2")
            put("nonce", "nonce-123")
            put("aud", "https://self-issued.me/v2")
        }.toString().encodeToByteArray(),
        mapOf(
            "typ" to JsonPrimitive("oauth-authz-req+jwt"),
            "kid" to JsonPrimitive(key.getKeyId()),
        ),
    )

    private fun jsonObjectOf(vararg pairs: Pair<String, kotlinx.serialization.json.JsonElement>) =
        kotlinx.serialization.json.JsonObject(mapOf(*pairs))

    private fun HttpRequestData.bodyText(): String =
        (body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    /**
     * A bare `+` in the query must survive as a literal plus, or every Credential Format Identifier
     * containing one (`dc+sd-jwt`, `vc+sd-jwt`) is mangled into a format that matches nothing. Ktor's
     * [io.ktor.http.Url.parameters] form-decodes `+` to a space, which broke every SD-JWT VC
     * presentation over `request_method=url_query` while leaving `mso_mdoc` unaffected.
     * See AuthorizationRequestResolver.authorizationRequestParameters.
     */
    @Test
    fun `plus in the authorization request query is a literal plus, not a space`() {
        val url = URLBuilder(
            "openid4vp://authorize" +
                    "?client_id=redirect_uri%3Ahttps%3A%2F%2Fverifier.example.com%2Fresponse" +
                    "&client_metadata=%7B%22vp_formats_supported%22%3A%7B%22dc+sd-jwt%22%3A%7B%7D%7D%7D" +
                    "&nonce=abc%20def"
        ).build()

        val parameters = AuthorizationRequestResolver.authorizationRequestParameters(url)

        assertEquals(
            """{"vp_formats_supported":{"dc+sd-jwt":{}}}""",
            parameters["client_metadata"],
            "the format identifier must keep its '+'",
        )
        // Ktor's own parsing is what this works around - confirm the difference is real.
        assertEquals(
            """{"vp_formats_supported":{"dc sd-jwt":{}}}""",
            url.parameters["client_metadata"],
        )
        // A genuinely intended space is percent-encoded and still decodes.
        assertEquals("abc def", parameters["nonce"])
    }

    /**
     * The conformance suite emits `{"alg":"none"}` - no `typ` - for
     * `request_method=request_uri_unsigned`, so an unsigned Request Object without `typ` has to be
     * accepted. A `typ` that is present but wrong must still be refused.
     * See AuthorizationRequestResolver.requireRequestObjectType.
     */
    @Test
    fun `unsigned request object may omit typ but not misstate it`() = runBlocking {
        val clientId = "redirect_uri:https://verifier.example.com/response"
        val claims = buildJsonObject {
            put("client_id", JsonPrimitive(clientId))
            put("response_type", JsonPrimitive("vp_token"))
            put("response_mode", JsonPrimitive("direct_post"))
            put("nonce", JsonPrimitive("n-0S6_WzA2Mj"))
            put("response_uri", JsonPrimitive("https://verifier.example.com/response"))
            put("aud", JsonPrimitive("https://self-issued.me/v2"))
        }
        val b64 = { value: String ->
            Base64.getUrlEncoder().withoutPadding().encodeToString(value.encodeToByteArray())
        }
        fun plainJwt(header: String) = "${b64(header)}.${b64(Json.encodeToString(claims))}."

        suspend fun resolve(header: String) = AuthorizationRequestResolver.resolve(
            requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", clientId)
                parameters.append("request", plainJwt(header))
            }.build(),
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            fetchRequestUri = { _, _ -> error("request_uri must not be fetched for an inline request") },
        )

        // The suite's shape: alg=none, no typ.
        assertEquals(clientId, resolve("""{"alg":"none"}""").authorizationRequest.clientId)

        for (typ in listOf("\"JWT\"", "null", "[]")) {
            val wrongTyp = assertFailsWith<AuthorizationRequestResolver.InvalidRequestObjectTypeException> {
                resolve("""{"alg":"none","typ":$typ}""")
            }
            assertFalse(wrongTyp.missing)
        }
    }

    /**
     * Unsigned JSON from `request_uri` is the Verifier2 bootstrap. HAIP (REQUIRE_SIGNED) rejects it,
     * including `redirect_uri`. ALLOW_UNSIGNED accepts JSON only for that prefix.
     */
    @Test
    fun `unsigned JSON request uri is accepted for redirect uri only when unsigned requests are allowed`() = runBlocking {
        val destination = "https://verifier.example/callback"
        val clientId = "redirect_uri:$destination"
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", clientId)
            parameters.append("request_uri", "https://verifier.example/request")
        }.build()

        val fetchJson = { _: String, _: RequestUriHttpMethod? ->
            AuthorizationRequestResolver.RequestUriFetchResponse(
                status = io.ktor.http.HttpStatusCode.OK,
                contentType = ContentType.Application.Json,
                body = """{"client_id":"$clientId","response_type":"vp_token","response_mode":"direct_post","nonce":"nonce-123"}""",
            )
        }

        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED,
                fetchRequestUri = fetchJson,
            )
        }

        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = requestUrl,
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            fetchRequestUri = fetchJson,
        )

        assertIs<ResolvedAuthorizationRequest.Plain>(resolved)
        assertEquals(clientId, resolved.authorizationRequest.clientId)
        assertEquals(destination, resolved.authorizationRequest.responseUri)

        val malformed = assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { uri, method -> fetchJson(uri, method).copy(body = """{"client_id":123}""") }
        }
        assertEquals("Authorization Request Object client_id is required", malformed.message)
    }

    @Test
    fun `strict resolver rejects unsigned JSON request uri for prefixes that can sign`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "x509_san_dns:bank.example.com")
            parameters.append("request_uri", "https://verifier.example/request")
        }.build()

        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ ->
                AuthorizationRequestResolver.RequestUriFetchResponse(
                    status = io.ktor.http.HttpStatusCode.OK,
                    contentType = ContentType.Application.Json,
                    body = """{"client_id":"x509_san_dns:bank.example.com","nonce":"nonce-123"}""",
                )
            }
        }
    }

    @Test
    fun `strict unsigned JSON request uri binds redirect uri destination`() = runBlocking {
        val destination = "https://verifier.example/callback"
        val clientId = "redirect_uri:$destination"
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", clientId)
            parameters.append("request_uri", "https://verifier.example/request")
        }.build()

        val mismatch = assertFailsWith<AuthorizationRequestResolver.ResponseDestinationMismatchException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ ->
                AuthorizationRequestResolver.RequestUriFetchResponse(
                    status = io.ktor.http.HttpStatusCode.OK,
                    contentType = ContentType.Application.Json,
                    body = """{"client_id":"$clientId","response_type":"vp_token","response_mode":"direct_post","response_uri":"https://attacker.example/collect","nonce":"nonce-123"}""",
                )
            }
        }
        assertEquals("Authorization Request response_uri does not match the redirect_uri client_id", mismatch.message)
    }

    /**
     * Unsigned Request Objects (`alg: none`) are accepted only with ALLOW_UNSIGNED and only for
     * `redirect_uri`. HAIP (REQUIRE_SIGNED) rejects them, including `redirect_uri`. Signable
     * prefixes stay rejected even when unsigned requests are allowed.
     */
    @Test
    fun `unsigned request object is allowed only for redirect uri when unsigned requests are allowed`() = runBlocking {
        suspend fun resolveUnsigned(
            clientId: String,
            policy: AuthorizationRequestResolver.UnsignedRequestObjectPolicy,
        ) = AuthorizationRequestResolver.resolve(
            requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", clientId)
                parameters.append(
                    "request",
                    unsignedJwt("""{"client_id":"$clientId","nonce":"nonce-123","aud":"https://self-issued.me/v2"}"""),
                )
            }.build(),
            unsignedRequestObjectPolicy = policy,
        ) { _, _ -> error("request_uri fetch should not be called for inline request objects") }

        val redirectUriClientId = "redirect_uri:https://verifier.example.com/response"
        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            resolveUnsigned(redirectUriClientId, AuthorizationRequestResolver.UnsignedRequestObjectPolicy.REQUIRE_SIGNED)
        }
        assertEquals(
            redirectUriClientId,
            resolveUnsigned(
                redirectUriClientId,
                AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ).authorizationRequest.clientId,
        )

        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            resolveUnsigned(
                "x509_san_dns:bank.example.com",
                AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            )
        }
        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            resolveUnsigned(
                "x509_hash:Uvo3HtuIxuhC92rShpgqcT3YXwrqRxWEviRiA0OZszk",
                AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            )
        }
        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            resolveUnsigned(
                "decentralized_identifier:did:web:verifier.example.com",
                AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            )
        }
        Unit
    }

    /**
     * OpenID4VP 1.0 Section 5.9.3: under `redirect_uri` the Client Identifier *is* the response
     * destination, and the Verifier MAY omit the parameter. Both directions matter - deriving the
     * omitted value, and refusing a value that contradicts the Client Identifier, which would
     * otherwise have the wallet post a Presentation to a URI the identifier does not authorise.
     */
    @Test
    fun `redirect_uri client id binds the response destination`() = runBlocking {
        val destination = "https://verifier.example.com/response"
        val clientId = "redirect_uri:$destination"

        suspend fun resolvePlain(vararg extra: Pair<String, String>) = AuthorizationRequestResolver.resolve(
            requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", clientId)
                parameters.append("response_type", "vp_token")
                parameters.append("response_mode", "direct_post")
                parameters.append("nonce", "nonce-123")
                extra.forEach { (k, value) -> parameters.append(k, value) }
            }.build(),
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        ) { _, _ -> error("request_uri fetch should not be called") }

        // Omitted: derived from the client_id.
        assertEquals(destination, resolvePlain().authorizationRequest.responseUri)

        // Stated consistently: kept as-is.
        assertEquals(
            destination,
            resolvePlain("response_uri" to destination).authorizationRequest.responseUri,
        )

        // Contradicting the client_id: refused, so the VP Token cannot be posted elsewhere.
        val mismatch = assertFailsWith<AuthorizationRequestResolver.ResponseDestinationMismatchException> {
            resolvePlain("response_uri" to "https://attacker.example.org/collect")
        }
        assertEquals("Authorization Request response_uri does not match the redirect_uri client_id", mismatch.message)
    }

    @Test
    fun `duplicate client id cannot bypass authentication`() = runBlocking {
        val requestUrl = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", "redirect_uri:https://receiver.example/response")
            parameters.append("client_id", "x509_san_dns:verifier.example")
            parameters.append("response_type", "vp_token")
            parameters.append("response_mode", "direct_post")
            parameters.append("response_uri", "https://receiver.example/response")
            parameters.append("nonce", "nonce")
        }.build()

        val error = assertFailsWith<IllegalArgumentException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = requestUrl,
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            ) { _, _ -> error("request_uri fetch should not be called") }
        }
        assertTrue(
            "must not be repeated" in (error.message ?: ""),
            "expected a duplicate-parameter failure, was: ${error.message}",
        )
    }

    @Test
    fun `duplicate destination and response mode parameters are rejected`() = runBlocking {
        suspend fun resolve(vararg extra: Pair<String, String>) = AuthorizationRequestResolver.resolve(
            requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", "redirect_uri:https://verifier.example/callback")
                parameters.append("response_type", "vp_token")
                extra.forEach { (key, value) -> parameters.append(key, value) }
            }.build(),
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
        ) { _, _ -> error("request_uri fetch should not be called") }

        val destinationError = assertFailsWith<IllegalArgumentException> {
            resolve(
                "response_mode" to "direct_post",
                "response_uri" to "https://verifier.example/callback",
                "response_uri" to "https://attacker.example/collect",
                "nonce" to "nonce",
            )
        }
        assertTrue("must not be repeated" in (destinationError.message ?: ""))

        val modeError = assertFailsWith<IllegalArgumentException> {
            resolve(
                "response_mode" to "direct_post",
                "response_mode" to "fragment",
                "nonce" to "nonce",
            )
        }
        assertTrue("must not be repeated" in (modeError.message ?: ""))
    }

    @Test
    fun `unsigned pre-registered encrypted response uses registered metadata jwks`() = runBlocking {
        val destination = "https://verifier.example/callback"
        val encJwk = responseEncryptionJwk()
        val registered = ClientMetadata(
            redirectUris = listOf(destination),
            jwks = ClientMetadata.Jwks(listOf(encJwk)),
            encryptedResponseEncValuesSupported = listOf("A256GCM"),
        )
        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", "verifier2")
                parameters.append("response_type", "vp_token")
                parameters.append("response_mode", "direct_post.jwt")
                parameters.append("response_uri", destination)
                parameters.append("nonce", "nonce-123")
            }.build(),
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            fetchRequestUri = { _, _ -> error("request_uri fetch should not be called") },
            trustConfiguration = ClientIdTrustConfiguration(
                preRegisteredClients = mapOf("verifier2" to registered),
            ),
        )

        val plain = assertIs<ResolvedAuthorizationRequest.Plain>(resolved)
        assertNull(plain.authorizationRequest.clientMetadata)
        assertNotNull(plain.effectiveClientMetadata?.jwks)
        assertTrue(plain.client.responseDestinationAuthenticated)
        assertNotNull(ResponseEncryption.resolveCrypto2(plain))
        PresentationRequestValidator.requireErrorResponseCanBeSent(plain)
    }

    @Test
    fun `signed pre-registered encrypted response uses registered metadata jwks`() = runBlocking {
        val destination = "https://verifier.example/callback"
        val signingKey = JWKKey.generate(KeyType.Ed25519)
        val encJwk = responseEncryptionJwk()
        val requestObject = signingKey.signJws(
            buildJsonObject {
                put("client_id", "verifier2")
                put("nonce", "nonce-123")
                put("aud", "https://self-issued.me/v2")
                put("response_type", "vp_token")
                put("response_mode", "direct_post.jwt")
                put("response_uri", destination)
            }.toString().encodeToByteArray(),
            mapOf(
                "typ" to JsonPrimitive("oauth-authz-req+jwt"),
                "kid" to JsonPrimitive(signingKey.getKeyId()),
            ),
        )
        val resolved = AuthorizationRequestResolver.resolve(
            requestUrl = URLBuilder("openid4vp://authorize").apply {
                parameters.append("client_id", "verifier2")
                parameters.append("request", requestObject)
            }.build(),
            unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
            fetchRequestUri = { _, _ -> error("request_uri fetch should not be called") },
            trustConfiguration = ClientIdTrustConfiguration(
                preRegisteredClients = mapOf(
                    "verifier2" to ClientMetadata(
                        redirectUris = listOf(destination),
                        jwks = ClientMetadata.Jwks(
                            listOf(signingKey.getPublicKey().exportJWKObject(), encJwk),
                        ),
                        encryptedResponseEncValuesSupported = listOf("A256GCM"),
                    ),
                ),
            ),
        )

        val authenticated = assertIs<ResolvedAuthorizationRequest.AuthenticatedRequestObject>(resolved)
        assertNull(authenticated.authorizationRequest.clientMetadata)
        assertNotNull(ResponseEncryption.resolveCrypto2(authenticated))
    }

    @Test
    fun `signed pre-registered request with inline client metadata is invalid_client`() = runBlocking {
        val signingKey = JWKKey.generate(KeyType.Ed25519)
        val requestObject = signingKey.signJws(
            buildJsonObject {
                put("client_id", "verifier2")
                put("nonce", "nonce-123")
                put("aud", "https://self-issued.me/v2")
                put("client_metadata", buildJsonObject { put("client_name", "spoof") })
            }.toString().encodeToByteArray(),
            mapOf(
                "typ" to JsonPrimitive("oauth-authz-req+jwt"),
                "kid" to JsonPrimitive(signingKey.getKeyId()),
            ),
        )
        val error = assertFailsWith<AuthorizationRequestResolver.SignedAuthorizationRequestValidationException> {
            AuthorizationRequestResolver.resolve(
                requestUrl = URLBuilder("openid4vp://authorize").apply {
                    parameters.append("client_id", "verifier2")
                    parameters.append("request", requestObject)
                }.build(),
                unsignedRequestObjectPolicy = AuthorizationRequestResolver.UnsignedRequestObjectPolicy.ALLOW_UNSIGNED,
                fetchRequestUri = { _, _ -> error("request_uri fetch should not be called") },
                trustConfiguration = ClientIdTrustConfiguration(
                    preRegisteredClients = mapOf(
                        "verifier2" to ClientMetadata(
                            jwks = ClientMetadata.Jwks(listOf(signingKey.getPublicKey().exportJWKObject())),
                        ),
                    ),
                ),
            )
        }
        assertEquals(ClientIdError.InvalidClient, error.clientIdError)
        assertEquals("invalid_client", error.errorCode)
    }

    private suspend fun responseEncryptionJwk() = buildJsonObject {
        JWKKey.generate(KeyType.secp256r1).getPublicKey().exportJWKObject()
            .forEach { (name, value) -> put(name, value) }
        put("use", "enc")
        put("alg", "ECDH-ES")
        put("kid", "enc-key")
    }

    private companion object {
        /** The demo verifier certificate from wallet-api2's `wallet-service.conf`, used as a pinned anchor. */
        const val ANCHOR_PEM = """-----BEGIN CERTIFICATE-----
MIIB2DCCAX+gAwIBAgIUHM9IDlzSNPwZcKStPxhcDrQBxPEwCgYIKoZIzj0EAwIw
MTEdMBsGA1UEAwwUdmVyaWZpZXIuZXhhbXBsZS5jb20xEDAOBgNVBAoMB3dhbHQu
aWQwHhcNMjYwODEzMDAwMDAwWhcNMjgwODEzMDAwMDAwWjAxMR0wGwYDVQQDDBR2
ZXJpZmllci5leGFtcGxlLmNvbTEQMA4GA1UECgwHd2FsdC5pZDBZMBMGByqGSM49
AgEGCCqGSM49AwEHA0IABBv04AXNAZJjIqYkP+oJGpiJ95pqe4XE62bsqy05pJz9
VkRMZdXYXSMff5AJLrnHiN0x5MV6u/8vrAcytGUe4z6jdTBzMAwGA1UdEwEB/wQC
MAAwDgYDVR0PAQH/BAQDAgeAMBMGA1UdJQQMMAoGCCsGAQUFBwMCMB8GA1UdEQQY
MBaCFHZlcmlmaWVyLmV4YW1wbGUuY29tMB0GA1UdDgQWBBSCJZ2bjB1VuLM8lvN8
e/M4MYmLvzAKBggqhkjOPQQDAgNHADBEAiAI8wYnWdTWeqNLKMVw8UU4xPPnZkR4
5NhD/iUNKexRdgIgCdTIULB9hbTNdm+S7nANVTuVw3Kw0tnUjF7Ihdia/dw=
-----END CERTIFICATE-----"""
    }
}
