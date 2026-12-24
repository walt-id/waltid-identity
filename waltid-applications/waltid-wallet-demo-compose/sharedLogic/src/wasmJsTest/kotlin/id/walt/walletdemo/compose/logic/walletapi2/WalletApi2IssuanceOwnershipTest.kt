package id.walt.walletdemo.compose.logic.walletapi2

import id.walt.walletdemo.compose.logic.*
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WalletApi2IssuanceOwnershipTest {
    @Test
    fun presentationPreviewOptsInToAdditionalClaimDetails() = runTest {
        val http = HttpClient(MockEngine { request ->
            assertEquals("true", request.url.parameters["includeDetails"])
            assertTrue(request.url.encodedPath.endsWith("/credentials/present/preview"))
            respond("""{"valid":true,"credentialOptions":[]}""", HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"))
        }) { install(ContentNegotiation) { json(walletApi2Json) } }
        try {
            assertTrue(WalletApi2Client("https://wallet.example", "token", http = http)
                .previewPresentation("wallet", "openid4vp://request", "holder").valid)
        } finally { http.close() }
    }

    @Test
    fun browserRetryLocksAndReusesReviewedHoldersForEitherGrant() = runTest {
        for (authorization in listOf(false, true)) withFixture {
            authorizationOffer = authorization
            val endpoint = if (authorization) "authorization-url/batch" else "credentials/receive"
            beforeRequest = { request ->
                if (request.url.encodedPath.endsWith(endpoint)) {
                    beforeRequest = {}
                    error("Temporary issuer failure")
                }
            }
            val controller = WalletDemoController(
                wallet, InMemoryDemoPinStore(), skipPin = true, scope = backgroundScope,
                signingProtectionMode = WalletDemoSigningProtectionMode.Disabled,
                issuanceRedirectUri = "https://wallet.example/callback",
            )
            controller.state.first { it.session is WalletSessionState.Ready }
            controller.updateOfferUrl("openid-credential-offer://offer")
            controller.previewOffer()
            controller.state.first { it.acceptOfferEnabled }
            controller.updateIssuanceCopies("pid", 2)
            controller.acceptOffer()
            val retry = controller.state.first { it.operation is WalletOperationState.Failed }
            assertTrue(retry.acceptOfferEnabled)
            assertTrue(assertNotNull(retry.offerPreview).selectionLocked)
            controller.updateIssuanceCopies("pid", 1)
            assertEquals(2, controller.state.value.issuanceCopyCounts["pid"])
            controller.acceptOffer()
            if (authorization) {
                controller.state.first { it.authorizationRequestUrl != null }
                val saved = assertNotNull(WalletApi2BrowserSessionStore.loadPendingIssuance())
                val holders = saved.credentials.single().holderBindings
                assertEquals(listOf("key-1", "key-2"), holders.map { it.keyId })
                assertEquals(listOf("did:jwk:key-1", "did:jwk:key-2"), holders.map { it.did })
            } else {
                val received = controller.state.first { it.issuanceReceipt != null }
                assertEquals(listOf("credential-1", "credential-2"), received.lastReceivedCredentialIds)
            }
            assertEquals(2, generatedKeys)
            assertEquals(2, requests.count { it.endsWith("/dids/create") })
        }
    }

    @Test
    fun cancelledAuthorizationCannotBeRestoredByLateResponse() = runTest {
        withFixture {
            val session = start(authorization = true)
            val pause = pauseRequests { request -> request.url.encodedPath.endsWith("authorization-url/batch") }
            val pending = async { runCatching { wallet.beginAuthorizationIssuance(session, BROWSER_REDIRECT_URI, copies()) } }
            pause.entered.await()
            wallet.cancelIssuance(session)
            pause.release.complete(Unit)
            assertTrue(pending.await().isFailure)
            assertNull(wallet.pendingAuthorizationId())
            assertFailsWith<IllegalStateException> { wallet.beginAuthorizationIssuance(session, BROWSER_REDIRECT_URI, copies()) }
            assertTrue(deletedKeys.isEmpty(), "Accepted keys may already be in use and must be retained")
        }
    }

    @Test
    fun concurrentAcceptanceCannotSendTheSameSessionTwice() = runTest {
        withFixture {
            val session = start()
            val pause = pauseRequests { request -> request.url.encodedPath.endsWith("/receive") }
            val first = async { wallet.continuePreAuthorizedIssuance(session, null, copies()) }
            pause.entered.await()
            val duplicate = async {
                runCatching { wallet.continuePreAuthorizedIssuance(session, null, copies()) }
            }
            // Let the second operation either reject or reach HTTP, without blocking the first.
            testScheduler.runCurrent()
            try {
                assertTrue(duplicate.isCompleted, "Concurrent acceptance must reject without waiting for HTTP")
            } finally {
                pause.release.complete(Unit)
            }
            assertIs<WalletDemoIssuanceOutcome.Stored>(first.await())
            assertTrue(duplicate.await().isFailure)
            assertEquals(1, receiveBodies.size)
            assertEquals(2, generatedKeys)
        }
    }

    @Test
    fun cancellingKeyPreparationCleansOnlyAcknowledgedKeys() = runTest {
        withFixture {
            val session = start()
            val pause = pauseRequests { request -> request.url.encodedPath.endsWith("dids/create") && generatedKeys == 2 }
            val pending = async { wallet.continuePreAuthorizedIssuance(session, null, copies()) }
            pause.entered.await()
            pending.cancelAndJoin()
            assertEquals(listOf("key-1", "key-2"), deletedKeys)
            assertEquals(listOf("did:jwk:key-1"), deletedDids)
            assertTrue(receiveBodies.isEmpty())
            beforeRequest = {}
            assertIs<WalletDemoIssuanceOutcome.Stored>(wallet.continuePreAuthorizedIssuance(session, null, copies()))
            assertEquals(4, generatedKeys, "Preparation cancelled before acceptance can be retried")
        }
    }

    @Test
    fun sessionCancellationDuringPreparationCannotAdoptNewKeys() = runTest {
        withFixture {
            val session = start()
            val pause = pauseRequests { request -> request.url.encodedPath.endsWith("dids/create") && generatedKeys == 2 }
            val pending = async { runCatching { wallet.continuePreAuthorizedIssuance(session, null, copies()) } }
            pause.entered.await()
            wallet.cancelIssuance(session)
            pause.release.complete(Unit)
            assertTrue(pending.await().isFailure)
            assertEquals(listOf("key-1", "key-2"), deletedKeys)
            assertEquals(listOf("did:jwk:key-1", "did:jwk:key-2"), deletedDids)
            assertTrue(receiveBodies.isEmpty())
        }
    }

    @Test
    fun failedReceiveRetainsSelectionsAndRetryDoesNotAllocateAgain() = runTest {
        withFixture {
            val session = start()
            failReceive = true
            assertFailsWith<WalletApi2Exception> { wallet.continuePreAuthorizedIssuance(session, "bad", copies()) }
            assertFailsWith<IllegalArgumentException> { wallet.continuePreAuthorizedIssuance(session, "ok", copies(1)) }
            failReceive = false
            assertIs<WalletDemoIssuanceOutcome.Stored>(wallet.continuePreAuthorizedIssuance(session, "ok", copies()))
            assertEquals(2, generatedKeys)
            assertEquals(2, receiveBodies.size)
            assertEquals(receiveBodies[0]["credentials"], receiveBodies[1]["credentials"])
            assertTrue(deletedKeys.isEmpty())
        }
    }

    @Test
    fun cleanupContinuesAfterOneDeleteFails() = runTest {
        withFixture {
            val session = start()
            failSecondDid = true
            failDidDeletion = true
            val error = assertFailsWith<WalletApi2Exception> {
                wallet.continuePreAuthorizedIssuance(session, null, copies())
            }
            assertEquals(listOf("key-1", "key-2"), deletedKeys)
            assertEquals(listOf("did:jwk:key-1"), deletedDids)
            assertEquals(1, error.suppressedExceptions.size)
            assertEquals(IssuanceReviewState.Editable, wallet.issuanceReviewState(session))
            assertTrue(receiveBodies.isEmpty())
        }
    }

    @Test
    fun olderSessionCompletionAndCancellationPreserveNewerPendingAuthorization() = runTest {
        withFixture {
            val older = start()
            val newer = start(authorization = true)
            wallet.beginAuthorizationIssuance(newer, BROWSER_REDIRECT_URI, copies())
            assertIs<WalletDemoIssuanceOutcome.Stored>(wallet.continuePreAuthorizedIssuance(older, null, copies()))
            assertEquals(newer, assertNotNull(wallet.pendingAuthorizationId()))
            wallet.cancelIssuance(older)
            assertEquals(newer, assertNotNull(wallet.pendingAuthorizationId()))
        }
    }

    @Test
    fun restoresAuthorizationWrittenBeforeIssuerIdentificationWasAvailable() = runTest {
        withFixture {
            val session = start(authorization = true)
            wallet.beginAuthorizationIssuance(session, BROWSER_REDIRECT_URI, copies(1))
            val key = "waltid.wallet2.pendingIssuance"
            val stored = walletApi2Json.parseToJsonElement(assertNotNull(kotlinx.browser.sessionStorage.getItem(key))).jsonObject
            val legacy = JsonObject(stored - "authorizationServerIssuer" - "authorizationResponseIssParameterSupported").toString()
            kotlinx.browser.sessionStorage.setItem(key, legacy)
            kotlinx.browser.localStorage.setItem(key, legacy)
            val restored = newWallet()
            assertEquals(session, restored.pendingAuthorizationId())
            assertIs<WalletDemoIssuanceOutcome.Stored>(
                restored.completeAuthorization(session, "$BROWSER_REDIRECT_URI?code=code&state=state"),
            )
        }
    }

    @Test
    fun browserRestorationUsesAcceptedBindingsForAuthorizationCallback() = runTest {
        withFixture {
            val session = start(authorization = true)
            val registeredRedirectUri = "https://wallet.example/authorized"
            wallet.beginAuthorizationIssuance(session, registeredRedirectUri, copies())
            val accepted = assertNotNull(WalletApi2BrowserSessionStore.loadPendingIssuance())
            assertEquals(registeredRedirectUri, accepted.redirectUri)
            val restored = newWallet()
            assertEquals(session, assertNotNull(restored.pendingAuthorizationId()))
            assertIs<WalletDemoIssuanceOutcome.Failed>(
                restored.completeAuthorization(session, "$registeredRedirectUri?code=code&state=state"),
            )
            assertTrue(receiveBodies.isEmpty())
            assertIs<WalletDemoIssuanceOutcome.Stored>(
                restored.completeAuthorization(session, "$registeredRedirectUri?code=code&state=state&iss=https://as.example"),
            )
            assertEquals(2, generatedKeys)
            val receive = receiveBodies.single()
            assertEquals(registeredRedirectUri, receive.getValue("redirectUri").jsonPrimitive.content)
            val bindings = receive["credentials"]!!.jsonArray.single().jsonObject["holderBindings"]!!.jsonArray
            assertEquals(accepted.credentials.single().holderBindings.map { it.keyId }, bindings.map { it.jsonObject["keyId"].toString().trim('"') })
            assertNull(WalletApi2BrowserSessionStore.loadPendingIssuance())
            assertTrue(deletedKeys.isEmpty())
        }
    }

    @Test
    fun resetRejectsInFlightResolutionPreparationAndReceive() = runTest {
        for (suffix in listOf("resolve-offer/batch", "dids/create", "/receive")) {
            withFixture {
                val session = if (suffix == "resolve-offer/batch") null else start()
                val pause = pauseRequests { request -> request.url.encodedPath.endsWith(suffix) }
                val pending = async {
                    if (session == null) start() else wallet.continuePreAuthorizedIssuance(session, null, copies())
                }
                pause.entered.await()
                try {
                    assertFailsWith<IllegalStateException> { wallet.deleteWallet() }
                    assertEquals(0, walletDeletes)
                    assertEquals(0, walletCreates)
                } finally {
                    pause.release.complete(Unit)
                }
                pending.await()
                beforeRequest = {}
                wallet.deleteWallet()
                assertEquals(1, walletDeletes)
                assertEquals(1, walletCreates)
                assertEquals(listOf("replacement-1"), publishedWalletIds)
                assertTrue(requests.none { it == "GET /wallet/replacement-1" }, "Reset must leave bootstrap to the controller")
                start()
                assertEquals("POST /wallet/replacement-1/credentials/receive/resolve-offer/batch", requests.last())
                val identity = wallet.bootstrap(WalletDemoSigningProtection.None)
                assertEquals("bootstrap-key", identity.keyId)
                assertEquals("did:jwk:bootstrap", identity.did)
            }
        }
    }

    @Test
    fun admittedResetRejectsNewOperationsAndConcurrentReset() = runTest {
        withFixture {
            val session = start(authorization = true)
            wallet.beginAuthorizationIssuance(session, BROWSER_REDIRECT_URI, copies())
            val pause = pauseRequests { request -> request.method == HttpMethod.Delete && request.url.encodedPath == "/wallet/wallet" }
            val reset = async { wallet.deleteWallet() }
            pause.entered.await()
            val requestCount = requests.size
            val handle = WalletDemoPresentationPreviewHandle("request")
            val operations: List<suspend () -> Unit> = listOf(
                { wallet.bootstrap(WalletDemoSigningProtection.None) },
                { wallet.listCredentialSummaries() },
                { wallet.listDeferredIssuance() },
                { start() },
                { wallet.beginAuthorizationIssuance(session, BROWSER_REDIRECT_URI, copies()) },
                { wallet.continuePreAuthorizedIssuance(session, null, copies()) },
                { wallet.completeAuthorization(session, "$BROWSER_REDIRECT_URI?code=code&state=state&iss=https://as.example") },
                { wallet.resumeDeferredIssuance("deferred") },
                { wallet.previewPresentation("request") },
                { wallet.submitStatusReviewedPresentation(handle, emptyList(), emptyList(), emptyMap()) },
                { wallet.rejectPresentation(handle) },
                { wallet.deleteCredential("credential") },
                { wallet.deleteWallet() },
            )
            try {
                assertNull(wallet.pendingAuthorizationId())
                for (operation in operations) assertFailsWith<IllegalStateException> { operation() }
                assertEquals(requestCount, requests.size, "Rejected operations must not reach HTTP")
            } finally {
                pause.release.complete(Unit)
            }
            reset.await()
            assertFailsWith<IllegalStateException> { wallet.beginAuthorizationIssuance(session, BROWSER_REDIRECT_URI, copies()) }
        }
    }

    @Test
    fun deletionFailureClosesWalletUntilExplicitResetRetry() = runTest {
        withFixture {
            val session = start(authorization = true)
            wallet.beginAuthorizationIssuance(session, BROWSER_REDIRECT_URI, copies())
            failWalletDelete = true
            assertFailsWith<WalletApi2Exception> { wallet.deleteWallet() }
            assertEquals(0, walletCreates)
            assertNull(wallet.pendingAuthorizationId())
            assertFailsWith<IllegalStateException> { start() }
            failWalletDelete = false
            wallet.deleteWallet()
            assertEquals(2, walletDeletes)
            assertEquals(1, walletCreates)
            start()
        }
    }

    @Test
    fun replacementFailureRetriesWithoutDeletingAcknowledgedOldWalletAgain() = runTest {
        withFixture {
            failWalletCreate = true
            assertFailsWith<WalletApi2Exception> { wallet.deleteWallet() }
            assertFailsWith<IllegalStateException> { wallet.listCredentialSummaries() }
            failWalletCreate = false
            wallet.deleteWallet()
            assertEquals(1, walletDeletes)
            assertEquals(2, walletCreates)
            assertEquals(listOf("replacement-2"), publishedWalletIds)
            start()
        }
    }

    @Test
    fun publicationFailureRetriesOnlyTheKnownReplacementId() = runTest {
        withFixture {
            failPublication = true
            assertFailsWith<IllegalStateException> { wallet.deleteWallet() }
            assertFailsWith<IllegalStateException> { start() }
            failPublication = false
            wallet.deleteWallet()
            assertEquals(1, walletDeletes)
            assertEquals(1, walletCreates)
            assertEquals(listOf("replacement-1", "replacement-1"), publishedWalletIds)
            start()
        }
    }

    @Test
    fun cancellationDuringResetLeavesOperationsClosedUntilRetry() = runTest {
        withFixture {
            val pause = pauseRequests { request -> request.method == HttpMethod.Delete }
            val reset = async { wallet.deleteWallet() }
            pause.entered.await()
            reset.cancelAndJoin()
            assertFailsWith<IllegalStateException> { start() }
            beforeRequest = {}
            wallet.deleteWallet()
            assertEquals(1, walletDeletes)
            assertEquals(1, walletCreates)
            start()
        }
    }

    @Test
    fun authorizationCallbackIsNotDeliveredToADifferentWallet() = runTest {
        withFixture {
            val session = start(authorization = true)
            wallet.beginAuthorizationIssuance(session, BROWSER_REDIRECT_URI, copies(1))
            assertEquals("wallet", WalletApi2BrowserSessionStore.loadPendingIssuance()?.walletId)
            val other = walletFor("other-wallet")
            assertNull(other.pendingAuthorizationId())
            assertFailsWith<IllegalStateException> {
                other.completeAuthorization(session, "$BROWSER_REDIRECT_URI?code=code&state=state&iss=https://as.example")
            }
            assertEquals(session, wallet.pendingAuthorizationId())
            assertTrue(receiveBodies.isEmpty())
        }
    }

    @Test
    fun enterpriseUsesMatchingStoredKeysInsteadOfGeneratingCopies() = runTest {
        val requests = mutableListOf<String>()
        val receiveBodies = mutableListOf<JsonObject>()
        val http = HttpClient(MockEngine { request ->
            requests += "${request.method.value} ${request.url.encodedPath}"
            val path = request.url.encodedPath
            val body = when {
                path.endsWith("/keys") -> """[
                  {"keyId":"key-0","keyType":"secp256r1","publicJwk":{"kty":"EC","crv":"P-256","x":"x0","y":"yy"}},
                  {"keyId":"key-1","keyType":"secp256r1","publicJwk":{"kty":"EC","crv":"P-256","x":"x1","y":"yy"}},
                  {"keyId":"key-2","keyType":"secp256r1","publicJwk":{"kty":"EC","crv":"P-256","x":"x2","y":"yy"}}
                ]"""
                path.endsWith("/dids") -> """[
                  {"did":"did:jwk:one","document":{"verificationMethod":[{"publicKeyJwk":{"kty":"EC","crv":"P-256","x":"x1","y":"yy"}}]}},
                  {"did":"did:jwk:two","document":{"verificationMethod":[{"publicKeyJwk":{"kty":"EC","crv":"P-256","x":"x2","y":"yy"}}]}}
                ]"""
                path.endsWith("resolve-offer/batch") -> """{"offer":{"credentialIssuer":"https://issuer.example","credentialEndpoint":"https://issuer.example/credential","preAuthorizedCode":"pre","issuer":{"credentialIssuer":"https://issuer.example"},"offeredCredentials":[{"configurationId":"pid","format":"mso_mdoc"}]},"batchSize":3}"""
                path.endsWith("/receive") -> {
                    receiveBodies += walletApi2Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    """{"credentialIds":["credential-1","credential-2"]}"""
                }
                else -> error("Unexpected request: ${request.method} $path")
            }
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }) {
            install(ContentNegotiation) { json(walletApi2Json) }
        }
        val wallet = WalletApi2DemoWallet(
            WalletApi2Client("https://wallet-api.example", "token", WalletApiKind.Enterprise, http),
            WalletApiKind.Enterprise,
            "tenant.wallet",
            BROWSER_REDIRECT_URI,
        ) {}
        try {
            val identity = wallet.bootstrap(WalletDemoSigningProtection.None)
            assertEquals("key-1", identity.keyId)
            assertEquals("did:jwk:one", identity.did)
            assertTrue(identity.publicJwk.contains("x1"))
            val session = wallet.startIssuance("openid-credential-offer://offer", BROWSER_REDIRECT_URI, identity.did)
            assertEquals(2, session.preview.batchSize)
            assertEquals(2, session.preview.holderKeyBudget)
            assertFailsWith<IllegalArgumentException> { wallet.continuePreAuthorizedIssuance(session.id, null, copies(3)) }
            assertIs<WalletDemoIssuanceOutcome.Stored>(wallet.continuePreAuthorizedIssuance(session.id, null, copies(2)))
            val bindings = receiveBodies.single()["credentials"]!!.jsonArray.single().jsonObject["holderBindings"]!!.jsonArray
            assertEquals(listOf("key-1", "key-2"), bindings.map { it.jsonObject.getValue("keyReference").jsonPrimitive.content })
            assertTrue(requests.none { it.contains("keys/generate") })
        } finally {
            http.close()
        }
    }

    private fun copies(count: Int = 2) = listOf(
        WalletDemoCredentialSelection("pid", WalletDemoCredentialHolders.NewKeys(count)),
    )

    private suspend fun withFixture(block: suspend Fixture.() -> Unit) {
        WalletApi2BrowserSessionStore.clearPendingIssuance()
        val fixture = Fixture()
        try {
            fixture.block()
        } finally {
            fixture.http.close()
            WalletApi2BrowserSessionStore.clearPendingIssuance()
        }
    }

    private class RequestPause {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        suspend fun awaitRelease() {
            entered.complete(Unit)
            release.await()
        }
    }

    private class Fixture {
        val requests = mutableListOf<String>()
        val publishedWalletIds = mutableListOf<String>()
        var walletDeletes = 0
        var walletCreates = 0
        var failWalletDelete = false
        var failWalletCreate = false
        var failPublication = false
        var authorizationOffer = false
        var generatedKeys = 0
        val deletedKeys = mutableListOf<String>()
        val deletedDids = mutableListOf<String>()
        val receiveBodies = mutableListOf<JsonObject>()
        var beforeRequest: suspend (HttpRequestData) -> Unit = {}
        fun pauseRequests(matches: (HttpRequestData) -> Boolean) = RequestPause().also { pause ->
            beforeRequest = { request -> if (matches(request)) pause.awaitRelease() }
        }
        var failReceive = false
        var failSecondDid = false
        var failDidDeletion = false
        val http = HttpClient(MockEngine { request ->
            requests += "${request.method.value} ${request.url.encodedPath}"
            beforeRequest(request)
            var status = HttpStatusCode.OK
            val path = request.url.encodedPath
            val body = when {
                request.method == HttpMethod.Delete && path.count { it == '/' } == 2 -> {
                    walletDeletes++
                    status = if (failWalletDelete) HttpStatusCode.ServiceUnavailable else HttpStatusCode.NoContent
                    ""
                }
                request.method == HttpMethod.Post && path == "/wallet" -> {
                    walletCreates++
                    status = if (failWalletCreate) HttpStatusCode.ServiceUnavailable else HttpStatusCode.Created
                    """{"walletId":"replacement-$walletCreates"}"""
                }
                request.method == HttpMethod.Get && path.count { it == '/' } == 2 ->
                    """{"walletId":"${path.substringAfterLast('/')}","defaultKeyId":"bootstrap-key","defaultDidId":"did:jwk:bootstrap"}"""
                request.method == HttpMethod.Get && path.endsWith("/dids") -> """[{"did":"did:jwk:bootstrap"}]"""
                request.method == HttpMethod.Put && path.endsWith("set-default") -> { status = HttpStatusCode.NoContent; "" }
                request.method == HttpMethod.Get && path.endsWith("/credentials") -> "[]"
                path.endsWith("/credentials/receive/deferred") -> "[]"
                path.endsWith("/credential-status") -> { status = HttpStatusCode.NotFound; "" }
                path.endsWith("resolve-offer/batch") -> {
                    val body = walletApi2Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    assertEquals("true", body["includeAuthorizationServerIssuer"]?.jsonPrimitive?.content)
                    """{"offer":{"authorizationServerIssuer":"https://preview.example","credentialIssuer":"https://issuer.example","credentialEndpoint":"https://issuer.example/credential","preAuthorizedCode":${if (authorizationOffer) "null" else "\"pre-authorized-code\""},"issuer":{"credentialIssuer":"https://issuer.example"},"offeredCredentials":[{"configurationId":"pid","format":"mso_mdoc"}]},"batchSize":2}"""
                }
                path.endsWith("keys/generate") -> {
                    generatedKeys++
                    status = HttpStatusCode.Created
                    """{"keyId":"key-$generatedKeys"}"""
                }
                path.endsWith("dids/create") -> {
                    status = if (failSecondDid && generatedKeys == 2) HttpStatusCode.BadRequest else HttpStatusCode.Created
                    """{"did":"did:jwk:key-$generatedKeys"}"""
                }
                request.method == HttpMethod.Delete && "/dids/" in path -> {
                    deletedDids += path.substringAfter("/dids/")
                    status = if (failDidDeletion) HttpStatusCode.ServiceUnavailable else HttpStatusCode.NoContent
                    ""
                }
                request.method == HttpMethod.Delete && "/keys/" in path -> {
                    deletedKeys += path.substringAfter("/keys/")
                    status = HttpStatusCode.NoContent
                    ""
                }
                path.endsWith("authorization-url/batch") -> {
                    val body = walletApi2Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    assertEquals("true", body["includeAuthorizationServerIssuer"]?.jsonPrimitive?.content)
                    """{"authorizationUrl":"https://as.example/authorize","authorizationServerIssuer":"https://as.example","authorizationResponseIssParameterSupported":true,"state":"state","codeVerifier":"verifier","credentialConfigurationIds":["pid"],"credentialIssuerBaseUrl":"https://issuer.example"}"""
                }
                path.endsWith("/receive") || path.endsWith("authorized/batch") -> {
                    receiveBodies += walletApi2Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    if (failReceive) status = HttpStatusCode.BadRequest
                    """{"credentialIds":["credential-1","credential-2"]}"""
                }
                else -> error("Unexpected request: ${request.method} $path")
            }
            respond(body, status, headersOf(HttpHeaders.ContentType, "application/json"))
        }) {
            install(ContentNegotiation) { json(walletApi2Json) }
        }
        private val client = WalletApi2Client("https://wallet-api.example", "token", http = http)
        val wallet = newWallet()
        fun walletFor(id: String) = WalletApi2DemoWallet(
            client,
            WalletApiKind.OpenSource,
            id,
            BROWSER_REDIRECT_URI,
        ) {}
        fun newWallet() = WalletApi2DemoWallet(
            client,
            WalletApiKind.OpenSource,
            "wallet",
            BROWSER_REDIRECT_URI,
        ) { id ->
            publishedWalletIds += id
            check(!failPublication) { "Browser storage unavailable" }
        }
        suspend fun start(authorization: Boolean = false): String {
            authorizationOffer = authorization
            return wallet.startIssuance("openid-credential-offer://offer", BROWSER_REDIRECT_URI, "did:example:holder").id
        }
    }
}

private const val BROWSER_REDIRECT_URI = "https://wallet.example/callback"
