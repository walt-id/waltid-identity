package id.walt.issuer2.controller

import id.walt.commons.web.plugins.navigationOnlyRoute
import id.walt.commons.web.plugins.publicCorsRoute
import id.walt.openid4vci.responses.OpenId4VciResponseHeaders
import id.walt.issuer2.config.Issuer2EndpointPaths
import id.walt.issuer2.controller.openapi.OpenId4VciRoutesDocs
import id.walt.issuer2.notifications.IssuanceNotificationService
import id.walt.issuer2.notifications.IssuanceSessionEvent
import id.walt.issuer2.service.CredentialOfferService
import id.walt.issuer2.service.openid4vci.MetadataService
import id.walt.issuer2.service.openid4vci.OpenId4VciProtocolService
import id.walt.issuer2.web.plugins.isExternalAuthorizationDenial
import id.walt.openid4vci.dpop.DPoPConstants
import id.walt.openid4vci.errors.CredentialErrorCodes
import id.walt.openid4vci.metadata.issuer.CredentialIssuerMetadataJwt
import id.walt.openid4vci.requests.credential.encryption.CredentialEncryptionProfile
import id.walt.openid4vci.responses.credential.CredentialResponseBody
import id.walt.openid4vci.responses.credential.CredentialResponseHttp
import id.walt.openid4vci.responses.notification.NotificationResponseHttp
import io.github.smiley4.ktoropenapi.get
import io.github.smiley4.ktoropenapi.post
import io.github.smiley4.ktoropenapi.route
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.parseAndSortContentTypeHeader
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.auth.OAuthAccessTokenResponse
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.NotFoundException
import io.ktor.server.plugins.callid.callId
import io.ktor.server.request.ContentTransformationException
import io.ktor.server.request.receive
import io.ktor.server.request.receiveParameters
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.util.AttributeKey
import io.ktor.util.toMap
import kotlinx.serialization.json.JsonObject
import kotlin.coroutines.cancellation.CancellationException

/**
 * Groups of OpenID4VCI routes that can be registered independently.
 *
 * A deployment that only issues through the pre-authorized code flow has no use for the
 * authorization code endpoints or the external login redirect, and one that always embeds offers by
 * value has no use for offer retrieval. Registering only the groups a deployment actually uses keeps
 * the unused ones out of the routing tree entirely, so they answer 404 rather than depending on a
 * guard or a gateway rule.
 */
enum class Issuer2RouteSurface {
    /** The `.well-known` metadata routes and `openid4vci/jwks` - discovery, needed by every flow. */
    METADATA,

    /** `openid4vci/token`, `nonce`, `challenge` and `credential` - the legs that actually issue. */
    ISSUANCE,

    /** `GET openid4vci/credential-offer` - only reachable when offers are created BY_REFERENCE. */
    CREDENTIAL_OFFER_BY_REFERENCE,

    /** `openid4vci/par`, `authorize` and `challenge` - the authorization code flow. */
    AUTHORIZATION_CODE,

    /**
     * `openid4vci/external_login/{...}` and `external/oauth/callback`.
     *
     * These sit inside `authenticate("auth-oauth")`, so excluding this group also removes the only
     * reason a deployment needs that authentication provider installed.
     */
    EXTERNAL_LOGIN,
    ;

    companion object {
        /** Everything, as a full issuer service exposes it. */
        val all: Set<Issuer2RouteSurface> = entries.toSet()

        /** Metadata plus issuance: enough to redeem a pre-authorized, by-value credential offer. */
        val preAuthorizedCodeOnly: Set<Issuer2RouteSurface> = setOf(METADATA, ISSUANCE)
    }
}

private val credentialResponseCacheControl = createRouteScopedPlugin("CredentialResponseCacheControl") {
    // Set this before parsing/authentication, including responses from StatusPages or rate limiting.
    onCall { call ->
        OpenId4VciResponseHeaders.NO_STORE.forEach { (name, value) ->
            if (call.response.headers[name] != value) call.response.headers.append(name, value)
        }
    }
}

private const val MISSING_CALL_ID_MESSAGE = "Missing call ID"
private val externalLoginIntercepted = AttributeKey<Unit>("issuer2ExternalLoginIntercepted")

class OpenId4VciController(
    private val metadataService: MetadataService,
    private val protocolService: OpenId4VciProtocolService,
    private val offerService: CredentialOfferService,
    private val notificationService: IssuanceNotificationService,
) {
    /**
     * Registers the OpenID4VCI routes for the [surfaces] this deployment needs.
     *
     * Defaults to [Issuer2RouteSurface.all] so a full issuer service is unchanged.
     */
    fun register(route: Route, surfaces: Set<Issuer2RouteSurface> = Issuer2RouteSurface.all) {
        require(surfaces.isNotEmpty()) { "At least one issuer route surface must be registered" }
        if (Issuer2RouteSurface.METADATA in surfaces) {
            route.publicCorsRoute(".well-known/openid-credential-issuer/openid4vci").get(OpenId4VciRoutesDocs.credentialIssuerMetadata()) {
                call.response.headers.append(HttpHeaders.Vary, HttpHeaders.Accept)
                val signedContentType = call.requestedSignedCredentialIssuerMetadataContentType()
                if (signedContentType == null) {
                    call.respond(metadataService.getCredentialIssuerMetadata())
                } else {
                    call.respondText(
                        text = metadataService.getSignedCredentialIssuerMetadata(),
                        contentType = signedContentType,
                    )
                }
            }

            route.publicCorsRoute(".well-known/oauth-authorization-server/openid4vci").get(OpenId4VciRoutesDocs.authorizationServerMetadata()) {
                call.respond(metadataService.getAuthorizationServerDiscoveryMetadata())
            }

            route.publicCorsRoute(".well-known/jwt-vc-issuer/openid4vci").get(OpenId4VciRoutesDocs.jwtVcIssuerMetadata()) {
                call.respond(metadataService.getJwtVcIssuerMetadata())
            }

            route.publicCorsRoute(".well-known/vct/{type}").get(OpenId4VciRoutesDocs.vctTypeMetadata()) {
                val credentialType = requireNotNull(call.parameters["type"]) { "Missing VCT type" }
                call.respondBytes(metadataService.getPublishedTypeMetadata(credentialType).bytes(), ContentType.Application.Json)
            }

            route.publicCorsRoute("openid4vci/{type}").get(OpenId4VciRoutesDocs.vctTypeMetadata()) {
                val credentialType = requireNotNull(call.parameters["type"]) { "Missing VCT type" }
                call.respondBytes(metadataService.getPublishedTypeMetadata(credentialType).bytes(), ContentType.Application.Json)
            }
        }

        route.publicCorsRoute("openid4vci").route({ tags = listOf(OpenId4VciRoutesDocs.OPENID4VCI_TAG) }) {
            if (Issuer2RouteSurface.METADATA in surfaces) get(Issuer2EndpointPaths.JWKS, OpenId4VciRoutesDocs.jwks()) {
                call.respond(metadataService.listJwks())
            }

            if (Issuer2RouteSurface.CREDENTIAL_OFFER_BY_REFERENCE in surfaces)
                get(Issuer2EndpointPaths.CREDENTIAL_OFFER, OpenId4VciRoutesDocs.credentialOffer()) {
                    val requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE }
                    val sessionId = requireNotNull(call.parameters["id"]) { "Missing credential offer id" }
                    call.respond(
                        offerService.getCredentialOffer(sessionId, requestId)
                            ?: throw NotFoundException("Credential offer not found: $sessionId")
                    )
                }

            if (Issuer2RouteSurface.ISSUANCE in surfaces || Issuer2RouteSurface.AUTHORIZATION_CODE in surfaces) {
                post(Issuer2EndpointPaths.CHALLENGE, OpenId4VciRoutesDocs.challenge()) {
                    val requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE }
                    val response = protocolService.processChallengeRequest(requestId)
                    response.headers.forEach { (name, value) -> call.response.headers.append(name, value) }
                    call.respond(HttpStatusCode.fromValue(response.status), response.payload)
                }
            }

            if (Issuer2RouteSurface.AUTHORIZATION_CODE in surfaces) {
                post(Issuer2EndpointPaths.PAR, OpenId4VciRoutesDocs.pushedAuthorizationRequest()) {
                    val requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE }
                    val parameters = try {
                        call.receiveParameters().toMap()
                    } catch (_: ContentTransformationException) {
                        emptyMap()
                    }
                    val response = protocolService.processPushedAuthorizationRequest(
                        parameters = parameters,
                        headers = call.request.headers.toMap(),
                        requestId = requestId,
                    )
                    response.headers.forEach { (name, value) -> call.response.headers.append(name, value) }
                    call.respond(HttpStatusCode.fromValue(response.status), response.payload)
                }

                navigationOnlyRoute(Issuer2EndpointPaths.AUTHORIZE).get(OpenId4VciRoutesDocs.authorize()) {
                    val requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE }
                    val response = protocolService.processAuthorizeRequest(
                        parameters = call.parameters.toMap(),
                        requestId = requestId,
                        externalLoginAvailable = Issuer2RouteSurface.EXTERNAL_LOGIN in surfaces,
                    )
                    response.redirectUri?.let { redirectUri ->
                        response.headers.filterKeys { it.lowercase() != "location" }
                            .forEach { (name, value) -> call.response.headers.append(name, value) }
                        call.respondRedirect(redirectUri)
                    } ?: run {
                        response.headers.forEach { (name, value) -> call.response.headers.append(name, value) }
                        call.respond(HttpStatusCode.fromValue(response.status), response.body ?: "")
                    }
                }

            }

            if (Issuer2RouteSurface.EXTERNAL_LOGIN in surfaces) {
                val authOAuthInterceptor = createRouteScopedPlugin("issuer2AuthOAuthInterceptor") {
                    onCallRespond { call, body ->
                        // Rejected by the navigation-only CORS policy: no login was started, so do not record one.
                        if (body == HttpStatusCode.Forbidden) return@onCallRespond
                        val authorizationRequestEnvelope = call.parameters["internalAuthReq"]
                            ?: return@onCallRespond
                        if (call.attributes.contains(externalLoginIntercepted)) return@onCallRespond
                        call.attributes.put(externalLoginIntercepted, Unit)
                        val requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE }
                        try {
                            protocolService.processExternalLoginInterception(
                                externalAuthorizationRequest = call.response.headers[HttpHeaders.Location],
                                authorizationRequestEnvelope = authorizationRequestEnvelope,
                                requestId = requestId,
                            )
                        } catch (e: IllegalArgumentException) {
                            throw BadRequestException("Invalid external login request", e)
                        }
                    }
                }

                // CORS must wrap authentication, which would otherwise answer first.
                navigationOnlyRoute(Issuer2EndpointPaths.EXTERNAL_LOGIN).authenticate("auth-oauth") {
                    install(authOAuthInterceptor)

                    get(OpenId4VciRoutesDocs.externalLogin()) {
                        // Ktor OAuth redirects to the configured external authorization server.
                    }
                }

                navigationOnlyRoute(Issuer2EndpointPaths.EXTERNAL_CALLBACK).authenticate("auth-oauth") {
                    install(authOAuthInterceptor)

                    get(OpenId4VciRoutesDocs.externalOAuthCallback()) {
                        val requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE }
                        val principal = call.principal<OAuthAccessTokenResponse.OAuth2>()
                        val idToken = principal?.extraParameters?.get("id_token")
                        val parameters = call.request.queryParameters
                        val state = parameters.getAll("state")?.singleOrNull()

                        val response = protocolService.processExternalAuthorizationCallback(
                            authServerState = state,
                            idToken = idToken?.takeIf { "error" !in parameters && parameters.getAll("code")?.size == 1 },
                            requestId = requestId,
                            accessDenied = isExternalAuthorizationDenial(parameters),
                        )
                        response.redirectUri?.let { redirectUri ->
                            response.headers.filterKeys { it.lowercase() != "location" }
                                .forEach { (name, value) -> call.response.headers.append(name, value) }
                            if (response.status == HttpStatusCode.SeeOther.value) {
                                call.response.headers.append(HttpHeaders.Location, redirectUri)
                                call.respond(HttpStatusCode.SeeOther)
                            } else call.respondRedirect(redirectUri)
                        } ?: run {
                            response.headers.forEach { (name, value) -> call.response.headers.append(name, value) }
                            call.respond(HttpStatusCode.fromValue(response.status), response.body ?: "")
                        }
                    }
                }

            }

            if (Issuer2RouteSurface.ISSUANCE in surfaces) {
                post(Issuer2EndpointPaths.TOKEN, OpenId4VciRoutesDocs.token()) {
                    val requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE }
                    val parameters = try {
                        call.receiveParameters().toMap()
                    } catch (_: ContentTransformationException) {
                        emptyMap()
                    }
                    val response = protocolService.processTokenRequest(
                        parameters = parameters,
                        headers = call.request.headers.toMap(),
                        requestId = requestId,
                    )
                    response.headers.forEach { (name, value) -> call.response.headers.append(name, value) }
                    call.respond(HttpStatusCode.fromValue(response.status), response.payload)
                }

                post(Issuer2EndpointPaths.NONCE, OpenId4VciRoutesDocs.nonce()) {
                    val requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE }
                    val response = protocolService.processNonceRequest(requestId)
                    response.headers.forEach { (name, value) -> call.response.headers.append(name, value) }
                    call.respond(HttpStatusCode.fromValue(response.status), response.payload)
                }

                post("deferred_credential", {
                    summary = "Collect a deferred credential"
                    description = "Authenticate each poll with a current access token and a fresh DPoP proof when required. Pending transactions return 202; successful collection consumes the transaction."
                    request {
                        headerParameter<String>("Authorization") { required = true }
                        headerParameter<String>("DPoP") { required = false }
                        body<id.walt.openid4vci.deferred.DeferredCredentialRequest>()
                        body<String> { mediaTypes(ContentType.parse("application/jwt")) }
                    }
                    response {
                        for (status in listOf(HttpStatusCode.OK, HttpStatusCode.Accepted)) {
                            status to {
                                body<id.walt.openid4vci.responses.credential.CredentialResponse>()
                                body<String> { mediaTypes(ContentType.parse("application/jwt")) }
                            }
                        }
                        HttpStatusCode.BadRequest to {
                            description = "credential_request_denied or invalid_transaction_id, including expired and consumed transactions"
                            body<id.walt.openid4vci.errors.CredentialError>()
                        }
                        HttpStatusCode.Unauthorized to OpenId4VciRoutesDocs.protectedResourceUnauthorized
                        HttpStatusCode.ServiceUnavailable to OpenId4VciRoutesDocs.replayUnavailable
                    }
                }) {
                    val response = protocolService.processDeferredCredentialRequest(
                        authorizationHeaders = call.request.headers.getAll(HttpHeaders.Authorization).orEmpty(),
                        dpopProofHeaderValues = call.request.headers.getAll(DPoPConstants.HEADER_NAME).orEmpty(),
                        parameters = if (!call.isEncryptedCredentialRequest()) call.receive<JsonObject>() else null,
                        encryptedRequest = if (call.isEncryptedCredentialRequest()) call.receiveText() else null,
                        requestId = requireNotNull(call.callId),
                    )
                    call.respondCredentialResponse(response)
                }.apply { install(credentialResponseCacheControl) }

                post(Issuer2EndpointPaths.CREDENTIAL, OpenId4VciRoutesDocs.credential()) {
                    val requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE }
                    val authorizationHeaders = call.request.headers.getAll(HttpHeaders.Authorization).orEmpty()
                    val dpopProofHeaderValues = call.request.headers.getAll(DPoPConstants.HEADER_NAME).orEmpty()
                    val response =
                        if (call.isEncryptedCredentialRequest()) {
                            protocolService.processCredentialRequest(
                                authorizationHeaders = authorizationHeaders,
                                dpopProofHeaderValues = dpopProofHeaderValues,
                                encryptedCredentialRequest = call.receiveText(),
                                requestId = requestId,
                            )
                        } else {
                            val parameters = try {
                                call.receive<JsonObject>()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: ContentTransformationException) {
                                notificationService.notify(
                                    requestId = requestId,
                                    session = null,
                                    event = IssuanceSessionEvent.CREDENTIAL_REQUEST_FAILED,
                                    error = CredentialErrorCodes.INVALID_CREDENTIAL_REQUEST,
                                    errorDescription = "Invalid credential request",
                                )
                                throw e
                            }
                            protocolService.processCredentialRequest(
                                authorizationHeaders = authorizationHeaders,
                                dpopProofHeaderValues = dpopProofHeaderValues,
                                parameters = parameters,
                                requestId = requestId,
                            )
                        }
                    call.respondCredentialResponse(response)
                }.apply { install(credentialResponseCacheControl) }

                post(Issuer2EndpointPaths.NOTIFICATION, OpenId4VciRoutesDocs.notification()) {
                    val contentType = call.request.headers[HttpHeaders.ContentType]?.let {
                        runCatching { ContentType.parse(it).withoutParameters() }.getOrNull()
                    }
                    if (contentType != ContentType.Application.Json) {
                        call.respond(HttpStatusCode.UnsupportedMediaType)
                        return@post
                    }
                    val authorizationHeaders = call.request.headers.getAll(HttpHeaders.Authorization).orEmpty()
                    val dpopProofHeaderValues = call.request.headers.getAll(DPoPConstants.HEADER_NAME).orEmpty()
                    val response = protocolService.processNotificationRequest(
                        authorizationHeaders = authorizationHeaders,
                        dpopProofHeaderValues = dpopProofHeaderValues,
                        requestBody = call.receiveText(),
                        requestId = requireNotNull(call.callId) { MISSING_CALL_ID_MESSAGE },
                    )
                    call.respondNotificationResponse(response)
                }
            }
        }
    }

    private suspend fun ApplicationCall.respondNotificationResponse(response: NotificationResponseHttp) {
        response.headers.forEach { (name, value) -> this.response.headers.append(name, value) }
        val status = HttpStatusCode.fromValue(response.status)
        val payload = response.payload
        if (payload == null) {
            respond(status)
        } else {
            respond(status, payload)
        }
    }

    private fun ApplicationCall.isEncryptedCredentialRequest(): Boolean =
        request.headers[HttpHeaders.ContentType]
            ?.substringBefore(';')
            ?.trim()
            ?.equals(CredentialEncryptionProfile.MEDIA_TYPE_JWT, ignoreCase = true) == true

    private fun ApplicationCall.requestedSignedCredentialIssuerMetadataContentType(): ContentType? {
        val selectedMediaType = parseAndSortContentTypeHeader(request.headers[HttpHeaders.Accept])
            .asSequence()
            .filter { it.quality > 0.0 }
            .map { it.value.lowercase() }
            .firstOrNull { mediaType ->
                mediaType == CredentialIssuerMetadataJwt.MEDIA_TYPE ||
                        mediaType == CredentialIssuerMetadataJwt.TYPED_MEDIA_TYPE ||
                        mediaType == ContentType.Application.Json.toString() ||
                        mediaType == "application/*" ||
                        mediaType == "*/*"
            }

        return when (selectedMediaType) {
            CredentialIssuerMetadataJwt.MEDIA_TYPE,
            CredentialIssuerMetadataJwt.TYPED_MEDIA_TYPE -> ContentType.parse(selectedMediaType)

            else -> null
        }
    }

    private suspend fun ApplicationCall.respondCredentialResponse(response: CredentialResponseHttp) {
        response.headers.forEach { (name, value) ->
            if (this.response.headers[name] != value) this.response.headers.append(name, value)
        }
        val status = HttpStatusCode.fromValue(response.status)

        when (val body = response.body) {
            is CredentialResponseBody.Json -> respond(status, body.payload)
            is CredentialResponseBody.EncryptedJwt ->
                respondText(
                    text = body.value,
                    contentType = ContentType.parse(body.contentType),
                    status = status,
                )
        }
    }
}
