
package id.walt.verifier2

import id.walt.commons.web.respondEventStream
import id.walt.commons.featureflag.CommonsFeatureCatalog
import id.walt.commons.featureflag.FeatureManager
import id.walt.verifier2.data.externalReaderOutcomeUpdate
import id.walt.verifier2.data.ExternalReaderDeviceResponse
import id.walt.verifier2.handlers.ExternalReaderVerification
import id.walt.errors.ClientRequestException
import io.ktor.server.plugins.BadRequestException
import id.walt.policies2.vc.policies.PolicyExecutionContext
import id.walt.policies2.vc.policies.StatusDecisionObserver
import id.walt.commons.config.ConfigManager
import id.walt.commons.fetchBinaryFile
import id.walt.commons.web.WebException
import id.walt.commons.web.plugins.httpJson
import id.walt.commons.web.plugins.publicCorsRoute
import id.walt.crypto.utils.Base64Utils.encodeToBase64
import id.walt.ktornotifications.WebhookNotifier
import id.walt.ktornotifications.KtorNotifications.notifySessionUpdate
import id.walt.ktornotifications.SseNotifier
import id.walt.ktornotifications.WebhookDestinationNotAllowedException
import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.transactiondata.TransactionDataProfileResponse
import id.walt.verifier.openid.transactiondata.toResponse
import id.walt.verifier.openid.transactiondata.TransactionDataProfilesConfig
import id.walt.verifier2.data.SessionEvent
import id.walt.verifier2.data.Verification2Session
import id.walt.verifier2.data.Verification2Session.VerificationSessionStatus
import id.walt.verifier2.data.VerificationSessionSetup
import id.walt.verifier2.data.Verifier2SessionUpdate
import id.walt.verifier2.handlers.authrequest.Verifier2AuthorizationRequestHandler.respondAuthorizationRequest
import id.walt.verifier2.handlers.authrequest.Verifier2RequestUriPostHandler.respondRequestUriPost
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.PresentationRejectionException
import id.walt.verifier2.handlers.vpresponse.Verifier2VPDirectPostHandler.respondHandleDirectPostResponseWithOutcome
import id.walt.verifier2.openapi.ExternalReaderDeviceResponseOpenApi
import id.walt.verifier2.openapi.VerificationSessionCreateOpenApi
import id.walt.vical.*
import io.github.smiley4.ktoropenapi.delete
import io.github.smiley4.ktoropenapi.get
import io.github.smiley4.ktoropenapi.post
import io.github.smiley4.ktoropenapi.route
import io.klogging.logger
import io.ktor.http.*
import io.ktor.server.plugins.doublereceive.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.sse.*
import io.ktor.server.util.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer


private val log = logger("Verifier2Service")

private data class VicalFetchSettings(val enabled: Boolean, val allowPrivateNetworks: Boolean)

/**
 * Absent configuration is the embedded and test case: fetch enabled, private networks refused.
 */
private fun vicalFetchSettings(): VicalFetchSettings = try {
    val config = ConfigManager.getConfig<OSSVerifier2ServiceConfig>()
    VicalFetchSettings(config.vicalFetchEnabled, config.allowPrivateNetworkVical)
} catch (_: IllegalArgumentException) {
    VicalFetchSettings(true, false)
}
private const val VERIFICATION_SESSION = "verification-session"
private const val VICAL = "vical"
private const val ENVELOPE_QUERY_PARAM = "envelope"

/**
 * Groups of verifier routes that can be registered independently.
 *
 * A deployment that only needs to receive presentations from wallets must not expose the
 * management surface: [SESSION_MANAGEMENT] lets any caller create a session with an arbitrary
 * DCQL query and its own verification policies, and [VICAL] makes the server fetch a
 * caller-supplied URL. Registering only the groups a deployment actually uses removes those
 * routes from the routing tree entirely, so they answer 404 instead of relying on a guard.
 */
enum class Verifier2RouteSurface {
    /** `POST create`, `GET {session}/info`, `SSE {session}/events` - verifier-operator surface. */
    SESSION_MANAGEMENT,

    /** `GET/POST {session}/request` and `POST {session}/response` - the wallet-facing surface. */
    CLIENT,

    /** `GET transaction-data-profiles` - discloses the configured transaction data profiles. */
    TRANSACTION_DATA_PROFILES,

    /** `POST vical/fetch` (http and https only, unless disabled) and `POST vical/validate`. */
    VICAL,
    ;

    companion object {
        /** Everything, as a full verifier service exposes it. */
        val all: Set<Verifier2RouteSurface> = entries.toSet()

        /** Only what a wallet needs to answer a presentation request. */
        val clientOnly: Set<Verifier2RouteSurface> = setOf(CLIENT)
    }
}

object Verifier2Service {

    /**
     * Safe default for OSS startup and tests. Deployments inject a repository into [registerRoute]
     * rather than replacing global process state at runtime.
     *
     * Its limits come from [OSSVerifier2ServiceConfig], because the right ceiling depends on the deployment:
     * how large the presented credentials are and how much heap the pod was given. They were hard-coded when the
     * bounds were introduced, which left the one number an operator needs to raise after an out-of-memory
     * incident reachable only by rebuilding. Lazy so that the configuration is read when the service is wired
     * rather than when this class initialises, and absent configuration falls back to the documented defaults so
     * that tests and embedded use need no config file.
     */
    val defaultSessionRepository: VerificationSessionRepository by lazy {
        // Absent configuration is normal for tests and embedded use, and means the documented defaults.
        inMemorySessionRepositoryFor(
            try {
                ConfigManager.getConfig<OSSVerifier2ServiceConfig>()
            } catch (_: IllegalArgumentException) {
                null
            }
        )
    }

    /**
     * Update data for this session and send session update notifications
     */
    private fun updateSessionCallback(repository: VerificationSessionRepository): suspend (
        session: Verification2Session,
        event: SessionEvent,
        block: Verification2Session.() -> Unit
    ) -> Unit = { session, event, block ->
        log.trace { "Updating session due to '$event': ${session.id}" }
        val notificationConfig = session.notifications
        val webhookGeneration = session.webhookGeneration
        // Request retrieval retries only a real status transition and never changes a processing claim's version.
        val updated = if (event == SessionEvent.authorization_request_requested) {
            repository.update(session.id, shouldUpdate = {
                requireAvailable()
                needsInUseTransition
            }, transform = block).session
        } else {
            val current = repository.get(session.id) ?: throw VerificationSessionNotFoundException(session.id)
            if (current.session.webhookGeneration != webhookGeneration) {
                throw WebException(409, "Verification session was purged during this attempt")
            }
            // The verification engine reads this same instance between updates.
            repository.compareAndSet(session.id, current.version, session.apply(block)).session
        }

        try {
            val update = Verifier2SessionUpdate(updated.id, event, updated)
            val publicUpdate = update.toPublicUpdate()
            publicUpdate.notifySessionUpdate(
                updated.id, notificationConfig, sessionOwner = updated.id,
                sessionGeneration = webhookGeneration,
            ) { update.toWebhookUpdate(publicUpdate) }
        } catch (exception: WebhookDestinationNotAllowedException) {
            log.warn { "Could not deliver verification session notification for ${updated.id}: ${exception.message}" }
        } catch (exception: Exception) {
            log.warn(exception) { "Could not deliver verification session notification for ${updated.id}" }
        }
    }

    /**
     * Mark this session as failed
     */
    private val failSessionCallback: suspend (
        session: Verification2Session,
        event: SessionEvent,
        updateSession: suspend (Verification2Session, SessionEvent, block: Verification2Session.() -> Unit) -> Unit
    ) -> Unit = { session, event, updateSession ->
        updateSession(session, event) {
            this.status = Verification2Session.VerificationSessionStatus.FAILED
        }
    }

    /**
     * Registers the verifier routes for the [surfaces] this deployment needs.
     *
     * Defaults to [Verifier2RouteSurface.all] so a full verifier service is unchanged. Deployments
     * that only receive presentations should pass [Verifier2RouteSurface.clientOnly] - see the
     * enum for why the management surface must not be public.
     */
    fun Route.registerRoute(
        repository: VerificationSessionRepository = defaultSessionRepository,
        surfaces: Set<Verifier2RouteSurface> = Verifier2RouteSurface.all,
    ) = registerRoute(repository, surfaces) { PolicyExecutionContext.Empty }

    /** Host-owned policy services are created per response, including metadata transport snapshots. */
    fun Route.registerRoute(
        repository: VerificationSessionRepository = defaultSessionRepository,
        surfaces: Set<Verifier2RouteSurface> = Verifier2RouteSurface.all,
        policyContextFactory: () -> PolicyExecutionContext,
    ) = registerVerifierRoutes(repository, surfaces, policyContextFactory) { null }

    private suspend inline fun <T> observeSafely(block: () -> T): T? = try {
        block()
    } catch (_: Exception) {
        // Propagate request cancellation, but isolate cancellation of the observer's own work.
        currentCoroutineContext().ensureActive()
        log.warn { "Status decision observer failed" }
        null
    }

    internal fun Route.registerVerifierRoutes(
        repository: VerificationSessionRepository = defaultSessionRepository,
        surfaces: Set<Verifier2RouteSurface> = Verifier2RouteSurface.all,
        policyContextFactory: () -> PolicyExecutionContext = { PolicyExecutionContext.Empty },
        observerFactory: () -> StatusDecisionObserver?,
    ) {
        require(surfaces.isNotEmpty()) { "At least one verifier route surface must be registered" }
        val updateSessionCallback = updateSessionCallback(repository)
        route(VERIFICATION_SESSION) {
            if (Verifier2RouteSurface.SESSION_MANAGEMENT in surfaces) route("", {
                tags("Verification Session Management")
            }) {
                if (FeatureManager.isFeatureEnabled(CommonsFeatureCatalog.proximityVerifierFeature)) {
                    post<ExternalReaderDeviceResponse>("proximity/device-response", ExternalReaderDeviceResponseOpenApi.docs) { request ->
                        val submission = try {
                            request.parse()
                        } catch (cause: ClientRequestException) {
                            throw ClientRequestException("Invalid external-reader submission: ${cause.message}", cause)
                        }
                        val outcome = ExternalReaderVerification.verify(
                            request, submission, ConfigManager.getConfig<OSSVerifier2ServiceConfig>().sessionRetention,
                        )
                        repository.create(outcome.session)
                        updateSessionCallback(outcome.session, outcome.event) {}
                        call.respond(outcome.session.publicView())
                    }
                }

                post<VerificationSessionSetup>("create", VerificationSessionCreateOpenApi.createDocs) { sessionSetup ->
                    val newSession = OSSVerifier2Manager.createVerificationSession(sessionSetup)
                    repository.create(newSession)
                    val creationResponse = newSession.toSessionCreationResponse()
                    call.respond(creationResponse)
                }

                route("{$VERIFICATION_SESSION}") {

                    get("info", {
                        summary = "View data of existing verification session"
                        request {
                            pathParameter<String>(VERIFICATION_SESSION)
                            headerParameter<String>("X-Response-Code") {
                                description = "Wallet redirect code required for a successful same-device result. Valid for five minutes; repeated reads are allowed within that window. Keep the session ID bound to the browser transaction on your backend."
                                required = false
                            }
                        }
                        response { HttpStatusCode.OK to { body<Verification2Session>() } }
                    }) {
                        call.response.headers.append(HttpHeaders.CacheControl, "no-store")
                        val verifierSession =
                            repository.get(call.parameters.getOrFail(VERIFICATION_SESSION))?.session
                                ?: throw VerificationSessionNotFoundException(call.parameters.getOrFail(VERIFICATION_SESSION))
                        val view = try {
                            verifierSession.completionView(call.request.headers["X-Response-Code"])
                        } catch (cause: IllegalArgumentException) {
                            throw BadRequestException(cause.message.orEmpty(), cause)
                        }
                        call.respond(view)
                    }

                    delete("", {
                        summary = "Delete a verification session"
                        description = "Removes the session and everything recorded about the verification. " +
                                "To keep the record but remove the personal data, delete its pii instead."
                        request { pathParameter<String>(VERIFICATION_SESSION) }
                        response {
                            HttpStatusCode.NoContent to { description = "Session deleted" }
                            HttpStatusCode.NotFound to { description = "No such session" }
                        }
                    }) {
                        val sessionId = call.parameters.getOrFail(VERIFICATION_SESSION)
                        if (repository.get(sessionId) == null) throw VerificationSessionNotFoundException(sessionId)
                        WebhookNotifier.eraseSession(sessionId)
                        if (!repository.delete(sessionId)) throw VerificationSessionNotFoundException(sessionId)
                        call.respond(HttpStatusCode.NoContent)
                    }

                    delete("pii", {
                        summary = "Purge the personal data of a verification session"
                        description = "Keeps the session and its outcome, and removes the presented credentials, " +
                                "the raw presentation, the ephemeral keys and the per-policy detail. For " +
                                "answering an erasure request without losing the record that a verification " +
                                "took place."
                        request { pathParameter<String>(VERIFICATION_SESSION) }
                        response {
                            HttpStatusCode.NoContent to { description = "Personal data purged" }
                            HttpStatusCode.Conflict to { description = "Session deletion in progress" }
                            HttpStatusCode.NotFound to { description = "No such session" }
                        }
                    }) {
                        val sessionId = call.parameters.getOrFail(VERIFICATION_SESSION)
                        if (repository.get(sessionId) == null) throw VerificationSessionNotFoundException(sessionId)
                        val generation = WebhookNotifier.eraseSession(sessionId, allowFutureCallbacks = true)
                        if (generation < 0) throw WebException(409, "Verification session deletion is in progress")
                        // Update the redacted snapshot and its generation in the same CAS. A concurrent
                        // purge can finish first, so never replace a newer generation with this one.
                        repository.update(sessionId, shouldUpdate = { webhookGeneration < generation }) {
                            deletePII()
                            // The old request loses its generation and cannot finish or roll back its claim.
                            when (status) {
                                VerificationSessionStatus.VALIDATING_RECEIVED_REQUEST -> {
                                    status = outcomeBeforeProcessingClaim ?: VerificationSessionStatus.IN_USE
                                    outcomeBeforeProcessingClaim = null
                                }
                                VerificationSessionStatus.PROCESSING_FLOW -> {
                                    status = VerificationSessionStatus.FAILED
                                    statusReason = "Presentation processing was interrupted by PII purge"
                                }
                                else -> Unit
                            }
                            webhookGeneration = generation
                        }
                        call.respond(HttpStatusCode.NoContent)
                    }

                    route({
                        summary = "Receive update events via SSE about the verification session"
                        request { pathParameter<String>(VERIFICATION_SESSION) }
                    }) {
                        // Not `sse(...)`: look the session up before the stream starts, so an unknown one is a readable 404.
                        get("events") {
                            val verifierSession =
                                repository.get(call.parameters.getOrFail(VERIFICATION_SESSION))?.session
                                    ?: throw VerificationSessionNotFoundException(call.parameters.getOrFail(VERIFICATION_SESSION))
                            call.respondEventStream(serialize = { typeInfo, it ->
                                val serializer = httpJson.serializersModule.serializer(typeInfo.kotlinType!!)
                                httpJson.encodeToString(serializer, it)
                            }) {
                                // Get the flow for this specific target.
                                val sseFlow = SseNotifier.getSseFlow(verifierSession.id)

                                // This will suspend until the client disconnects.
                                send(JsonObject(emptyMap()))
                                if (sseFlow.replayCache.isEmpty()) {
                                    verifierSession.externalReaderOutcomeUpdate()?.let { send(it.toKtorSessionUpdate()) }
                                }
                                sseFlow.collect { event -> send(event) }
                            }
                        }
                    }
                }
            }
            if (Verifier2RouteSurface.CLIENT in surfaces) route("{$VERIFICATION_SESSION}", {
                tags("Client endpoints")
            }) {
                publicCorsRoute("request").get(
                    {
                        summary = "Wallets lookup the AuthorizationRequest here"
                        request { pathParameter<String>(VERIFICATION_SESSION) }
                        response { HttpStatusCode.OK to { body<AuthorizationRequest>() } }
                    }) {
                    val verificationSession =
                        repository.get(call.parameters.getOrFail(VERIFICATION_SESSION))?.session
                            ?: throw VerificationSessionNotFoundException(call.parameters.getOrFail(VERIFICATION_SESSION))

                    call.respondAuthorizationRequest(
                        verificationSession = verificationSession,
                        updateSessionCallback = updateSessionCallback
                    )
                }

                publicCorsRoute("request").post({
                        summary = "Wallets POST to the request URI (request_uri_method=post), optionally sending wallet_nonce"
                        request {
                            pathParameter<String>(VERIFICATION_SESSION)
                        }
                        response { HttpStatusCode.OK to { body<String> { description = "Signed request object JWT (application/oauth-authz-req+jwt)" } } }
                    }) {
                    val verificationSession =
                        repository.get(call.parameters.getOrFail(VERIFICATION_SESSION))?.session
                            ?: throw VerificationSessionNotFoundException(call.parameters.getOrFail(VERIFICATION_SESSION))

                    call.respondRequestUriPost(
                        verificationSession = verificationSession,
                        updateSessionCallback = updateSessionCallback,
                        resolveSigningKey = OSSVerifier2Manager::resolveRequestSigningKey,
                        resolveCrypto2SigningKey = OSSVerifier2Manager::resolveCrypto2RequestSigningKey,
                    )
                }

                publicCorsRoute("response").route("") {
                    install(DoubleReceive)

                    post<String>(
                        {
                            summary = "Wallets respond to an AuthorizationRequest here"
                            request {
                                pathParameter<String>(VERIFICATION_SESSION)
                                body<String> {
                                    description = "For direct post, submit a form with a presentation or wallet error. " +
                                        "For direct_post.jwt, put the encrypted result and any requested state in the response JWE. " +
                                        "A wallet unable to encrypt may send a plain error with the requested state."
                                }
                            }
                            response {
                                HttpStatusCode.OK to {
                                    description = "The verifier processed the presentation or recorded a wallet error."
                                    body<Map<String, String>>()
                                }
                                HttpStatusCode.BadRequest to {
                                    description = "An invalid presentation, including an altered SD-JWT disclosure, returns invalid_request."
                                    body<Map<String, String>>()
                                }
                                HttpStatusCode.ServiceUnavailable to {
                                    description = "An unavailable verification dependency returns temporarily_unavailable."
                                    body<Map<String, String>>()
                                }
                            }
                        }) { body ->
                        val sessionId = call.parameters.getOrFail(VERIFICATION_SESSION)
                        log.trace { "Received verification session response to session: $sessionId" }
                        val claim = repository.claimForProcessingWithOriginal(sessionId)
                        try {
                            val observer = observeSafely(observerFactory)
                            call.respondHandleDirectPostResponseWithOutcome(
                                verificationSession = claim.original.session,
                                policyContext = policyContextFactory(),
                                updateSessionCallback = updateSessionCallback,
                                failSessionCallback = failSessionCallback,
                                beforeRespond = { failure ->
                                    repository.restoreProcessingClaim(claim)
                                    if (observer != null && failure is PresentationRejectionException) {
                                        for (decision in failure.statusRejections) {
                                            observeSafely { observer.onRejected(decision) }
                                        }
                                    }
                                },
                            )
                        } catch (exception: Exception) {
                            try {
                                withContext(NonCancellable) { repository.restoreProcessingClaim(claim) }
                            } catch (rollbackException: Exception) {
                                exception.addSuppressed(rollbackException)
                            }
                            throw exception
                        }
                    }
                }
            }
        }
        if (Verifier2RouteSurface.TRANSACTION_DATA_PROFILES in surfaces) get("transaction-data-profiles", {
            tags("Transaction Data")
            summary = "List available transaction data type profiles"
            response {
                HttpStatusCode.OK to { body<List<TransactionDataProfileResponse>>() }
            }
        }) {
            val config = ConfigManager.getConfig<TransactionDataProfilesConfig>()
            call.respond(config.transactionDataProfiles.map { it.toResponse() })
        }

        if (Verifier2RouteSurface.VICAL in surfaces) route(VICAL) {
            route("", {
                tags("VICAL")
            }) {
                val fetchSettings = vicalFetchSettings()
                if (fetchSettings.enabled) post("fetch", {
                    summary = "Fetches an http(s) VICAL and returns it Base64-encoded."
                    request {
                        body<VicalFetchRequest> {
                            example("Remote VICAL") {
                                value = VicalFetchRequest(vicalUrl = "https://beta.nationaldts.com.au/api/vical")
                            }
                        }
                    }
                    response { HttpStatusCode.OK to { body<VicalFetchResponse>() } }
                }) {
                    val vicalFetchRequest = call.receive<VicalFetchRequest>()
                    val vicalCbor = withContext(Dispatchers.IO) {
                        fetchBinaryFile(
                            url = vicalFetchRequest.vicalUrl,
                            allowPrivateNetworks = fetchSettings.allowPrivateNetworks,
                        )
                    }
                    call.respond(VicalFetchResponse(vicalCbor.encodeToBase64()))
                }

                post("validate", {
                    summary = "Validates a VICAL by the provided verification key"
                    request {
                        body<VicalValidationRequest> {
                            example("Validate provided VICAL") {
                                value = Json.decodeFromString<VicalValidationRequest>(
                                    """
                                        {
                                           "verificationKey":{
                                              "type":"jwk",
                                              "jwk":{
                                                 "kty":"EC",
                                                 "crv":"P-256",
                                                 "x":"5n7yVdsDcdYRBAzb78_-6iAjpXCrIHId6qdJ7wwg1lE",
                                                 "y":"EFp0x5hbusr51g61xDoL9Y1nlVUqFZGBcSdsuBsjizM"
                                              }
                                           },
                                           "vicalBase64":"hEOhASahGCFZAy ..."
                                        }
                                    """.trimIndent()
                                )
                            }
                        }
                    }
                    response { HttpStatusCode.OK to { body<VicalValidationResponse>() } }
                }) {
                    val vicalValidationRequest = call.receive<VicalValidationRequest>()
                    log.debug { "Received VICAL validation request: $vicalValidationRequest" }
                    call.respond(VicalService.validateVical(vicalValidationRequest))
                }
            }
        }
    }
}
