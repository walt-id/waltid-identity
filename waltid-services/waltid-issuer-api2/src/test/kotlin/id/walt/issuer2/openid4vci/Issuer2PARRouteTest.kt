package id.walt.issuer2.openid4vci

import id.walt.issuer2.service.openid4vci.decodeExternalLoginAuthorizationParameters
import id.walt.commons.auth.ExternalIdTokenValidator
import id.walt.issuer2.web.plugins.isExternalAuthorizationDenial
import io.ktor.http.HttpMethod
import io.ktor.server.auth.OAuthServerSettings
import io.ktor.server.auth.oauth
import id.walt.issuer2.repository.openid4vci.AuthorizationErrorLoginStore
import id.walt.commons.testing.LocalOAuthIdentityProvider
import id.walt.commons.persistence.InMemoryPersistence
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.persistence.PersistenceNode
import id.walt.crypto.keys.KeyManager
import id.walt.crypto2.jose.Jwk
import id.walt.crypto2.keys.toPublicJwk
import id.walt.issuer2.application.openid4vci.OpenId4VciModule
import id.walt.issuer2.config.Issuer2MetadataConfig
import id.walt.issuer2.config.Issuer2ProfilesConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.controller.OpenId4VciController
import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.domain.IssuanceRequest
import id.walt.issuer2.domain.IssuanceSessionStatus
import id.walt.issuer2.notifications.IssuanceNotificationService
import id.walt.issuer2.notifications.IssuanceSessionEvent
import id.walt.issuer2.repository.IssuanceSessionRepository
import id.walt.issuer2.repository.openid4vci.createReplayRedisClient
import id.walt.issuer2.repository.openid4vci.redisProofReplayRepository
import id.walt.issuer2.service.CredentialOfferService
import id.walt.issuer2.service.CredentialProfileService
import id.walt.issuer2.service.IssuanceSessionService
import id.walt.issuer2.service.openid4vci.IssuerTypeMetadataCatalogue
import id.walt.issuer2.service.openid4vci.MetadataService
import id.walt.issuer2.service.openid4vci.OpenId4VciProtocolService
import id.walt.issuer2.testsupport.createIssuer2ClientAttestationTestMaterial
import id.walt.issuer2.testsupport.generateIssuer2WalletInstanceKey
import id.walt.issuer2.web.plugins.configureMonitoring
import id.walt.ktornotifications.core.KtorSessionUpdate
import id.walt.openid4vci.clientauth.attestation.ClientAttestationHeaders
import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.dpop.DPoPConstants
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.InMemoryAuthorizationCodeRepository
import id.walt.openid4vci.repository.par.DefaultPARRecord
import id.walt.openid4vci.repository.par.DuplicatePARRecordException
import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.repository.par.PARRecord
import id.walt.openid4vci.repository.par.PARRepository
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRecord
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRepository
import id.walt.openid4vci.repository.refresh.InMemoryRefreshTokenRepository
import id.walt.openid4vci.repository.replay.InMemoryProofReplayRepository
import id.walt.openid4vci.repository.replay.ProofReplayRepository
import id.walt.openid4vci.responses.par.PushedAuthorizationResponse
import id.waltid.openid4vci.wallet.dpop.DPoPProofBuilder
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.bearer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation as ServerContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.containers.GenericContainer
import redis.clients.jedis.JedisPooled
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Issuer2PARRouteTest {
    private val catalogues = mutableListOf<IssuerTypeMetadataCatalogue>()

    @AfterEach
    fun closeCatalogues() {
        catalogues.forEach { it.close() }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = false
    }

    @Test
    fun `par route returns no-store response and request uri payload`() = testParApplication { client ->
        val requestId = "par-success-request"
        val (response, event) = client.postParAndCaptureEvent(
            requestId = requestId,
        ) {
            setBody(validParForm())
        }

        assertEquals(HttpStatusCode.Created, response.status)
        assertEquals(requestId, response.headers[HttpHeaders.XRequestId])
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        assertEquals("no-cache", response.headers[HttpHeaders.Pragma])

        val payload = response.body<JsonObject>()
        val requestUri = assertNotNull(payload["request_uri"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, requestUri.startsWith("urn:ietf:params:oauth:request_uri:"))
        assertEquals("90", payload["expires_in"]?.jsonPrimitive?.content)

        assertEquals(IssuanceSessionEvent.PUSHED_AUTHORIZATION_REQUEST_SUCCEEDED.value, event.event)
        assertEquals(requestId, event.target)
        assertEquals(true, event.session.isEmpty())
        assertNull(event.error)
        assertNull(event.errorDescription)
    }

    @Test
    fun `authorize without required PAR ignores the supplied callback and state`() =
        testParApplication(serviceConfig = requiredParConfig()) { client ->
            val response = client.get("/openid4vci/authorize") {
                parameter("client_id", "test-client")
                parameter("response_type", "code")
                parameter("redirect_uri", "https://wallet.example/callback")
                parameter("state", "untrusted-state")
                parameter("scope", "openid")
            }

            response.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
        }

    @Test
    fun `authorize without PAR authenticates before sending the direct error and original state`() {
        val callback = "https://wallet.example/callback"
        val config = requiredParConfig().copy(registeredParErrorCallbacks = mapOf("test-client" to callback))
        val sessions = TestIssuanceSessionRepository()
        testParApplication(serviceConfig = config, issuanceSessionRepository = sessions) { client ->
            suspend fun authorize(
                clientId: String = "test-client",
                uri: String = callback,
                extra: HttpRequestBuilder.() -> Unit = {},
            ) = client.get("/openid4vci/authorize") {
                parameter("client_id", clientId)
                parameter("response_type", "code")
                parameter("redirect_uri", uri)
                parameter("state", "untrusted-state")
                extra()
            }

            val upstream = client.beginErrorLogin(authorize())
            val response = client.finishErrorLogin(upstream)
            response.assertRegisteredAuthorizationError(OAuthErrorCodes.INVALID_REQUEST, callback, "untrusted-state")
            client.finishErrorLogin(upstream).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            authorize { parameter("state", "duplicate") }.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            authorize(clientId = "unknown-client").assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            authorize(uri = "$callback/other").assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            authorize(uri = "https://wallet.example:443/callback").assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            authorize { parameter("client_id", "test-client") }.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            authorize { parameter("redirect_uri", callback) }.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            authorize { parameter("request_uri", "") }.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            authorize { parameter("request", "unverified") }.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            assertTrue(sessions.list().isEmpty())
        }
    }

    @Test
    fun `authorize with another client's request URI returns a local error and leaves PAR pending`() {
        val repository = InMemoryPARRepository()
        testParApplication(serviceConfig = requiredParConfig(), parRepository = repository) { client ->
            val requestUri = client.pushRequestUri()

            val response = client.get("/openid4vci/authorize") {
                parameter("client_id", "different-client")
                parameter("request_uri", requestUri)
                parameter("redirect_uri", "https://different-wallet.example/callback")
                parameter("state", "different-state")
            }

            response.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            val requestId = assertNotNull(PushedAuthorizationResponse.extractRequestId(requestUri))
            val pending = assertNotNull(repository.get(requestId, Clock.System.now()))
            assertEquals("test-client", pending.clientId)
            assertEquals("state123", pending.authorizationRequest.state)
        }
    }

    @Test
    fun `wrong-client PAR rejection can use only the independently registered callback`() {
        val originalCallback = "https://wallet.example/callback"
        val otherCallback = "https://other-wallet.example/callback"
        val config = requiredParConfig().copy(registeredParErrorCallbacks = mapOf(
            "test-client" to originalCallback,
            "different-client" to otherCallback,
        ))
        val repository = InMemoryPARRepository()
        testParApplication(serviceConfig = config, parRepository = repository) { client ->
            val requestUri = client.pushRequestUri()
            suspend fun authorize(callback: String) = client.get("/openid4vci/authorize") {
                parameter("client_id", "different-client")
                parameter("request_uri", requestUri)
                parameter("redirect_uri", callback)
                parameter("state", "browser-state")
            }

            authorize(originalCallback).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            val denied = client.beginErrorLogin(authorize(otherCallback))
            client.finishErrorLogin(denied, deny = true).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            client.finishErrorLogin(denied).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            client.finishErrorLogin(client.beginErrorLogin(authorize(otherCallback)))
                .assertRegisteredAuthorizationError(OAuthErrorCodes.INVALID_REQUEST, otherCallback)
            val id = assertNotNull(PushedAuthorizationResponse.extractRequestId(requestUri))
            val pending = assertNotNull(repository.get(id, Clock.System.now()))
            assertEquals("test-client", pending.clientId)
            assertEquals("state123", pending.authorizationRequest.state)
        }
    }

    @Test
    fun `authorize with an expired request URI returns a local error during login retention`() {
        val repository = InMemoryPARRepository(loginLifetime = 90.seconds)
        testParApplication(serviceConfig = requiredParConfig(), parRepository = repository) { client ->
            val requestUri = client.pushRequestUri()
            val requestId = assertNotNull(PushedAuthorizationResponse.extractRequestId(requestUri))
            val now = Clock.System.now()
            val record = assertIs<DefaultPARRecord>(repository.consume(requestId, now))
            repository.save(record.copy(createdAt = now - 2.seconds, expiresAt = now - 1.seconds))

            val response = client.get("/openid4vci/authorize") {
                parameter("client_id", "test-client")
                parameter("request_uri", requestUri)
            }

            response.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST_URI)
            assertNotNull(repository.consume(requestId, Clock.System.now()), "Pending login can still claim the record")
        }
    }

    @Test
    fun `authorize with a consumed request URI returns a local error`() {
        val repository = InMemoryPARRepository()
        testParApplication(serviceConfig = requiredParConfig(), parRepository = repository) { client ->
            val requestUri = client.pushRequestUri()
            val requestId = assertNotNull(PushedAuthorizationResponse.extractRequestId(requestUri))
            assertNotNull(repository.consume(requestId, Clock.System.now()))

            val response = client.get("/openid4vci/authorize") {
                parameter("client_id", "test-client")
                parameter("request_uri", requestUri)
            }

            response.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST_URI)
        }
    }

    @Test
    fun `expired and consumed PAR references remain unusable with a registered callback`() {
        val callback = "https://wallet.example/callback"
        val config = requiredParConfig().copy(registeredParErrorCallbacks = mapOf("test-client" to callback))
        val repository = InMemoryPARRepository(loginLifetime = 90.seconds)
        testParApplication(serviceConfig = config, parRepository = repository) { client ->
            suspend fun authorize(uri: String, redirect: String = callback) = client.get("/openid4vci/authorize") {
                parameter("client_id", "test-client")
                parameter("request_uri", uri)
                parameter("redirect_uri", redirect)
                parameter("state", "browser-state")
            }

            val expired = client.pushRequestUri()
            val expiredId = assertNotNull(PushedAuthorizationResponse.extractRequestId(expired))
            val now = Clock.System.now()
            val record = assertIs<DefaultPARRecord>(repository.consume(expiredId, now))
            repository.save(record.copy(createdAt = now - 2.seconds, expiresAt = now - 1.seconds))
            client.finishErrorLogin(client.beginErrorLogin(authorize(expired))).assertRegisteredAuthorizationError(OAuthErrorCodes.INVALID_REQUEST_URI, callback)
            assertNull(repository.get(expiredId, Clock.System.now()))
            assertNotNull(repository.consume(expiredId, Clock.System.now()), "Pending login can still claim the record")

            val consumed = client.pushRequestUri()
            val consumedId = assertNotNull(PushedAuthorizationResponse.extractRequestId(consumed))
            assertNotNull(repository.consume(consumedId, Clock.System.now()))
            client.finishErrorLogin(client.beginErrorLogin(authorize(consumed))).assertRegisteredAuthorizationError(OAuthErrorCodes.INVALID_REQUEST_URI, callback)
            authorize(consumed, "https://wallet.example/unregistered").assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST_URI)
            assertNull(repository.consume(consumedId, Clock.System.now()))
        }
    }

    @Test
    fun `par verifies all proof headers against the configured issuer URL`() {
        val repository = InMemoryPARRepository()
        testParApplication(
            serviceConfig = Issuer2ServiceConfig(baseUrl = "https://issuer.example", requireDpop = true),
            parRepository = repository,
        ) { client ->
            val key = generateIssuer2WalletInstanceKey()
            val publicKey = assertNotNull(key.capabilities.publicKeyExporter).exportPublicKey().toPublicJwk(key.spec)
            val proof = DPoPProofBuilder().buildProof(key, "POST", "https://issuer.example/openid4vci/par")

            val duplicate = client.post("/openid4vci/par") {
                header(DPoPConstants.HEADER_NAME, proof)
                header(DPoPConstants.HEADER_NAME, proof)
                setBody(validParForm())
            }
            assertEquals(HttpStatusCode.BadRequest, duplicate.status)
            assertEquals("invalid_request", duplicate.body<JsonObject>()["error"]?.jsonPrimitive?.content)

            val accepted = client.post("/openid4vci/par") {
                header(DPoPConstants.HEADER_NAME, proof)
                setBody(validParForm())
            }
            assertEquals(HttpStatusCode.Created, accepted.status)
            val requestUri = assertNotNull(accepted.body<JsonObject>()["request_uri"]).jsonPrimitive.content
            val requestId = assertNotNull(PushedAuthorizationResponse.extractRequestId(requestUri))
            val restored = assertNotNull(repository.consume(requestId, Clock.System.now()))
            assertEquals(DPoPBinding.Bound(Jwk.sha256Thumbprint(publicKey)), restored.authorizationRequest.dpopBinding)

            val tokenWithoutProof = client.post("/openid4vci/token") {
                setBody(FormDataContent(Parameters.build {
                    append("grant_type", "authorization_code")
                    append("client_id", "test-client")
                    append("code", "test-code")
                    append("redirect_uri", "https://wallet.example/callback")
                }))
            }
            assertEquals(HttpStatusCode.BadRequest, tokenWithoutProof.status)
            val failure = tokenWithoutProof.body<JsonObject>()
            assertEquals("invalid_dpop_proof", failure["error"]?.jsonPrimitive?.content)
            assertNull(failure["access_token"])
            assertNull(failure["refresh_token"])
        }
    }

    @Tag("redis")
    @Test
    fun `par returns 503 when the replay pool is exhausted and recovers when a connection is released`() = testApplication {
        GenericContainer("redis:7-alpine").withExposedPorts(6379).use { redis ->
            redis.start()
            val config = PersistenceConfiguration(type = "redis", nodes = listOf(PersistenceNode(redis.host, redis.firstMappedPort)))
            (createReplayRedisClient(config) as JedisPooled).use { jedis ->
                val baseUrl = "https://issuer.example"
                val issuer = "$baseUrl/openid4vci"
                val client = createParTestClient(
                    serviceConfig = Issuer2ServiceConfig(baseUrl = baseUrl, requireDpop = true),
                    proofReplayRepository = redisProofReplayRepository(jedis, issuer),
                )
                val key = generateIssuer2WalletInstanceKey()
                suspend fun submit() = client.post("/openid4vci/par") {
                    header(DPoPConstants.HEADER_NAME, DPoPProofBuilder().buildProof(key, "POST", "$issuer/par"))
                    setBody(validParForm())
                }

                assertEquals(HttpStatusCode.Created, submit().status)
                val pool = jedis.pool
                pool.maxTotal = 1
                pool.resource.use {
                    val response = withContext(Dispatchers.IO) { withTimeout(10.seconds) { submit() } }
                    assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
                    assertEquals("temporarily_unavailable", response.body<JsonObject>()["error"]?.jsonPrimitive?.content)
                }
                assertEquals(HttpStatusCode.Created, submit().status)
            }
        }
    }

    @Test
    fun `par requires an explicit redirect uri`() = testParApplication { client ->
        val response = client.post("/openid4vci/par") {
            setBody(validParForm(redirectUri = null))
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val payload = response.body<JsonObject>()
        assertEquals("invalid_request", payload["error"]?.jsonPrimitive?.content)
        val description = assertNotNull(payload["error_description"]?.jsonPrimitive?.content)
        assertTrue(description.contains("redirect_uri"), description)
        assertNull(payload["request_uri"])
    }

    @Test
    fun `par validation failure publishes an uncorrelated failure`() = testParApplication { client ->
        val requestId = "par-validation-failure"
        val (response, event) = client.postParAndCaptureEvent(
            requestId = requestId,
        ) {
            setBody(FormDataContent(Parameters.build { append("client_id", "test-client") }))
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        val payload = response.body<JsonObject>()
        assertEquals("invalid_request", payload["error"]?.jsonPrimitive?.content)
        assertEquals("Missing response_type", payload["error_description"]?.jsonPrimitive?.content)
        assertEquals(IssuanceSessionEvent.PUSHED_AUTHORIZATION_REQUEST_FAILED.value, event.event)
        assertEquals("invalid_request", event.error)
        assertEquals("Missing response_type", event.errorDescription)
        assertEquals(true, event.session.isEmpty())
    }

    @Test
    fun `par body decoding failure uses the normal failure path`() = testParApplication { client ->
        val requestId = "par-body-decoding-failure"
        val (response, event) = client.postParAndCaptureEvent(
            requestId = requestId,
        ) {
            contentType(ContentType.Text.Plain)
            setBody("client_id=test-client")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        val payload = response.body<JsonObject>()
        assertEquals("invalid_request", payload["error"]?.jsonPrimitive?.content)
        assertEquals("Missing client_id", payload["error_description"]?.jsonPrimitive?.content)
        assertEquals(IssuanceSessionEvent.PUSHED_AUTHORIZATION_REQUEST_FAILED.value, event.event)
        assertEquals(requestId, event.target)
        assertEquals("invalid_request", event.error)
        assertEquals("Missing client_id", event.errorDescription)
        assertEquals(true, event.session.isEmpty())
    }

    @Test
    fun `par success publishes the validated issuance session`() {
        val session = authorizedSession("authorized-session")
        testParApplication(
            issuanceSessionRepository = TestIssuanceSessionRepository(session),
        ) { client ->
            val requestId = "par-correlated-success"
            val (response, event) = client.postParAndCaptureEvent(
                requestId = requestId,
            ) {
                setBody(validParForm(issuerState = session.sessionId))
            }

            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals(IssuanceSessionEvent.PUSHED_AUTHORIZATION_REQUEST_SUCCEEDED.value, event.event)
            assertEquals(session.sessionId, event.target)
            assertEquals(session.sessionId, event.session["sessionId"]?.jsonPrimitive?.content)
            assertNull(event.error)
            assertNull(event.errorDescription)
        }
    }

    @Test
    fun `par accepts a successful open authorization session`() {
        val session = authorizedSession("successful-open-session").copy(
            status = IssuanceSessionStatus.SUCCESSFUL,
        )
        testParApplication(
            issuanceSessionRepository = TestIssuanceSessionRepository(session),
        ) { client ->
            val requestId = "par-successful-open-session"
            val (response, event) = client.postParAndCaptureEvent(
                requestId = requestId,
            ) {
                setBody(validParForm(issuerState = session.sessionId))
            }

            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals(IssuanceSessionEvent.PUSHED_AUTHORIZATION_REQUEST_SUCCEEDED.value, event.event)
            assertEquals(session.sessionId, event.target)
            assertEquals(session.sessionId, event.session["sessionId"]?.jsonPrimitive?.content)
            assertNull(event.error)
            assertNull(event.errorDescription)
        }
    }

    @Test
    fun `par rejects unknown issuer state without session correlation`() = testParApplication { client ->
        val requestId = "par-invalid-issuer-state"
        val (response, event) = client.postParAndCaptureEvent(
            requestId = requestId,
        ) {
            setBody(validParForm(issuerState = "injected-state"))
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        val payload = response.body<JsonObject>()
        assertEquals("invalid_request", payload["error"]?.jsonPrimitive?.content)
        assertEquals("issuer_state is invalid", payload["error_description"]?.jsonPrimitive?.content)
        assertEquals(requestId, event.target)
        assertEquals("invalid_request", event.error)
        assertEquals("issuer_state is invalid", event.errorDescription)
        assertEquals(true, event.session.isEmpty())
    }

    @Test
    fun `par rejects sessions that cannot authorize issuance`() {
        val sessions = listOf(
            authorizedSession("pre-authorized").copy(authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED),
            authorizedSession("closed").copy(isClosed = true),
            authorizedSession("expired").copy(expiresAt = Instant.DISTANT_PAST),
        )

        testParApplication(
            issuanceSessionRepository = TestIssuanceSessionRepository(*sessions.toTypedArray()),
        ) { client ->
            sessions.forEach { session ->
                val requestId = "par-rejected-${session.sessionId}"
                val (response, event) = client.postParAndCaptureEvent(
                    requestId = requestId,
                ) {
                    setBody(validParForm(issuerState = session.sessionId))
                }

                assertEquals(HttpStatusCode.BadRequest, response.status, session.sessionId)
                val payload = response.body<JsonObject>()
                assertEquals("invalid_request", payload["error"]?.jsonPrimitive?.content, session.sessionId)
                assertEquals(
                    "issuer_state is invalid",
                    payload["error_description"]?.jsonPrimitive?.content,
                    session.sessionId,
                )
                assertEquals("invalid_request", event.error, session.sessionId)
                assertEquals("issuer_state is invalid", event.errorDescription, session.sessionId)
                assertEquals(requestId, event.target, session.sessionId)
                assertEquals(true, event.session.isEmpty(), session.sessionId)
            }
        }
    }

    @Test
    fun `par response failure publishes a correlated server error`() {
        val session = authorizedSession("par-response-failure-session")
        testParApplication(
            issuanceSessionRepository = TestIssuanceSessionRepository(session),
            parRepository = DuplicatePARRepository,
        ) { client ->
            val requestId = "par-response-failure"
            val (response, event) = client.postParAndCaptureEvent(requestId) {
                setBody(validParForm(issuerState = session.sessionId))
            }

            assertEquals(HttpStatusCode.InternalServerError, response.status)
            val payload = response.body<JsonObject>()
            assertEquals("server_error", payload["error"]?.jsonPrimitive?.content)
            assertEquals(
                "Unable to store pushed authorization request",
                payload["error_description"]?.jsonPrimitive?.content,
            )
            assertEquals(IssuanceSessionEvent.PUSHED_AUTHORIZATION_REQUEST_FAILED.value, event.event)
            assertEquals(session.sessionId, event.target)
            assertEquals(session.sessionId, event.session["sessionId"]?.jsonPrimitive?.content)
            assertEquals("server_error", event.error)
            assertEquals("Unable to store pushed authorization request", event.errorDescription)
        }
    }

    @Test
    fun `unexpected par failure publishes a correlated server error`() {
        val session = authorizedSession("par-unexpected-failure-session")
        testParApplication(
            issuanceSessionRepository = TestIssuanceSessionRepository(session),
            parRepository = FailingPARRepository,
        ) { client ->
            val requestId = "par-unexpected-failure"
            val (response, event) = client.postParAndCaptureEvent(requestId) {
                setBody(validParForm(issuerState = session.sessionId))
            }

            assertEquals(HttpStatusCode.InternalServerError, response.status)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            val payload = response.body<JsonObject>()
            assertEquals("server_error", payload["error"]?.jsonPrimitive?.content)
            assertEquals("PAR processing failed", payload["error_description"]?.jsonPrimitive?.content)
            assertEquals(IssuanceSessionEvent.PUSHED_AUTHORIZATION_REQUEST_FAILED.value, event.event)
            assertEquals(session.sessionId, event.target)
            assertEquals(session.sessionId, event.session["sessionId"]?.jsonPrimitive?.content)
            assertEquals("server_error", event.error)
            assertEquals("PAR processing failed", event.errorDescription)
        }
    }

    @Test
    fun `nonce route returns a signed no-store nonce`() = testApplication {
        val serviceConfig = Issuer2ServiceConfig(baseUrl = "http://localhost")
        application {
            configureMonitoring()
            install(ServerContentNegotiation) {
                json(json)
            }
            install(Authentication) {
                bearer("auth-oauth") {}
            }
            routing {
                testController(serviceConfig).register(this)
            }
        }
        val client = createClient {
            install(ClientContentNegotiation) {
                json(json)
            }
        }
        val events = id.walt.ktornotifications.SseNotifier.getSseFlow(
            IssuanceNotificationService.ISSUER_EVENT_STREAM_TARGET,
        )

        val response = client.post("/openid4vci/nonce")

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(listOf("no-store"), response.headers.getAll(HttpHeaders.CacheControl))
        assertEquals(null, response.headers[HttpHeaders.Pragma])
        val requestId = assertNotNull(response.headers[HttpHeaders.XRequestId])
        val payload = response.body<JsonObject>()
        val nonce = assertNotNull(payload["c_nonce"]?.jsonPrimitive?.contentOrNull)
        assertTrue(KeyManager.resolveSerializedKey(serviceConfig.ciTokenKey).getPublicKey().verifyJws(nonce).isSuccess)
        val event = events.replayCache.single { it.requestId == requestId }
        assertEquals(IssuanceSessionEvent.NONCE_REQUEST_SUCCEEDED.value, event.event)
        assertEquals(requestId, event.target)
        assertEquals(true, event.session.isEmpty())
        assertNull(event.error)
        assertNull(event.errorDescription)
    }

    @Test
    fun `token route returns no-store headers on errors`() = testApplication {
        application {
            configureMonitoring()
            install(ServerContentNegotiation) {
                json(json)
            }
            install(Authentication) {
                bearer("auth-oauth") {}
            }
            routing {
                testController().register(this)
            }
        }
        val client = createClient {
            install(ClientContentNegotiation) {
                json(json)
            }
        }

        val response = client.post("/openid4vci/token") {
            setBody(
                FormDataContent(
                    Parameters.build {
                        append("grant_type", "unsupported")
                    }
                )
            )
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        assertEquals("no-cache", response.headers[HttpHeaders.Pragma])
    }

    @Test
    fun `par route accepts client attestation headers`() = testApplication {
        val clientAttestation = createIssuer2ClientAttestationTestMaterial()
        val client = createParTestClient(
            serviceConfig = Issuer2ServiceConfig(
                baseUrl = "http://localhost",
                clientAuthenticationConfig = clientAttestation.clientAuthenticationConfig,
            ),
        )
        val attestationHeaders = clientAttestation.attestationAssembler.buildAttestationHeaders(
            instanceKey = generateIssuer2WalletInstanceKey("par-wallet-instance"),
            clientId = EUDI_WALLET_CLIENT_ID,
            audience = "http://localhost/openid4vci",
        )
        val requestId = "par-client-attestation"
        val (response, event) = client.postParAndCaptureEvent(
            requestId = requestId,
        ) {
            header(ClientAttestationHeaders.CLIENT_ATTESTATION, attestationHeaders.attestationJwt)
            header(ClientAttestationHeaders.CLIENT_ATTESTATION_POP, attestationHeaders.popJwt)
            setBody(validParForm(clientId = EUDI_WALLET_CLIENT_ID))
        }

        assertEquals(HttpStatusCode.Created, response.status)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        assertEquals("no-cache", response.headers[HttpHeaders.Pragma])

        val payload = response.body<JsonObject>()
        val requestUri = assertNotNull(payload["request_uri"]?.jsonPrimitive?.contentOrNull)
        assertEquals(true, requestUri.startsWith("urn:ietf:params:oauth:request_uri:"))
        assertEquals("90", payload["expires_in"]?.jsonPrimitive?.content)
        assertEquals(IssuanceSessionEvent.PUSHED_AUTHORIZATION_REQUEST_SUCCEEDED.value, event.event)
        assertNull(event.error)
        assertNull(event.errorDescription)
    }

    @Test
    fun `par client authentication failure publishes an uncorrelated failure`() = testApplication {
        val clientAttestation = createIssuer2ClientAttestationTestMaterial()
        val client = createParTestClient(
            serviceConfig = Issuer2ServiceConfig(
                baseUrl = "http://localhost",
                clientAuthenticationConfig = clientAttestation.clientAuthenticationConfig,
            ),
        )
        val requestId = "par-client-authentication-failure"
        val (response, event) = client.postParAndCaptureEvent(requestId) {
            setBody(validParForm(clientId = EUDI_WALLET_CLIENT_ID))
        }

        assertEquals(HttpStatusCode.Unauthorized, response.status)
        val payload = response.body<JsonObject>()
        assertEquals("invalid_client", payload["error"]?.jsonPrimitive?.content)
        assertEquals(
            "Client authentication is required for this endpoint",
            payload["error_description"]?.jsonPrimitive?.content,
        )
        assertEquals(IssuanceSessionEvent.PUSHED_AUTHORIZATION_REQUEST_FAILED.value, event.event)
        assertEquals(requestId, event.target)
        assertEquals(true, event.session.isEmpty())
        assertEquals("invalid_client", event.error)
        assertEquals("Client authentication is required for this endpoint", event.errorDescription)
    }

    @Test
    fun `removing a registration during external login prevents the error redirect`() {
        val callback = "https://wallet.example/cb"
        val registrations = mutableMapOf("test-client" to callback)
        testParApplication(requiredParConfig().copy(registeredParErrorCallbacks = registrations)) { client ->
            val response = client.get("/openid4vci/authorize") {
                parameter("client_id", "test-client")
                parameter("redirect_uri", callback)
            }
            val upstream = client.beginErrorLogin(response)
            registrations.clear()
            client.finishErrorLogin(upstream).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            registrations["test-client"] = callback
            client.finishErrorLogin(upstream).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
        }
    }

    @Test
    fun `invalid identity tokens consume the error login without redirecting or issuing`() = testApplication {
        val sessions = TestIssuanceSessionRepository()
        val callback = "https://wallet.example/cb"
        val config = requiredParConfig().copy(registeredParErrorCallbacks = mapOf("test-client" to callback))
        LocalOAuthIdentityProvider().use { idp ->
            HttpClient().use { upstream ->
                val client = createParTestClient(config, sessions, login = idp, upstream = upstream)
                for (fault in LocalOAuthIdentityProvider.InvalidToken.entries) {
                    val challenge = client.beginErrorLogin(client.get("/openid4vci/authorize") {
                        parameter("client_id", "test-client")
                        parameter("redirect_uri", callback)
                    })
                    idp.invalidToken = fault
                    client.finishErrorLogin(challenge).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
                    idp.invalidToken = null
                    client.finishErrorLogin(challenge).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
                    assertTrue(sessions.list().isEmpty(), fault.name)
                }
            }
        }
    }

    @Test
    fun `a different issuer cannot consume a shared login reference or its state`() = testApplication {
        val records = InMemoryPersistence<String>("shared-errors", 300.seconds)
        val owner = AuthorizationErrorLoginStore(records)
        val other = AuthorizationErrorLoginStore(records)
        val callback = "https://wallet.example/cb"
        val config = requiredParConfig().copy(registeredParErrorCallbacks = mapOf("test-client" to callback))
        LocalOAuthIdentityProvider().use { idp ->
            HttpClient().use { upstream ->
                val client = createParTestClient(config, login = idp, upstream = upstream, errorLogins = owner)
                val response = client.get("/openid4vci/authorize") {
                    parameter("client_id", "test-client")
                    parameter("redirect_uri", callback)
                }
                val envelope = assertNotNull(response.headers[HttpHeaders.Location]).substringAfterLast("/")
                val reference = envelope.decodeExternalLoginAuthorizationParameters().values.single().single()
                val wrongIssuer = "https://other.example/openid4vci"
                kotlin.test.assertFailsWith<id.walt.errors.ClientRequestException> {
                    other.start(reference, wrongIssuer, "other-state", null)
                }
                val challenge = client.beginErrorLogin(response)
                assertNull(other.consume(assertNotNull(challenge.parameters["state"]), wrongIssuer))
                client.finishErrorLogin(challenge).assertRegisteredAuthorizationError(OAuthErrorCodes.INVALID_REQUEST, callback)
                client.finishErrorLogin(challenge).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
            }
        }
    }

    @Test
    fun `only the configured signing key and matching nonce are accepted`() {
        LocalOAuthIdentityProvider().use { idp ->
            val validator = assertNotNull(ExternalIdTokenValidator.create(idp.trust, "issuer"))
            val signed = idp.issueIdToken(nonce = "original")
            assertEquals("challenge-holder", validator.validate(signed, "original")?.subject)
            assertNull(validator.validate(signed, "different"))
            assertNull(validator.validate(idp.issueIdToken(), "original"))
            assertNull(validator.validate("malformed"))
            assertNull(ExternalIdTokenValidator.create(null, "issuer"))
            assertNull(ExternalIdTokenValidator.create(idp.trust.copy(jwks = "{}"), "issuer"))
        }
    }

    @Test
    fun `abandoned error login expires before callback and cannot start issuance`() = testApplication {
        val time = kotlin.time.TestTimeSource()
        val logins = AuthorizationErrorLoginStore(InMemoryPersistence("errors", 300.seconds, time))
        val sessions = TestIssuanceSessionRepository()
        val callback = "https://wallet.example/cb"
        val config = requiredParConfig().copy(registeredParErrorCallbacks = mapOf("test-client" to callback))
        LocalOAuthIdentityProvider().use { idp ->
            HttpClient().use { upstream ->
                val client = createParTestClient(config, sessions, login = idp, upstream = upstream, errorLogins = logins)
                val response = client.get("/openid4vci/authorize") {
                    parameter("client_id", "test-client")
                    parameter("redirect_uri", callback)
                }
                val challenge = client.beginErrorLogin(response)
                time += 301.seconds
                client.finishErrorLogin(challenge).assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
                assertTrue(sessions.list().isEmpty())
            }
        }
    }

    @Test
    fun `missing external login keeps registered error local`() = testApplication {
        val callback = "https://wallet.example/callback"
        val client = createParTestClient(
            requiredParConfig().copy(registeredParErrorCallbacks = mapOf("test-client" to callback)),
        )
        client.get("/openid4vci/authorize") {
            parameter("client_id", "test-client")
            parameter("redirect_uri", callback)
        }.assertLocalAuthorizationError(OAuthErrorCodes.INVALID_REQUEST)
    }

    private fun testParApplication(
        serviceConfig: Issuer2ServiceConfig = Issuer2ServiceConfig(baseUrl = "http://localhost"),
        issuanceSessionRepository: IssuanceSessionRepository = NoopIssuanceSessionRepository,
        parRepository: PARRepository = InMemoryPARRepository(),
        test: suspend ApplicationTestBuilder.(HttpClient) -> Unit,
    ) = testApplication {
        if (serviceConfig.registeredParErrorCallbacks.isEmpty()) {
            test(createParTestClient(serviceConfig, issuanceSessionRepository, parRepository))
        } else LocalOAuthIdentityProvider().use { idp ->
            HttpClient().use { upstream ->
                test(createParTestClient(
                    serviceConfig, issuanceSessionRepository, parRepository, login = idp, upstream = upstream,
                ))
            }
        }
    }

    private fun ApplicationTestBuilder.createParTestClient(
        serviceConfig: Issuer2ServiceConfig = Issuer2ServiceConfig(baseUrl = "http://localhost"),
        issuanceSessionRepository: IssuanceSessionRepository = NoopIssuanceSessionRepository,
        parRepository: PARRepository = InMemoryPARRepository(),
        proofReplayRepository: ProofReplayRepository = InMemoryProofReplayRepository(),
        login: LocalOAuthIdentityProvider? = null,
        upstream: HttpClient? = null,
        errorLogins: AuthorizationErrorLoginStore? = login?.let {
            AuthorizationErrorLoginStore(InMemoryPersistence("errors", 300.seconds))
        },
    ): HttpClient {
        application {
            configureMonitoring()
            install(ServerContentNegotiation) { json(json) }
            install(Authentication) {
                if (login == null) bearer("auth-oauth") {} else oauth("auth-oauth") {
                    skipWhen { isExternalAuthorizationDenial(it.request.queryParameters) }
                    client = requireNotNull(upstream)
                    providerLookup = {
                        OAuthServerSettings.OAuth2ServerSettings(
                            name = "test", authorizeUrl = "${login.baseUrl}/authorize", accessTokenUrl = "${login.baseUrl}/token",
                            clientId = "issuer", clientSecret = "test", requestMethod = HttpMethod.Post,
                        )
                    }
                    urlProvider = { "http://localhost/openid4vci/external/oauth/callback" }
                }
            }
            routing {
                testController(
                    serviceConfig = serviceConfig,
                    issuanceSessionRepository = issuanceSessionRepository,
                    parRepository = parRepository,
                    proofReplayRepository = proofReplayRepository,
                    errorLogins = errorLogins,
                    errorLoginValidator = ExternalIdTokenValidator.create(login?.trust, "issuer"),
                ).register(this)
            }
        }
        val client = createClient {
            followRedirects = false
            install(ClientContentNegotiation) { json(json) }
        }
        return client
    }

    private fun testController(
        serviceConfig: Issuer2ServiceConfig = Issuer2ServiceConfig(baseUrl = "http://localhost"),
        issuanceSessionRepository: IssuanceSessionRepository = NoopIssuanceSessionRepository,
        parRepository: PARRepository = InMemoryPARRepository(),
        proofReplayRepository: ProofReplayRepository = InMemoryProofReplayRepository(),
        errorLogins: AuthorizationErrorLoginStore? = null,
        errorLoginValidator: ExternalIdTokenValidator? = null,
    ): OpenId4VciController {
        val metadataConfig = Issuer2MetadataConfig()
        val profileService = CredentialProfileService(
            profilesConfig = Issuer2ProfilesConfig(),
            metadataConfig = metadataConfig,
        )
        val sessionService = IssuanceSessionService(issuanceSessionRepository)
        val notificationService = IssuanceNotificationService()
        val typeMetadata = IssuerTypeMetadataCatalogue(
            serviceConfig, metadataConfig, InMemoryPersistence("types", Duration.INFINITE),
        ).also(catalogues::add)
        val openId4VciModule = OpenId4VciModule.create(
            config = serviceConfig,
            authorizationCodeRepository = NoopAuthorizationCodeRepository,
            preAuthorizedCodeRepository = NoopPreAuthorizedCodeRepository,
            parRepository = parRepository,
            refreshTokenRepository = InMemoryRefreshTokenRepository(),
            metadataResolver = typeMetadata,
            proofReplayRepository = proofReplayRepository,
        )
        val metadataService = MetadataService(
            serviceConfig = serviceConfig,
            metadataConfig = metadataConfig,
            typeMetadata = typeMetadata,
            profileService = profileService,
            sessionService = sessionService,
            preAuthorizedGrantAnonymousAccessSupported =
                openId4VciModule.preAuthorizedCodeIssuer.anonymousAccessSupported,
        )

        return OpenId4VciController(
            metadataService = metadataService,
            protocolService = OpenId4VciProtocolService(
                parRepository = parRepository,
                errorLogins = errorLogins,
                errorLoginValidator = errorLoginValidator,
                oauth2Provider = openId4VciModule.oauth2Provider,
                sessionService = sessionService,
                profileService = profileService,
                metadataService = metadataService,
                notificationService = notificationService,
                credentialNonceService = openId4VciModule.credentialNonceService,
            ),
            offerService = CredentialOfferService(
                profileService = profileService,
                sessionService = sessionService,
                preAuthorizedCodeIssuer = openId4VciModule.preAuthorizedCodeIssuer,
                config = serviceConfig,
                notificationService = notificationService,
                typeMetadata = typeMetadata,
            ),
            notificationService = notificationService,
        )
    }

    private fun validParForm(
        clientId: String = "test-client",
        issuerState: String? = null,
        redirectUri: String? = "https://wallet.example/callback",
    ) =
        FormDataContent(
            Parameters.build {
                append("client_id", clientId)
                append("response_type", "code")
                redirectUri?.let { append("redirect_uri", it) }
                append("scope", "openid")
                append("state", "state123")
                issuerState?.let { append("issuer_state", it) }
            }
        )

    private fun requiredParConfig() =
        Issuer2ServiceConfig(baseUrl = "http://localhost", enforcePushedAuthorizationRequests = true)

    private suspend fun HttpClient.pushRequestUri(): String {
        val response = post("/openid4vci/par") { setBody(validParForm()) }
        assertEquals(HttpStatusCode.Created, response.status)
        return assertNotNull(response.body<JsonObject>()["request_uri"]?.jsonPrimitive?.contentOrNull)
    }

    private suspend fun HttpResponse.assertLocalAuthorizationError(expectedError: String) {
        assertEquals(HttpStatusCode.BadRequest, status)
        assertNull(headers[HttpHeaders.Location])
        assertEquals("no-store", headers[HttpHeaders.CacheControl])
        assertEquals(ContentType.Application.Json, contentType()?.withoutParameters())
        val payload = body<JsonObject>()
        assertEquals(expectedError, payload["error"]?.jsonPrimitive?.content)
        assertTrue(payload.keys.all { it == "error" || it == "error_description" })
    }

    private suspend fun HttpClient.beginErrorLogin(response: HttpResponse): Url {
        assertEquals(HttpStatusCode.Found, response.status)
        val local = assertNotNull(response.headers[HttpHeaders.Location])
        assertTrue(local.startsWith("http://localhost/openid4vci/external_login/"))
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val challenge = get(local)
        assertEquals(HttpStatusCode.Found, challenge.status)
        return Url(assertNotNull(challenge.headers[HttpHeaders.Location])).also {
            assertEquals("127.0.0.1", it.host)
            assertTrue(it.parameters["state"] != "untrusted-state")
        }
    }

    private suspend fun HttpClient.finishErrorLogin(upstream: Url, deny: Boolean = false) =
        get(assertNotNull(upstream.parameters["redirect_uri"])) {
            parameter("state", assertNotNull(upstream.parameters["state"]))
            if (deny) parameter("error", "access_denied") else parameter("code", "local-login")
        }

    private fun HttpResponse.assertRegisteredAuthorizationError(expectedError: String, expectedCallback: String, state: String? = null) {
        assertEquals(HttpStatusCode.SeeOther, status)
        assertEquals("no-store", headers[HttpHeaders.CacheControl])
        val location = assertNotNull(headers[HttpHeaders.Location])
        assertEquals(expectedCallback, location.substringBefore('?'))
        val parameters = Url(location).parameters
        assertEquals(expectedError, parameters["error"])
        assertEquals("http://localhost/openid4vci", parameters["iss"])
        assertEquals(state, parameters["state"])
        assertEquals(setOf("error", "error_description", "iss"), parameters.names() - "state")
    }

    private suspend fun HttpClient.postParAndCaptureEvent(
        requestId: String,
        configure: HttpRequestBuilder.() -> Unit,
    ): Pair<HttpResponse, KtorSessionUpdate> {
        val events = id.walt.ktornotifications.SseNotifier.getSseFlow(
            IssuanceNotificationService.ISSUER_EVENT_STREAM_TARGET,
        )
        val response = post("/openid4vci/par") {
            header(HttpHeaders.XRequestId, requestId)
            configure()
        }

        val matchingEvents = events.replayCache.filter { it.requestId == requestId }
        assertEquals(1, matchingEvents.size, "Expected exactly one PAR event for request $requestId")
        return response to matchingEvents.single()
    }

    private fun authorizedSession(sessionId: String) = IssuanceSession(
        sessionId = sessionId,
        authenticationMethod = AuthenticationMethod.AUTHORIZED,
        issuanceRequests = listOf(
            IssuanceRequest(
                credentialIdentifier = "credential",
                profileId = "identity-profile",
                credentialConfigurationId = "identity_credential",
                issuerKey = buildJsonObject { put("type", "jwk") },
                credentialData = buildJsonObject {},
            )
        ),
        expiresAt = Instant.DISTANT_FUTURE,
    )

    private class TestIssuanceSessionRepository(vararg initial: IssuanceSession) : IssuanceSessionRepository {
        private val sessions = initial.associateBy { it.sessionId }.toMutableMap()

        override suspend fun compareAndSet(expected: IssuanceSession, replacement: IssuanceSession): Boolean =
            sessions.replace(expected.sessionId, expected, replacement)

        override suspend fun save(session: IssuanceSession): IssuanceSession =
            session.also { sessions[it.sessionId] = it }

        override suspend fun get(sessionId: String): IssuanceSession? = sessions[sessionId]
        override suspend fun list(): List<IssuanceSession> = sessions.values.toList()
        override suspend fun remove(sessionId: String) {
            sessions.remove(sessionId)
        }
    }

    private object FailingPARRepository : PARRepository by InMemoryPARRepository() {
        override suspend fun save(record: PARRecord) {
            error("PAR storage failed")
        }

        override suspend fun consume(requestId: String, now: Instant): PARRecord? = null
    }

    private object DuplicatePARRepository : PARRepository by InMemoryPARRepository() {
        override suspend fun save(record: PARRecord): Unit = throw DuplicatePARRecordException()
        override suspend fun consume(requestId: String, now: Instant): PARRecord? = null
    }

    private object NoopAuthorizationCodeRepository : InMemoryAuthorizationCodeRepository() {
        override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?) = true
    }

    private object NoopPreAuthorizedCodeRepository : PreAuthorizedCodeRepository {
        override suspend fun save(record: PreAuthorizedCodeRecord) = Unit
        override suspend fun getForRedemption(code: String): PreAuthorizedCodeRecord? = null
        override suspend fun compareAndSetRedemptionState(
            expected: PreAuthorizedCodeRecord,
            replacement: id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRedemptionState,
        ): Boolean = false
    }

    private object NoopIssuanceSessionRepository : IssuanceSessionRepository {
        override suspend fun save(session: IssuanceSession): IssuanceSession = session
        override suspend fun get(sessionId: String): IssuanceSession? = null
        override suspend fun list(): List<IssuanceSession> = emptyList()
        override suspend fun remove(sessionId: String) = Unit
        override suspend fun take(sessionId: String): IssuanceSession? = null
    }

    private companion object {
        const val EUDI_WALLET_CLIENT_ID = "eudiw-abca"
    }
}
