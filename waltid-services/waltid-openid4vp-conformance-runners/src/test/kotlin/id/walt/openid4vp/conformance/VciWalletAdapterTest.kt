package id.walt.openid4vp.conformance

import id.walt.openid4vp.conformance.adapter.INVOCATION_HEADER
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto2.keys.EncodedKey
import id.walt.crypto2.serialization.BinaryData
import id.walt.openid4vp.conformance.adapter.VciWalletConformanceAdapter
import id.walt.openid4vp.conformance.adapter.VciWalletReceipt
import id.walt.openid4vp.conformance.adapter.completeSessionIssuance
import id.walt.openid4vp.conformance.adapter.observedIssuanceOutcome
import id.walt.openid4vp.conformance.adapter.resolveAuthorizationRedirect
import id.walt.openid4vp.conformance.config.ConformanceConfig
import id.walt.openid4vp.conformance.config.ConformanceExecutionMode
import id.walt.openid4vp.conformance.testplans.keys.ClientAttestationTestAuthority
import id.walt.openid4vp.conformance.testplans.keys.TestKeyMaterial
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.handlers.ReceiveCredentialRequest
import id.walt.wallet2.handlers.WalletCredentialSelection
import id.walt.wallet2.handlers.WalletDeferredCredential
import id.walt.wallet2.handlers.WalletIssuanceOutcome
import id.walt.wallet2.handlers.WalletIssuanceSessionService
import id.waltid.openid4vci.wallet.attestation.GenericHttpWalletAttestationProvider
import id.waltid.openid4vci.wallet.attestation.PUBLIC_JWK_PLACEHOLDER
import id.waltid.openid4vci.wallet.authorization.AuthorizationResponseParser
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.encodeURLParameter
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class VciWalletAdapterTest {
    @Test
    fun sdkResolvesIssuerOffersWithoutAFallbackIssuerAndRejectsCompetingSources() = runBlocking<Unit> {
        withControls { client, publicPort, controlPort ->
            val session = "http://127.0.0.1:$controlPort" + ConformanceConfig.VCI_WALLET_SESSION_PATH
            val endpoint = "http://127.0.0.1:$publicPort/credential-offer"
            val reference = "https://issuer.example/credential_offer/test"
            val inline = "$endpoint?credential_offer=${AUTH_OFFER.encodeURLParameter()}"
            val referenced = "$endpoint?credential_offer_uri=${reference.encodeURLParameter()}"
            for (url in listOf(inline, referenced)) {
                val response = client.post(session) {
                    header(INVOCATION_HEADER, INVOCATION)
                    parameter("offer_url", url)
                    parameter("format", "sd_jwt_vc")
                }
                assertEquals("ISSUER_METADATA", observedIssuanceOutcome(response, INVOCATION, batch = false, sdkSession = true))
            }
            assertEquals(HttpStatusCode.BadRequest, client.post(session).status)
            assertEquals(HttpStatusCode.BadRequest, client.post(session) {
                parameter("credential_issuer", "https://issuer.example")
                parameter("offer_url", inline)
            }.status)
            assertEquals(HttpStatusCode.BadRequest, client.post(session) {
                parameter("offer_url", inline)
                parameter("offer_url", referenced)
            }.status)
            assertEquals(HttpStatusCode.BadRequest, client.post(endpoint) {
                parameter("credential_offer", AUTH_OFFER)
                parameter("credential_offer_uri", reference)
            }.status)
            assertEquals(HttpStatusCode.BadRequest, client.post(endpoint) {
                parameter("credential_offer_uri", reference)
                parameter("credential_offer_uri", reference)
            }.status)
        }
    }

    @Test
    fun suitePortExcludesPrivateControlsEvenThroughALoopbackTunnel() = runBlocking<Unit> {
        withControls { client, publicPort, controlPort ->
            val suite = "http://127.0.0.1:$publicPort"
            assertNoControls(client, suite)

            val controls = "http://127.0.0.1:$controlPort"
            val session = client.post(controls + ConformanceConfig.VCI_WALLET_SESSION_PATH) {
                header(INVOCATION_HEADER, INVOCATION)
                parameter("credential_issuer", "https://issuer.example")
                parameter("format", "sd_jwt_vc")
            }
            // The real SDK must report the discovery mismatch supplied by our test issuer.
            assertEquals("ISSUER_METADATA", observedIssuanceOutcome(session, INVOCATION, batch = false, sdkSession = true))

            val provider = GenericHttpWalletAttestationProvider(
                attesterUrl = controls + ConformanceConfig.VCI_WALLET_ATTESTATION_PATH,
                requestBodyTemplate = buildJsonObject { put("jwk", PUBLIC_JWK_PLACEHOLDER) },
                httpClient = client,
            )
            val jwk = TestKeyMaterial.SUITE_WALLET_CLIENT_PUBLIC_JWK
            val attestation = provider.getAttestationJwt(
                EncodedKey.Jwk(BinaryData(jwk.encodeToByteArray()), privateMaterial = false),
                ConformanceConfig.VCI_WALLET_CLIENT_ID,
            )
            val claims = Json.parseToJsonElement(SignedJWT.parse(attestation).payload.toString()).jsonObject
            assertEquals(ConformanceConfig.VCI_WALLET_CLIENT_ID, claims.getValue("sub").jsonPrimitive.content)
            assertEquals(Json.parseToJsonElement(jwk), claims.getValue("cnf").jsonObject.getValue("jwk"))
        }
    }

    @Test
    fun nonLoopbackInterfaceServesSuiteRoutesButCannotConnectToControlPort() = runBlocking<Unit> {
        val address = NetworkInterface.getNetworkInterfaces().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.asSequence() }
            .filterIsInstance<Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }
        assumeTrue(address != null, "A non-loopback IPv4 interface is required")
        withControls { client, publicPort, controlPort ->
            val suite = "http://${requireNotNull(address).hostAddress}:$publicPort"
            assertEquals(HttpStatusCode.OK, client.get("$suite/health").status)
            assertEquals(HttpStatusCode.OK, client.post("$suite/credential-offer").status)
            assertEquals(HttpStatusCode.OK, client.get("$suite/callback?code=test&state=test").status)
            assertNoControls(client, suite)
            assertFailsWith<ConnectException> {
                Socket().use { it.connect(InetSocketAddress(address, controlPort), 2_000) }
            }
        }
    }

    private suspend fun assertNoControls(client: HttpClient, suite: String) {
        assertEquals(HttpStatusCode.NotFound, client.post("$suite/issuance-session") {
            parameter("credential_issuer", "https://issuer.example")
            parameter("format", "sd_jwt_vc")
        }.status)
        assertEquals(HttpStatusCode.NotFound, client.post("$suite/wallet-instance-attestation/jwk") {
            setBody("""{"jwk":${TestKeyMaterial.SUITE_WALLET_CLIENT_PUBLIC_JWK}}""")
        }.status)
    }

    private suspend fun withControls(block: suspend (HttpClient, Int, Int) -> Unit) {
        val (publicPort, controlPort) = ServerSocket(0).use { first ->
            first.localPort to ServerSocket(0).use { it.localPort }
        }
        val wallet = Wallet("test", staticKey = JWKKey.importJWK(TestKeyMaterial.SUITE_WALLET_CLIENT_KEY).getOrThrow())
        val authority = ClientAttestationTestAuthority.create(ConformanceConfig.VCI_WALLET_CLIENT_ID)
        HttpClient(MockEngine { request ->
            val body = when (request.url.encodedPath) {
                "/credential_offer/test" -> AUTH_OFFER
                "/.well-known/openid-credential-issuer" -> """{"credential_issuer":"https://issuer.example",
                    "credential_endpoint":"https://issuer.example/credential",
                    "credential_configurations_supported":{"identity":{"format":"dc+sd-jwt","vct":"identity"}}}"""
                "/.well-known/oauth-authorization-server" -> """{"issuer":"https://wrong.example",
                    "authorization_endpoint":"https://issuer.example/authorize","token_endpoint":"https://issuer.example/token",
                    "response_types_supported":["code"]}"""
                else -> error("Unexpected issuer request")
            }
            respond(body, headers = headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json() } }.use { issuer ->
            WalletIssuanceSessionService(wallet, httpClient = issuer).use { sessions ->
                val adapter = VciWalletConformanceAdapter(
                    adapterPort = publicPort, controlPort = controlPort, walletId = wallet.id,
                    attestationAuthority = authority, issuanceSessions = { sessions },
                )
                try {
                    adapter.start(issuer)
                    HttpClient().use { client -> block(client, publicPort, controlPort) }
                } finally {
                    adapter.stop()
                }
            }
        }
    }

    @Test
    fun sdkDeferredIssuanceRetainsStoredCopiesAndResumesUpdatedHandles() = runBlocking<Unit> {
        val ids = mutableListOf<String>()
        val initial = WalletIssuanceOutcome.Deferred("session", listOf("already-stored"),
            listOf(WalletDeferredCredential("first", "config", 0)))
        val result = completeSessionIssuance(initial, 1_000) { id ->
            ids += id
            when (id) {
                "first" -> WalletIssuanceOutcome.Deferred("session", listOf("second-stored"),
                    listOf(WalletDeferredCredential("next", "config", 0)))
                "next" -> WalletIssuanceOutcome.Stored("session", listOf("third-stored"))
                else -> error("Polled a handle outside this issuance")
            }
        }
        assertEquals(listOf("first", "next"), ids)
        assertEquals(WalletIssuanceOutcome.Stored("session", listOf("already-stored", "second-stored", "third-stored")), result)
    }

    @Test
    fun sdkDeferredDeadlineDoesNotPollEarlyAndParentCancellationPropagates() = runBlocking<Unit> {
        val waiting = WalletIssuanceOutcome.Deferred("session", emptyList(),
            listOf(WalletDeferredCredential("pending", "config", 60)))
        assertNull(completeSessionIssuance(waiting, 25) { error("Polled before issuer interval") })
        val ready = waiting.copy(credentials = listOf(WalletDeferredCredential("pending", "config", 0)))
        assertFailsWith<CancellationException> {
            completeSessionIssuance(ready, 1_000) { throw CancellationException("parent cancelled") }
        }
    }

    @Test
    fun referencedAuthorizationOfferUsesTheResolverAndPreservesTheReferenceUri() = runBlocking<Unit> {
        val reference = "https://issuer.example/offer?id=one&hint=a%2Fb"
        var receivedReference: String? = null
        val unexpectedReceives = AtomicInteger()
        withAdapter { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive/resolve-offer") { exchange ->
                val request = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
                receivedReference = Url(request.getValue("offerUrl").jsonPrimitive.content).parameters["credential_offer_uri"]
                exchange.json(400, "{\"error\":\"resolver-reached\"}")
            }
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                unexpectedReceives.incrementAndGet()
                exchange.json(500, "{}")
            }
            backend.start()
            val response = client.post(endpoint) {
                parameter("credential_offer_uri", reference)
                parameter("grant_type", "authorization_code")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertFalse(response.bodyAsText().contains("resolver-reached"))
            assertEquals(reference, receivedReference)
            assertEquals(0, unexpectedReceives.get(), "Authorization offers must not enter pre-authorized receive")
        }
    }

    @Test
    fun callbackDoesNotInheritAuthorizationRequestParameters() {
        val callback = "http://127.0.0.1:7007/callback?code=test-code&state=expected&iss=https%3A%2F%2Fissuer.example"
        val resolved = resolveAuthorizationRedirect(
            "https://issuer.example/authorize?client_id=wallet&request_uri=urn%3Atest", callback)
        assertEquals(setOf("code", "state", "iss"), Url(resolved.toString()).parameters.names())
        assertEquals("https://issuer.example/callback?code=x", resolveAuthorizationRedirect(
            "https://issuer.example/authorize?request_uri=old", "/callback?code=x").toString())
        assertEquals("test-code", AuthorizationResponseParser.parseAuthorizationResponse(
            resolved.toString(), "expected", "http://127.0.0.1:7007/callback", "https://issuer.example", true).code)
    }

    @Test
    fun deferredIssuanceUsesOnlyItsOwnHandleAndSuccessorDespiteOtherWalletWork() = runBlocking<Unit> {
        val requests = CopyOnWriteArrayList<String>()
        val polls = CopyOnWriteArrayList<String>()
        val pollTimes = CopyOnWriteArrayList<Long>()
        val listings = AtomicInteger()
        withAdapter(executionMode = ConformanceExecutionMode.FULL_PLAN) { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                when (val path = exchange.requestURI.path) {
                    "/wallet/test/credentials/receive/resolve-offer" ->
                        exchange.json(200, """{"credentialConfigurationIds":["config"]}""")
                    "/wallet/test/credentials/receive" -> {
                        requests += exchange.requestBody.readBytes().decodeToString()
                        pollTimes += System.nanoTime()
                        exchange.json(200, """{"credentialIds":[],"deferredCredentials":[${deferred("own")}]}""")
                    }
                    "/wallet/test/credentials/receive/deferred" -> {
                        listings.incrementAndGet()
                        // Only the concurrent transaction is newly visible. A snapshot delta would
                        // have the expected size but resume the wrong issuance.
                        exchange.json(200, if (requests.isEmpty()) """[{"id":"old"}]"""
                            else """[{"id":"old"},{"id":"concurrent","credentialConfigurationId":"config"}]""")
                    }
                    else -> {
                        val id = path.substringAfterLast('/')
                        polls += id
                        pollTimes += System.nanoTime()
                        exchange.json(200, when (id) {
                            "own" -> """{"type":"deferred","sessionId":"own","storedCredentialIds":["first"],
                                "credentials":[{"id":"next","credentialConfigurationId":"config","intervalSeconds":2}]}"""
                            "next" -> """{"type":"stored","sessionId":"own","credentialIds":["second"]}"""
                            else -> """{"type":"stored","sessionId":"$id","credentialIds":["unrelated"]}"""
                        })
                    }
                }
            }
            backend.start()
            val result = client.post(endpoint) {
                header(INVOCATION_HEADER, INVOCATION)
                parameter("credential_offer", OFFER)
            }
            assertEquals(HttpStatusCode.OK, result.status)
            assertEquals(VciWalletReceipt.Stored(INVOCATION, 2), Json.decodeFromString<VciWalletReceipt>(result.bodyAsText()))
            assertEquals(1, requests.size)
            val request = Json.decodeFromString<ReceiveCredentialRequest>(requests.single())
            assertEquals(listOf(WalletCredentialSelection("config")), request.credentials)
            assertEquals(Json.parseToJsonElement(OFFER).jsonObject, request.offerJson)
            assertEquals(0, listings.get())
            assertEquals(listOf("own", "next"), polls)
            assertTrue(pollTimes[1] - pollTimes[0] >= 1_000_000_000L)
            assertTrue(pollTimes[2] - pollTimes[1] >= 2_000_000_000L)
        }
    }

    @Test
    fun cannotCountProgressOrFollowASuccessorFromAnotherSession() = runBlocking<Unit> {
        val polls = CopyOnWriteArrayList<String>()
        val redemptions = AtomicInteger()
        withAdapter(batchHolderKeyIds = listOf("first", "second")) { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                when (val path = exchange.requestURI.path) {
                    "/wallet/test/credentials/receive/resolve-offer" -> exchange.json(200, """{"credentialConfigurationIds":["config"]}""")
                    "/wallet/test/credentials/receive" -> {
                        redemptions.incrementAndGet()
                        exchange.json(200, """{"credentialIds":["first"],"deferredCredentials":[${deferred("own")}]}""")
                    }
                    else -> {
                        val id = path.substringAfterLast('/')
                        polls += id
                        exchange.json(200, if (id == "own")
                            """{"type":"deferred","sessionId":"another","storedCredentialIds":["unrelated"],
                                "credentials":[{"id":"foreign","credentialConfigurationId":"config","intervalSeconds":0}]}"""
                            else """{"type":"stored","sessionId":"another","credentialIds":["foreign"]}""")
                    }
                }
            }
            backend.start()
            val response = client.post(endpoint) { parameter("credential_offer", OFFER) }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(1, redemptions.get())
            assertEquals(listOf("own"), polls)
        }
    }

    @Test
    fun issuerTransactionMapAloneCannotIdentifyAWalletContinuation() = runBlocking<Unit> {
        val redemptions = AtomicInteger()
        val polls = AtomicInteger()
        withAdapter { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                when (exchange.requestURI.path) {
                    "/wallet/test/credentials/receive" -> {
                        redemptions.incrementAndGet()
                        exchange.json(200, """{"credentialIds":["immediate"],"deferredTransactionIds":{"config":"transaction"}}""")
                    }
                    "/wallet/test/credentials/receive/deferred" -> exchange.json(200,
                        if (redemptions.get() == 0) "[]" else """[{"id":"concurrent","credentialConfigurationId":"config"}]""")
                    else -> {
                        polls.incrementAndGet()
                        exchange.json(200, """{"type":"stored","sessionId":"concurrent","credentialIds":["foreign"]}""")
                    }
                }
            }
            backend.start()
            val result = client.post(endpoint) { parameter("credential_offer", OFFER) }
            assertEquals(HttpStatusCode.BadRequest, result.status)
            assertTrue(result.bodyAsText().contains("Missing wallet continuation"))
            assertEquals(1, redemptions.get())
            assertEquals(0, polls.get())
        }
    }

    @Test
    fun immediateIssuanceWithoutStoredCredentialIdsFails() = runBlocking<Unit> {
        withAdapter { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                when (exchange.requestURI.path) {
                    "/wallet/test/credentials/receive" -> exchange.json(200, """{"credentialIds":[]}""")
                    "/wallet/test/credentials/receive/deferred" -> exchange.json(200, "[]")
                    else -> exchange.json(404, "{}")
                }
            }
            backend.start()

            val response = client.post(endpoint) { parameter("credential_offer", OFFER) }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("No credentials were stored"))
        }
    }

    @Test
    fun deferredStoredOutcomeWithoutCredentialIdsFails() = runBlocking<Unit> {
        val polls = AtomicInteger()
        withAdapter(executionMode = ConformanceExecutionMode.FULL_PLAN) { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                when (exchange.requestURI.path) {
                    "/wallet/test/credentials/receive/resolve-offer" -> exchange.json(200, """{"credentialConfigurationIds":["config"]}""")
                    "/wallet/test/credentials/receive" ->
                        exchange.json(200, """{"credentialIds":[],"deferredCredentials":[${deferred("new")}]}""")
                    "/wallet/test/credentials/receive/deferred/new" -> {
                        polls.incrementAndGet()
                        exchange.json(200, """{"type":"stored","sessionId":"new","credentialIds":[]}""")
                    }
                    else -> exchange.json(404, "{}")
                }
            }
            backend.start()

            val response = client.post(endpoint) { parameter("credential_offer", OFFER) }
            assertEquals(1, polls.get())
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("No credentials were stored by deferred issuance"))
        }
    }

    @Test
    fun deferredPollingDeadlineReturnsAFailedClaimRatherThanCancellation() = runBlocking<Unit> {
        val polls = AtomicInteger()
        withAdapter(deferredTimeoutMillis = 100, executionMode = ConformanceExecutionMode.FULL_PLAN) { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                when (exchange.requestURI.path) {
                    "/wallet/test/credentials/receive/resolve-offer" -> exchange.json(200, """{"credentialConfigurationIds":["config"]}""")
                    "/wallet/test/credentials/receive" ->
                        exchange.json(200, """{"credentialIds":[],"deferredCredentials":[${deferred("new")}]}""")
                    else -> { polls.incrementAndGet(); exchange.json(500, "{}") }
                }
            }
            backend.start()
            val response = client.post(endpoint) { parameter("credential_offer", OFFER) }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("Deferred issuance exceeded polling budget"))
            assertEquals(0, polls.get(), "Do not poll before the issuer's required interval")
        }
    }

    @Test
    fun walletFailureIsNotReportedAsSuccessfulOfferProcessing() = runBlocking<Unit> {
        withAdapter { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                if (exchange.requestURI.path.endsWith("/deferred")) exchange.json(200, "[]")
                else exchange.json(400, "{\"error\":\"invalid_grant\"}")
            }
            backend.start()
            assertEquals(HttpStatusCode.BadRequest, client.post(endpoint) {
                parameter("credential_offer", OFFER)
            }.status)
        }
    }

    @Test
    fun onlyACompleteBatchProducesAReceiptAndWalletBodiesStayPrivate() = runBlocking<Unit> {
        val success = """{"credentialIds":["CANARY-first","CANARY-second"]}"""
        val partial = """{"credentialIds":["CANARY-first","CANARY-second"],
            "failure":{"target":{"credentialConfigurationId":"config"},"stage":"STORAGE"}}"""
        var status = 200
        var body = success
        withAdapter(batchHolderKeyIds = listOf("first", "second")) { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                when (exchange.requestURI.path) {
                    "/wallet/test/credentials/receive/resolve-offer" -> exchange.json(200, """{"credentialConfigurationIds":["config"]}""")
                    "/wallet/test/credentials/receive/deferred" -> exchange.json(200, "[]")
                    "/wallet/test/credentials/receive" -> exchange.json(status, body)
                    else -> exchange.json(404, "{}")
                }
            }
            backend.start()
            for ((code, responseBody) in listOf(
                207 to partial,
                207 to success,
                200 to partial,
                200 to """{"credentialIds":[true,"CANARY-second"]}""",
                200 to """{"credentialIds":[" ","CANARY-second"]}""",
                200 to """{"credentialIds":["CANARY-first","CANARY-second"],"storageOutcome":{}}""",
                200 to """{"credentialIds":["CANARY-first","CANARY-second"],"deferredCredentials":[${deferred("new")}]}""",
                200 to """{"credentialIds":[],"deferredCredentials":[${deferred("one")},${deferred("one")}]}""",
                200 to """{"credentialIds":[],"deferredCredentials":[${deferred(null)}]}""",
                200 to "malformed CANARY",
                409 to success,
                200 to success,
            )) {
                status = code
                body = responseBody
                val response = client.post(endpoint) {
                    header(INVOCATION_HEADER, INVOCATION)
                    parameter("credential_offer", OFFER)
                }
                val complete = code == 200 && body == success
                assertEquals(if (complete) HttpStatusCode.OK else HttpStatusCode.BadRequest, response.status)
                assertFalse("CANARY" in response.bodyAsText())
                assertEquals(if (complete) "STORED" else "ERROR",
                    observedIssuanceOutcome(response, INVOCATION, batch = true, sdkSession = false))
            }
        }
    }

    @Test
    fun releasedConflictRequiresCompletionOfEveryDetailedDeferredTarget() = runBlocking<Unit> {
        val polls = AtomicInteger()
        val redemptions = AtomicInteger()
        withAdapter { backend, client, endpoint ->
            backend.createContext("/wallet/test/credentials/receive") { exchange ->
                when (val path = exchange.requestURI.path) {
                    "/wallet/test/credentials/receive" -> {
                        redemptions.incrementAndGet()
                        // The released map cannot represent two datasets under one configuration.
                        exchange.json(409, """{"credentialIds":["CANARY-already-stored"],
                            "deferredCredentials":[${deferred("first")},${deferred("second")}]}""")
                    }
                    else -> {
                        val id = path.substringAfterLast('/')
                        polls.incrementAndGet()
                        exchange.json(200, """{"type":"stored","sessionId":"$id","credentialIds":["CANARY-$id"]}""")
                    }
                }
            }
            backend.start()
            val response = client.post(endpoint) {
                header(INVOCATION_HEADER, INVOCATION)
                parameter("credential_offer", OFFER)
            }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("STORED", observedIssuanceOutcome(response, INVOCATION, batch = false, sdkSession = false))
            assertFalse("CANARY" in response.bodyAsText())
            assertEquals(1, redemptions.get())
            assertEquals(2, polls.get())
        }
    }

    @Test
    fun batchRequiresTwoDistinctStoredIdsForImmediateAndDeferredIssuance() = runBlocking<Unit> {
        data class Case(
            val initialIds: String,
            val polledIds: String?,
            val expected: HttpStatusCode,
        )
        val cases = listOf(
            Case("[]", null, HttpStatusCode.BadRequest),
            Case("""["a"]""", null, HttpStatusCode.BadRequest),
            Case("""["a","a"]""", null, HttpStatusCode.BadRequest),
            Case("""["a","b"]""", null, HttpStatusCode.OK),
            Case("[]", "[]", HttpStatusCode.BadRequest),
            Case("[]", """["a"]""", HttpStatusCode.BadRequest),
            Case("[]", """["a","a"]""", HttpStatusCode.BadRequest),
            Case("[]", """["a","b"]""", HttpStatusCode.OK),
            Case("""["a"]""", """["a"]""", HttpStatusCode.BadRequest),
            Case("""["a"]""", """["b"]""", HttpStatusCode.OK),
        )
        for ((initialIds, polledIds, expected) in cases) {
            withAdapter(batchHolderKeyIds = listOf("holder-a", "holder-b")) { backend, client, endpoint ->
                val requestedBody = java.util.concurrent.atomic.AtomicReference<String>()
                val polls = AtomicInteger()
                backend.createContext("/wallet/test/credentials/receive") { exchange ->
                    when (exchange.requestURI.path) {
                        "/wallet/test/credentials/receive/resolve-offer" ->
                            exchange.json(200, """{"credentialConfigurationIds":["config"]}""")
                        "/wallet/test/credentials/receive" -> {
                            requestedBody.set(exchange.requestBody.readBytes().decodeToString())
                            val pending = if (polledIds != null) deferred("new") else ""
                            exchange.json(200, """{"credentialIds":$initialIds,"deferredCredentials":[$pending]}""")
                        }
                        "/wallet/test/credentials/receive/deferred/new" -> {
                            polls.incrementAndGet()
                            exchange.json(200, """{"type":"stored","sessionId":"new","credentialIds":$polledIds}""")
                        }
                        else -> exchange.json(404, "{}")
                    }
                }
                backend.start()
                val result = client.post(endpoint) { parameter("credential_offer", OFFER) }
                val selections = Json.parseToJsonElement(requestedBody.get()).jsonObject.getValue("credentials").jsonArray
                val keys = selections.single().jsonObject.getValue("holderBindings").jsonArray
                assertEquals(listOf("holder-a", "holder-b"), keys.map { it.jsonObject.getValue("keyId").jsonPrimitive.content })
                assertEquals(if (polledIds == null) 0 else 1, polls.get())
                assertEquals(expected, result.status, "Initial $initialIds, deferred $polledIds")
            }
        }
    }

    private suspend fun withAdapter(
        deferredTimeoutMillis: Long = 55_000,
        batchHolderKeyIds: List<String> = emptyList(),
        executionMode: ConformanceExecutionMode = ConformanceExecutionMode.CI,
        block: suspend (HttpServer, HttpClient, String) -> Unit,
    ) {
        val backend = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = ServerSocket(0).use { it.localPort }
        val adapter = VciWalletConformanceAdapter(
            walletApiUrl = "http://127.0.0.1:${backend.address.port}", adapterPort = port, walletId = "test",
            deferredTimeoutMillis = deferredTimeoutMillis, batchHolderKeyIds = batchHolderKeyIds,
            executionMode = executionMode)
        HttpClient().use { client ->
            try {
                adapter.start(client)
                block(backend, client, "http://127.0.0.1:$port/credential-offer")
            } finally {
                adapter.stop()
                backend.stop(0)
            }
        }
    }

    private fun HttpExchange.json(status: Int, body: String) = use {
        requestBody.readBytes()
        responseHeaders.add("Content-Type", "application/json")
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }

    private fun deferred(id: String?) = """{"credentialConfigurationId":"config","credentialIdentifier":"dataset-$id",
        "transactionId":"transaction-$id","holderBindings":[{}],"intervalSeconds":1,"deferredCredentialId":${Json.encodeToString(id)}}"""

    private companion object {
        const val INVOCATION = "12345678-0000-4000-8000-0123456789ab"
        const val AUTH_OFFER = """{"credential_issuer":"https://issuer.example","credential_configuration_ids":["identity"],"grants":{"authorization_code":{"issuer_state":"test"}}}"""
        const val OFFER = """{"credential_issuer":"https://issuer.example","credential_configuration_ids":["config"],"grants":{"urn:ietf:params:oauth:grant-type:pre-authorized_code":{"pre-authorized_code":"test"}}}"""
    }
}
