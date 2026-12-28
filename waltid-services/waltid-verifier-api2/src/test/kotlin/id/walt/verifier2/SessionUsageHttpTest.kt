package id.walt.verifier2

import id.walt.commons.config.ConfigManager
import id.walt.commons.config.statics.RunConfiguration
import id.walt.commons.featureflag.CommonsFeatureCatalog
import id.walt.commons.featureflag.FeatureManager
import id.walt.commons.featureflag.OptionalFeature
import id.walt.commons.featureflag.ServiceFeatureCatalog
import id.walt.commons.web.plugins.configureStatusPages
import id.walt.crypto.keys.jwk.JWKKey
import id.walt.dcql.models.CredentialFormat
import id.walt.dcql.models.CredentialQuery
import id.walt.dcql.models.DcqlQuery
import id.walt.dcql.models.meta.NoMeta
import id.walt.ktornotifications.SseNotifier
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.SessionEvent
import id.walt.verifier2.data.SessionFailure
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.VerificationSessionSetup
import id.walt.verifier2.data.VerificationSessionUsage
import id.walt.verifier2.handlers.sessioncreation.VerificationSessionCreationResponse
import io.klogging.Level
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation as ClientContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.formUrlEncode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.deleteIfExists
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SessionUsageHttpTest {
    private val files = mutableListOf<Path>()
    private val repository = InMemoryVerificationSessionRepository()

    @AfterTest
    fun cleanup() {
        for (id in listOf("verifier-service", "web")) System.clearProperty("config.file.$id")
        FeatureManager.preclear()
        ConfigManager.preclear()
        files.forEach { it.deleteIfExists() }
    }

    private suspend fun ApplicationTestBuilder.service(): HttpClient {
        for ((id, contents) in mapOf(
            "verifier-service" to """
                clientId = "verifier"
                urlPrefix = "http://localhost/verification-session"
                urlHost = "openid4vp://authorize"
            """.trimIndent(),
            "web" to "humanReadableResultEncoding = false",
        )) {
            val file = Files.createTempFile("wal1662-$id", ".conf")
            files.add(file)
            Files.writeString(file, contents)
            System.setProperty("config.file.$id", file.toString())
        }
        ConfigManager.preclear()
        FeatureManager.preclear()
        FeatureManager.registerCatalog(object : ServiceFeatureCatalog {
            override val baseFeatures = listOf(CommonsFeatureCatalog.webFeature, OSSVerifier2FeatureCatalog.verifierService)
            override val optionalFeatures = emptyList<OptionalFeature>()
        })
        RunConfiguration.args = emptyArray()
        RunConfiguration.configArgs = emptyArray()
        FeatureManager.load(emptyMap())
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }
        return createClient { install(ClientContentNegotiation) { json() } }
    }

    private suspend fun stored(id: String): Verification2Session = assertNotNull(repository.get(id)).session

    @Test
    fun `wallet errors close strict sessions while other modes permit another attempt`() = testApplication {
        val http = service()
        for (mode in VerificationSessionUsage.entries) {
            val setup: VerificationSessionSetup = CrossDeviceFlowSetup(core = GeneralFlowConfig(sessionUsage = mode))
            val createdResponse = http.post("/verification-session/create") { contentType(ContentType.Application.Json); setBody(setup) }
            assertEquals(HttpStatusCode.OK, createdResponse.status)
            val id = createdResponse.body<VerificationSessionCreationResponse>().sessionId
            val request = http.get("/verification-session/$id/request").body<AuthorizationRequest>()
            assertEquals(HttpStatusCode.BadRequest, http.post("/verification-session/$id/response") {
                contentType(ContentType.Application.FormUrlEncoded); setBody("error=access_denied&state=wrong-state")
            }.status)
            assertFalse(stored(id).attempted)
            val form = listOf("error" to "access_denied", "state" to requireNotNull(request.state)).formUrlEncode()
            assertEquals(HttpStatusCode.OK, http.post("/verification-session/$id/response") {
                contentType(ContentType.Application.FormUrlEncoded); setBody(form)
            }.status)
            val failed = stored(id)
            assertEquals(Verification2Session.VerificationSessionStatus.FAILED, failed.status)
            assertEquals(mode, failed.sessionUsage)
            val retry = http.post("/verification-session/$id/response") {
                contentType(ContentType.Application.FormUrlEncoded); setBody(form)
            }
            assertEquals(if (mode == VerificationSessionUsage.SINGLE_ATTEMPT) HttpStatusCode.Conflict else HttpStatusCode.OK, retry.status)
            assertEquals(if (mode == VerificationSessionUsage.SINGLE_ATTEMPT) HttpStatusCode.BadRequest else HttpStatusCode.OK,
                http.get("/verification-session/$id/request").status)
            if (mode == VerificationSessionUsage.SINGLE_ATTEMPT) {
                assertEquals(failed.presentationId, stored(id).presentationId)
                assertEquals(failed.failure, stored(id).failure)
            }
            assertEquals(HttpStatusCode.OK, http.get("/verification-session/$id/info").status)
        }
    }

    @Test
    fun `only a valid encrypted wallet error claims a strict session`() = testApplication {
        val http = service()
        val setup: VerificationSessionSetup = CrossDeviceFlowSetup(core = GeneralFlowConfig(
            clientId = "redirect_uri",
            encryptedResponse = true,
            sessionUsage = VerificationSessionUsage.SINGLE_ATTEMPT,
        ))
        val id = http.post("/verification-session/create") { contentType(ContentType.Application.Json); setBody(setup) }
            .body<VerificationSessionCreationResponse>().sessionId
        val request = http.get("/verification-session/$id/request").body<AuthorizationRequest>()
        val state = requireNotNull(request.state)
        val jwk = requireNotNull(request.clientMetadata?.jwks).keys.single()
        val key = JWKKey.importJWK(jwk.toString()).getOrThrow()
        val events = SseNotifier.getSseFlow(id)
        val walletErrorEvent = SessionEvent.wallet_error_response_received.name
        suspend fun encrypted(json: String) = "response=" + key.encryptJwe(json.encodeToByteArray(), "A128GCM")
        suspend fun submit(form: String) = http.post("/verification-session/$id/response") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(form)
        }

        val refusal = encrypted("""{"error":"access_denied","state":"$state"}""")
        val tag = refusal.substringAfterLast('.')
        val badTag = (if (tag.first() == 'A') "B" else "A") + tag.drop(1)
        for ((reason, form) in listOf(
            "wrong inner state" to (encrypted("""{"error":"access_denied","state":"other"}""") + "&state=$state"),
            "missing state" to encrypted("""{"error":"access_denied"}"""),
            "non-string error" to encrypted("""{"error":false,"state":"$state"}"""),
            "empty error" to encrypted("""{"error":"","state":"$state"}"""),
            "invalid error characters" to encrypted("""{"error":"access_denied\n","state":"$state"}"""),
            "invalid description" to encrypted("""{"error":"access_denied","error_description":{},"state":"$state"}"""),
            "duplicate error with valid value last" to encrypted(
                """{"error":false,"error":"access_denied","state":"$state"}"""
            ),
            "duplicate state with matching value first" to encrypted(
                """{"error":"access_denied","state":"$state","\u0073tate":"other"}"""
            ),
            "duplicate state with matching value last" to encrypted(
                """{"error":"access_denied","\u0073tate":"other","state":"$state"}"""
            ),
            "mixed inner result" to encrypted("""{"error":"access_denied","vp_token":{},"state":"$state"}"""),
            "mixed outer result" to "$refusal&error=access_denied&state=$state",
            "duplicate envelope" to "$refusal&$refusal",
            "invalid authentication tag" to refusal.replaceAfterLast('.', badTag),
        )) {
            assertEquals(HttpStatusCode.BadRequest, submit(form).status, reason)
            assertFalse(stored(id).attempted, reason)
            assertTrue(events.replayCache.none { it.event == walletErrorEvent }, reason)
        }

        val marker = "synthetic-decrypted-marker"
        val encryptedForm = encrypted("""{"error":"access_denied","error_description":"$marker","state":"$state",}""")
        val (malformed, debugEvents) = VerifierLogCapture.record { submit(encryptedForm) }
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        assertEquals(
            mapOf("error" to "invalid_request", "error_description" to "Invalid presentation response"),
            malformed.body<Map<String, String>>(),
        )
        val stackTrace = assertNotNull(debugEvents.single { it.message == "Invalid presentation response" }.stackTrace)
        assertTrue("MalformedEncryptedResponse: Invalid JSON in encrypted response" in stackTrace)
        assertFalse("Caused by:" in stackTrace)
        debugEvents.assertOmits(marker, encryptedForm.substringAfter("="))
        assertFalse(stored(id).attempted)
        assertTrue(events.replayCache.none { it.event == walletErrorEvent })

        assertEquals(HttpStatusCode.OK, submit(refusal).status)
        assertEquals("access_denied", assertIs<SessionFailure.WalletErrorResponse>(stored(id).failure).error)
        assertEquals(1, events.replayCache.count { it.event == walletErrorEvent })
        assertEquals(HttpStatusCode.Conflict, submit(refusal).status)
    }

    @Test
    fun `malformed and rejected direct posts keep wallet input out of diagnostics`() = testApplication {
        val http = service()
        val setup: VerificationSessionSetup = CrossDeviceFlowSetup(core = GeneralFlowConfig(
            dcqlQuery = DcqlQuery(listOf(CredentialQuery(id = "credential", format = CredentialFormat.JWT_VC_JSON, meta = NoMeta))),
        ))
        val id = http.post("/verification-session/create") { contentType(ContentType.Application.Json); setBody(setup) }
            .body<VerificationSessionCreationResponse>().sessionId
        val state = requireNotNull(http.get("/verification-session/$id/request").body<AuthorizationRequest>().state)
        suspend fun submit(token: String) = http.post("/verification-session/$id/response") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(listOf("vp_token" to token, "state" to state, "id_token" to "private-id-token").formUrlEncode())
        }

        val (_, logs) = VerifierLogCapture.record {
            assertEquals(HttpStatusCode.BadRequest, submit("private-malformed-vp").status)
            assertEquals(HttpStatusCode.BadRequest, http.post("/verification-session/$id/response") {
                contentType(ContentType.Application.Json)
                setBody("""{"data":"private-json-body"}""")
            }.status)
            assertFalse(stored(id).attempted)
            assertEquals(HttpStatusCode.BadRequest, submit("""{"private-query":["private-presentation"]}""").status)
            assertEquals(Verification2Session.VerificationSessionStatus.FAILED, stored(id).status)
        }
        logs.assertOmits("private-malformed-vp", "private-id-token", "private-json-body", "private-query", "private-presentation")
        assertTrue(logs.any {
            it.level == Level.INFO && "Could not parse vp_token" in it.message && "exception=" in it.message
        })
        assertTrue(logs.any { it.level == Level.TRACE && "Parsed vp_token" in it.message && "queries=1" in it.message })
        assertTrue(logs.any { it.level == Level.WARN && "Rejecting vp_token" in it.message })
        assertTrue(logs.any { it.level == Level.DEBUG && "Presentation rejected" in it.message })
    }

    @Test
    fun `an admitted invalid credential consumes a strict session`() = testApplication {
        val http = service()
        val setup: VerificationSessionSetup = CrossDeviceFlowSetup(core = GeneralFlowConfig(
            sessionUsage = VerificationSessionUsage.SINGLE_ATTEMPT,
            dcqlQuery = DcqlQuery(listOf(CredentialQuery(id = "credential", format = CredentialFormat.JWT_VC_JSON, meta = NoMeta))),
        ))
        val id = http.post("/verification-session/create") { contentType(ContentType.Application.Json); setBody(setup) }
            .body<VerificationSessionCreationResponse>().sessionId
        val request = http.get("/verification-session/$id/request").body<AuthorizationRequest>()
        val body = listOf("vp_token" to """{"credential":["not-a-credential"]}""", "state" to requireNotNull(request.state)).formUrlEncode()
        val (response, logs) = VerifierLogCapture.record {
            http.post("/verification-session/$id/response") {
                contentType(ContentType.Application.FormUrlEncoded); setBody(body)
            }
        }
        assertEquals(HttpStatusCode.BadRequest, response.status)
        logs.assertOmits("not-a-credential")
        assertTrue(logs.any { it.level == Level.WARN && "could not parse presentation" in it.message && "exception=" in it.message })
        assertEquals(Verification2Session.VerificationSessionStatus.FAILED, stored(id).status)
        assertEquals(HttpStatusCode.Conflict, http.post("/verification-session/$id/response") {
            contentType(ContentType.Application.FormUrlEncoded); setBody(body)
        }.status)
    }

    @Test
    fun `unknown policies and sessions return client errors`() = testApplication {
        val http = service()
        assertEquals(HttpStatusCode.BadRequest, http.post("/verification-session/create") {
            contentType(ContentType.Application.Json)
            setBody("""{"flow_type":"cross_device","core_flow":{"session_usage":"unknown"}}""")
        }.status)
        assertEquals(HttpStatusCode.NotFound, http.post("/verification-session/missing/response").status)
    }
}
