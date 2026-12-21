package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.adapter.VciWalletConformanceAdapter
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.wallet2.handlers.ReceiveAuthorizedCredentialsRequest
import id.walt.wallet2.handlers.WalletCredentialSelection
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class VciWalletCallbackTest {
    @Test
    fun singleDeferredRedemptionKeepsTheAuthorizedConfigurationAndOneDefaultHolder() = runBlocking {
        for (mode in ConformanceExecutionMode.entries) {
            checkCallbacks(mode = mode, deferred = true, scope = mode == ConformanceExecutionMode.FULL_PLAN) { redirect ->
                listOf(Case("$redirect?$CODE&state=saved&iss=${ISSUER.encodeURLParameter()}", accept = true))
            }
        }
    }

    @Test
    fun issuerInitiatedScopeCallbacksRedeemOnlyTheSavedRequest() = runBlocking {
        checkCallbacks { redirect ->
            val success = "$redirect?$CODE&state=saved&iss=${ISSUER.encodeURLParameter()}"
            listOf(
                Case(success, accept = true),
                Case(success.replace("state=saved", "state=other")),
                Case(success.replace("&state=saved", "")),
                Case(success.substringBefore("&iss=")),
                Case(success.substringBefore("&iss=") + "&iss=https%3A%2F%2Fwrong.example"),
                Case("$success&state=saved"),
                Case("$success&%73tate=saved"),
                Case("$success&iss=${ISSUER.encodeURLParameter()}"),
                Case("$success&code=other"),
                Case(success.replace("$CODE&", "")),
                Case(success.replace(CODE, "code=")),
                Case(success.replace(CODE, "code=%20")),
                Case(success.replace(CODE, "code=%00")),
                Case(success.replace(CODE, "code=%ZZ")),
                Case(success.replace(CODE, "error=access_denied")),
                Case("$success&error=access_denied"),
                Case("$success&error_description=CANARY"),
                Case("$success&error"),
                Case("$success#fragment"),
                Case(success.replace("/callback", "/wrong")),
                Case(success.replace("127.0.0.1", "user@127.0.0.1")),
                Case(success.replace("127.0.0.1", "wrong.example")),
                Case("${ISSUER}other?$CODE&state=saved"),
                Case(success, status = HttpStatusCode.OK),
                Case(success, duplicateLocation = true),
            )
        }
    }

    @Test
    fun ordinaryAuthorizationDetailsUsesTheDeclaredServerAndItsOptionalIssuerPolicy() = runBlocking {
        val server = "https://authorization.example/test/"
        checkCallbacks(scope = false, server = server, requireIssuer = false) { redirect ->
            val success = "$redirect?$CODE&state=saved"
            listOf(
                Case(success, accept = true),
                Case("$success&iss=${server.encodeURLParameter()}", accept = true),
                Case("$success&session_state=extension", accept = ConformanceExecutionMode.current == ConformanceExecutionMode.CI),
                Case("$success&session_state=extension&error=access_denied"),
                Case("$success&session_state=extension&code"),
                Case("$success&iss=${ISSUER.encodeURLParameter()}"),
                Case("$success&iss="),
            )
        }
    }

    private data class Case(
        val location: String,
        val accept: Boolean = false,
        val status: HttpStatusCode = HttpStatusCode.SeeOther,
        val duplicateLocation: Boolean = false,
    )

    private suspend fun checkCallbacks(
        scope: Boolean = true,
        server: String = ISSUER,
        requireIssuer: Boolean = true,
        mode: ConformanceExecutionMode = ConformanceExecutionMode.current,
        deferred: Boolean = false,
        cases: (String) -> List<Case>,
    ) {
        val adapter = VciWalletConformanceAdapter(
            walletApiUrl = "https://wallet.example",
            adapterPort = ServerSocket(0).use { it.localPort },
            walletId = "test", useScope = scope, batchHolderKeyIds = listOf("first", "second"),
            executionMode = mode,
        )
        val redirect = adapter.getRedirectUri()
        val servers = if (server == ISSUER) "" else """"authorization_servers":["$server"],"""
        lateinit var case: Case
        val engine = MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "$RECEIVE/resolve-offer" -> """{"credentialIssuer":"$ISSUER","credentialEndpoint":"${ISSUER}credential",
                    "tokenEndpoint":"${server}token"}"""
                "/.well-known/openid-credential-issuer/test/" -> """{"credential_issuer":"$ISSUER",$servers
                    "credential_endpoint":"${ISSUER}credential",
                    "credential_configurations_supported":{"identity":{"format":"dc+sd-jwt","vct":"identity"}}}"""
                "/.well-known/oauth-authorization-server/test" -> """{"issuer":"$server",
                    "authorization_endpoint":"${server}authorize","token_endpoint":"${server}token",
                    "response_types_supported":["code"],"authorization_response_iss_parameter_supported":$requireIssuer}"""
                "$RECEIVE/authorization-url", "$RECEIVE/authorization-url/batch" -> {
                    val config = if (request.url.encodedPath.endsWith("/batch")) """"credentialConfigurationIds":["identity"]"""
                        else """"credentialConfigurationId":"identity""""
                    """{"authorizationUrl":"${server}authorize?request_uri=urn%3Atest","state":"saved","codeVerifier":"verifier",
                        "credentialIssuerBaseUrl":"$ISSUER",$config}"""
                }
                "/test/authorize" -> return@MockEngine respond("", HttpStatusCode.Found,
                    headersOf(HttpHeaders.Location, "/test/continue"))
                "/test/continue" -> return@MockEngine respond("", case.status,
                    headersOf(HttpHeaders.Location, List(if (case.duplicateLocation) 2 else 1) { case.location }))
                "$RECEIVE/authorized" -> """{"credentialIds":["one"]}"""
                "$RECEIVE/authorized/batch" -> if (deferred)
                    """{"credentialIds":[],"deferredCredentials":[{"credentialConfigurationId":"identity",
                        "transactionId":"issuer-transaction","holderBindings":[{}],"intervalSeconds":1,"deferredCredentialId":"own"}]}"""
                    else """{"credentialIds":["one","two"]}"""
                "$RECEIVE/deferred/own" -> """{"type":"stored","sessionId":"own","credentialIds":["one"]}"""
                else -> return@MockEngine respond("", HttpStatusCode.NotFound)
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }
        HttpClient(engine) { install(ContentNegotiation) { json() } }.use { backend ->
            try {
                adapter.start(backend)
                HttpClient().use { client ->
                    for (batch in if (deferred) listOf(false) else listOf(false, true)) {
                        for ((index, scenario) in cases(redirect).withIndex()) {
                            case = scenario
                            val start = engine.requestHistory.size
                            val response = client.post(adapter.getCredentialOfferEndpoint()) {
                                parameter("batch", batch)
                                if (mode == ConformanceExecutionMode.CI && deferred) parameter("deferred", true)
                                parameter("credential_offer", OFFER)
                            }
                            scenario.checkResult(response, engine.requestHistory.drop(start), redirect, scope, batch, index,
                                detailed = batch || mode == ConformanceExecutionMode.FULL_PLAN || deferred, deferred = deferred)
                        }
                    }
                }
            } finally {
                adapter.stop()
            }
        }
    }

    private suspend fun Case.checkResult(
        response: HttpResponse,
        requests: List<HttpRequestData>,
        redirect: String,
        scope: Boolean,
        batch: Boolean,
        index: Int,
        detailed: Boolean,
        deferred: Boolean,
    ) {
        val label = "case $index, batch=$batch"
        val suffix = if (batch) "/batch" else ""
        val authorizationSuffix = if (scope) "" else suffix
        val paths = requests.map { it.url.encodedPath }
        val browser = listOf(
            "$RECEIVE/resolve-offer",
            "/.well-known/openid-credential-issuer/test/",
            "/.well-known/oauth-authorization-server/test",
            "$RECEIVE/authorization-url$authorizationSuffix",
            "/test/authorize",
            "/test/continue",
        )
        if (!accept) {
            assertEquals(HttpStatusCode.BadRequest, response.status, label)
            assertFalse("CANARY" in response.bodyAsText())
            assertEquals(browser, paths, "Invalid callback must stop before redemption or polling in $label")
            return
        }
        assertEquals(HttpStatusCode.OK, response.status, label)
        val receive = if (detailed) "$RECEIVE/authorized/batch" else "$RECEIVE/authorized"
        val polls = if (deferred) listOf("$RECEIVE/deferred/own") else emptyList()
        assertEquals(browser + receive + polls, paths, label)
        val redeemed = requests.single { it.url.encodedPath == receive }.body.toByteArray().decodeToString()
        if (detailed && !batch) {
            val selection = Json.decodeFromString<ReceiveAuthorizedCredentialsRequest>(redeemed)
            assertEquals(listOf(WalletCredentialSelection("identity")), selection.credentials)
        }
        val body = Json.parseToJsonElement(redeemed).jsonObject
        assertEquals("CANARY+code/=", body.getValue("code").jsonPrimitive.content)
        assertEquals("verifier", body.getValue("codeVerifier").jsonPrimitive.content)
        assertEquals(redirect, body.getValue("redirectUri").jsonPrimitive.content)
        assertEquals("true", body.getValue("useDpop").jsonPrimitive.content)
    }

    private companion object {
        const val RECEIVE = "/wallet/test/credentials/receive"
        const val ISSUER = "https://issuer.example/test/"
        const val CODE = "code=CANARY%2Bcode%2F%3D"
        const val OFFER = """{"credential_issuer":"$ISSUER","credential_configuration_ids":["identity"],"grants":{"authorization_code":{"issuer_state":"test"}}}"""
    }
}
