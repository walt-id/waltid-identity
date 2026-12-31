package id.walt.ktorauthnz.methods

import id.walt.crypto2.CryptoRuntime
import id.walt.crypto2.jose.CompactJws
import id.walt.crypto2.jose.JwsAlgorithm
import id.walt.crypto2.keys.EcCurve
import id.walt.crypto2.keys.KeyId
import id.walt.crypto2.keys.KeySpec
import id.walt.crypto2.keys.KeyUsage
import id.walt.crypto2.keys.toPublicJwk
import id.walt.crypto2.providers.GenerateSoftwareKeyRequest
import id.walt.crypto2.providers.cryptography.defaultSoftwareKeyProviders
import id.walt.ktorauthnz.AuthContext
import id.walt.ktorauthnz.KtorAuthnzManager
import id.walt.ktorauthnz.accounts.EditableAccountStore
import id.walt.ktorauthnz.accounts.RegisteredAccount
import id.walt.ktorauthnz.accounts.identifiers.methods.AccountIdentifier
import id.walt.ktorauthnz.auth.ktorAuthnz
import id.walt.ktorauthnz.ephemeral.InMemoryExpiringStore
import id.walt.ktorauthnz.flows.AuthFlow
import id.walt.ktorauthnz.methods.storeddata.AuthMethodStoredData
import id.walt.ktorauthnz.sessions.AuthSessionInformation
import id.walt.ktorauthnz.sessions.SessionStore
import id.walt.ktorauthnz.sessions.SessionTokenCookieHandler
import id.walt.ktorauthnz.sessions.AuthSessionNextStepRedirectData
import id.walt.ktorauthnz.sessions.AuthSessionStatus
import id.walt.ktorauthnz.sessions.InMemorySessionStore
import id.walt.ktorauthnz.tokens.TokenHandler
import id.walt.ktorauthnz.tokens.ktorauthnztoken.KtorAuthNzTokenHandler
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.auth.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.uuid.Uuid

/** A full OIDC login against a mock identity provider on a local port. */
class OidcLoginTest {

    private val clientId = "authnz-test-client"

    /** Accounts by identifier; account ids are whatever the library hands to [addAccountIdentifierToAccount]. */
    private object Accounts : EditableAccountStore {
        val byIdentifier = ConcurrentHashMap<AccountIdentifier, String>()
        override suspend fun addAccountIdentifierToAccount(accountId: String, newAccountIdentifier: AccountIdentifier) {
            byIdentifier[newAccountIdentifier] = accountId
        }
        override suspend fun lookupAccountUuid(identifier: AccountIdentifier) = byIdentifier[identifier]
        override suspend fun removeAccountIdentifierFromAccount(accountIdentifier: AccountIdentifier) {}
        override suspend fun addAccountIdentifierStoredData(accountIdentifier: AccountIdentifier, method: String, data: AuthMethodStoredData) {}
        override suspend fun addAccountStoredData(accountId: String, method: String, data: AuthMethodStoredData) {}
        override suspend fun updateAccountIdentifierStoredData(accountIdentifier: AccountIdentifier, method: String, data: AuthMethodStoredData) {}
        override suspend fun updateAccountStoredData(accountId: String, method: String, data: AuthMethodStoredData) {}
        override suspend fun deleteAccountIdentifierStoredData(accountIdentifier: AccountIdentifier, method: String) {}
        override suspend fun deleteAccountStoredData(accountId: String, method: String) {}
        override suspend fun lookupStoredDataForAccount(accountId: String, method: AuthenticationMethod) = null
        override suspend fun lookupStoredDataForAccountIdentifier(identifier: AccountIdentifier, method: AuthenticationMethod) = null
        override suspend fun hasStoredDataFor(identifier: AccountIdentifier, method: AuthenticationMethod) = false
    }

    /** A mock IdP: discovery, token (ID token for [subject], with [sid] if set), userinfo, JWKS, end session. */
    private inner class MockIdp {
        var subject = "12345"
        /** The ID token's `sub`, if not [subject]. */
        var subjectClaim: JsonElement? = null
        var sid: JsonElement? = null
        /** Further claims of the ID token. */
        var idTokenClaims = JsonObject(emptyMap())
        var nonce = ""
        /** The userinfo response, if not the usual one for [subject]. */
        var userInfo: JsonObject? = null

        /** A back-channel logout token for the session [sid], signed like the ID tokens. */
        suspend fun logoutToken(sid: JsonElement): String {
            val now = Clock.System.now().epochSeconds
            return CompactJws.sign(
                payload = buildJsonObject {
                    put("iss", "http://127.0.0.1:${port()}")
                    put("aud", clientId)
                    put("iat", now)
                    put("exp", now + 300)
                    put("jti", Uuid.random().toString())
                    putJsonObject("events") { putJsonObject("http://schemas.openid.net/event/backchannel-logout") {} }
                    put("sid", sid)
                }.toString().encodeToByteArray(),
                key = key,
                algorithm = JwsAlgorithm.ES256,
                protectedHeader = buildJsonObject { put("kid", "idp-key") },
            )
        }

        private val key = runBlocking {
            CryptoRuntime(defaultSoftwareKeyProviders()).generateSoftwareKey(
                GenerateSoftwareKeyRequest(KeyId("idp-key"), KeySpec.Ec(EcCurve.P256), setOf(KeyUsage.SIGN, KeyUsage.VERIFY))
            )
        }
        private val publicJwk = runBlocking {
            Json.parseToJsonElement(
                key.capabilities.publicKeyExporter!!.exportPublicKey().toPublicJwk(key.spec).data.toByteArray().decodeToString()
            ).jsonObject.let { JsonObject(it + ("kid" to JsonPrimitive("idp-key"))) }
        }

        private val port = java.net.ServerSocket(0).use { it.localPort }

        val server = embeddedServer(CIO, port = port) {
            install(ContentNegotiation) { json() }
            routing {
                get("/.well-known/openid-configuration") {
                    val base = "http://127.0.0.1:${port()}"
                    call.respond(buildJsonObject {
                        put("issuer", base)
                        put("authorization_endpoint", "$base/authorize")
                        put("token_endpoint", "$base/token")
                        put("userinfo_endpoint", "$base/userinfo")
                        put("jwks_uri", "$base/jwks")
                        put("end_session_endpoint", "$base/logout")
                        putJsonArray("id_token_signing_alg_values_supported") { add("ES256") }
                    })
                }
                post("/token") {
                    val now = Clock.System.now().epochSeconds
                    val idToken = CompactJws.sign(
                        payload = buildJsonObject {
                            put("iss", "http://127.0.0.1:${port()}")
                            put("aud", clientId)
                            put("sub", subjectClaim ?: JsonPrimitive(subject))
                            put("nonce", nonce)
                            put("iat", now)
                            put("exp", now + 300)
                            sid?.let { put("sid", it) }
                            idTokenClaims.forEach { (name, value) -> put(name, value) }
                        }.toString().encodeToByteArray(),
                        key = key,
                        algorithm = JwsAlgorithm.ES256,
                        protectedHeader = buildJsonObject { put("kid", "idp-key") },
                    )
                    call.respond(buildJsonObject {
                        put("id_token", idToken); put("access_token", "at"); put("token_type", "Bearer")
                    })
                }
                get("/userinfo") { call.respond(userInfo ?: buildJsonObject { put("sub", subject) }) }
                get("/jwks") { call.respond(buildJsonObject { putJsonArray("keys") { add(publicJwk) } }) }
            }
        }.start(wait = false)

        fun port() = port
    }

    private lateinit var idp: MockIdp

    @BeforeTest
    fun setUp() {
        idp = MockIdp()
        Accounts.byIdentifier.clear()
        KtorAuthnzManager.accountStore = Accounts
        KtorAuthnzManager.sessionStore = InMemorySessionStore()
        KtorAuthnzManager.expiringStore = InMemoryExpiringStore()
        KtorAuthnzManager.tokenHandler = KtorAuthNzTokenHandler()
        KtorAuthnzManager.onAccountRegistered = null
    }

    @AfterTest
    fun tearDown() {
        KtorAuthnzManager.onAccountRegistered = null
        idp.server.stop()
    }

    private fun oidcTest(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val flow = AuthFlow.fromConfig(
            """
            {"method": "oidc", "success": true, "config": {
               "openIdConfigurationUrl": "http://127.0.0.1:${idp.port()}/.well-known/openid-configuration",
               "clientId": "$clientId", "clientSecret": "secret",
               "callbackUri": "http://localhost/oidc-flow/oidc/callback",
               "postLogoutRedirectUri": "http://localhost/bye"}}
            """.trimIndent()
        )
        application {
            install(io.ktor.server.plugins.contentnegotiation.ContentNegotiation) { json() }
            install(Authentication) { ktorAuthnz("ktor-authnz") {} }
            routing {
                route("oidc-flow") {
                    registerAuthenticationMethod(OIDC, {
                        AuthContext(sessionId = parameters["sessionId"], implicitSessionGeneration = true, initialFlow = flow)
                    })
                }
            }
        }
        block()
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** Runs the login up to the IdP's callback; a failure in the callback may reach the test as an exception. */
    private suspend fun ApplicationTestBuilder.callback(): Result<HttpResponse> {
        val started = json.decodeFromString<AuthSessionInformation>(client.get("/oidc-flow/oidc/auth").bodyAsText())
        val authUrl = (started.nextStep as AuthSessionNextStepRedirectData).url
        idp.nonce = assertNotNull(authUrl.parameters["nonce"])
        val state = assertNotNull(authUrl.parameters["state"])
        return runCatching { client.get("/oidc-flow/oidc/callback?code=c&state=$state") }
    }

    /** Runs the login and returns the finished session information. */
    private suspend fun ApplicationTestBuilder.login(): AuthSessionInformation {
        val callback = callback().getOrThrow()
        assertEquals(HttpStatusCode.OK, callback.status, callback.bodyAsText())
        return json.decodeFromString<AuthSessionInformation>(callback.bodyAsText())
    }

    @Test
    fun `a new OIDC identity gets a fresh account id, not the IdP subject`() = oidcTest {
        idp.subject = "not-a-uuid-subject"
        val first = login()
        assertEquals(AuthSessionStatus.SUCCESS, first.status)

        val accountId = Accounts.byIdentifier.values.single()
        assertNotEquals(idp.subject, accountId)
        Uuid.parse(accountId) // a store-format id

        login()
        assertEquals(listOf(accountId), Accounts.byIdentifier.values.toList(), "the same identity logs into the same account")
    }

    @Test
    fun `userinfo for another or no subject fails the login`() = oidcTest {
        for (userInfo in listOf(buildJsonObject { put("sub", "someone-else") }, buildJsonObject { put("email", "a@example.org") })) {
            idp.userInfo = userInfo
            val callback = callback()
            callback.onSuccess { assertNotEquals(HttpStatusCode.OK, it.status, "$userInfo: ${it.bodyAsText()}") }
                .onFailure { assertEquals("UserInfo subject does not match the ID token subject.", it.message, "$userInfo") }
            assertTrue(Accounts.byIdentifier.isEmpty(), "$userInfo: no account is created")
        }
    }

    @Test
    fun `an ID token subject that is not a string fails the login, even if userinfo has its text`() = oidcTest {
        for (subject in listOf(JsonPrimitive(123), JsonPrimitive(true), JsonNull)) {
            idp.subjectClaim = subject
            idp.userInfo = buildJsonObject { put("sub", subject.content) }
            val callback = callback()
            callback.onSuccess { assertNotEquals(HttpStatusCode.OK, it.status, "$subject: ${it.bodyAsText()}") }
                .onFailure { assertEquals("ID Token 'sub' claim is missing or not a string.", it.message, "$subject") }
            assertTrue(Accounts.byIdentifier.isEmpty(), "$subject: no account is created")
        }
    }

    @Test
    fun `a new account is registered with the ID token claims and the userinfo claims it lacks`() = oidcTest {
        var registered: RegisteredAccount? = null
        KtorAuthnzManager.onAccountRegistered = { registered = it }
        idp.idTokenClaims = buildJsonObject { put("name", "From the ID token"); put("email_verified", false) }
        idp.userInfo = buildJsonObject { put("sub", idp.subject); put("name", "From userinfo"); put("given_name", "Given") }

        login()

        val details = assertNotNull(registered?.details)
        assertEquals("From the ID token", details["name"]?.jsonPrimitive?.content)
        assertEquals("Given", details["given_name"]?.jsonPrimitive?.content)
        assertEquals(false, details["email_verified"]?.jsonPrimitive?.boolean)
        assertEquals(idp.subject, details["sub"]?.jsonPrimitive?.content)
    }

    @Test
    fun `a new account's email comes with the verification of its own source`() = oidcTest {
        var registered: RegisteredAccount? = null
        KtorAuthnzManager.onAccountRegistered = { registered = it }
        idp.idTokenClaims = buildJsonObject { put("email_verified", true) }
        idp.userInfo = buildJsonObject { put("sub", idp.subject); put("email", "a@x.example"); put("email_verified", false) }

        login()

        val details = assertNotNull(registered?.details)
        assertEquals("a@x.example", details["email"]?.jsonPrimitive?.content)
        assertEquals(false, details["email_verified"]?.jsonPrimitive?.boolean, "the ID token's flag is not about userinfo's address")
    }

    @Test
    fun `the IdP may omit sid`() = oidcTest {
        idp.sid = null
        assertEquals(AuthSessionStatus.SUCCESS, login().status)
    }

    @Test
    fun `a sid that is not a string names no session`() = oidcTest {
        suspend fun backchannelLogout(sid: JsonElement): Result<HttpResponse> {
            val logoutToken = idp.logoutToken(sid)
            return runCatching { client.submitForm("/oidc-flow/oidc/logout/backchannel", parameters { append("logout_token", logoutToken) }) }
        }
        val tokens = KtorAuthnzManager.tokenHandler

        // In the logout token: the session that the string "123" names is not logged out by the number 123.
        idp.sid = JsonPrimitive("123")
        val token = assertNotNull(login().token)
        backchannelLogout(JsonPrimitive(123)).onSuccess { assertNotEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }
        assertTrue(tokens.validateToken(token), "a numeric sid in the logout token logged the session out")
        assertEquals(HttpStatusCode.OK, backchannelLogout(JsonPrimitive("123")).getOrThrow().status)
        assertFalse(tokens.validateToken(token), "the string sid logs the session out")

        // In the ID token: a numeric sid is no session id, so no logout token can name the session.
        idp.sid = JsonPrimitive(456)
        val other = assertNotNull(login().token)
        backchannelLogout(JsonPrimitive("456")).onSuccess { assertNotEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }
        assertTrue(tokens.validateToken(other), "a numeric sid in the ID token named the session")
    }

    @Test
    fun `RP-initiated logout names the client and the post-logout redirect`() = oidcTest {
        val token = assertNotNull(login().token)
        val logout = client.get("/oidc-flow/oidc/logout") { bearerAuth(token) }
        val endSessionUrl = Url(assertNotNull(json.parseToJsonElement(logout.bodyAsText()).jsonObject["end_session_url"]).jsonPrimitive.content)

        assertEquals(clientId, endSessionUrl.parameters["client_id"])
        assertEquals("http://localhost/bye", endSessionUrl.parameters["post_logout_redirect_uri"])
        assertTrue(endSessionUrl.parameters["id_token_hint"] != null)
    }

    @Test
    fun `RP-initiated logout that cannot be recorded is reported and keeps the cookie, and a retry logs out`() = oidcTest {
        val token = assertNotNull(login().token)
        val tokens = KtorAuthnzManager.tokenHandler
        var recordingFails = true
        KtorAuthnzManager.tokenHandler = object : TokenHandler by tokens {
            override suspend fun dropToken(token: String) {
                if (recordingFails) throw IllegalStateException("revocation storage unavailable")
                tokens.dropToken(token)
            }
        }

        val failed = client.get("/oidc-flow/oidc/logout") { bearerAuth(token) }
        assertEquals(HttpStatusCode.ServiceUnavailable, failed.status, failed.bodyAsText())
        assertEquals("logout_failed", json.parseToJsonElement(failed.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content)
        assertTrue(failed.headers.getAll(HttpHeaders.SetCookie).isNullOrEmpty(), "the session is still valid, so is its cookie")
        assertTrue(KtorAuthnzManager.tokenHandler.validateToken(token))

        recordingFails = false
        val retried = client.get("/oidc-flow/oidc/logout") { bearerAuth(token) }
        assertEquals(HttpStatusCode.OK, retried.status, retried.bodyAsText())
        assertEquals("logged_out", json.parseToJsonElement(retried.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content)
        assertFalse(KtorAuthnzManager.tokenHandler.validateToken(token))
    }

    @Test
    fun `session read failure preserves the cookie for a retry`() = oidcTest {
        val token = assertNotNull(login().token)
        val sessions = KtorAuthnzManager.sessionStore
        suspend fun logout() = client.get("/oidc-flow/oidc/logout") {
            cookie(SessionTokenCookieHandler.cookieName, token)
        }

        KtorAuthnzManager.sessionStore = object : SessionStore by sessions {
            override suspend fun findSessionById(sessionId: String) = super<SessionStore>.findSessionById(sessionId)
            override suspend fun resolveSessionById(sessionId: String) = error("store unavailable")
        }
        val failed = try {
            logout()
        } finally {
            KtorAuthnzManager.sessionStore = sessions
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, failed.status)
        assertEquals("logout_failed", json.parseToJsonElement(failed.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content)
        assertTrue(failed.headers.getAll(HttpHeaders.SetCookie).isNullOrEmpty())
        assertTrue(KtorAuthnzManager.tokenHandler.validateToken(token))

        val retried = logout()
        assertEquals(HttpStatusCode.OK, retried.status)
        assertEquals("logged_out", json.parseToJsonElement(retried.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content)
        assertTrue(retried.headers.getAll(HttpHeaders.SetCookie).orEmpty().any { it.startsWith("${SessionTokenCookieHandler.cookieName}=;") })
        assertFalse(KtorAuthnzManager.tokenHandler.validateToken(token))
    }

    @Test
    fun `a login without local session data must be inactive before logout succeeds`() = oidcTest {
        val token = assertNotNull(login().token)
        val tokens = KtorAuthnzManager.tokenHandler
        val sessionId = tokens.getTokenSessionId(token)
        KtorAuthnzManager.sessionStore = InMemorySessionStore()
        var active = true
        var canRevoke = false
        KtorAuthnzManager.tokenHandler = object : TokenHandler by tokens {
            override suspend fun resolveTokenToSession(token: String) = super<TokenHandler>.resolveTokenToSession(token)
            override suspend fun getTokenSessionId(token: String) = sessionId
            override suspend fun validateToken(token: String) = active
            override suspend fun dropToken(token: String) {
                if (canRevoke) active = false
            }
        }
        suspend fun logout() = client.get("/oidc-flow/oidc/logout") { bearerAuth(token) }

        val failed = logout()
        assertEquals(HttpStatusCode.ServiceUnavailable, failed.status)
        assertTrue(failed.headers.getAll(HttpHeaders.SetCookie).isNullOrEmpty())
        canRevoke = true
        assertEquals(HttpStatusCode.OK, logout().status)
        assertFalse(active)
        assertEquals(HttpStatusCode.OK, logout().status)
    }

    @Test
    fun `RP-initiated logout terminates the local session when the IdP cannot be reached`() = oidcTest {
        val token = assertNotNull(login().token)
        idp.server.stop()
        OIDC.configurationCache.clear() // discovery from the login would otherwise answer

        val logout = client.get("/oidc-flow/oidc/logout") { bearerAuth(token) }

        assertEquals(HttpStatusCode.OK, logout.status, logout.bodyAsText())
        val body = json.parseToJsonElement(logout.bodyAsText()).jsonObject
        assertEquals("logged_out", body["status"]?.jsonPrimitive?.content)
        assertEquals(null, body["end_session_url"])
        assertFalse(KtorAuthnzManager.tokenHandler.validateToken(token))
    }
}
