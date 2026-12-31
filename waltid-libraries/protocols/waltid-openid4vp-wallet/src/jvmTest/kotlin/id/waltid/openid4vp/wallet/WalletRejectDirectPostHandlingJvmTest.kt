package id.waltid.openid4vp.wallet

import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.sun.net.httpserver.HttpServer
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.NoMeta
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts
import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import io.ktor.http.parseQueryString
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

@OptIn(ExperimentalSerializationApi::class)
class WalletRejectDirectPostHandlingJvmTest {

    @Test
    fun registeredMetadataEncryptsRejectionsDuringPresentation() = runTest {
        val recipient = ECKeyGenerator(Curve.P_256).keyID("registered-recipient").keyUse(KeyUse.ENCRYPTION).algorithm(JWEAlgorithm.ECDH_ES).generate()
        val publicKey = Json.parseToJsonElement(recipient.toPublicJWK().toJSONString()).jsonObject
        val metadata = ClientMetadata(
            jwks = ClientMetadata.Jwks(listOf(publicKey)), encryptedResponseEncValuesSupported = listOf("A256GCM"),
        )
        withRecordingServer { origin, requests ->
            for (queries in listOf(emptyList(), listOf(CredentialQuery(
                id = "credential", format = CredentialFormat.JWT_VC_JSON, meta = NoMeta,
            )))) {
                val previousCount = requests.size
                val request = AuthorizationRequest(
                    clientId = "registered-verifier", nonce = "nonce", responseUri = "$origin/response",
                    responseMode = OpenID4VPResponseMode.DIRECT_POST_JWT,
                    dcqlQuery = DcqlQuery(credentials = queries),
                )
                assertNull(request.clientMetadata)
                val result = WalletPresentFunctionality2.walletPresentHandling(
                    holderKey = JWKKey.generate(KeyType.Ed25519), holderDid = "did:example:holder",
                    presentationRequestUrl = Url("openid4vp://authorize"),
                    resolvedAuthorizationRequest = ResolvedAuthorizationRequest.Plain(
                        request, AuthenticatedClientFacts.registered(metadata, request),
                    ),
                    selectCredentialsForQuery = { emptyMap() }, holderPoliciesToRun = null, runPolicies = null,
                    transactionDataTypeRegistry = TransactionDataTypeRegistry(emptySet()),
                ).getOrThrow()
                assertEquals(true, result.transmissionSuccess)
                assertEquals(previousCount + 1, requests.size)
                assertEquals("/response", requests.last().path)
                val form = parseQueryString(requests.last().body)
                assertEquals(setOf("response"), form.names())
                val encrypted = JWEObject.parse(assertNotNull(form["response"]))
                encrypted.decrypt(ECDHDecrypter(recipient))
                val error = Json.parseToJsonElement(encrypted.payload.toString()).jsonObject
                assertNotNull(error["error"])
            }
        }
    }

    @Test
    fun directPost_sendsErrorResponseToResponseUri() = runTest {
        withRecordingServer { origin, requests ->
            val responseUri = "$origin/response"
            val result = WalletPresentFunctionality2.walletRejectHandling(
                authorizationRequest = AuthorizationRequest(
                    responseUri = responseUri,
                    responseMode = OpenID4VPResponseMode.DIRECT_POST,
                    state = "state-123",
                ),
                error = WalletPresentFunctionality2.OID4VPErrorCode.ACCESS_DENIED,
                errorDescription = "User denied",
            ).getOrThrow()

            assertEquals(true, result.transmissionSuccess)
            assertEquals("acknowledged", result.verifierResponse?.jsonObjectValue("status"))
            assertEquals("error=access_denied&error_description=User+denied&state=state-123", requests.single().body)
        }
    }

    @Test
    fun refusalWithBothDestinationsSendsNothing() = runTest {
        withRecordingServer { origin, requests ->
            val uri = "$origin/response"
            for (mode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) {
                val request = AuthorizationRequest(responseUri = uri, redirectUri = uri, responseMode = mode)
                assertTrue(WalletPresentFunctionality2.walletRejectHandling(request).isFailure)
                assertTrue(requests.isEmpty())
            }
        }
    }

    @Test
    fun directPostJwt_protectsTheEntireErrorForTheVerifier() = runTest {
        val recipient = ECKeyGenerator(Curve.P_256).keyID("recipient").keyUse(KeyUse.ENCRYPTION)
            .algorithm(JWEAlgorithm.ECDH_ES).generate()
        val publicKey = Json.parseToJsonElement(recipient.toPublicJWK().toJSONString()).jsonObject
        withRecordingServer { origin, requests ->
            val request = AuthorizationRequest(
                responseUri = "$origin/response",
                responseMode = OpenID4VPResponseMode.DIRECT_POST_JWT,
                state = "state-456",
                clientMetadata = ClientMetadata(
                    jwks = ClientMetadata.Jwks(listOf(publicKey)),
                    encryptedResponseEncValuesSupported = listOf("A256GCM"),
                ),
            )
            WalletPresentFunctionality2.walletRejectHandling(request, errorDescription = "User denied").getOrThrow()
            assertEncryptedError(
                requests.single(), recipient,
                """{"error":"access_denied","error_description":"User denied","state":"state-456"}""",
            )
        }
    }

    @Test
    fun directPostJwt_doesNotSendAPlainErrorWhenEncryptionIsUnavailable() = runTest {
        withRecordingServer { origin, requests ->
            val request = AuthorizationRequest(responseUri = "$origin/response", responseMode = OpenID4VPResponseMode.DIRECT_POST_JWT)
            assertTrue(WalletPresentFunctionality2.walletRejectHandling(request).isFailure)
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun lostOrInvalidAcknowledgementDoesNotProveNonDelivery() = runTest {
        for (reply in listOf("lost", "empty", "wrong-type", "invalid-redirect")) {
            withRecordingServer(reply) { origin, requests ->
                val request = AuthorizationRequest(responseUri = "$origin/response", responseMode = OpenID4VPResponseMode.DIRECT_POST)
                val result = WalletPresentFunctionality2.walletRejectHandling(request)
                assertEquals("error=access_denied", requests.single().body, reply)
                assertEquals(false, result.getOrNull()?.transmissionSuccess, reply)
                assertNull(result.getOrThrow().redirectTo, reply)
                assertEquals(if (reply == "lost") null else 200, result.getOrThrow().httpStatus)
            }
        }
    }

    @Test
    fun malformedDirectPostSendsOnlyInvalidRequestToTheBoundEndpoint() = runTest {
        withRecordingServer { origin, requests ->
            val request = malformedRequest(origin, OpenID4VPResponseMode.DIRECT_POST)

            val result = presentMalformedRequest(request).getOrThrow()

            assertEquals(true, result.transmissionSuccess)
            assertNull(result.getUrl)
            assertNull(result.formPostHtml)
            assertEquals(
                ReceivedRequest("POST", "/response", "error=invalid_request&state=state-123"),
                requests.single(),
            )
        }
    }

    @Test
    fun malformedDirectPostJwtEncryptsTheErrorUsingRegisteredMetadata() = runTest {
        val recipient = ECKeyGenerator(Curve.P_256).keyID("recipient").keyUse(KeyUse.ENCRYPTION)
            .algorithm(JWEAlgorithm.ECDH_ES).generate()
        val publicKey = Json.parseToJsonElement(recipient.toPublicJWK().toJSONString()).jsonObject
        withRecordingServer { origin, requests ->
            val request = malformedRequest(origin, OpenID4VPResponseMode.DIRECT_POST_JWT, clientId = "verifier")
                .copy(redirectUri = "$origin/response")
            val trust = ClientIdTrustConfiguration(preRegisteredClients = mapOf(
                "verifier" to ClientMetadata(
                    redirectUris = listOf("$origin/response"),
                    jwks = ClientMetadata.Jwks(listOf(publicKey)),
                    encryptedResponseEncValuesSupported = listOf("A256GCM"),
                ),
            ))

            assertEquals(true, presentMalformedRequest(request, trust).getOrThrow().transmissionSuccess)

            assertEncryptedError(requests.single(), recipient, """{"error":"invalid_request","state":"state-123"}""")
        }
    }

    private fun assertEncryptedError(post: ReceivedRequest, recipient: ECKey, expected: String) {
        assertEquals("POST", post.method)
        assertEquals("/response", post.path)
        val form = parseQueryString(post.body)
        assertEquals(setOf("response"), form.names())
        val jwe = JWEObject.parse(assertNotNull(form.getAll("response")).single())
        assertEquals(recipient.keyID, jwe.header.keyID)
        assertEquals("A256GCM", jwe.header.encryptionMethod.name)
        jwe.decrypt(ECDHDecrypter(recipient))
        assertEquals(Json.parseToJsonElement(expected), Json.parseToJsonElement(jwe.payload.toString()))
    }

    @Test
    fun expiredResolvedDirectPostCannotSendAnError() = runTest {
        withRecordingServer { origin, requests ->
            val request = malformedRequest(origin, OpenID4VPResponseMode.DIRECT_POST).copy(expiresAt = 1L)
            val resolved = ResolvedAuthorizationRequest.UnsignedRequestObject(request, requestObject = "request")
            val failure = assertFailsWith<IllegalArgumentException> {
                WalletPresentFunctionality2.walletRejectHandling(resolved, "invalid_request").getOrThrow()
            }
            assertTrue(failure.message.orEmpty().contains("expired"))
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun expiredOrRevokedRegistrationPreventsDirectPostRefusal() = runTest {
        withRecordingServer { origin, requests ->
            val request = malformedRequest(origin, OpenID4VPResponseMode.DIRECT_POST)
            val client = AuthenticatedClientFacts.redirectUriBound(request)
            val expired = client.copy(registrationExpiresAt = Instant.fromEpochSeconds(1))
            var checks = 0
            val revoked = client.copy(recheckRegistrationStatus = {
                require(++checks == 1) { "Registration revoked before delivery" }
            })
            for (facts in listOf(expired, revoked)) {
                val resolved = ResolvedAuthorizationRequest.Plain(request, facts)
                val failure = assertFailsWith<IllegalArgumentException> {
                    WalletPresentFunctionality2.walletRejectHandling(resolved, "invalid_request").getOrThrow()
                }
                assertTrue(failure.message.orEmpty().contains("registration", ignoreCase = true))
            }
            assertEquals(2, checks)
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun malformedDirectPostJwtWithoutEncryptionMetadataStaysLocal() = runTest {
        withRecordingServer { origin, requests ->
            val request = malformedRequest(origin, OpenID4VPResponseMode.DIRECT_POST_JWT)
            val failure = assertFailsWith<IllegalArgumentException> {
                presentMalformedRequest(request).getOrThrow()
            }
            assertTrue(failure.message.orEmpty().contains("client_metadata is required"))
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun aCompetingRedirectCannotAuthorizeTheDirectPostResponseUri() = runTest {
        withRecordingServer { origin, requests ->
            val request = malformedRequest(origin, OpenID4VPResponseMode.DIRECT_POST, clientId = "redirect_uri:$origin/competing")

            val failure = assertFailsWith<IllegalArgumentException> {
                presentMalformedRequest(request, withLegacyParameter = true).getOrThrow()
            }

            assertTrue(failure.message.orEmpty().contains("response_uri"))
            assertTrue(requests.isEmpty())
        }
    }

    @Test
    fun theStandaloneWritersCannotSendAnUnverifiedErrorOrAPresentation() = runTest {
        withRecordingServer { origin, requests ->
            val request = malformedRequest(origin, OpenID4VPResponseMode.DIRECT_POST)

            assertFailsWith<IllegalArgumentException> {
                WalletPresentFunctionality2.walletRejectHandling(request, "invalid_request").getOrThrow()
            }
            assertFailsWith<IllegalArgumentException> {
                val unbound = ResolvedAuthorizationRequest.Plain(request)
                WalletPresentFunctionality2.walletRejectHandling(unbound, "invalid_request").getOrThrow()
            }
            assertFailsWith<IllegalArgumentException> {
                WalletPresentFunctionality2.sendAuthorizationResponse(request, vpToken = "{}").getOrThrow()
            }
            assertTrue(requests.isEmpty())
        }
    }

    private fun malformedRequest(
        origin: String,
        mode: OpenID4VPResponseMode,
        clientId: String = "redirect_uri:$origin/response",
    ) = AuthorizationRequest(
        clientId = clientId,
        responseMode = mode,
        responseUri = "$origin/response",
        redirectUri = "$origin/competing",
        state = "state-123",
        nonce = "nonce",
        dcqlQuery = DcqlQuery(credentials = listOf(CredentialQuery("pid", CredentialFormat.JWT_VC_JSON, meta = NoMeta))),
    )

    private suspend fun presentMalformedRequest(
        request: AuthorizationRequest,
        trust: ClientIdTrustConfiguration = ClientIdTrustConfiguration(),
        withLegacyParameter: Boolean = false,
    ): Result<WalletPresentFunctionality2.WalletPresentResult> = WalletPresentFunctionality2.walletPresentHandling(
        holderKey = CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
            GenerateSoftwareKeyRequest(KeyId("holder"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY)),
        ),
        holderDid = null,
        presentationRequestUrl = request.toHttpUrl(URLBuilder("openid4vp://authorize").apply {
            if (withLegacyParameter) parameters.append("presentation_definition", "{}")
        }),
        selectCredentialsForQuery = { error("Malformed request must not select credentials") },
        holderPoliciesToRun = null,
        runPolicies = null,
        transactionDataTypeRegistry = TransactionDataTypeRegistry(),
        clientIdTrustConfiguration = trust,
        legacyFallbackCallback = { throw AssertionError("Malformed direct post must not reach legacy presentation") },
    )

    private data class ReceivedRequest(val method: String, val path: String, val body: String)

    private suspend fun withRecordingServer(
        reply: String = "ok",
        block: suspend (origin: String, requests: List<ReceivedRequest>) -> Unit,
    ) {
        val requests = CopyOnWriteArrayList<ReceivedRequest>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests += ReceivedRequest(
                exchange.requestMethod,
                exchange.requestURI.path,
                exchange.requestBody.readBytes().decodeToString(),
            )
            if (reply == "lost") {
                exchange.close()
                return@createContext
            }
            val response = when (reply) {
                "empty" -> ""
                "invalid-redirect" -> """{"redirect_uri":{}}"""
                else -> """{"status":"acknowledged"}"""
            }.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", if (reply == "wrong-type") "text/plain" else "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }

        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}", requests)
        } finally {
            server.stop(0)
        }
    }

    private fun JsonElement.jsonObjectValue(name: String): String? =
        jsonObject[name]?.jsonPrimitive?.content
}
