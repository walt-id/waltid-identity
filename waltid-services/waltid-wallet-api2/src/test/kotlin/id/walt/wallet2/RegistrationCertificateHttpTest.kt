package id.walt.wallet2

import id.walt.commons.config.ConfigManager
import id.walt.commons.featureflag.FeatureConfig
import id.walt.commons.featureflag.FeatureManager
import id.walt.commons.testing.E2ETest
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.registration.RegistrationCertificate
import id.walt.registration.RegistrationCertificateTrustSettings
import id.walt.registration.registrationFixture
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

class RegistrationCertificateHttpTest {
    @Test
    fun `startup-configured registration permissions are enforced over HTTP`() {
        val fixture = runBlocking { registrationFixture() }
        val requestKey = runBlocking { JWKKey.generate(KeyType.secp256r1) }
        val publicKey = runBlocking { requestKey.getPublicKey().exportJWKObject() }
        // Independent wire values exercise the ETSI singular claim field through the HTTP boundary.
        val registered = Json.parseToJsonElement("""[{"format":"dc+sd-jwt","meta":{"vct_values":["pid"]},"claim":[{"path":["age_over_18"]}]}]""")
        val certificate = runBlocking { RegistrationCertificate.generate(JsonObject(fixture.claims + ("credentials" to registered)),
            fixture.key, listOf(fixture.leaf.encodedDer.toByteArray().encodeToBase64())) }
        suspend fun requestUrl(claim: String, registration: String? = certificate): String {
            val jwt = requestKey.signJws(buildJsonObject {
                put("client_id", "verifier"); put("response_type", "vp_token"); put("response_mode", "direct_post")
                put("response_uri", "https://verifier.example/response"); put("nonce", "nonce")
                put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE); put("iat", Clock.System.now().epochSeconds)
                put("dcql_query", Json.parseToJsonElement("""{"credentials":[{"id":"pid","format":"dc+sd-jwt","meta":{"vct_values":["pid"]},"claims":[{"path":["$claim"]}]}]}"""))
                if (registration != null) put("verifier_info", JsonArray(listOf(buildJsonObject { put("format", "registration_cert"); put("data", registration) })))
            }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("oauth-authz-req+jwt"), "kid" to JsonPrimitive("request-key")))
            return URLBuilder("openid4vp://authorize").apply { parameters.append("client_id", "verifier"); parameters.append("request", jwt) }.buildString()
        }
        try {
            E2ETest("127.0.0.1", 0, failEarly = true).testBlock(
                features = listOf(OSSWallet2FeatureCatalog),
                preload = {
                    ConfigManager.preloadConfig("_features", FeatureConfig(disabledFeatures = listOf("auth", "wallet2-persistence")))
                    ConfigManager.preloadConfig("wallet-service", OSSWallet2ServiceConfig(
                        publicBaseUrl = Url("http://127.0.0.1"), clientIdTrust = ClientIdTrustConfig(
                            preRegisteredClients = mapOf("verifier" to ClientMetadata(
                                jwks = ClientMetadata.Jwks(listOf(JsonObject(publicKey + ("kid" to JsonPrimitive("request-key"))))),
                                redirectUris = listOf("https://verifier.example/response"),
                            )),
                            registrationCertificates = RegistrationCertificateTrustSettings(listOf(fixture.root.encodedPem), mapOf("verifier" to "registered-party")),
                        ),
                    ))
                },
                init = { OSSWallet2Service.configureInMemory() },
                module = { wallet2Module(withPlugins = false) },
            ) {
                val http = testHttpClient()
                test("real routes accept registered requests and reject over-asking") {
                    val created = http.post("/wallet") { setBody(buildJsonObject {}) }
                    assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
                    val wallet = Json.parseToJsonElement(created.bodyAsText()).jsonObject.getValue("walletId").jsonPrimitive.content
                    val key = http.post("/wallet/$wallet/keys/generate") {
                        setBody(Json.parseToJsonElement("""{"backend":"jwk","keyType":"secp256r1"}"""))
                    }
                    assertEquals(HttpStatusCode.Created, key.status, key.bodyAsText())
                    for ((url, status) in listOf(
                        requestUrl("age_over_18") to HttpStatusCode.OK,
                        requestUrl("name") to HttpStatusCode.BadRequest,
                        requestUrl("age_over_18", "not-a-token") to HttpStatusCode.BadRequest,
                        requestUrl("name", null) to HttpStatusCode.OK,
                    )) {
                        val response = http.post("/wallet/$wallet/credentials/present/resolve-request") { setBody(buildJsonObject { put("requestUrl", url) }) }
                        assertEquals(status, response.status, response.bodyAsText())
                    }
                    val blockedBuild = http.post("/wallet/$wallet/credentials/present/build-vp-token") {
                        setBody(buildJsonObject { put("requestUrl", requestUrl("name")) })
                    }
                    assertEquals(HttpStatusCode.BadRequest, blockedBuild.status, blockedBuild.bodyAsText())
                    assertTrue(blockedBuild.bodyAsText().contains("registered credential permissions"))
                    val missing = http.post("/wallet/missing/credentials/present/resolve-request") {
                        setBody(buildJsonObject { put("requestUrl", requestUrl("age_over_18")) })
                    }
                    assertEquals(HttpStatusCode.NotFound, missing.status)
                }
            }
        } finally {
            OSSWallet2Service.configureInMemory()
            ConfigManager.preclear()
            FeatureManager.preclear()
        }
    }
}
