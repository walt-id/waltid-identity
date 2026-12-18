package id.walt.wallet2.mobile

import com.sun.net.httpserver.HttpServer
import id.walt.crypto.utils.Base64Utils.encodeToBase64Url
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.sdjwt.SDJwt
import id.walt.wallet2.mobile.presentation.PresentationCredentialSelection
import id.walt.wallet2.mobile.presentation.PresentationPreviewResult
import id.walt.wallet2.mobile.presentation.PresentationSelection
import io.ktor.http.URLBuilder
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Real reviewed wallet submission and HTTP delivery; native authentication is simulated here. */
class NativeScaDirectPostTest {
    @Test
    fun reviewedOrdinaryPaymentDeliversTheSignedProof() = runTest { withContext(Dispatchers.Default) {
        val provider = SyntheticPaymentProvider.create()
        val key = provider.key
        val fixture = scaWalletFixture(key, provider, includeAddress = true)
        val received = AtomicReference<Map<String, String>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/response") { exchange ->
            received.set(exchange.requestBody.bufferedReader().readText().split("&").associate { item ->
                val pair = item.split("=", limit = 2)
                URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
            })
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".toByteArray()) }
        }
        server.start()
        try {
            val endpoint = "http://127.0.0.1:${server.address.port}/response"
            val request = URLBuilder("openid4vp://authorize").apply {
                fixture.request.forEach { (name, value) ->
                    parameters.append(name, if (value is JsonPrimitive) value.content else value.toString())
                }
                parameters["response_mode"] = "direct_post"
                parameters["response_uri"] = endpoint
                parameters["client_id"] = "redirect_uri:$endpoint"
            }.buildString()
            val preview = assertIs<PresentationPreviewResult.Ready>(fixture.wallet.previewPresentation(request)).preview
            val selections = preview.credentialOptions.map {
                PresentationCredentialSelection(it.queryId, it.credential.id)
            }
            val review = fixture.wallet.reviewPresentation(
                preview.previewHandle,
                PresentationSelection(credentials = selections),
            )
            val address = review.claims.credentials.single { it.queryId == "address" }
            val location = address.locations.single { it.sourcePathJson == """["address","city"]""" }
            assertEquals(listOf("synthetic-sca", "synthetic-address"), review.transactions.map { it.authorizer.credentialId })
            val (payment, delivery) = review.transactions
            assertTrue(payment.requiresUnsignedRequestWarning)
            assertFalse(payment.isMdocPayment)
            assertEquals("Delivery", delivery.displayName)
            assertEquals("""{"service":"post"}""", delivery.detailsJson)
            assertEquals(null, delivery.payment)
            assertFalse(delivery.requiresUnsignedRequestWarning)
            val fields = assertNotNull(payment.payment).payment.fields
            val payee = fields.single { it.path == listOf("payee", "name") }
            // Mutation can fail or affect only a detached copy, as with statuses.
            for (rows in listOf(payee.path, fields, location.sharedBy, address.locations, review.claims.credentials, review.statuses, review.transactions)) {
                runCatching { (rows as MutableList<*>).clear() }
            }

            assertEquals(setOf("synthetic-address", "synthetic-sca"), review.statuses.map { it.reference.credentialId }.toSet())
            val reviewedAddress = review.claims.credentials.single { it.queryId == "address" }
            assertEquals(setOf("\"address\".\"city\"", "\"address\".\"country\""), reviewedAddress.locations.single {
                it.sourcePathJson == """["address","city"]"""
            }.sharedBy.toSet())
            assertEquals(mapOf(
                listOf("transaction_id") to "synthetic", listOf("amount") to "12.5", listOf("currency") to "EUR",
                listOf("payee", "name") to "Synthetic shop", listOf("payee", "id") to "synthetic",
            ), assertNotNull(review.transactions.first().payment).payment.fields.associate { it.path to it.value })

            fixture.wallet.submitPresentation(review)
            val posted = Json.parseToJsonElement(assertNotNull(received.get()).getValue("vp_token")).jsonObject
            fun token(query: String) = posted.getValue(query).jsonArray.single().jsonPrimitive.content
            val vp = token("payment")
            val proof = CompactJws.verify(vp.substringAfterLast('~'), key, JwsAlgorithm.ES256)
            val claims = Json.parseToJsonElement(proof.payload.decodeToString()).jsonObject
            assertEquals("redirect_uri:$endpoint", claims["aud"]?.jsonPrimitive?.content)
            assertEquals("direct_post", claims["response_mode"]?.jsonPrimitive?.content)
            assertEquals(2, claims["amr"]?.jsonArray?.size)
            assertFalse(claims["jti"]?.jsonPrimitive?.content.isNullOrBlank())
            val hashes = fixture.request.getValue("transaction_data").jsonArray.map {
                MessageDigest.getInstance("SHA-256").digest(it.jsonPrimitive.content.encodeToByteArray()).encodeToBase64Url()
            }
            assertEquals(buildJsonArray { add(hashes.first()) }, claims["transaction_data_hashes"])
            val addressProof = CompactJws.verify(token("address").substringAfterLast('~'), key, JwsAlgorithm.ES256)
            val addressClaims = Json.parseToJsonElement(addressProof.payload.decodeToString()).jsonObject
            assertEquals(buildJsonArray { add(hashes.last()) }, addressClaims["transaction_data_hashes"])
            assertFalse("amr" in addressClaims)
            assertEquals(setOf("address", "payment"), posted.keys)
            assertEquals(posted.keys, review.claims.credentials.map { it.queryId }.toSet())
            review.claims.credentials.forEach {
                assertEquals(SDJwt.parse(token(it.queryId)).fullPayload, Json.parseToJsonElement(it.claimsJson))
            }
        } finally { server.stop(0) }
    } }
}
