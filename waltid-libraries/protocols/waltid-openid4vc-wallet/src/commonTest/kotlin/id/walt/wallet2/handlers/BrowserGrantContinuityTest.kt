package id.walt.wallet2.handlers

import id.walt.commons.util.ShaUtils.sha256Base64Url
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.errors.ClientRequestException
import id.walt.errors.ClientStateConflictException
import id.walt.wallet2.data.Wallet
import id.walt.wallet2.stores.inmemory.InMemoryIssuanceSessionStore
import id.waltid.openid4vci.wallet.token.TokenRequestException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.*

class BrowserGrantContinuityTest {
    private val issuer = BATCH_TEST_ISSUER
    private val a = "https://a.example"
    private val b = "https://b.example"
    private val handler = WalletIssuanceHandler
    private val records = InMemoryIssuanceSessionStore()
    private var time = 10_000L

    private fun BatchTestFixture.reopen(
        store: WalletIssuanceSessionStore = records, default: Int = 0, owner: String = wallet.id,
    ) = Wallet(owner, keyStores = wallet.keyStores, credentialStores = wallet.credentialStores, defaultKeyId = keys[default].keyId)
        .attachIssuanceSessionState(WalletIssuanceSessionState(owner, store).also { it.challengeNow = { time } })

    private inner class Peer(val fixture: BatchTestFixture) {
        var servers = listOf(a, b)
        var both = false
        var par = false
        var lost = false
        var reject = false
        var scoped = true
        var detailsA: String? = "openid_credential"
        var responseTypesA = listOf("code")
        var discovery = 0
        val posts = mutableListOf<String>()
        val client = HttpClient(MockEngine) {
            engine { addHandler { request ->
                val url = request.url.toString()
                var status = HttpStatusCode.OK
                if (request.method == HttpMethod.Post) posts += url
                val body = when (url) {
                    "$issuer/.well-known/openid-credential-issuer" -> batchTestMetadata()
                        .let { if (scoped) it else it.replace("\"scope\":\"identity\",", "") }.replace(
                        "\"credential_endpoint\":", "\"authorization_servers\":${Json.encodeToString(servers)},\"credential_endpoint\":")
                    "$a/.well-known/oauth-authorization-server", "$b/.well-known/oauth-authorization-server" -> {
                        discovery++
                        val server = url.substringBefore("/.well-known/")
                        val details = if (server == a) detailsA else "openid_credential"
                        val responseTypes = if (server == a) responseTypesA else listOf("code")
                        val grant = if (server == b || both) "authorization_code" else "client_credentials"
                        """{"issuer":"$server","authorization_endpoint":"$server/authorize","token_endpoint":"$server/token",
                           "grant_types_supported":["$grant"],"response_types_supported":${Json.encodeToString(responseTypes)},
                           "code_challenge_methods_supported":["S256"],
                           ${if (par) """"pushed_authorization_request_endpoint":"$server/par","require_pushed_authorization_requests":true,""" else ""}
                           "dpop_signing_alg_values_supported":["ES256"]""" +
                            (details?.let { ""","authorization_details_types_supported":["$it"]""" } ?: "") + "}"
                    }
                    "$b/par" -> {
                        val form = parseQueryString(request.body.toByteArray().decodeToString())
                        assertEquals("code", form["response_type"])
                        assertEquals(fixture.keys[0].jwkThumbprint(), form["dpop_jkt"])
                        status = HttpStatusCode.Created
                        """{"request_uri":"urn:example:request","expires_in":90}"""
                    }
                    "$b/token", "$issuer/credential", "$issuer/deferred" -> {
                        if (lost) error("Lost reply")
                        val token = url.endsWith("/token")
                        if (token && reject) return@addHandler respond("""{"error":"invalid_client"}""", HttpStatusCode.BadRequest, jsonHeaders)
                        val proof = request.headers["DPoP"]
                        if (token && proof == null) return@addHandler respond(BATCH_TEST_TOKEN, headers = jsonHeaders)
                        val verified = CompactJws.verify(assertNotNull(proof), requireNotNull(fixture.keys[0].crypto2Key), JwsAlgorithm.ES256)
                        val payload = Json.parseToJsonElement(verified.payload.decodeToString()).jsonObject
                        assertEquals(url, payload.getValue("htu").jsonPrimitive.content)
                        if (token) {
                            assertNull(payload["ath"])
                            grantedToken("private-access", "DPoP", listOf("identity")) { put("expires_in", 60) }
                        } else {
                            assertEquals("DPoP private-access", request.headers[HttpHeaders.Authorization])
                            assertEquals(sha256Base64Url("private-access".encodeToByteArray()), payload["ath"]?.jsonPrimitive?.content)
                            if (url.endsWith("/credential")) {
                                status = HttpStatusCode.Accepted
                                """{"transaction_id":"pending","interval":1}"""
                            } else {
                                val credential = batchTestCredential(fixture.keys[1])
                                """{"credentials":[{"credential":${JsonPrimitive(credential)}}]}"""
                            }
                        }
                    }
                    "$issuer/nonce" -> """{"c_nonce":"nonce"}"""
                    else -> error("Unexpected destination")
                }
                respond(body, status, jsonHeaders)
            } }
            install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        }
        suspend fun launch(wallet: Wallet, dpop: Boolean = false): ExchangeCodeRequest {
            val result = handler.generateBatchAuthorizationUrl(wallet,
                GenerateBatchAuthorizationUrlRequest(credentialIssuer = issuer, credentialConfigurationIds = listOf("identity"), useDpop = dpop),
                httpClient = client)
            assertEquals("b.example", result.authorizationUrl.host)
            return ExchangeCodeRequest("private-code", issuer, assertNotNull(result.codeVerifier))
        }
    }

    private val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

    @Test fun splitExchangeRetainsTheApprovedTargetAndRejectsMismatchesAndLostOrSpentLaunches() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture)
        peer.client.use { http ->
            val start = peer.launch(fixture.reopen())
            assertTrue(records.list().none { requireNotNull(start.codeVerifier) in it.payload })
            peer.servers = listOf(a)
            peer.both = true
            suspend fun exchange(request: ExchangeCodeRequest, wallet: Wallet = fixture.reopen()) =
                handler.exchangeCode(wallet, request, httpClient = http)
            for (invalid in listOf(start.copy(codeVerifier = null), start.copy(clientId = "other"),
                start.copy(credentialIssuerBaseUrl = a), start.copy(redirectUri = Url("openid://other")))) {
                assertFailsWith<ClientRequestException> { exchange(invalid) }
            }
            assertFailsWith<IllegalArgumentException> {
                exchange(start.copy(tokenRequestHeaders = mapOf(HttpHeaders.ContentLength to "0")))
            }
            assertFailsWith<ClientRequestException> { exchange(start, fixture.reopen(InMemoryIssuanceSessionStore())) }
            assertFailsWith<IllegalStateException> { exchange(start, fixture.reopen(owner = "other")) }
            assertTrue(peer.posts.isEmpty())
            assertEquals("access", exchange(start).accessToken)
            assertFailsWith<ClientRequestException> { exchange(start) }
            assertEquals(2, peer.discovery)
            assertEquals(listOf("$b/token"), peer.posts)
        }
    }

    @Test fun retainedLaunchSkipsAHybridOnlyServerBeforeChoosingTheFirstCandidate() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture).apply {
            both = true
            responseTypesA = listOf("code id_token")
        }
        peer.client.use { http ->
            val service = WalletIssuanceSessionService(fixture.wallet, httpClient = http)
            val preview = service.start(WalletIssuanceSessionRequest(
                credentialIssuer = issuer, credentialConfigurationIds = listOf("identity"),
            ))
            val url = Url(service.beginAuthorization(preview.id).url)
            assertEquals("b.example", url.host)
            assertEquals("code", url.parameters["response_type"])
            assertTrue(peer.posts.isEmpty())
        }
    }

    @Test fun splitLaunchExcludesHybridOnlyServersBeforeCountingCandidatesOrSubmittingPar() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture).apply {
            both = true
            responseTypesA = listOf("code id_token")
            par = true
        }
        peer.client.use {
            peer.launch(fixture.reopen(), dpop = true)
            assertEquals(listOf("$b/par"), peer.posts)
            peer.responseTypesA = listOf("code id_token", "code")
            assertFailsWith<ClientRequestException> { peer.launch(fixture.reopen(), dpop = true) }
            assertEquals(listOf("$b/par"), peer.posts)
        }
    }

    @Test fun singleDetailsSelectionFiltersBeforeCountingOrSubmittingPar() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture).apply {
            both = true
            servers = listOf(a)
            scoped = false
            detailsA = "payment_initiation"
            par = true
        }
        peer.client.use { http ->
            suspend fun launch(offer: JsonObject = batchTestBrowserOffer()) = handler.generateAuthorizationUrl(
                fixture.reopen(), GenerateAuthorizationUrlRequest(offerJson = offer), httpClient = http).authorizationUrl
            assertFailsWith<ClientRequestException> { launch() }
            peer.servers = listOf(a, b)
            val hinted = JsonObject(batchTestBrowserOffer() + ("grants" to
                Json.parseToJsonElement("""{"authorization_code":{"authorization_server":"$a"}}""")))
            assertFailsWith<ClientRequestException> { launch(hinted) }
            peer.detailsA = null
            assertFailsWith<ClientRequestException> { launch(hinted) }
            assertTrue(peer.posts.isEmpty())
            peer.par = false
            peer.detailsA = "payment_initiation"
            assertEquals("b.example", launch().host)
            peer.scoped = true
            assertFailsWith<ClientRequestException> { launch(hinted) }
            peer.detailsA = null
            val legacy = launch(hinted)
            assertEquals("a.example", legacy.host)
            assertNotNull(legacy.parameters["authorization_details"])
            assertNull(legacy.parameters["scope"])
        }
    }

    @Test fun issuerRejectionSpendsTheWalletLaunch() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture)
        peer.client.use { http ->
            val start = peer.launch(fixture.reopen())
            peer.reject = true
            val rejection = assertFailsWith<TokenRequestException> {
                handler.exchangeCode(fixture.reopen(), start, httpClient = http)
            }
            assertEquals(400, rejection.statusCode)
            assertEquals("invalid_client", rejection.oauthError)
            peer.reject = false
            assertFailsWith<ClientRequestException> { handler.exchangeCode(fixture.reopen(), start, httpClient = http) }
            assertEquals(listOf("$b/token"), peer.posts)
        }
    }

    @Test fun invalidPreflightAndLostRepliesNeverAuthorizeAnotherAttempt() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture)
        peer.client.use { http ->
            peer.par = true
            peer.both = true
            assertFailsWith<ClientRequestException> { peer.launch(fixture.reopen(), true) }
            assertTrue(peer.posts.isEmpty())
            peer.both = false
            val start = peer.launch(fixture.reopen(), true)
            suspend fun exchange(request: ExchangeCodeRequest, dpop: Boolean = true) =
                handler.exchangeCode(fixture.reopen(), request, httpClient = http, useDpop = dpop)
            assertFailsWith<ClientRequestException> { exchange(start, false) }
            assertFailsWith<ClientRequestException> { exchange(start.copy(tokenRequestHeaders = mapOf("DPoP" to "invalid")), false) }
            assertEquals(listOf("$b/par"), peer.posts)
            peer.lost = true
            assertFails { exchange(start) }
            assertFailsWith<ClientRequestException> { exchange(start) }
            val expired = peer.launch(fixture.reopen(), true)
            time += 600_000
            assertFailsWith<ClientRequestException> { exchange(expired) }
            assertEquals(listOf("$b/par", "$b/token", "$b/par"), peer.posts)
        }
    }

    @Test fun expiredSenderHasTheSameCutoffBeforeAndAfterCleanup() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture)
        peer.client.use { http ->
            peer.servers = listOf(b)
            val start = peer.launch(fixture.reopen())
            val token = handler.exchangeCodeDetailed(fixture.reopen(), start, httpClient = http, useDpop = true)
            val fetch = FetchCredentialRequest(Url("$issuer/credential"), token.accessToken, "identity",
                credentialIssuerBaseUrl = issuer, tokenType = "DPoP", dpopKeyId = fixture.keys[0].keyId)
            suspend fun collect() = handler.fetchCredentials(fixture.reopen(), fetch, http)
            time += 60_001
            assertFailsWith<ClientStateConflictException> { collect() }
            peer.launch(fixture.reopen())
            val marker = records.list().single { it.id.startsWith("issuance-sender:") }
            assertTrue("spent" in marker.payload)
            assertFalse("private-access" in marker.payload || fixture.keys[0].keyId in marker.payload)
            time += 3_599_998
            assertFailsWith<ClientStateConflictException> { collect() }
            assertEquals(listOf("$b/token"), peer.posts)
            time++
            collect()
            assertEquals(listOf("$b/token", "$issuer/credential"), peer.posts)
            peer.launch(fixture.reopen())
            assertNull(records.get(marker.id))
        }
    }

    @Test fun isolatedDpopPersistsAcrossDiscoveryReorderKeyChangesAndDeferredPolling() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture)
        peer.client.use { http ->
            val start = peer.launch(fixture.reopen())
            peer.servers = listOf(b, a)
            val token = handler.exchangeCodeDetailed(fixture.reopen(), start, httpClient = http, useDpop = true)
            assertEquals("DPoP", token.tokenType)
            assertTrue(records.list().none { token.accessToken in it.payload || start.code in it.payload })
            val fetch = FetchCredentialRequest(Url("$issuer/credential"), token.accessToken, "identity",
                credentialIssuerBaseUrl = issuer, tokenType = "DPoP", dpopKeyId = fixture.keys[0].keyId)
            val poll = PollDeferredRequest(Url("$issuer/deferred"), "pending", token.accessToken,
                credentialIssuerBaseUrl = issuer, credentialConfigurationId = "identity",
                holderBindings = listOf(CredentialHolderBinding(fixture.keys[1].keyId)), proofRequired = true,
                tokenType = "DPoP", dpopKeyId = fetch.dpopKeyId)
            suspend fun collect(wallet: Wallet) = handler.fetchCredentials(wallet, fetch, http)
            assertFailsWith<IllegalArgumentException> { handler.fetchCredentials(fixture.reopen(), fetch.copy(dpopKeyId = fixture.keys[1].keyId), http) }
            assertFailsWith<IllegalArgumentException> { handler.fetchCredentials(fixture.reopen(), fetch.copy(tokenType = "Bearer"), http) }
            assertFailsWith<IllegalArgumentException> {
                handler.pollDeferred(fixture.reopen(), poll.copy(deferredCredentialEndpoint = Url("$a/deferred")), httpClient = http)
            }
            val rotated = batchTestFixture(true).reopen()
            assertFailsWith<ClientStateConflictException> { collect(rotated) }
            assertFailsWith<ClientStateConflictException> { handler.pollDeferred(rotated, poll, httpClient = http) }
            assertEquals(listOf("$b/token"), peer.posts)
            assertEquals("pending", collect(fixture.reopen(default = 1)).deferredCredential?.transactionId)
            assertEquals(1, handler.pollDeferred(fixture.reopen(default = 1), poll, httpClient = http).credentialIds.size)
            assertEquals(2, peer.discovery)
            time += 60_000
            assertFailsWith<ClientStateConflictException> { collect(fixture.reopen()) }
            assertFails { collect(fixture.reopen(InMemoryIssuanceSessionStore())) }
            assertEquals(listOf("$b/token", "$issuer/credential", "$issuer/deferred"), peer.posts)
        }
    }

    @Test fun fullReceiveAndIsolatedExchangeShareOneConditionalClaim() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture)
        val first = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val paused = object : AtomicWalletIssuanceSessionCreationStore by records {
            override suspend fun compareAndSet(expected: WalletIssuanceSessionRecord, replacement: WalletIssuanceSessionRecord?): Boolean {
                first.complete(Unit)
                release.await()
                return records.compareAndSet(expected, replacement)
            }
        }
        peer.client.use { http ->
            peer.par = true
            val start = peer.launch(fixture.reopen(), true)
            val isolated = async { assertFailsWith<ClientRequestException> {
                handler.exchangeCode(fixture.reopen(paused), start, httpClient = http, useDpop = true)
            } }
            first.await()
            val request = ReceiveAuthorizedCredentialsRequest(
                listOf(WalletCredentialSelection("identity", holderBindings = listOf(CredentialHolderBinding(fixture.keys[1].keyId)))),
                start.code, start.codeVerifier, issuer, Url("$issuer/credential"), useDpop = true,
            )
            try {
                val result = handler.receiveCredentialsAuthCode(fixture.reopen(default = 1), request, httpClient = http)
                assertEquals(1, result.deferredCredentials.size)
            } finally { release.complete(Unit) }
            isolated.await()
            assertEquals(1, peer.posts.count { it.endsWith("/token") })
            assertEquals(2, peer.discovery)
        }
    }

    @Test fun bindingStoreFailureDoesNotReturnAManagedTokenOrAllowReexchange() = runTest {
        val fixture = batchTestFixture(true)
        val peer = Peer(fixture)
        val fault = object : AtomicWalletIssuanceSessionCreationStore by records {
            override suspend fun putIfAbsent(record: WalletIssuanceSessionRecord): Boolean = error("Write failed")
        }
        val offline = object : AtomicWalletIssuanceSessionCreationStore by records {
            override suspend fun get(id: String): WalletIssuanceSessionRecord = error("Unreadable")
        }
        peer.client.use { http ->
            val start = peer.launch(fixture.reopen())
            suspend fun exchange(wallet: Wallet) = handler.exchangeCode(wallet, start, httpClient = http, useDpop = true)
            assertFailsWith<IllegalStateException> { exchange(fixture.reopen(offline)) }
            assertTrue(peer.posts.isEmpty())
            assertFailsWith<ClientStateConflictException> { exchange(fixture.reopen(fault)) }
            assertFailsWith<ClientRequestException> { exchange(fixture.reopen()) }
            assertEquals(listOf("$b/token"), peer.posts)
        }
    }
}
