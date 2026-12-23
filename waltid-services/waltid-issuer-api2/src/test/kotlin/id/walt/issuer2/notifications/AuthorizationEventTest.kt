package id.walt.issuer2.notifications

import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.commons.persistence.InMemoryPersistence
import id.walt.crypto.keys.KeyType
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.issuer2.application.openid4vci.OpenId4VciModule
import id.walt.issuer2.config.Issuer2MetadataConfig
import id.walt.issuer2.config.Issuer2ProfilesConfig
import id.walt.issuer2.config.Issuer2ServiceConfig
import id.walt.issuer2.domain.IssuanceSession
import id.walt.issuer2.domain.IssuanceRequest
import id.walt.issuer2.domain.IssuanceSessionStatus
import id.walt.issuer2.models.DEFAULT_ISSUANCE_SESSION_LIFETIME
import id.walt.issuer2.repository.IssuanceSessionRepository
import id.walt.issuer2.service.CredentialProfileService
import id.walt.issuer2.service.IssuanceSessionService
import id.walt.issuer2.service.openid4vci.IssuerTypeMetadataCatalogue
import id.walt.issuer2.service.openid4vci.encodeExternalLoginAuthorizationParameters
import id.walt.issuer2.service.openid4vci.decodeExternalLoginAuthorizationParameters
import id.walt.issuer2.service.openid4vci.MetadataService
import id.walt.issuer2.service.openid4vci.OpenId4VciProtocolService
import id.walt.ktornotifications.SseNotifier
import id.walt.ktornotifications.core.KtorSessionUpdate
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.core.OAuth2Provider
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.offers.AuthenticationMethod
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRecord
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRepository
import id.walt.openid4vci.repository.authorization.InMemoryAuthorizationCodeRepository
import id.walt.openid4vci.repository.par.InMemoryPARRepository
import id.walt.openid4vci.repository.par.PARRecord
import id.walt.openid4vci.repository.par.PARRepository
import id.walt.openid4vci.repository.preauthorized.InMemoryPreAuthorizedCodeRepository
import id.walt.openid4vci.repository.refresh.InMemoryRefreshTokenRepository
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseHttp
import io.ktor.http.Url
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * Covers authorization events across initial request processing and the external identity provider callback.
 * The callback sits behind Ktor's `auth-oauth` provider and needs a live Keycloak, so the protocol service is
 * exercised directly.
 */
class AuthorizationEventTest {
    private val catalogues = mutableListOf<IssuerTypeMetadataCatalogue>()

    @AfterEach
    fun closeCatalogues() {
        catalogues.forEach { it.close() }
    }

    @Test
    fun `malformed authorization request publishes an uncorrelated failure`() = runTest {
        val requestId = "authorize-validation-failure"
        val service = protocolService()
        val (response, events) = service.processAuthorizationAndCaptureEvents(
            requestId = requestId,
            parameters = validAuthorizationParameters(issuerState = "untrusted-session") - "response_type",
        )

        assertEquals(400, response.status)
        val payload = Json.parseToJsonElement(requireNotNull(response.body)).jsonObject
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, payload["error"]?.jsonPrimitive?.content)
        assertEquals("Missing response_type", payload["error_description"]?.jsonPrimitive?.content)
        val event = events.single()
        assertEquals(IssuanceSessionEvent.AUTHORIZATION_REQUEST_FAILED.value, event.event)
        assertEquals(requestId, event.target)
        assertEquals(true, event.session.isEmpty())
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error)
        assertEquals("Missing response_type", event.errorDescription)
    }

    @Test
    fun `unknown issuer state publishes an uncorrelated authorization failure`() = runTest {
        val requestId = "authorize-unknown-issuer-state"
        val service = protocolService()
        val (response, events) = service.processAuthorizationAndCaptureEvents(
            requestId = requestId,
            parameters = validAuthorizationParameters(issuerState = "unknown-session"),
        )

        assertEquals(302, response.status)
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, response.parameters["error"])
        assertEquals("issuer_state is invalid", response.parameters["error_description"])
        val event = events.single()
        assertEquals(requestId, event.target)
        assertEquals(true, event.session.isEmpty())
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error)
        assertEquals("issuer_state is invalid", event.errorDescription)
    }

    @Test
    fun `unusable authorization sessions publish correlated failures`() = runTest {
        val sessions = listOf(
            session("pre-authorized").copy(authenticationMethod = AuthenticationMethod.PRE_AUTHORIZED),
            session("closed").copy(isClosed = true),
            session("expired").copy(expiresAt = Instant.DISTANT_PAST),
        )
        val service = protocolService(*sessions.toTypedArray())

        sessions.forEach { session ->
            val requestId = "authorize-rejected-${session.sessionId}"
            val (response, events) = service.processAuthorizationAndCaptureEvents(
                requestId = requestId,
                parameters = validAuthorizationParameters(issuerState = session.sessionId),
            )

            assertEquals(302, response.status, session.sessionId)
            assertEquals(OAuthErrorCodes.INVALID_REQUEST, response.parameters["error"], session.sessionId)
            assertEquals("issuer_state is invalid", response.parameters["error_description"], session.sessionId)
            val event = events.single()
            assertEquals(session.sessionId, event.target, session.sessionId)
            assertEquals(session.sessionId, event.session["sessionId"]?.jsonPrimitive?.content, session.sessionId)
            assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error, session.sessionId)
            assertEquals("issuer_state is invalid", event.errorDescription, session.sessionId)
        }
    }

    @Test
    fun `successful open authorization session remains usable`() = runTest {
        val session = session("successful-open-authorization").copy(
            status = IssuanceSessionStatus.SUCCESSFUL,
        )
        val service = protocolService(session)
        val (response, events) = service.processAuthorizationAndCaptureEvents(
            requestId = "authorize-successful-open",
            parameters = validAuthorizationParameters(issuerState = session.sessionId),
        )

        assertEquals(302, response.status)
        val redirectUri = assertNotNull(response.redirectUri)
        assertEquals(true, redirectUri.contains("/external_login/"))
        assertEquals(emptyList(), events)
    }

    @Test
    fun `accepted authorization request remains pending without a success event`() = runTest {
        val session = session("pending-authorization")
        val service = protocolService(session)
        val (response, events) = service.processAuthorizationAndCaptureEvents(
            requestId = "authorize-pending",
            parameters = validAuthorizationParameters(issuerState = session.sessionId),
        )

        assertEquals(302, response.status)
        val redirectUri = assertNotNull(response.redirectUri)
        assertEquals(true, redirectUri.contains("/external_login/"))
        assertEquals(emptyList(), events)
    }

    @Test
    fun `failure after session resolution publishes a correlated authorization failure`() = runTest {
        val session = session("authorization-envelope-failure")
        val service = protocolService(session)
        val (response, events) = service.processAuthorizationAndCaptureEvents(
            requestId = "authorize-envelope-failure",
            parameters = validAuthorizationParameters(issuerState = session.sessionId) +
                ("state" to listOf("x".repeat(4096))),
        )

        assertEquals(302, response.status)
        val event = events.single()
        assertEquals(session.sessionId, event.target)
        assertEquals(session.sessionId, event.session["sessionId"]?.jsonPrimitive?.content)
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error)
        assertEquals(
            "External login authorization parameters exceed the maximum encoded length of 4096 characters",
            event.errorDescription,
        )
    }

    @Test
    fun `malformed external login interception publishes an uncorrelated failure`() = runTest {
        val requestId = "external-login-invalid-envelope"
        val service = protocolService()
        val events = SseNotifier.getSseFlow(IssuanceNotificationService.ISSUER_EVENT_STREAM_TARGET)

        assertFailsWith<IllegalArgumentException> {
            service.processExternalLoginInterception(
                externalAuthorizationRequest = null,
                authorizationRequestEnvelope = "not-valid-base64",
                requestId = requestId,
            )
        }

        val event = events.replayCache.filter { it.requestId == requestId }.single()
        assertEquals(requestId, event.target)
        assertEquals(true, event.session.isEmpty())
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error)
        assertEquals("Invalid external login authorization parameters", event.errorDescription)
    }

    @Test
    fun `external login interception failure after session resolution is correlated`() = runTest {
        val session = session("external-login-state-failure")
        val requestId = "external-login-state-failure"
        val service = protocolService(session)
        val events = SseNotifier.getSseFlow(IssuanceNotificationService.ISSUER_EVENT_STREAM_TARGET)
        val envelope = session.loginEnvelope()

        assertFailsWith<IllegalArgumentException> {
            service.processExternalLoginInterception(
                externalAuthorizationRequest = "https://identity.example/authorize",
                authorizationRequestEnvelope = envelope,
                requestId = requestId,
            )
        }

        val event = events.replayCache.filter { it.requestId == requestId }.single()
        assertEquals(session.sessionId, event.target)
        assertEquals(session.sessionId, event.session["sessionId"]?.jsonPrimitive?.content)
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error)
        // The external provider's authorization URL comes from configuration, not from the wallet: its parse
        // failure is reported generically, with the errorId under which it is logged.
        assertContains(event.errorDescription.orEmpty(), "Authorization request processing failed (errorId=")
    }

    @Test
    fun `unusable id_token from the external provider publishes an authorization failure`() = runTest {
        val sessionId = "external-auth-session"
        val service = protocolService(session(sessionId, externalState = STATE))

        // The provider redirected back, but what it returned cannot be decoded. The user authenticated
        // successfully, so this is not a rejected wallet request - see the note on the event name.
        val (response, events) = service.processExternalCallbackAndCaptureEvents(
            requestId = "external-id-token-failure",
            authServerState = STATE,
            idToken = "not-a-jws",
        )

        assertEquals(OAuthErrorCodes.SERVER_ERROR, response.parameters["error"])
        assertEquals(
            "Could not process the external identity token",
            response.parameters["error_description"],
        )
        val update = events.single()
        assertEquals(IssuanceSessionEvent.AUTHORIZATION_REQUEST_FAILED.value, update.event)
        assertEquals(sessionId, update.target)
        assertEquals(OAuthErrorCodes.SERVER_ERROR, update.error)
        assertEquals("Could not process the external identity token", update.errorDescription)
    }

    @Test
    fun `invalid external claims mapping publishes a sanitized server failure`() = runTest {
        val sessionId = "external-claims-mapping-failure"
        val service = protocolService(
            session(
                sessionId = sessionId,
                externalState = STATE,
                idTokenClaimsMapping = mapOf("$.missing" to "$.credentialSubject.id"),
            )
        )
        val idToken = JWKKey.generate(KeyType.secp256r1).signJws(
            buildJsonObject { put("sub", JsonPrimitive("jane@walt.id")) }.toString().encodeToByteArray(),
        )

        val (response, events) = service.processExternalCallbackAndCaptureEvents(
            requestId = "external-claims-mapping-failure",
            authServerState = STATE,
            idToken = idToken,
        )

        assertEquals(OAuthErrorCodes.SERVER_ERROR, response.parameters["error"])
        assertEquals(
            "Could not map external identity claims to credential data",
            response.parameters["error_description"],
        )
        val update = events.single()
        assertEquals(IssuanceSessionEvent.AUTHORIZATION_REQUEST_FAILED.value, update.event)
        assertEquals(sessionId, update.target)
        assertEquals(OAuthErrorCodes.SERVER_ERROR, update.error)
        assertEquals(
            "Could not map external identity claims to credential data",
            update.errorDescription,
        )
    }

    @Test
    fun `callback restores stored request without parsing authorization again`() = runTest {
        val sessionId = "authorization-request-reconstruction-failure"
        val service = protocolService(
            session(sessionId, externalState = STATE),
            oauth2ProviderDecorator = { delegate ->
                object : OAuth2Provider by delegate {
                    override suspend fun createAuthorizationRequest(
                        parameters: Map<String, List<String>>,
                    ): AuthorizationRequestResult = error("Sensitive provider failure")
                }
            },
        )

        val idToken = JWKKey.generate(KeyType.secp256r1).signJws(
            buildJsonObject { put("sub", "jane@walt.id") }.toString().encodeToByteArray(),
        )
        val (response, events) = service.processExternalCallbackAndCaptureEvents(
            requestId = "authorization-request-restored", authServerState = STATE, idToken = idToken,
        )
        assertEquals(302, response.status)
        assertNotNull(response.parameters["code"])
        assertEquals(IssuanceSessionEvent.AUTHORIZATION_REQUEST_SUCCEEDED.value, events.single().event)
    }

    @Test
    fun `completed external authentication publishes successful authorization request`() = runTest {
        val sessionId = "authorized-session"
        val service = protocolService(session(sessionId, externalState = STATE))

        val idToken = JWKKey.generate(KeyType.secp256r1).signJws(
            buildJsonObject { put("sub", JsonPrimitive("jane@walt.id")) }.toString().encodeToByteArray(),
        )
        val (_, events) = service.processExternalCallbackAndCaptureEvents(
            requestId = "external-authorization-success",
            authServerState = STATE,
            idToken = idToken,
        )

        val event = events.single()
        assertEquals(IssuanceSessionEvent.AUTHORIZATION_REQUEST_SUCCEEDED.value, event.event)
        assertEquals(sessionId, event.target)
        assertNull(event.error)
        assertNull(event.errorDescription)
    }

    @Test
    fun `authorization code storage failure remains correlated and retryable`() = runTest {
        val sessionId = "authorization-code-storage-failure"
        val service = protocolService(
            session(sessionId, externalState = STATE),
            authorizationCodeRepository = FailingAuthorizationCodeRepository,
        )
        val idToken = JWKKey.generate(KeyType.secp256r1).signJws(
            buildJsonObject { put("sub", JsonPrimitive("jane@walt.id")) }.toString().encodeToByteArray(),
        )

        repeat(2) { attempt ->
            val requestId = "authorization-code-storage-failure-$attempt"
            val (response, events) = service.processExternalCallbackAndCaptureEvents(
                requestId = requestId,
                authServerState = STATE,
                idToken = idToken,
            )

            assertEquals(302, response.status)
            assertEquals(OAuthErrorCodes.SERVER_ERROR, response.parameters["error"])
            val event = events.single()
            assertEquals(sessionId, event.target)
            assertEquals(sessionId, event.session["sessionId"]?.jsonPrimitive?.content)
            assertEquals(OAuthErrorCodes.SERVER_ERROR, event.error)
            // The store's own message must reach neither the wallet nor the event.
            assertFalse("secret-host" in event.errorDescription.orEmpty(), event.errorDescription)
            assertFalse("secret-host" in response.parameters["error_description"].orEmpty())
            assertContains(event.errorDescription.orEmpty(), "Authorization request processing failed (errorId=")
        }
    }

    @Test
    fun `closed session cannot complete the external authorization callback`() = runTest {
        val session = session("closed-callback-session", externalState = STATE).copy(isClosed = true)
        val requestId = "closed-callback-session"
        val service = protocolService(session)
        val (_, events) = service.processExternalCallbackAndCaptureEvents(
            requestId = requestId,
            authServerState = STATE,
            idToken = "not-used",
        )

        val event = events.single()
        assertEquals(session.sessionId, event.target)
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error)
        assertEquals("issuer_state is invalid", event.errorDescription)
    }

    @Test
    fun `unknown external state publishes an uncorrelated failure`() = runTest {
        val sessionId = "unmatched-session"
        val service = protocolService(session(sessionId, externalState = STATE))
        val requestId = "unknown-external-state"
        val (response, events) = service.processExternalCallbackAndCaptureEvents(
            requestId = requestId,
            authServerState = "some-other-state",
            idToken = "not-a-jws",
        )

        assertEquals(400, response.status)
        val event = events.single()
        assertEquals(requestId, event.target)
        assertEquals(true, event.session.isEmpty())
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error)
        assertEquals("No issuance session found for external OAuth state", event.errorDescription)
    }

    @Test
    fun `missing callback state publishes an uncorrelated failure`() = runTest {
        val requestId = "missing-callback-state"
        val service = protocolService()
        val (response, events) = service.processExternalCallbackAndCaptureEvents(
            requestId = requestId,
            authServerState = null,
            idToken = "not-used",
        )

        assertEquals(400, response.status)
        val event = events.single()
        assertEquals(requestId, event.target)
        assertEquals(true, event.session.isEmpty())
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error)
        assertEquals("state parameter is missing in the callback request", event.errorDescription)
    }

    @Test
    fun `missing id token publishes a correlated callback failure`() = runTest {
        val session = session("missing-id-token", externalState = STATE)
        val requestId = "missing-id-token"
        val service = protocolService(session)
        val (response, events) = service.processExternalCallbackAndCaptureEvents(
            requestId = requestId,
            authServerState = STATE,
            idToken = null,
        )

        assertEquals(302, response.status)
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, response.parameters["error"])
        val event = events.single()
        assertEquals(session.sessionId, event.target)
        assertEquals(session.sessionId, event.session["sessionId"]?.jsonPrimitive?.content)
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, event.error)
        assertEquals("id_token is missing in the callback request", event.errorDescription)
    }

    @Test
    fun `declining external consent publishes one correlated authorization failure`() = runTest {
        val session = session("consent-denied-session", externalState = STATE)
        val requestId = "consent-denied-callback"
        val service = protocolService(session)
        val (_, events) = service.processExternalCallbackAndCaptureEvents(
            requestId = requestId,
            authServerState = STATE,
            idToken = null,
            accessDenied = true,
        )

        val event = events.single()
        assertEquals(IssuanceSessionEvent.AUTHORIZATION_REQUEST_FAILED.value, event.event)
        assertEquals(OAuthErrorCodes.ACCESS_DENIED, event.error)
        assertEquals(requestId, event.requestId)
        assertEquals(session.sessionId, event.target)
        assertEquals(session.sessionId, event.session["sessionId"]?.jsonPrimitive?.content)
    }

    @Test
    fun `overlapping approval and denial complete only once`() = runTest {
        val idToken = JWKKey.generate(KeyType.secp256r1).signJws(
            buildJsonObject { put("sub", "jane@walt.id") }.toString().encodeToByteArray(),
        )

        for (denialWins in listOf(true, false)) {
            val pending = session("overlapping-callbacks", externalState = STATE)
            val snapshotLoaded = CompletableDeferred<Unit>()
            val resumeFirstCallback = CompletableDeferred<Unit>()
            val repository = InMemorySessionRepository(listOf(pending))
            val codes = InMemoryAuthorizationCodeRepository()
            val savedCodes = mutableListOf<AuthorizationCodeRecord>()
            val service = protocolService(
                sessionRepository = object : IssuanceSessionRepository by repository {
                    override suspend fun list(): List<IssuanceSession> {
                        val snapshot = repository.list()
                        if (snapshotLoaded.complete(Unit)) resumeFirstCallback.await()
                        return snapshot
                    }
                },
                authorizationCodeRepository = object : AuthorizationCodeRepository by codes {
                    override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
                        val saved = codes.save(grant, expected)
                        if (saved && expected == null) savedCodes += grant.record
                        return saved
                    }
                },
            )
            val first = async {
                service.processExternalAuthorizationCallback(
                    STATE, idToken.takeIf { denialWins }, "first-callback", accessDenied = !denialWins,
                )
            }
            snapshotLoaded.await()
            val winner = try {
                service.processExternalAuthorizationCallback(
                    STATE, idToken.takeUnless { denialWins }, "second-callback", accessDenied = denialWins,
                )
            } finally {
                resumeFirstCallback.complete(Unit)
            }
            val loser = first.await()

            assertEquals(302, winner.status)
            assertEquals("wallet-state", winner.parameters["state"])
            assertEquals(400, loser.status)
            assertNull(loser.redirectUri)
            assertEquals(if (denialWins) 0 else 1, savedCodes.size)
            if (denialWins) {
                assertEquals(OAuthErrorCodes.ACCESS_DENIED, winner.parameters["error"])
                assertNull(winner.parameters["code"])
            } else {
                assertNotNull(winner.parameters["code"])
                assertNull(winner.parameters["error"])
            }
        }
    }

    @Test
    fun `login reference stays used while approval is creating a code`() = runTest {
        val pending = session("approval-in-progress", externalState = STATE)
        val savingCode = CompletableDeferred<Unit>()
        val resumeApproval = CompletableDeferred<Unit>()
        val codes = InMemoryAuthorizationCodeRepository()
        val service = protocolService(
            pending,
            authorizationCodeRepository = object : AuthorizationCodeRepository by codes {
                override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
                    if (expected == null) {
                        savingCode.complete(Unit)
                        resumeApproval.await()
                    }
                    return codes.save(grant, expected)
                }
            },
        )
        val idToken = JWKKey.generate(KeyType.secp256r1).signJws(
            buildJsonObject { put("sub", "jane@walt.id") }.toString().encodeToByteArray(),
        )
        val approval = async {
            service.processExternalAuthorizationCallback(STATE, idToken, "approve")
        }
        savingCode.await()
        try {
            assertFailsWith<IllegalArgumentException> {
                service.processExternalLoginInterception(
                    "https://provider.example/authorize?state=new-state", pending.loginEnvelope(), "retry-login",
                )
            }
        } finally {
            resumeApproval.complete(Unit)
        }
        assertNotNull(approval.await().parameters["code"])
        assertFailsWith<IllegalArgumentException> {
            service.processExternalLoginInterception(
                "https://provider.example/authorize?state=new-state", pending.loginEnvelope(), "retry-after-approval",
            )
        }
    }

    private fun session(
        sessionId: String,
        externalState: String? = null,
        idTokenClaimsMapping: Map<String, String>? = null,
        credentialData: JsonObject = buildJsonObject {},
    ) = IssuanceSession(
        sessionId = sessionId,
        authenticationMethod = AuthenticationMethod.AUTHORIZED,
        issuanceRequests = listOf(
            IssuanceRequest(
                credentialIdentifier = "credential",
                profileId = "test-profile",
                credentialConfigurationId = "identity_credential",
                issuerKey = JsonObject(emptyMap()),
                credentialData = credentialData,
                idTokenClaimsMapping = idTokenClaimsMapping,
            )
        ),
        expiresAt = Clock.System.now() + 1.hours,
        externalAuthorizationState = externalState,
        authorizationRequest = id.walt.openid4vci.requests.authorization.DefaultAuthorizationRequest(
            client = id.walt.openid4vci.DefaultClient("demo-client", listOf("https://wallet.example/callback"), setOf("authorization_code"), setOf("code")),
            responseTypes = setOf("code"),
            dpopBinding = id.walt.openid4vci.dpop.DPoPBinding.Unbound,
            redirectUri = "https://wallet.example/callback",
            state = "wallet-state",
            requestForm = validAuthorizationParameters(sessionId),
        ),
    )

    private fun validAuthorizationParameters(issuerState: String): Map<String, List<String>> =
        mapOf(
            "response_type" to listOf("code"),
            "client_id" to listOf("demo-client"),
            "redirect_uri" to listOf("https://wallet.example/callback"),
            "state" to listOf("wallet-state"),
            "issuer_state" to listOf(issuerState),
        )

    private suspend fun OpenId4VciProtocolService.processAuthorizationAndCaptureEvents(
        requestId: String,
        parameters: Map<String, List<String>>,
    ): Pair<AuthorizationResponseHttp, List<KtorSessionUpdate>> {
        val events = SseNotifier.getSseFlow(IssuanceNotificationService.ISSUER_EVENT_STREAM_TARGET)
        val response = processAuthorizeRequest(parameters, requestId)
        return response to events.replayCache.filter { it.requestId == requestId }
    }

    private suspend fun OpenId4VciProtocolService.processExternalCallbackAndCaptureEvents(
        requestId: String,
        authServerState: String?,
        idToken: String?,
        accessDenied: Boolean = false,
    ): Pair<AuthorizationResponseHttp, List<KtorSessionUpdate>> {
        val events = SseNotifier.getSseFlow(IssuanceNotificationService.ISSUER_EVENT_STREAM_TARGET)
        val response = processExternalAuthorizationCallback(authServerState, idToken, requestId, accessDenied)
        return response to events.replayCache.filter { it.requestId == requestId }
    }

    @Test
    fun `mandatory PAR survives login without parsing again`() = runTest {
        val original = session("mandatory-par").copy(authorizationRequest = null)
        lateinit var provider: OAuth2Provider
        var authorizationParses = 0
        val service = protocolService(original, requirePar = true, oauth2ProviderDecorator = { delegate ->
            provider = delegate
            object : OAuth2Provider by delegate {
                override suspend fun createAuthorizationRequest(parameters: Map<String, List<String>>): AuthorizationRequestResult {
                    authorizationParses++
                    return delegate.createAuthorizationRequest(parameters)
                }
            }
        })
        val parameters = validAuthorizationParameters(original.sessionId) + mapOf(
            "redirect_uri" to listOf("https://wallet.example/callback?existing=value"),
            "code_challenge" to listOf("a".repeat(43)), "code_challenge_method" to listOf("S256"),
        )
        val pushed = kotlin.test.assertIs<AuthorizationRequestResult.Success>(provider.createPushedAuthorizationRequest(parameters)).request
        val par = kotlin.test.assertIs<id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult.Success>(
            provider.createPushedAuthorizationResponse(pushed)
        ).response
        val browserParameters = mapOf(
            "client_id" to listOf("demo-client"), "request_uri" to listOf(par.requestUri),
            "redirect_uri" to listOf("https://attacker.example"), "state" to listOf("tampered"),
        )
        val firstVisit = service.processAuthorizeRequest(browserParameters, "first-visit")
        assertTrue(requireNotNull(firstVisit.redirectUri).contains("/external_login/"))
        val response = service.processAuthorizeRequest(browserParameters, "second-visit")
        val reference = requireNotNull(response.redirectUri).substringAfter("/external_login/")
        val stored = requireNotNull(service.resolveExternalLoginSession(reference).authorizationRequest)
        assertEquals(parameters, stored.requestForm)
        val envelopeParameters = reference.decodeExternalLoginAuthorizationParameters()
        for ((name, value) in mapOf(
            "_issuer2_request_id" to "wrong", "_issuer2_session_id" to "other", "_issuer2_login_visit" to "other",
            "redirect_uri" to "https://attacker.example", "state" to "tampered",
            "scope" to "other", "code_challenge" to "tampered", "issuer_state" to "other",
        )) {
            val tampered = (envelopeParameters + (name to listOf(value))).encodeExternalLoginAuthorizationParameters()
            assertFailsWith<IllegalArgumentException> { service.resolveExternalLoginSession(tampered) }
        }
        service.processExternalLoginInterception("https://idp.example/authorize?state=upstream", reference, "login")
        assertFailsWith<IllegalArgumentException> {
            service.processExternalLoginInterception("https://idp.example/authorize?state=replay", reference, "replay")
        }
        val idToken = JWKKey.generate(KeyType.secp256r1).signJws(
            buildJsonObject { put("sub", "jane@walt.id") }.toString().encodeToByteArray(),
        )
        val callback = service.processExternalAuthorizationCallback("upstream", idToken, "callback")
        assertNotNull(callback.parameters["code"])
        assertEquals(true, requireNotNull(callback.redirectUri).contains("existing=value"))
        assertEquals("wallet-state", callback.parameters["state"])
        assertEquals(2, authorizationParses)
        kotlin.test.assertIs<AuthorizationRequestResult.Failure>(provider.createAuthorizationRequest(mapOf(
            "client_id" to listOf("demo-client"), "request_uri" to listOf(par.requestUri),
        )))
    }

    private suspend fun OAuth2Provider.pushForLogin(sessionId: String): Map<String, List<String>> {
        val request = assertIs<AuthorizationRequestResult.Success>(
            createPushedAuthorizationRequest(validAuthorizationParameters(sessionId)),
        ).request
        val par = assertIs<PushedAuthorizationResponseResult.Success>(createPushedAuthorizationResponse(request))
        return mapOf("client_id" to listOf(request.client.id), "request_uri" to listOf(par.response.requestUri))
    }

    @Test
    fun `first tab can complete after the second tab starts login`() = runTest {
        for (deny in listOf(true, false)) {
            val offer = session("two-tabs-$deny")
            lateinit var provider: OAuth2Provider
            val service = protocolService(offer, oauth2ProviderDecorator = { delegate ->
                provider = delegate
                delegate
            })
            val params = provider.pushForLogin(offer.sessionId)
            for (tab in listOf("first", "second")) {
                val response = service.processAuthorizeRequest(params, tab)
                val reference = assertNotNull(response.redirectUri).substringAfter("/external_login/")
                service.processExternalLoginInterception("https://idp.example/authorize?state=$tab", reference, tab)
            }
            val token = if (deny) null else JWKKey.generate(KeyType.secp256r1).signJws("""{"sub":"wallet-user"}""".encodeToByteArray())
            val winner = service.processExternalAuthorizationCallback("first", token, "winner", accessDenied = deny)
            assertEquals("wallet-state", winner.parameters["state"])
            if (deny) assertEquals(OAuthErrorCodes.ACCESS_DENIED, winner.parameters["error"])
            else assertNotNull(winner.parameters["code"])
            val stale = service.processExternalAuthorizationCallback("second", token, "stale", accessDenied = deny)
            assertNull(stale.parameters["code"])
            assertEquals(400, stale.status)
            assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, assertIs<AuthorizationRequestResult.Failure>(
                provider.createAuthorizationRequest(params)).error.error)
        }
    }

    @Test
    fun `a failed denial leaves other visits usable when another tab opens`() = runTest {
        val offer = session("failed-par-denial")
        val entered = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        val store = InMemoryPARRepository(DEFAULT_ISSUANCE_SESSION_LIFETIME)
        val storageError = "Internal PAR storage operation failed"
        var failNextConsume = true
        val parRepository = object : PARRepository by store {
            override suspend fun consume(requestId: String, now: Instant): PARRecord? {
                if (failNextConsume) {
                    failNextConsume = false
                    entered.complete(Unit)
                    resume.await()
                    error(storageError)
                }
                return store.consume(requestId, now)
            }
        }
        lateinit var provider: OAuth2Provider
        val sessions = InMemorySessionRepository(listOf(offer))
        val service = protocolService(sessionRepository = sessions, parRepository = parRepository, oauth2ProviderDecorator = {
            provider = it
            it
        })
        val params = provider.pushForLogin(offer.sessionId)
        for (tab in listOf("first", "second")) {
            val visit = service.processAuthorizeRequest(params, tab)
            val reference = assertNotNull(visit.redirectUri).substringAfter("/external_login/")
            service.processExternalLoginInterception("https://idp.example/authorize?state=$tab", reference, tab)
        }

        val first = async { service.processExternalAuthorizationCallback("first", null, "failed", accessDenied = true) }
        entered.await()
        try {
            assertEquals(302, service.processAuthorizeRequest(params, "third").status)
        } finally {
            resume.complete(Unit)
        }
        val failed = first.await()
        assertEquals(302, failed.status)
        val walletRedirect = Url(assertNotNull(failed.redirectUri))
        assertEquals(OAuthErrorCodes.SERVER_ERROR, walletRedirect.parameters["error"])
        assertEquals("Could not complete authorization denial", walletRedirect.parameters["error_description"])
        assertEquals("wallet-state", walletRedirect.parameters["state"])
        assertTrue(walletRedirect.parameters.entries().flatMap { it.value }.none { storageError in it })
        val visits = assertNotNull(sessions.get(offer.sessionId)).externalLoginVisits.values
        assertEquals(setOf("first", "second", null), visits.map { it.state }.toSet())
        val second = service.processExternalAuthorizationCallback("second", null, "retry", accessDenied = true)
        assertEquals(OAuthErrorCodes.ACCESS_DENIED, second.parameters["error"])
    }

    @Test
    fun `an admitted PAR visit can finish when the URI expires during the session read`() = runTest {
        val offer = session("admitted-before-expiry")
        val sessions = InMemorySessionRepository(listOf(offer))
        val sessionRead = CompletableDeferred<Unit>()
        val resumeVisit = CompletableDeferred<Unit>()
        var pauseVisit = false
        var uriDeadline = Instant.DISTANT_FUTURE
        val delayedReads = object : IssuanceSessionRepository by sessions {
            override suspend fun get(sessionId: String): IssuanceSession? {
                if (pauseVisit) {
                    pauseVisit = false
                    sessionRead.complete(Unit)
                    resumeVisit.await()
                }
                return sessions.get(sessionId)
            }
        }
        val store = InMemoryPARRepository(DEFAULT_ISSUANCE_SESSION_LIFETIME)
        val parRepository = object : PARRepository by store {
            override suspend fun get(requestId: String, now: Instant): PARRecord? =
                if (now < uriDeadline) store.get(requestId, now) else null
        }
        lateinit var provider: OAuth2Provider
        val service = protocolService(sessionRepository = delayedReads, parRepository = parRepository,
            oauth2ProviderDecorator = { provider = it; it },
        )
        val params = provider.pushForLogin(offer.sessionId)
        assertEquals(302, service.processAuthorizeRequest(params, "first").status)
        pauseVisit = true
        val admitted = async { service.processAuthorizeRequest(params, "admitted") }
        sessionRead.await()
        uriDeadline = Clock.System.now()
        resumeVisit.complete(Unit)

        val response = admitted.await()
        assertEquals(302, response.status)
        val fresh = assertIs<AuthorizationRequestResult.Failure>(provider.createAuthorizationRequest(params))
        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, fresh.error.error)
        assertEquals(400, service.processAuthorizeRequest(params, "expired").status)

        service.processExternalLoginInterception("https://idp.example/authorize?state=upstream",
            assertNotNull(response.redirectUri).substringAfter("/external_login/"), "login")
        val idToken = JWKKey.generate(KeyType.secp256r1).signJws("""{"sub":"wallet-user"}""".encodeToByteArray())
        val callback = service.processExternalAuthorizationCallback("upstream", idToken, "approved")
        assertNotNull(callback.parameters["code"], callback.parameters["error_description"])
    }

    @Test
    fun `a saved scalar login can finish only for direct authorization`() = runTest {
        val direct = session("old-direct", externalState = "direct-state").copy(externalLoginStarted = true)
        val legacyPar = session("old-par", externalState = "par-state").let {
            it.copy(authorizationRequest = requireNotNull(it.authorizationRequest).copy(pushedRequestId = "legacy-par"))
        }
        val service = protocolService(direct, legacyPar)
        assertFailsWith<IllegalArgumentException> { service.resolveExternalLoginSession(legacyPar.loginEnvelope()) }
        val rejected = service.processExternalAuthorizationCallback("par-state", null, "stale", accessDenied = true)
        assertEquals(400, rejected.status)
        assertNull(rejected.redirectUri)
        val error = Json.parseToJsonElement(requireNotNull(rejected.body)).jsonObject
        assertEquals(JsonPrimitive(OAuthErrorCodes.INVALID_REQUEST), error["error"])

        val idToken = JWKKey.generate(KeyType.secp256r1).signJws("""{"sub":"wallet-user"}""".encodeToByteArray())
        val completed = service.processExternalAuthorizationCallback("direct-state", idToken, "approved")
        assertNotNull(completed.parameters["code"], completed.parameters["error_description"])
    }

    @Test
    fun `a delayed authorize visit preserves the completed login and mapped claims`() = runTest {
        verifyDelayedVisit(snapshotBeforeCallback = true)
        verifyDelayedVisit(snapshotBeforeCallback = false)
    }

    private suspend fun CoroutineScope.verifyDelayedVisit(snapshotBeforeCallback: Boolean) {
        val offer = session(
            "delayed-visit", idTokenClaimsMapping = mapOf("$.sub" to "$.name"),
            credentialData = buildJsonObject { put("name", "") },
        )
        val repository = InMemorySessionRepository(listOf(offer))
        val sessionRead = CompletableDeferred<Unit>()
        val resumeVisit = CompletableDeferred<Unit>()
        var pauseVisit = false
        lateinit var provider: OAuth2Provider
        val delayedReads = object : IssuanceSessionRepository by repository {
            override suspend fun get(sessionId: String): IssuanceSession? {
                if (pauseVisit) {
                    val snapshot = if (snapshotBeforeCallback) repository.get(sessionId) else null
                    pauseVisit = false
                    sessionRead.complete(Unit)
                    resumeVisit.await()
                    if (snapshotBeforeCallback) return snapshot
                }
                return repository.get(sessionId)
            }
        }
        val service = protocolService(sessionRepository = delayedReads, oauth2ProviderDecorator = { delegate ->
            provider = delegate
            delegate
        })
        val params = provider.pushForLogin(offer.sessionId)
        val first = service.processAuthorizeRequest(params, "first")
        service.processExternalLoginInterception("https://idp.example/authorize?state=upstream",
            assertNotNull(first.redirectUri).substringAfter("/external_login/"), "login")
        val idToken = JWKKey.generate(KeyType.secp256r1).signJws("""{"sub":"wallet-user"}""".encodeToByteArray())
        pauseVisit = true
        val delayed = async { service.processAuthorizeRequest(params, "delayed") }
        sessionRead.await()
        try {
            val callback = service.processExternalAuthorizationCallback("upstream", idToken, "winner")
            assertNotNull(callback.parameters["code"], callback.parameters["error_description"])
        } finally {
            resumeVisit.complete(Unit)
        }
        assertEquals(400, delayed.await().status)
        val winner = assertNotNull(repository.get(offer.sessionId))
        assertEquals(JsonPrimitive("wallet-user"), winner.authorizationClaims?.get("sub"))
        assertEquals(JsonPrimitive("wallet-user"), winner.issuanceRequests.single().credentialData["name"])
        assertTrue(winner.externalLoginStarted)
    }

    @Test
    fun `denial consumes the PAR and prevents a pending approval`() = runTest {
        val offer = session("denied-par")
        lateinit var provider: OAuth2Provider
        val service = protocolService(offer, oauth2ProviderDecorator = { delegate ->
            provider = delegate
            delegate
        })
        val params = provider.pushForLogin(offer.sessionId)
        val pending = assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(params)).request
        val visit = service.processAuthorizeRequest(params, "visit")
        service.processExternalLoginInterception("https://idp.example/authorize?state=upstream",
            assertNotNull(visit.redirectUri).substringAfter("/external_login/"), "login")

        val denial = service.processExternalAuthorizationCallback("upstream", null, "deny", accessDenied = true)
        assertEquals("wallet-state", denial.parameters["state"])
        assertEquals(OAuthErrorCodes.ACCESS_DENIED, denial.parameters["error"])
        assertNull(denial.parameters["code"])
        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI, assertIs<AuthorizationRequestResult.Failure>(
            provider.createAuthorizationRequest(params)).error.error)
        val stale = provider.createAuthorizationResponse(pending, DefaultSession(subject = "wallet-user"))
        assertEquals(OAuthErrorCodes.INVALID_REQUEST_URI,
            assertIs<AuthorizationResponseResult.Failure>(stale).error.error)
    }

    @Test
    fun `PAR login checks its own deadline while the offer remains active`() = runTest {
        val short = session("short-offer").copy(expiresAt = Clock.System.now() + DEFAULT_ISSUANCE_SESSION_LIFETIME / 2)
        val unlimited = session("unlimited-offer").copy(expiresAt = Instant.DISTANT_FUTURE)
        val repository = InMemorySessionRepository(listOf(short, unlimited))
        lateinit var provider: OAuth2Provider
        val service = protocolService(sessionRepository = repository, oauth2ProviderDecorator = { delegate ->
            provider = delegate
            delegate
        })
        val before = Clock.System.now()
        val shortVisit = service.processAuthorizeRequest(provider.pushForLogin(short.sessionId), "short")
        assertEquals(302, shortVisit.status)
        assertEquals(short.expiresAt, repository.get(short.sessionId)?.externalLoginVisits?.values?.single()?.expiresAt)

        val params = provider.pushForLogin(unlimited.sessionId)
        val visit = service.processAuthorizeRequest(params, "unlimited")
        val reference = assertNotNull(visit.redirectUri).substringAfter("/external_login/")
        service.processExternalLoginInterception("https://idp.example/authorize?state=upstream", reference, "login")
        val stored = assertNotNull(repository.get(unlimited.sessionId))
        assertEquals(unlimited.expiresAt, stored.expiresAt)
        val (visitId, login) = stored.externalLoginVisits.entries.single()
        assertTrue(login.expiresAt in
            (before + DEFAULT_ISSUANCE_SESSION_LIFETIME)..(Clock.System.now() + DEFAULT_ISSUANCE_SESSION_LIFETIME))

        repository.save(stored.copy(externalLoginVisits = mapOf(visitId to login.copy(expiresAt = before))))
        assertFailsWith<IllegalArgumentException> { service.resolveExternalLoginSession(reference) }
        val denial = service.processExternalAuthorizationCallback("upstream", null, "late-denial", accessDenied = true)
        assertEquals(OAuthErrorCodes.INVALID_REQUEST, denial.parameters["error"])
        assertIs<AuthorizationRequestResult.Success>(provider.createAuthorizationRequest(params))
    }

    @Test
    fun `expired issuance session cannot be used as login reference`() = runTest {
        val expired = session("expired-login").copy(expiresAt = Clock.System.now() - 1.hours)
        assertFailsWith<IllegalArgumentException> {
            protocolService(expired).resolveExternalLoginSession(expired.loginEnvelope())
        }
    }

    private fun IssuanceSession.loginEnvelope(): String = (requireNotNull(authorizationRequest).requestForm + mapOf(
        "_issuer2_session_id" to listOf(sessionId), "_issuer2_request_id" to listOf(authorizationRequest.id),
    )).encodeExternalLoginAuthorizationParameters()

    private fun protocolService(
        vararg sessions: IssuanceSession,
        authorizationCodeRepository: AuthorizationCodeRepository = InMemoryAuthorizationCodeRepository(),
        oauth2ProviderDecorator: (OAuth2Provider) -> OAuth2Provider = { it },
        requirePar: Boolean = false,
        sessionRepository: IssuanceSessionRepository = InMemorySessionRepository(sessions.toList()),
        parRepository: PARRepository = InMemoryPARRepository(DEFAULT_ISSUANCE_SESSION_LIFETIME),
    ): OpenId4VciProtocolService {
        val serviceConfig = Issuer2ServiceConfig(baseUrl = "http://localhost", enforcePushedAuthorizationRequests = requirePar)
        val metadataConfig = Issuer2MetadataConfig()
        val profileService = CredentialProfileService(
            profilesConfig = Issuer2ProfilesConfig(),
            metadataConfig = metadataConfig,
        )
        val sessionService = IssuanceSessionService(sessionRepository)
        val typeMetadata = IssuerTypeMetadataCatalogue(
            serviceConfig, metadataConfig, InMemoryPersistence("types", Duration.INFINITE),
        ).also(catalogues::add)
        val module = OpenId4VciModule.create(
            config = serviceConfig,
            authorizationCodeRepository = authorizationCodeRepository,
            preAuthorizedCodeRepository = InMemoryPreAuthorizedCodeRepository(),
            parRepository = parRepository,
            refreshTokenRepository = InMemoryRefreshTokenRepository(),
            metadataResolver = typeMetadata,
        )
        val metadataService = MetadataService(
            serviceConfig = serviceConfig,
            metadataConfig = metadataConfig,
            typeMetadata = typeMetadata,
            profileService = profileService,
            sessionService = sessionService,
            preAuthorizedGrantAnonymousAccessSupported = module.preAuthorizedCodeIssuer.anonymousAccessSupported,
        )
        return OpenId4VciProtocolService(
            oauth2Provider = oauth2ProviderDecorator(module.oauth2Provider),
            parRepository = parRepository,
            sessionService = sessionService,
            profileService = profileService,
            metadataService = metadataService,
            notificationService = IssuanceNotificationService(),
            credentialNonceService = module.credentialNonceService,
        )
    }

    private class InMemorySessionRepository(initial: List<IssuanceSession>) : IssuanceSessionRepository {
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

    private object FailingAuthorizationCodeRepository : InMemoryAuthorizationCodeRepository() {
        override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
            error("redis://secret-host:6379 Authorization code storage failed")
        }

    }

    private companion object {
        const val STATE = "external-auth-state"
    }
}
