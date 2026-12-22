package id.walt.issuer2.controller

import id.walt.commons.web.plugins.humanizeRequestBodyError
import io.ktor.server.plugins.BadRequestException
import id.walt.commons.web.respondEventStream
import id.walt.issuer2.controller.openapi.Issuer2ManagementRoutesDocs
import id.walt.issuer2.domain.CredentialProfile
import id.walt.issuer2.models.CredentialOfferCreateRequest
import id.walt.issuer2.models.CredentialOfferRequestBody
import id.walt.issuer2.models.MultiCredentialOfferCreateRequest
import id.walt.issuer2.models.PublicIssuanceSession
import id.walt.issuer2.models.withRedactedIssuerKey
import id.walt.issuer2.controller.openapi.Issuer2RequestExamples
import id.walt.issuer2.notifications.IssuanceNotificationService
import id.walt.issuer2.service.CredentialOfferService
import id.walt.issuer2.service.CredentialProfileService
import id.walt.issuer2.service.IssuanceSessionService
import id.walt.ktornotifications.SseNotifier
import io.github.smiley4.ktoropenapi.get
import io.github.smiley4.ktoropenapi.post
import io.github.smiley4.ktoropenapi.route
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.callid.callId
import id.walt.issuer2.models.DeferredOfferCompletion
import id.walt.issuer2.service.DeferredOfferCompletionService
import id.walt.issuer2.service.openid4vci.MetadataService
import id.walt.openid4vci.deferred.DeferredIssuance
import id.walt.openid4vci.deferred.DeferredDecisionException
import id.walt.openid4vci.deferred.DeferredStatus
import io.ktor.server.request.receiveText
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.sse.sse
import kotlinx.serialization.json.Json

class Issuer2ManagementController(
    private val profileService: CredentialProfileService,
    private val sessionService: IssuanceSessionService,
    private val offerService: CredentialOfferService,
    metadataService: MetadataService,
) {
    private val completionService = DeferredOfferCompletionService(sessionService, metadataService, profileService)

    fun register(route: Route) =
        route.route("issuer2", { tags = listOf(Issuer2ManagementRoutesDocs.CREDENTIAL_ISSUANCE_TAG) }) {
            val profileExamples = Issuer2ManagementRoutesDocs.selectProfileExamples(profileService.listProfiles())

            get("profiles", Issuer2ManagementRoutesDocs.listProfiles(profileExamples)) {
                val profiles = profileService.listProfiles().map(CredentialProfile::withRedactedIssuerKey)
                call.respondText(
                    text = Json.encodeToString(profiles),
                    contentType = ContentType.Application.Json,
                )
            }

            get("profiles/{profileId}", Issuer2ManagementRoutesDocs.getProfile(profileExamples)) {
                val profileId = requireNotNull(call.parameters["profileId"]) { "Missing profileId" }
                call.respondText(
                    text = Json.encodeToString(profileService.getProfile(profileId).withRedactedIssuerKey()),
                    contentType = ContentType.Application.Json,
                )
            }

            post("credential-offers", Issuer2ManagementRoutesDocs.createCredentialOffer()) {
                val requestId = requireNotNull(call.callId) { "Missing call ID" }
                val request = try {
                    call.receive<CredentialOfferRequestBody>()
                } catch (cause: BadRequestException) {
                    throw BadRequestException(humanizeRequestBodyError(cause)?.message ?: "Invalid credential offer request")
                }
                when (request) {
                    is CredentialOfferCreateRequest -> call.respond(
                        HttpStatusCode.Created,
                        offerService.createCredentialOffer(request, requestId)
                    )

                    is MultiCredentialOfferCreateRequest -> call.respond(
                        HttpStatusCode.Created,
                        offerService.createCredentialOffer(request, requestId)
                    )
                }
            }

            for ((operation, decision) in mapOf("complete" to DeferredStatus.READY, "deny" to DeferredStatus.DENIED)) {
                post("credential-offers/{offerId}/deferred/$operation", {
                    summary = "${operation.replaceFirstChar(Char::uppercase)} deferred issuance"
                    request {
                        pathParameter<String>("offerId") { description = "Existing credential offer ID" }
                        if (decision == DeferredStatus.READY) body<DeferredOfferCompletion> {
                            required = false
                            description = "Optional final runtime overrides for one or more credentials"
                            example("Single credential") { value = Issuer2RequestExamples.DEFERRED_COMPLETION }
                            example("Multiple credentials") { value = Issuer2RequestExamples.MULTI_DEFERRED_COMPLETION }
                        }
                    }
                    response {
                        HttpStatusCode.NoContent to { description = "Decision recorded (idempotent)" }
                        if (decision == DeferredStatus.READY) HttpStatusCode.BadRequest to { description = "Invalid final settings or ambiguous profile" }
                        if (decision == DeferredStatus.READY) HttpStatusCode.ServiceUnavailable to {
                            description = "Approval dependency temporarily unavailable. Retry the same request."
                        }
                        HttpStatusCode.NotFound to { description = "Unknown or expired offer" }
                        HttpStatusCode.Conflict to { description = "Ordinary offer, conflicting decision or different approval body" }
                    }
                }) {
                    try {
                        val id = requireNotNull(call.parameters["offerId"])
                        val body = if (decision == DeferredStatus.READY) call.receiveText() else ""
                        if (body.isEmpty()) DeferredIssuance(sessionService.deferredStore).decide(id, decision)
                        else completionService.complete(id, Json.decodeFromString(body))
                        call.respond(HttpStatusCode.NoContent)
                    } catch (e: DeferredDecisionException) {
                        call.respond(HttpStatusCode.fromValue(e.httpStatus), mapOf("error" to e.message))
                    } catch (e: IllegalArgumentException) {
                        call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Invalid deferred approval request"))
                    }
                }
            }

            get("sessions", Issuer2ManagementRoutesDocs.listSessions()) {
                call.respond(sessionService.listSessions().map(::PublicIssuanceSession))
            }

            get("sessions/{sessionId}", Issuer2ManagementRoutesDocs.getSession()) {
                val sessionId = requireNotNull(call.parameters["sessionId"]) { "Missing sessionId" }
                call.respond(PublicIssuanceSession(sessionService.getSession(sessionId)))
            }

            route(Issuer2ManagementRoutesDocs.issuerEvents()) {
                sse("events") {
                    val sseFlow = SseNotifier.getSseFlow(IssuanceNotificationService.ISSUER_EVENT_STREAM_TARGET)

                    send("{}")
                    sseFlow.collect { update ->
                        send(Json.encodeToString(update))
                    }
                }
            }

            route(Issuer2ManagementRoutesDocs.sessionEvents()) {
                // Not `sse(...)`: look the session up before the stream starts, so an unknown one is a readable 404.
                get("sessions/{sessionId}/events") {
                    val sessionId = requireNotNull(call.parameters["sessionId"]) { "Missing sessionId" }
                    sessionService.getSession(sessionId)
                    call.respondEventStream {
                        val sseFlow = SseNotifier.getSseFlow(sessionId)

                        send("{}")
                        sseFlow.collect { update ->
                            send(Json.encodeToString(update))
                        }
                    }
                }
            }
        }
}
