@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package id.walt.itb

import id.walt.commons.util.Base64Utils.encodeToBase64Url
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.wallet2.data.Wallet
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.serialization.json.Json
import kotlin.test.assertEquals
import io.ktor.http.URLBuilder
import io.ktor.http.Url
import kotlinx.coroutines.test.runTest
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertFailsWith

class ItbWalletDriverTest {
    @Test
    fun `the shared browser redirect requires the launch issuer before exchange`() = runTest {
        val issuer = "https://issuer.example"
        val server = "https://authorization.example"
        val posts = mutableListOf<String>()
        val client = HttpClient(MockEngine) {
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            engine { addHandler { request ->
                if (request.method == HttpMethod.Post) posts += request.url.toString()
                val body = when (request.url.toString()) {
                    "$issuer/offer" -> """{"credential_issuer":"$issuer","credential_configuration_ids":["id"],"grants":{"authorization_code":{}}}"""
                    "$issuer/.well-known/openid-credential-issuer" -> """{
                        "credential_issuer":"$issuer","authorization_servers":["$server"],"credential_endpoint":"$issuer/credential",
                        "credential_configurations_supported":{"id":{"format":"dc+sd-jwt","vct":"id","scope":"id"}}}"""
                    "$server/.well-known/oauth-authorization-server" -> """{"issuer":"$server","token_endpoint":"$server/token",
                        "authorization_endpoint":"$server/authorize","response_types_supported":["code"]}"""
                    "$server/token" -> error("Stop after the authorized submission")
                    else -> error("Unexpected destination")
                }
                respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
            } }
        }
        client.use {
            for (iss in listOf(null, issuer, server)) {
                var opened = false
                val driver = ItbWalletDriver.create(client, Url(server), ClientIdTrustConfiguration()) { url, redirect ->
                    opened = true
                    URLBuilder(redirect).apply {
                        parameters.append("code", "fixture")
                        parameters.append("state", requireNotNull(url.parameters["state"]))
                        if (iss != null) parameters.append("iss", iss)
                    }.build()
                }
                assertFailsWith<IllegalStateException> {
                    driver.execute(ItbWalletInteraction.Offer(URI("openid-credential-offer://?credential_offer_uri=$issuer/offer")))
                }
                assertEquals(true, opened)
                assertEquals(if (iss == server) listOf("$server/token") else emptyList(), posts)
            }
        }
    }

    @Test
    fun `live presentation rejects an unsigned request before wallet disclosure`() = runTest {
        val clientId = "redirect_uri:https://verifier.example/response"
        val header = """{"alg":"none","typ":"oauth-authz-req+jwt"}""".encodeToByteArray().encodeToBase64Url()
        val body = """{"client_id":"$clientId","nonce":"nonce","aud":"https://self-issued.me/v2","response_type":"vp_token","response_mode":"direct_post","response_uri":"https://verifier.example/response"}"""
            .encodeToByteArray().encodeToBase64Url()
        val url = URLBuilder("openid4vp://authorize").apply {
            parameters.append("client_id", clientId)
            parameters.append("request", "$header.$body.")
        }.build()
        val driver = ItbWalletDriver(
            wallet = Wallet(id = "fixture"),
            client = HttpClient(MockEngine) { engine { addHandler { error("No network request expected") } } },
            trustedOrigin = Url("https://dev-i4mlab.aegean.gr"),
            clientIdTrust = ClientIdTrustConfiguration(),
            authorize = { _, _ -> error("No authorization callback expected") },
        )
        assertFailsWith<AuthorizationRequestResolver.UnsignedAuthorizationRequestNotAllowedException> {
            driver.execute(ItbWalletInteraction.Presentation(URI(url.toString())))
        }
    }
}
