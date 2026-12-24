package id.waltid.openid4vp.wallet

import io.ktor.http.Url

import id.waltid.openid4vp.wallet.request.ResolvedAuthorizationRequest

import id.waltid.openid4vp.wallet.request.AuthenticatedClientFacts

import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry

import id.walt.dcql.models.meta.NoMeta

import id.walt.dcql.models.DcqlQuery

import id.walt.dcql.models.CredentialQuery

import id.walt.dcql.models.CredentialFormat

import id.walt.crypto.keys.jwk.JWKKey

import id.walt.crypto.keys.KeyType

import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.crypto.ECDHDecrypter
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.sun.net.httpserver.HttpServer
import id.walt.verifier.openid.models.authorization.ClientMetadata
import io.ktor.http.parseQueryString
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.openid.OpenID4VPResponseMode
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSerializationApi::class)
class WalletRejectDirectPostHandlingJvmTest {

    @Test
    fun registeredMetadataEncryptsRejectionsDuringPresentation() = runTest {
        val recipient = ECKeyGenerator(Curve.P_256).keyID("registered-recipient").keyUse(KeyUse.ENCRYPTION).algorithm(JWEAlgorithm.ECDH_ES).generate()
        val publicKey = Json.parseToJsonElement(recipient.toPublicJWK().toJSONString()).jsonObject
        val metadata = ClientMetadata(
            jwks = ClientMetadata.Jwks(listOf(publicKey)), encryptedResponseEncValuesSupported = listOf("A256GCM"),
        )
        withRecordingServer { uri, body ->
            for (queries in listOf(emptyList(), listOf(CredentialQuery(
                id = "credential", format = CredentialFormat.JWT_VC_JSON, meta = NoMeta,
            )))) {
                body.set(null)
                val request = AuthorizationRequest(
                    clientId = "registered-verifier", nonce = "nonce", responseUri = uri,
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
                val form = parseQueryString(assertNotNull(body.get()))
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
        withRecordingServer { responseUri, receivedBody ->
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
            assertEquals("error=access_denied&error_description=User+denied&state=state-123", assertNotNull(receivedBody.get()))
        }
    }

    @Test
    fun refusalWithBothDestinationsSendsNothing() = runTest {
        withRecordingServer { uri, body ->
            for (mode in OpenID4VPResponseMode.DIRECT_POST_RESPONSES) {
                val request = AuthorizationRequest(responseUri = uri, redirectUri = uri, responseMode = mode)
                assertTrue(WalletPresentFunctionality2.walletRejectHandling(request).isFailure)
                assertNull(body.get())
            }
        }
    }

    @Test
    fun directPostJwt_protectsTheEntireErrorForTheVerifier() = runTest {
        val recipient = ECKeyGenerator(Curve.P_256).keyID("recipient").keyUse(KeyUse.ENCRYPTION)
            .algorithm(JWEAlgorithm.ECDH_ES).generate()
        val publicKey = Json.parseToJsonElement(recipient.toPublicJWK().toJSONString()).jsonObject
        withRecordingServer { uri, body ->
            val request = AuthorizationRequest(
                responseUri = uri,
                responseMode = OpenID4VPResponseMode.DIRECT_POST_JWT,
                state = "state-456",
                clientMetadata = ClientMetadata(
                    jwks = ClientMetadata.Jwks(listOf(publicKey)),
                    encryptedResponseEncValuesSupported = listOf("A256GCM"),
                ),
            )
            WalletPresentFunctionality2.walletRejectHandling(request, errorDescription = "User denied").getOrThrow()
            val form = parseQueryString(assertNotNull(body.get()))
            assertEquals(setOf("response"), form.names())
            val encrypted = JWEObject.parse(assertNotNull(form.getAll("response")).single())
            assertEquals(recipient.keyID, encrypted.header.keyID)
            encrypted.decrypt(ECDHDecrypter(recipient))
            assertEquals(
                Json.parseToJsonElement("""{"error":"access_denied","error_description":"User denied","state":"state-456"}"""),
                Json.parseToJsonElement(encrypted.payload.toString()),
            )
        }
    }

    @Test
    fun directPostJwt_doesNotSendAPlainErrorWhenEncryptionIsUnavailable() = runTest {
        withRecordingServer { uri, body ->
            val request = AuthorizationRequest(responseUri = uri, responseMode = OpenID4VPResponseMode.DIRECT_POST_JWT)
            assertTrue(WalletPresentFunctionality2.walletRejectHandling(request).isFailure)
            assertNull(body.get())
        }
    }

    @Test
    fun lostOrInvalidAcknowledgementDoesNotProveNonDelivery() = runTest {
        for (reply in listOf("lost", "empty", "wrong-type", "invalid-redirect")) {
            withRecordingServer(reply) { uri, body ->
                val request = AuthorizationRequest(responseUri = uri, responseMode = OpenID4VPResponseMode.DIRECT_POST)
                val result = WalletPresentFunctionality2.walletRejectHandling(request)
                assertEquals("error=access_denied", body.get(), reply)
                assertEquals(false, result.getOrNull()?.transmissionSuccess, reply)
                assertNull(result.getOrThrow().redirectTo, reply)
                assertEquals(if (reply == "lost") null else 200, result.getOrThrow().httpStatus)
            }
        }
    }

    private suspend fun withRecordingServer(
        reply: String = "ok",
        block: suspend (responseUri: String, receivedBody: AtomicReference<String?>) -> Unit,
    ) {
        val receivedBody = AtomicReference<String?>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/response") { exchange ->
            receivedBody.set(exchange.requestBody.readBytes().decodeToString())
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
            block("http://127.0.0.1:${server.address.port}/response", receivedBody)
        } finally {
            server.stop(0)
        }
    }

    private fun JsonElement.jsonObjectValue(name: String): String? =
        jsonObject[name]?.jsonPrimitive?.content
}
