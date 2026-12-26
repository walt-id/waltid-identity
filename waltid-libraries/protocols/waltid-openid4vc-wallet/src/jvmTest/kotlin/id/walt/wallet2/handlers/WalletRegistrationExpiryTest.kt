package id.walt.wallet2.handlers

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import id.walt.webdatafetching.ssrf.PrivateNetworkGuardSettings
import id.waltid.openid4vp.wallet.WalletPresentFunctionality2
import id.walt.certificate.x509.truststore.InMemoryTrustStore
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.registration.RegistrationFixture
import id.walt.statuslist.codec.TokenStatusListCodec
import io.ktor.client.HttpClient
import id.walt.webdatafetching.WebDataFetcher
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.headers
import id.walt.credentials.CredentialParser
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.dcql.models.ClaimsQuery
import id.walt.dcql.models.meta.JwtVcJsonMeta
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.SdJwtVcMeta
import id.walt.openid4vp.clientidprefix.ClientIdTrustConfiguration
import id.walt.openid4vp.clientidprefix.RegistrationCertificateTrust
import id.walt.registration.RegistrationCertificate
import id.walt.registration.RegistrationCredential
import id.walt.registration.registrationFixture
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.walt.verifier.openid.transactiondata.TransactionDataTypeRegistry
import id.walt.wallet2.data.StoredCredential
import id.walt.wallet2.history.HistoryOutcome
import id.walt.wallet2.history.RecordingHistory
import id.waltid.openid4vp.wallet.request.AuthorizationRequestResolver
import io.ktor.http.Url
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Timeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@Timeout(30)
class WalletRegistrationExpiryTest {
    private val query = DcqlQuery(listOf(CredentialQuery("identity", CredentialFormat.DC_SD_JWT, meta = SdJwtVcMeta(listOf("identity")))))
    private val registry = TransactionDataTypeRegistry()
    private val origin = "https://verifier.example"

    private suspend fun request(
        dcApi: Boolean,
        expiresAt: Instant,
        statusChecker: (suspend (RegistrationCertificate) -> Unit)? = null,
        registrarFixture: RegistrationFixture? = null,
        requested: DcqlQuery = query,
        responseUri: String = "$origin/response",
        directPost: Boolean = false,
        hasStatus: Boolean = statusChecker != null,
    ): Pair<String, ClientIdTrustConfiguration> {
        val registrar = registrarFixture ?: registrationFixture()
        val requester = JWKKey.generate(KeyType.Ed25519)
        val registration = RegistrationCertificate.generate(JsonObject(registrar.claims + buildJsonObject {
            put("exp", expiresAt.epochSeconds)
            if (hasStatus) put("status", buildJsonObject {
                put("status_list", buildJsonObject { put("uri", "https://registrar.example/status"); put("idx", 0) })
            })
            put("credentials", JsonArray(listOf(RegistrationCredential(requested.credentials.single()).toJson())))
        }), registrar.key, listOf(registrar.leaf.encodedDer.toByteArray().encodeToBase64()))
        val signed = requester.signJws(buildJsonObject {
            put("client_id", "verifier"); put("response_type", "vp_token")
            put("response_mode", when { dcApi -> "dc_api"; directPost -> "direct_post"; else -> "fragment" })
            if (dcApi) put("expected_origins", JsonArray(listOf(JsonPrimitive(origin))))
            else put(if (directPost) "response_uri" else "redirect_uri", responseUri)
            put("nonce", "retained-registration")
            put("iat", Clock.System.now().epochSeconds)
            put("aud", AuthorizationRequestResolver.DEFAULT_REQUEST_OBJECT_AUDIENCE)
            put("dcql_query", Json.encodeToJsonElement(DcqlQuery.serializer(), requested))
            put("verifier_info", JsonArray(listOf(buildJsonObject { put("format", "registration_cert"); put("data", registration) })))
        }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("oauth-authz-req+jwt"), "kid" to JsonPrimitive("requester")))
        return signed to ClientIdTrustConfiguration(
            preRegisteredClients = mapOf("verifier" to ClientMetadata(
                jwks = ClientMetadata.Jwks(listOf(JsonObject(requester.getPublicKey().exportJWKObject() + ("kid" to JsonPrimitive("requester"))))),
                redirectUris = listOf(responseUri),
            )),
            registrationCertificates = RegistrationCertificateTrust(InMemoryTrustStore(listOf(registrar.root)),
                subjects = mapOf("verifier" to "registered-party"), checkStatus = statusChecker),
        )
    }

    private suspend fun fixture(): BatchTestFixture = batchTestFixture(true).also {
        it.store.addCredential(StoredCredential("resident", CredentialParser.detectAndParse(batchTestCredential(it.keys.first())).second))
    }

    private suspend fun awaitExpiry(deadline: Instant) {
        val remaining = deadline - Clock.System.now()
        if (remaining.isPositive()) delay(remaining.inWholeMilliseconds + 1)
    }

    @Test
    fun combinedPresentationPreservesALateHttpOutcome(): Unit = runBlocking {
        assertDirectPostDeadline(combined = true)
    }

    @Test
    fun separateSubmissionPreservesALateHttpOutcome(): Unit = runBlocking {
        assertDirectPostDeadline(combined = false)
    }

    private suspend fun assertDirectPostDeadline(combined: Boolean) {
        val fixture = fixture()
        val history = RecordingHistory()
        val sends = AtomicInteger()
        var deadline = Clock.System.now()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/response") { exchange ->
            exchange.requestBody.use { assertTrue(it.readBytes().decodeToString().contains("vp_token=")) }
            sends.incrementAndGet()
            val remaining = deadline - Clock.System.now()
            if (remaining.isPositive()) Thread.sleep(remaining.inWholeMilliseconds + 25)
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("{}".encodeToByteArray()) }
        }
        val wasExplicit = PrivateNetworkGuardSettings.allowLoopbackExplicit
        val previous = PrivateNetworkGuardSettings.allowLoopback
        PrivateNetworkGuardSettings.allowLoopback = true
        server.start()
        try {
            for (expireBeforeSend in listOf(false, true)) {
                deadline = Instant.fromEpochSeconds((Clock.System.now() + 4.seconds).epochSeconds)
                val (signed, trust) = request(false, deadline,
                    responseUri = "http://127.0.0.1:${server.address.port}/response", directPost = true)
                val resolved = AuthorizationRequestResolver.resolveInlineRequestObject(signed, trust)
                if (expireBeforeSend) awaitExpiry(deadline)
                suspend fun submit() = if (combined) {
                    WalletPresentFunctionality2.walletPresentHandling(
                        holderKey = fixture.keys.first().requireCrypto2Key(), holderDid = null,
                        presentationRequestUrl = Url("openid4vp://request"),
                        selectCredentialsForQuery = { requested -> selectFromStores(fixture.wallet, requested) },
                        holderPoliciesToRun = null, runPolicies = null, transactionDataTypeRegistry = registry,
                        resolvedAuthorizationRequest = resolved, clientIdTrustConfiguration = trust,
                        scaAuthorizer = null, credentialHolderKeyResolver = null,
                    ).getOrThrow()
                } else {
                    val vp = """{"identity":["${batchTestCredential(fixture.keys.first())}"]}"""
                    WalletPresentationHandler.sendAuthorizationResponse(fixture.wallet.copy(history = history),
                        SendAuthorizationResponseRequest(Url("openid4vp://request"), vp),
                        transactionDataTypeRegistry = registry, resolveAuthorizationRequest = { resolved })
                }
                if (expireBeforeSend) assertFailsWith<IllegalArgumentException> { submit() }
                else assertEquals(true, submit().transmissionSuccess)
                assertEquals(1, sends.get())
                if (!combined) assertEquals(HistoryOutcome.Completed, history.events.values.single().facts.outcome)
            }
        } finally {
            server.stop(0)
            if (wasExplicit) PrivateNetworkGuardSettings.allowLoopback = previous
            else PrivateNetworkGuardSettings.clearAllowLoopbackChoice()
        }
    }

    @Test
    fun partialPermissionCannotDeliverTheAddressInASignedJwtVc(): Unit = runBlocking {
        val fixture = fixture()
        val issuer = JWKKey.generate(KeyType.Ed25519)
        val credential = issuer.signJws(buildJsonObject {
            put("iss", "https://issuer.example")
            putJsonObject("vc") {
                put("@context", JsonArray(listOf(JsonPrimitive("https://www.w3.org/2018/credentials/v1"))))
                put("type", JsonArray(listOf(JsonPrimitive("VerifiableCredential"), JsonPrimitive("Identity"))))
                putJsonObject("credentialSubject") { put("age_over_18", true); put("address", "Private address") }
            }
        }.toString().encodeToByteArray(), mapOf("typ" to JsonPrimitive("JWT")))
        fixture.store.addCredential(StoredCredential("whole-jwt", CredentialParser.detectAndParse(credential).second))
        val limited = DcqlQuery(listOf(CredentialQuery("identity", CredentialFormat.JWT_VC_JSON,
            meta = JwtVcJsonMeta(listOf(listOf("Identity"))),
            claims = listOf(ClaimsQuery(pathStrings = listOf("credentialSubject", "age_over_18"))))))
        val (signed, trust) = request(false, Clock.System.now() + 60.seconds, requested = limited)
        assertFailsWith<IllegalArgumentException> {
            WalletPresentationHandler.previewPresentation(fixture.wallet, PreviewPresentationRequest(Url("openid4vp://request")),
                executionKey = { fixture.keys.first() }, onEvent = {}, transactionDataTypeRegistry = registry,
                resolveAuthorizationRequest = { AuthorizationRequestResolver.resolveInlineRequestObject(signed, trust) })
        }
    }

    @Test
    fun heldUrlAndDcApiPreviewsRejectRefreshedRevokedStatus(): Unit = runBlocking {
        for (cacheControl in listOf(null, "max-age=3600", "no-store", "no-cache, max-age=3600", "max-age=0")) for (dcApi in listOf(false, true)) {
            val fixture = fixture()
            val registrar = registrationFixture()
            val reusable = cacheControl == "max-age=3600"
            var statusDeadline: Instant? = null
            suspend fun statusToken(value: Byte, expiresAt: Instant) = CompactJws.sign(buildJsonObject {
                put("sub", "https://registrar.example/status")
                put("iat", Clock.System.now().epochSeconds - 60)
                put("exp", expiresAt.epochSeconds)
                put("ttl", if (reusable) 3600 else 4)
                put("status_list", buildJsonObject { put("bits", 1); put("lst", TokenStatusListCodec.encode(byteArrayOf(value))) })
            }.toString().encodeToByteArray(), registrar.key, JwsAlgorithm.ES256,
                buildJsonObject { put("typ", "statuslist+jwt") })
            var body: String? = null
            var requests = 0
            val http = HttpClient(MockEngine {
                requests++
                if (body == null) {
                    statusDeadline = Instant.fromEpochSeconds((Clock.System.now() +
                        (if (cacheControl == null) 4.seconds else 3600.seconds)).epochSeconds)
                    body = statusToken(0, requireNotNull(statusDeadline))
                }
                respond(requireNotNull(body), headers = headers {
                    append(HttpHeaders.ContentType, "application/statuslist+jwt")
                    cacheControl?.let { append(HttpHeaders.CacheControl, it) }
                })
            })
            mockkConstructor(WebDataFetcher::class)
            every { anyConstructed<WebDataFetcher>().httpClient } returns http
            try {
                val (signed, trust) = request(dcApi, Clock.System.now() + 60.seconds,
                    registrarFixture = registrar, hasStatus = true)
                suspend fun assertSubmission(submit: suspend () -> Unit) {
                    if (reusable) {
                        submit()
                        assertEquals(1, requests)
                    } else {
                        assertFailsWith<IllegalArgumentException> { submit() }
                        assertTrue(requests >= 2)
                    }
                }
                val choices = listOf(PresentationCredentialSelection("identity", "resident"))
                if (dcApi) {
                    val preview = WalletPresentationHandler.previewDcApiPresentation(fixture.wallet,
                        PreviewDcApiPresentationRequest("openid4vp-v1-signed", buildJsonObject { put("request", signed) }, origin),
                        transactionDataTypeRegistry = registry, clientIdTrustConfiguration = trust)
                    if (cacheControl == null) awaitExpiry(requireNotNull(statusDeadline))
                    body = statusToken(1, Clock.System.now() + 60.seconds)
                    assertSubmission {
                        WalletPresentationHandler.submitDcApiPresentation(fixture.wallet,
                            SubmitDcApiPresentationRequest(preview.requestId, choices), transactionDataTypeRegistry = registry)
                    }
                } else {
                    val preview = assertIs<PreviewPresentationResult.Ready>(WalletPresentationHandler.previewPresentation(
                        fixture.wallet, PreviewPresentationRequest(Url("openid4vp://request")),
                        executionKey = { fixture.keys.first() }, onEvent = {}, transactionDataTypeRegistry = registry,
                        resolveAuthorizationRequest = { AuthorizationRequestResolver.resolveInlineRequestObject(signed, trust) },
                    ))
                    if (cacheControl == null) awaitExpiry(requireNotNull(statusDeadline))
                    body = statusToken(1, Clock.System.now() + 60.seconds)
                    assertSubmission {
                        WalletPresentationHandler.submitPresentation(fixture.wallet,
                            SubmitPresentationRequest(preview.handle, choices), transactionDataTypeRegistry = registry)
                    }
                }
            } finally {
                unmockkConstructor(WebDataFetcher::class)
                http.close()
            }
        }
    }

    @Test
    fun heldUrlPreviewCannotSubmitAfterRegistrationExpires(): Unit = runBlocking {
        val fixture = fixture()
        val deadline = Instant.fromEpochSeconds((Clock.System.now() + 4.seconds).epochSeconds)
        val (signed, trust) = request(false, deadline)
        suspend fun preview() = assertIs<PreviewPresentationResult.Ready>(WalletPresentationHandler.previewPresentation(
            fixture.wallet, PreviewPresentationRequest(Url("openid4vp://request")),
            executionKey = { fixture.keys.first() }, onEvent = {}, transactionDataTypeRegistry = registry,
            resolveAuthorizationRequest = { AuthorizationRequestResolver.resolveInlineRequestObject(signed, trust) },
        ))
        val choices = listOf(PresentationCredentialSelection("identity", "resident"))
        val immediate = WalletPresentationHandler.submitPresentation(fixture.wallet,
            SubmitPresentationRequest(preview().handle, choices), transactionDataTypeRegistry = registry)
        assertContains(assertNotNull(immediate.getUrl), "vp_token=")
        val held = preview()
        awaitExpiry(deadline)
        assertFailsWith<IllegalArgumentException> {
            WalletPresentationHandler.submitPresentation(fixture.wallet,
                SubmitPresentationRequest(held.handle, choices), transactionDataTypeRegistry = registry)
        }
        assertFailsWith<IllegalArgumentException> { preview() }
    }

    @Test
    fun heldDcApiPreviewAndRetriesCannotSubmitAfterRegistrationExpires(): Unit = runBlocking {
        val history = RecordingHistory()
        val wallet = fixture().wallet.copy(history = history)
        val deadline = Instant.fromEpochSeconds((Clock.System.now() + 4.seconds).epochSeconds)
        val (signed, trust) = request(true, deadline)
        suspend fun preview() = WalletPresentationHandler.previewDcApiPresentation(wallet,
            PreviewDcApiPresentationRequest("openid4vp-v1-signed", buildJsonObject { put("request", signed) }, origin),
            transactionDataTypeRegistry = registry, clientIdTrustConfiguration = trust)
        val choices = listOf(PresentationCredentialSelection("identity", "resident"))
        val immediate = WalletPresentationHandler.submitDcApiPresentation(wallet,
            SubmitDcApiPresentationRequest(preview().requestId, choices), transactionDataTypeRegistry = registry)
        assertNotNull(immediate.data["vp_token"])
        val held = preview()
        awaitExpiry(deadline)
        repeat(2) {
            assertFailsWith<IllegalArgumentException> {
                WalletPresentationHandler.submitDcApiPresentation(wallet,
                    SubmitDcApiPresentationRequest(held.requestId, choices), transactionDataTypeRegistry = registry)
            }
        }
        assertEquals(listOf(HistoryOutcome.Prepared, HistoryOutcome.Pending), history.events.values.map { it.facts.outcome })
        assertFailsWith<IllegalArgumentException> { preview() }
    }
}
