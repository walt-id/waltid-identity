package id.walt.wallet2.server

import com.sun.net.httpserver.HttpServer
import id.walt.errors.ClientRequestException
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.server.models.ResolveBatchOfferResponse
import id.walt.wallet2.server.models.ResolveOfferDetailedResponse
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import id.walt.wallet2.handlers.RequestTokenRequest
import id.walt.wallet2.handlers.WalletIssuanceHandler
import id.walt.wallet2.handlers.RequestTokenDetailedResult
import id.walt.wallet2.handlers.RequestTokenResult
import id.walt.wallet2.server.handlers.Wallet2RouteHandler.registerWallet2Routes
import id.walt.wallet2.stores.inmemory.InMemoryWalletStore
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class WalletTokenRoutesTest {
    @Test
    fun isolatedRoutesPreserveReleasedWireAndExposeBatchMetadata() = testApplication {
        val issuer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val issuerUrl = "http://127.0.0.1:${issuer.address.port}"
        val authorizationServer = "$issuerUrl/as"
        val selectedServer = AtomicReference(authorizationServer)
        val advertised = AtomicReference<String?>("true")
        val tokenCalls = AtomicInteger()
        issuer.createContext("/") { exchange ->
            val response = when (exchange.requestURI.path) {
                "/.well-known/openid-credential-issuer" -> """{
                  "credential_issuer":"$issuerUrl","authorization_servers":["${selectedServer.get()}"],"credential_endpoint":"$issuerUrl/credential","batch_credential_issuance":{"batch_size":2},
                  "credential_configurations_supported":{"identity":{"format":"dc+sd-jwt","vct":"identity","scope":"identity"}}}"""
                "/.well-known/oauth-authorization-server/as", "/.well-known/oauth-authorization-server/consent" -> """{
                  "issuer":"${selectedServer.get()}",${advertised.get()?.let { """"authorization_response_iss_parameter_supported":$it,""" }.orEmpty()}"token_endpoint":"$issuerUrl/token","authorization_endpoint":"${selectedServer.get()}/authorize",
                  "response_types_supported":["code"]}"""
                "/token" -> {
                    exchange.requestBody.use { val _ = it.readBytes() }
                    tokenCalls.incrementAndGet()
                    """{"access_token":"access","expires_in":60,"token_type":"Bearer","scope":"identity",
                      "authorization_details":[{"type":"openid_credential","credential_configuration_id":"identity",
                      "credential_identifiers":["dataset-a","dataset-b"]}]}"""
                }
                else -> error("Unexpected issuer request ${exchange.requestURI.path}")
            }.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        issuer.start()
        try {
            val wallet = Wallet("token-wallet")
            val wallets = InMemoryWalletStore()
            wallets.saveWallet(wallet)
            wallets.linkWalletToAccount("owner", wallet.id)
            val resolver = object : WalletResolver {
                override val publicBaseUrl = Url("https://wallet.example")
                override val walletStore = wallets
            }
            application {
                install(ContentNegotiation) { json(Json { encodeDefaults = true }) }
                routing { registerWallet2Routes(resolver, getAccountId = { request.headers["X-Test-Account"] }) }
            }
            for (authCode in listOf(false, true)) for (batch in listOf(false, true)) {
                val route = if (authCode) "exchange-code" else "request-token"
                val path = "/wallet/${wallet.id}/credentials/receive/$route" + if (batch) "/batch" else ""
                val body = if (authCode) {
                    val launch = client.post(path.replace("/exchange-code", "/authorization-url")) {
                        header("X-Test-Account", "owner")
                        contentType(ContentType.Application.Json)
                        setBody("""{"offerJson":{"credential_issuer":"$issuerUrl","credential_configuration_ids":["identity"],
                          "grants":{"authorization_code":{}}}}""")
                    }
                    assertEquals(HttpStatusCode.OK, launch.status, launch.bodyAsText())
                    val verifier = Json.parseToJsonElement(launch.bodyAsText()).jsonObject.getValue("codeVerifier").jsonPrimitive.content
                    """{"code":"code","credentialIssuerBaseUrl":"$issuerUrl","codeVerifier":"$verifier"}"""
                }
                    else """{"tokenEndpoint":"$issuerUrl/token","preAuthorizedCode":"code","credentialIssuer":"$issuerUrl"}"""
                val before = tokenCalls.get()
                for (account in listOf(null, "other")) {
                    val denied = client.post(path) {
                        account?.let { header("X-Test-Account", it) }
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(if (account == null) HttpStatusCode.Unauthorized else HttpStatusCode.Forbidden, denied.status)
                }
                assertEquals(before, tokenCalls.get())
                val response = client.post(path) {
                    header("X-Test-Account", "owner")
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                if (batch) {
                    val result = Json.decodeFromString<RequestTokenDetailedResult>(response.bodyAsText())
                    assertEquals("access", result.accessToken)
                    assertEquals("identity", result.scope)
                    assertEquals(listOf("dataset-a", "dataset-b"), result.authorizationDetails?.single()?.credentialIdentifiers)
                } else {
                    assertEquals(RequestTokenResult("access", 60, "Bearer"), Json.decodeFromString<RequestTokenResult>(response.bodyAsText()))
                    assertEquals(setOf("accessToken", "expiresIn", "tokenType"), Json.parseToJsonElement(response.bodyAsText()).jsonObject.keys)
                }
                assertEquals(before + 1, tokenCalls.get())
            }
            for ((batch, support, includeIssuer) in listOf(
                Triple(false, "true", false), Triple(true, "true", false),
                Triple(false, "true", true), Triple(true, "true", true),
                Triple(false, "false", true), Triple(true, null, true),
            )) {
                advertised.set(support)
                val path = "/wallet/${wallet.id}/credentials/receive/resolve-offer" + if (batch) "/batch" else ""
                val response = client.post(path) {
                    contentType(ContentType.Application.Json)
                    val optIn = if (includeIssuer) """"includeAuthorizationServerIssuer":true,""" else ""
                    setBody("""{$optIn"offerJson":{"credential_issuer":"$issuerUrl","credential_configuration_ids":["identity"],
                      "grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"code"}}}}""")
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val offer = if (batch) {
                    val result = Json.decodeFromString<ResolveBatchOfferResponse>(response.bodyAsText())
                    assertEquals(2, result.batchSize)
                    result.offer
                } else Json.decodeFromString<ResolveOfferDetailedResponse>(response.bodyAsText())
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val details = if (batch) body.getValue("offer").jsonObject else body
                assertEquals(includeIssuer, "authorizationServerIssuer" in details)
                assertEquals(includeIssuer && support == "true", "authorizationResponseIssParameterSupported" in details)
                assertEquals(includeIssuer && support == "true", offer.authorizationResponseIssParameterSupported)
                assertEquals(authorizationServer.takeIf { includeIssuer }, offer.authorizationServerIssuer)
                assertEquals(issuerUrl, offer.credentialIssuer)
                assertEquals(listOf("identity"), offer.credentialConfigurationIds)
                assertEquals("code", offer.preAuthorizedCode)
                assertEquals(4, tokenCalls.get(), "Offer resolution must not redeem a grant")
            }
            // Discovery can select another server between the consent preview and URL creation.
            val consentServer = "$issuerUrl/consent"
            selectedServer.set(consentServer)
            for ((batch, support, optIn) in listOf(
                Triple(false, "true", true), Triple(true, "true", true),
                Triple(false, "false", true), Triple(true, null, true), Triple(false, "true", false),
            )) {
                advertised.set(support)
                val suffix = if (batch) "/batch" else ""
                val response = client.post("/wallet/${wallet.id}/credentials/receive/authorization-url$suffix") {
                    contentType(ContentType.Application.Json)
                    header("X-Test-Account", "owner")
                    val flag = if (optIn) """"includeAuthorizationServerIssuer":true,""" else ""
                    setBody("""{$flag"offerJson":{"credential_issuer":"$issuerUrl","credential_configuration_ids":["identity"],
                      "grants":{"authorization_code":{}}}}""")
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val result = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertTrue(result.getValue("authorizationUrl").jsonPrimitive.content.startsWith("$consentServer/authorize?"))
                assertTrue(result.getValue("state").jsonPrimitive.content.isNotBlank())
                assertEquals(consentServer.takeIf { optIn }, result["authorizationServerIssuer"]?.jsonPrimitive?.content)
                assertEquals("true".takeIf { optIn && support == "true" }, result["authorizationResponseIssParameterSupported"]?.jsonPrimitive?.content)
            }
        } finally {
            issuer.stop(0)
        }
    }

    @Test
    fun selectedPreAuthorizedServerIsValidatedWithoutConsultingAnUnrelatedServer() = testApplication {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val issuer = "http://127.0.0.1:${server.address.port}"
        val selected = "$issuer/b"
        val token = Url("$issuer/token")
        val unrelated = AtomicInteger()
        val forms = java.util.concurrent.CopyOnWriteArrayList<Parameters>()
        val mode = java.util.concurrent.atomic.AtomicReference("unavailable-a")
        server.createContext("/") { exchange ->
            val scenario = mode.get()
            val path = exchange.requestURI.path
            var status = 200
            val body = when {
                path == "/.well-known/openid-credential-issuer" -> """{
                    "credential_issuer":"$issuer","credential_endpoint":"$issuer/credential",
                    "authorization_servers":["$issuer/a","$selected"],
                    "credential_configurations_supported":{"identity":{"format":"dc+sd-jwt","vct":"identity","scope":"identity"}}}"""
                path.startsWith("/.well-known/") -> {
                    val first = path.endsWith("/a")
                    if (first) unrelated.incrementAndGet()
                    if (scenario == "unavailable-${path.last()}") status = 503
                    val owner = if (first || scenario == "wrong-issuer") "$issuer/a" else selected
                    val endpoint = if (scenario == "moved") "$issuer/changed" else token.toString()
                    val grant = if (scenario == "wrong-grant") "authorization_code" else "urn:ietf:params:oauth:grant-type:pre-authorized_code"
                    """{"issuer":"$owner","token_endpoint":"$endpoint","response_types_supported":["code"],
                        "grant_types_supported":["$grant"]}"""
                }
                path == "/token" -> {
                    forms += parseQueryString(exchange.requestBody.use { it.readBytes().decodeToString() })
                    """{"access_token":"access","token_type":"Bearer","authorization_details":[
                        {"type":"openid_credential","credential_configuration_id":"identity","credential_identifiers":["dataset-a"]}]}"""
                }
                else -> { status = 404; "{}" }
            }.encodeToByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val wallet = Wallet("selection")
            val wallets = InMemoryWalletStore().also { it.saveWallet(wallet) }
            val resolver = object : WalletResolver {
                override val publicBaseUrl = Url("https://wallet.example")
                override val walletStore = wallets
            }
            application {
                install(ContentNegotiation) { json() }
                install(StatusPages) {
                    exception<ClientRequestException> { call, error -> call.respond(HttpStatusCode.fromValue(error.status)) }
                }
                routing { registerWallet2Routes(resolver) }
            }
            val request = RequestTokenRequest(token, "grant", issuer, authorizationServerIssuer = selected)
            val defaults = Json { encodeDefaults = true }
            val legacy = request.copy(authorizationServerIssuer = null)
            assertFalse("authorizationServerIssuer" in defaults.encodeToString(legacy))
            assertEquals(selected, request.copy(clientId = "attested").authorizationServerIssuer)
            assertFailsWith<IllegalArgumentException> { request.copy(authorizationServerIssuer = " ") }
            assertFailsWith<IllegalArgumentException> { request.copy(credentialIssuer = null) }

            for (batch in listOf(false, true)) {
                val suffix = if (batch) "/batch" else ""
                val response = client.post("/wallet/selection/credentials/receive/request-token$suffix") {
                    contentType(ContentType.Application.Json)
                    setBody(defaults.encodeToString(request.copy(credentialConfigurationIds = listOf("identity"))))
                }
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertEquals("identity", forms.last()["scope"])
                assertEquals(listOf(issuer), forms.last().getAll("resource"))
            }
            assertEquals("access", WalletIssuanceHandler.requestToken(request.copy(scope = "manual")).accessToken)
            assertEquals("manual", forms.last()["scope"])
            assertNull(forms.last()["resource"])
            WalletIssuanceHandler.requestToken(request.copy(scope = "openid identity"))
            assertEquals(listOf(issuer), forms.last().getAll("resource"))
            WalletIssuanceHandler.requestToken(RequestTokenRequest(token, "grant", scope = "identity"))
            assertNull(forms.last()["resource"])
            mode.set("shared")
            val details = listOf(AuthorizationDetail("openid_credential", "identity"))
            assertEquals("access", WalletIssuanceHandler.requestTokenDetailed(wallet, request.copy(authorizationDetails = details)).accessToken)
            val located = details.single().copy(locations = listOf(issuer))
            fun sentDetails() = Json.decodeFromString<List<AuthorizationDetail>>(assertNotNull(forms.last()["authorization_details"]))
            assertEquals(listOf(located), sentDetails())
            for (suffix in listOf("", "/batch")) {
                suspend fun post(input: List<AuthorizationDetail>) = client.post("/wallet/selection/credentials/receive/request-token$suffix") {
                    contentType(ContentType.Application.Json)
                    setBody(defaults.encodeToString(request.copy(authorizationDetails = input)))
                }
                assertEquals(HttpStatusCode.OK, post(details).status)
                assertEquals(listOf(located), sentDetails())
                assertNull(forms.last()["resource"])
                assertEquals(HttpStatusCode.BadRequest, post(details + located.copy(locations = listOf(selected))).status)
            }
            assertTrue(forms.all { "authorizationServerIssuer" !in it && "authorization_server" !in it })
            assertEquals(8, forms.size)
            assertEquals(0, unrelated.get())
            assertFailsWith<IllegalArgumentException> {
                WalletIssuanceHandler.requestToken(wallet, request.copy(authorizationServerIssuer = "$issuer/unlisted"))
            }
            for (failure in listOf("wrong-issuer", "unavailable-b", "moved", "wrong-grant")) {
                mode.set(failure)
                assertFails { WalletIssuanceHandler.requestToken(wallet, request) }
                assertFails { WalletIssuanceHandler.requestTokenDetailed(request) }
            }
            assertEquals(0, unrelated.get())
            mode.set("shared")
            assertFailsWith<IllegalArgumentException> { WalletIssuanceHandler.requestToken(wallet, legacy) }
            mode.set("unavailable-a")
            assertFails { WalletIssuanceHandler.requestToken(wallet, legacy) }
            assertTrue(unrelated.get() > 0)
            assertEquals(8, forms.size)
        } finally {
            server.stop(0)
        }
    }
}
