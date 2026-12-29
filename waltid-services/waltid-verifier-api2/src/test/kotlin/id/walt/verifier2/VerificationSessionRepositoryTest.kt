package id.walt.verifier2

import id.walt.commons.web.plugins.configureStatusPages
import id.walt.ktornotifications.WebhookDelivery
import id.walt.ktornotifications.WebhookNotifier
import id.walt.ktornotifications.core.KtorSessionNotifications.WebhookRetryPolicy
import java.nio.file.Files
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.PresentationVerificationUnavailableException
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.respondHandleDirectPostResponse
import id.walt.verifier2.data.CrossDeviceFlowSetup
import id.walt.verifier2.data.VerificationSessionUsage
import id.walt.verifier2.data.GeneralFlowConfig
import id.walt.verifier2.data.Verification2Session
import io.klogging.Level
import io.ktor.client.statement.bodyAsText
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.testApplication
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

class VerificationSessionRepositoryTest {
    @Test
    fun `create rejects duplicate session id`() = runTest {
        val repository = InMemoryVerificationSessionRepository()
        repository.create(session("duplicate"))

        assertFailsWith<DuplicateVerificationSessionException> { repository.create(session("duplicate")) }
    }

    @Test
    fun `compare and set rejects stale version`() = runTest {
        val repository = InMemoryVerificationSessionRepository()
        val initial = repository.create(session("stale"))
        repository.compareAndSet("stale", initial.version, initial.session.apply { attempted = true })

        assertFailsWith<StaleVerificationSessionException> {
            repository.compareAndSet("stale", initial.version, initial.session)
        }
    }

    @Test
    fun `concurrent updates are atomic and preserve all mutations`() = runTest {
        val repository = InMemoryVerificationSessionRepository()
        repository.create(session("concurrent"))

        coroutineScope {
            repeat(50) {
                launch { repository.update("concurrent") { statusReason = (statusReason ?: "") + "x" } }
            }
        }

        assertEquals(50, repository.get("concurrent")!!.session.statusReason!!.length)
        assertEquals(50, repository.get("concurrent")!!.version)
    }

    @Test
    fun `returned sessions cannot mutate stored snapshots`() = runTest {
        val repository = InMemoryVerificationSessionRepository()
        val created = repository.create(session("isolated"))
        created.session.status = Verification2Session.VerificationSessionStatus.FAILED

        assertEquals(Verification2Session.VerificationSessionStatus.ACTIVE, repository.get("isolated")!!.session.status)
    }

    @Test
    fun `failed parsing can restore an unchanged processing claim`() = runTest {
        val repository = InMemoryVerificationSessionRepository()
        repository.create(session("retryable"))
        val claim = repository.claimForProcessingWithOriginal("retryable")

        repository.restoreProcessingClaim(claim)

        assertEquals(Verification2Session.VerificationSessionStatus.ACTIVE, repository.get("retryable")!!.session.status)
        repository.claimForProcessing("retryable")
    }

    @Test
    fun `claim rollback never overwrites persisted processing progress`() = runTest {
        val repository = InMemoryVerificationSessionRepository()
        repository.create(session("progressed"))
        val claim = repository.claimForProcessingWithOriginal("progressed")
        repository.update("progressed") { attempted = true }

        repository.restoreProcessingClaim(claim)

        assertEquals(true, repository.get("progressed")!!.session.attempted)
    }

    @Test
    fun `processing claims exclude concurrent submissions in both modes`() = runTest {
        for (reattemptable in listOf(false, true)) {
            val repository = InMemoryVerificationSessionRepository()
            repository.create(session("exclusive").copy(reattemptable = reattemptable))
            repository.claimForProcessing("exclusive")
            assertFailsWith<VerificationSessionAlreadyUsedException> { repository.claimForProcessing("exclusive") }
        }
    }

    @Test
    fun `concurrent request fetches leave an in-flight processing claim unchanged`() = testApplication {
        val repository = InMemoryVerificationSessionRepository()
        repository.create(session("fetch-during-processing"))
        val claim = repository.claimForProcessingWithOriginal("fetch-during-processing")
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }
        coroutineScope {
            repeat(8) {
                launch {
                    assertEquals(HttpStatusCode.OK, client.get("/verification-session/fetch-during-processing/request").status)
                    assertEquals(
                        HttpStatusCode.BadRequest,
                        client.post("/verification-session/fetch-during-processing/request") {
                            contentType(ContentType.Application.FormUrlEncoded)
                            setBody("wallet_nonce=request-nonce")
                        }.status,
                        "Unsigned sessions stay on GET; request_uri POST requires a signed Request Object",
                    )
                }
            }
        }
        assertEquals(claim.claimed.version, repository.get("fetch-during-processing")!!.version)
        assertEquals(Verification2Session.VerificationSessionStatus.VALIDATING_RECEIVED_REQUEST,
            repository.get("fetch-during-processing")!!.session.status)
        repository.restoreProcessingClaim(claim)
        assertEquals(claim.original.session.status, repository.get("fetch-during-processing")!!.session.status)
    }

    @Test
    fun `failed attempts can be retried in both modes and success consumes only single use sessions`() = runTest {
        for (reattemptable in listOf(false, true)) {
            val repository = InMemoryVerificationSessionRepository()
            repository.create(session("retry").copy(reattemptable = reattemptable))
            repository.update("retry") {
                attempted = true
                status = Verification2Session.VerificationSessionStatus.FAILED
            }
            val claim = repository.claimForProcessingWithOriginal("retry")
            // Releasing a claim before an attempt is admitted leaves the stored outcome intact.
            repository.restoreProcessingClaim(claim)
            assertEquals(Verification2Session.VerificationSessionStatus.FAILED, repository.get("retry")!!.session.status)
            repository.claimForProcessing("retry")
            repository.update("retry") { status = Verification2Session.VerificationSessionStatus.SUCCESSFUL }
            if (reattemptable) repository.claimForProcessing("retry")
            else assertFailsWith<VerificationSessionAlreadyUsedException> { repository.claimForProcessing("retry") }
        }
    }

    @Test
    fun `explicit session usage controls processing claims after failure and success`() = runTest {
        for (mode in VerificationSessionUsage.entries) {
            val repository = InMemoryVerificationSessionRepository()
            repository.create(session("mode").copy(
                setup = CrossDeviceFlowSetup(core = GeneralFlowConfig(sessionUsage = mode)),
                reattemptable = mode != VerificationSessionUsage.REUSABLE,
            ))
            repository.update("mode") { attempted = true; status = Verification2Session.VerificationSessionStatus.FAILED }
            if (mode == VerificationSessionUsage.SINGLE_ATTEMPT) {
                assertFailsWith<VerificationSessionAlreadyUsedException> { repository.claimForProcessing("mode") }
            } else {
                repository.claimForProcessing("mode")
                repository.update("mode") { status = Verification2Session.VerificationSessionStatus.SUCCESSFUL }
                if (mode == VerificationSessionUsage.REUSABLE) repository.claimForProcessing("mode")
                else assertFailsWith<VerificationSessionAlreadyUsedException> { repository.claimForProcessing("mode") }
            }
        }
    }

    @Test
    fun `terminal session uses retention instead of request expiration`() = runTest {
        val repository = InMemoryVerificationSessionRepository()
        val now = Clock.System.now()
        val completed = session("completed").copy(
            expirationDate = now - 1.minutes,
            retentionDate = now + 1.minutes,
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL,
            attempted = true,
        )
        val unused = session("unused").copy(
            expirationDate = now - 1.minutes,
            retentionDate = now + 1.minutes,
        )
        val expired = session("expired").copy(
            expirationDate = now - 1.minutes,
            retentionDate = now + 1.minutes,
            status = Verification2Session.VerificationSessionStatus.EXPIRED,
        )
        repository.create(completed)
        repository.create(unused)
        repository.create(expired)

        assertNotNull(repository.get("completed"))
        assertNull(repository.get("unused"))
        assertNull(repository.get("expired"))
    }

    @Test
    fun `a session with no retention date is kept indefinitely`() = runTest {
        // Null retention is how a verifier configured to retain indefinitely is expressed. It used to be
        // impossible - the field was non-nullable - even though its documentation offered it.
        val repository = InMemoryVerificationSessionRepository()
        val kept = session("kept").copy(
            expirationDate = Clock.System.now() - 1.minutes,
            retentionDate = null,
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL,
            attempted = true,
        )
        repository.create(kept)

        assertNull(kept.persistenceExpirationDate(), "no expiry date means nothing may discard it")
        assertNotNull(repository.get("kept"))
    }

    @Test
    fun `an unused session still expires when retention is indefinite`() = runTest {
        // Retention only applies once a session has been used, so an abandoned one must not become immortal
        // just because finished sessions are kept forever.
        val repository = InMemoryVerificationSessionRepository()
        val abandoned = session("abandoned").copy(
            expirationDate = Clock.System.now() - 1.minutes,
            retentionDate = null,
        )
        repository.create(abandoned)

        assertNull(repository.get("abandoned"))
    }

    @Test
    fun `used sessions reject presentations and request fetches after expiry in both modes`() = testApplication {
        val repository = InMemoryVerificationSessionRepository()
        for (reattemptable in listOf(false, true)) {
            repository.create(session("expired-$reattemptable").copy(
                reattemptable = reattemptable,
                attempted = true,
                status = Verification2Session.VerificationSessionStatus.FAILED,
                expirationDate = Clock.System.now() - 1.minutes,
            ))
        }
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }
        for (reattemptable in listOf(false, true)) {
            val path = "/verification-session/expired-$reattemptable"
            assertEquals(HttpStatusCode.BadRequest, client.get("$path/request").status)
            assertEquals(HttpStatusCode.BadRequest, client.post("$path/request").status)
            assertEquals(HttpStatusCode.BadRequest, client.post("$path/response").status)
            assertEquals(HttpStatusCode.OK, client.get("$path/info").status)
        }
    }

    @Test
    fun `routes return 404 for missing sessions`() = testApplication {
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(InMemoryVerificationSessionRepository()) } }
        }

        assertEquals(HttpStatusCode.NotFound, client.get("/verification-session/missing/info").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/verification-session/missing/request").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/verification-session/missing/request").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/verification-session/missing/response").status)
    }

    @Test
    fun `delete route removes the session and reports 404 for a missing one`() = testApplication {
        val repository = InMemoryVerificationSessionRepository()
        repository.create(session("deletable"))
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }

        assertEquals(HttpStatusCode.NoContent, client.delete("/verification-session/deletable").status)
        assertNull(repository.get("deletable"), "the session should be gone")
        assertEquals(HttpStatusCode.NotFound, client.delete("/verification-session/deletable").status)
    }

    @Test
    fun `erasure routes remove a callback waiting for retry across restart`() = testApplication {
        val root = Files.createTempDirectory("verifier-erasure")
        val repository = InMemoryVerificationSessionRepository()
        val pending = Files.createDirectories(root.resolve("pending"))
        for (id in listOf("purged", "deleted")) {
            repository.create(session(id))
            val delivery = WebhookDelivery(
                deliveryId = id, url = "https://receiver.example", payload = """{"session":{"presentedRawData":"private"}}""",
                contentDigest = "digest", target = id, event = "credential_policy_results_available", requestId = null,
                basicAuthUser = null, basicAuthPass = null, bearerToken = null, retryPolicy = WebhookRetryPolicy(),
                enqueueOrder = 1, attemptCount = 1, createdAtEpochMilliseconds = 0,
                nextAttemptAtEpochMilliseconds = Long.MAX_VALUE, sessionOwner = id,
            )
            Files.writeString(pending.resolve("$id.json"), Json.encodeToString(delivery))
        }
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }
        WebhookNotifier.stop()
        try {
            WebhookNotifier.start(root)
            assertEquals(HttpStatusCode.NoContent, client.delete("/verification-session/purged/pii").status)
            assertEquals(false, Files.exists(pending.resolve("purged.json")))
            assertEquals(true, Files.exists(pending.resolve("deleted.json")))
            assertEquals(HttpStatusCode.NoContent, client.delete("/verification-session/deleted").status)
            assertEquals(false, Files.exists(pending.resolve("deleted.json")))
        } finally {
            WebhookNotifier.stop()
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pii route removes personal data but keeps the session and its outcome`() = testApplication {
        // The erasure counterpart to deleting: what is left has to still show that a verification happened and
        // how it ended, which is the whole reason for having both.
        val repository = InMemoryVerificationSessionRepository()
        val used = session("purgeable").copy(
            status = Verification2Session.VerificationSessionStatus.SUCCESSFUL,
            attempted = true,
        ).apply { presentedRawData = Verification2Session.PresentedRawData(
                vpToken = mapOf("stub" to listOf("a-raw-presentation")),
                state = null,
            ) }
        repository.create(used)
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }

        assertEquals(HttpStatusCode.NoContent, client.delete("/verification-session/purgeable/pii").status)

        val remaining = assertNotNull(repository.get("purgeable"), "the session itself must survive a purge")
        assertNull(remaining.session.presentedRawData, "the raw presentation is personal data")
        assertNull(remaining.session.presentedCredentials, "the presented credentials are personal data")
        assertEquals(
            Verification2Session.VerificationSessionStatus.SUCCESSFUL,
            remaining.session.status,
            "the outcome is what is being kept",
        )
    }

    @Test
    fun `purging an active attempt leaves the reusable session available and fenced from rollback`() = testApplication {
        val repository = InMemoryVerificationSessionRepository()
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }
        for (admitted in listOf(false, true)) {
            val id = "overlap-$admitted"
            repository.create(session(id).copy(reattemptable = true))
            val old = repository.claimForProcessingWithOriginal(id)
            if (admitted) repository.update(id) {
                attempted = true
                status = Verification2Session.VerificationSessionStatus.PROCESSING_FLOW
            }

            assertEquals(HttpStatusCode.NoContent, client.delete("/verification-session/$id/pii").status)
            repository.restoreProcessingClaim(old)
            val next = repository.claimForProcessingWithOriginal(id)
            assertEquals(admitted, next.original.session.attempted)
            assertEquals(
                if (admitted) Verification2Session.VerificationSessionStatus.FAILED
                else Verification2Session.VerificationSessionStatus.IN_USE,
                next.original.session.status,
            )
            assertTrue(next.original.session.webhookGeneration > old.original.session.webhookGeneration)
        }
    }

    @Test
    fun `purge before admission preserves the previous outcome and presentation ID`() = testApplication {
        val repository = InMemoryVerificationSessionRepository()
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }
        val outcomes = listOf(
            Verification2Session.VerificationSessionStatus.SUCCESSFUL,
            Verification2Session.VerificationSessionStatus.FAILED,
        )
        for (outcome in outcomes) {
            val id = "retry-purge-${outcome.name}"
            val previous = session(id).copy(
                status = outcome,
                attempted = true,
                presentationId = "previous-presentation",
                statusReason = if (outcome.successful == false) "wallet declined" else null,
                presentedRawData = Verification2Session.PresentedRawData(mapOf("stub" to listOf("previous-token")), null),
            )
            repository.create(previous)
            val retry = repository.claimForProcessingWithOriginal(id)
            assertEquals(HttpStatusCode.NoContent, client.delete("/verification-session/$id/pii").status)
            repository.restoreProcessingClaim(retry)

            val retained = repository.claimForProcessingWithOriginal(id).original.session
            assertEquals(outcome, retained.status)
            assertEquals(previous.presentationId, retained.presentationId)
            assertEquals(previous.statusReason, retained.statusReason)
            assertNull(retained.presentedRawData)
            assertTrue(retained.webhookGeneration > retry.original.session.webhookGeneration)
        }
    }

    @Test
    fun `pii route reports 404 for a missing session`() = testApplication {
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(InMemoryVerificationSessionRepository()) } }
        }

        assertEquals(HttpStatusCode.NotFound, client.delete("/verification-session/missing/pii").status)
    }

    @Test
    fun `info route returns 503 when repository is unavailable`() = testApplication {
        val unavailable = object : VerificationSessionRepository {
            override suspend fun create(session: Verification2Session) = error("unused")
            override suspend fun get(sessionId: String): VerificationSessionSnapshot? =
                throw VerificationSessionRepositoryUnavailableException("database unavailable")

            override suspend fun compareAndSet(
                sessionId: String,
                expectedVersion: Long,
                session: Verification2Session,
            ) = error("unused")
            override suspend fun delete(sessionId: String) = error("unused")
        }
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(unavailable) } }
        }

        assertEquals(HttpStatusCode.ServiceUnavailable, client.get("/verification-session/missing/info").status)
    }

    @Test
    fun `malformed direct-post response restores session for retry`() = testApplication {
        val repository = InMemoryVerificationSessionRepository()
        repository.create(session("malformed"))
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }

        val response = client.post("/verification-session/malformed/response") {
            contentType(ContentType.Application.Json)
            setBody("{")
        }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals(Verification2Session.VerificationSessionStatus.ACTIVE, repository.get("malformed")!!.session.status)
        repository.claimForProcessing("malformed")
    }

    @Test
    fun `malformed wallet responses return neutral protocol errors and release processing claims`() = testApplication {
        val repository = InMemoryVerificationSessionRepository()
        val inputs = listOf(
            ContentType.Application.Json to "{",
            ContentType.Application.FormUrlEncoded to "",
            ContentType.Application.FormUrlEncoded to "state=s&vp_token=PRIVATE-INVALID-CREDENTIAL",
            ContentType.Application.FormUrlEncoded to "state=s&response=PRIVATE-INVALID-JWE",
        )
        inputs.indices.forEach { repository.create(session("invalid-$it")) }
        application {
            install(ContentNegotiation) { json() }
            install(SSE)
            configureStatusPages()
            routing { Verifier2Service.run { registerRoute(repository) } }
        }

        inputs.forEachIndexed { index, (type, body) ->
            val response = client.post("/verification-session/invalid-$index/response") {
                contentType(type)
                setBody(body)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(
                Json.parseToJsonElement("""{"error":"invalid_request","error_description":"Invalid presentation response"}"""),
                Json.parseToJsonElement(response.bodyAsText()),
            )
            assertEquals(Verification2Session.VerificationSessionStatus.ACTIVE, repository.get("invalid-$index")!!.session.status)
            repository.claimForProcessing("invalid-$index")
        }
    }

    @Test
    fun `verification outages keep 503 without exposing internal details`() = testApplication {
        var cleanupCalls = 0
        val errorId = kotlin.uuid.Uuid.random()
        application {
            install(ContentNegotiation) { json() }
            routing {
                post("/response") {
                    call.respondHandleDirectPostResponse(
                        verificationSession = session("outage"),
                        updateSessionCallback = { _, _, _ ->
                            throw PresentationVerificationUnavailableException(errorId, IllegalStateException("PRIVATE database failure"))
                        },
                        failSessionCallback = { _, _, _ -> error("unused") },
                        beforeRespond = { _: Boolean -> cleanupCalls++ },
                    )
                }
            }
        }
        val (response, logs) = VerifierLogCapture.record {
            client.post("/response") {
                contentType(ContentType.Application.FormUrlEncoded)
                setBody("error=access_denied")
            }
        }
        logs.assertOmits("PRIVATE database failure")
        assertTrue(logs.any { it.level == Level.WARN && "errorId=$errorId" in it.message })
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertEquals(
            Json.parseToJsonElement("""{"error":"temporarily_unavailable","error_description":"Verification temporarily unavailable"}"""),
            Json.parseToJsonElement(response.bodyAsText()),
        )
        assertEquals(errorId.toString(), response.headers["X-Error-Id"])
        assertEquals(1, cleanupCalls)
    }

    private fun session(id: String) = Verification2Session(
        id = id,
        setup = CrossDeviceFlowSetup(
            core = GeneralFlowConfig(
                dcqlQuery = Json.decodeFromString(
                    """{"credentials":[{"id":"stub","format":"dc+sd-jwt","meta":{"vct_values":["https://example.com/stub"]}}]}"""
                ),
            ),
        ),
        authorizationRequest = AuthorizationRequest(clientId = "https://verifier.example.com"),
        authorizationRequestUrl = Url("openid4vp://authorize?client_id=test"),
        requestMode = Verification2Session.RequestMode.URL_ENCODED,
        status = Verification2Session.VerificationSessionStatus.ACTIVE,
    )
}
