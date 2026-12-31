package id.waltid.openid4vp.wallet.request

import id.walt.verifier.openid.models.authorization.AuthorizationRequest
import id.walt.verifier.openid.models.authorization.ClientMetadata
import id.waltid.openid4vp.wallet.hasForbiddenDirectPostRedirect
import id.waltid.openid4vp.wallet.httpDestination
import kotlin.time.Instant
import id.waltid.openid4vp.wallet.presentingWith

/**
 * Client identity facts established while resolving an Authorization Request.
 *
 * Later stages (encryption, format negotiation, error responses) consume these facts
 * instead of reconstructing trust from wire fields or the coarse Plain/signed split.
 */
data class AuthenticatedClientFacts(
    /** Registered or authenticated in-band metadata. Null when none was established. */
    val effectiveClientMetadata: ClientMetadata? = null,
    /** True when a Request Object signature, client identifier or registration binds the destination. */
    val responseDestinationAuthenticated: Boolean = false,
    /** Bound response destination, when [responseDestinationAuthenticated][AuthenticatedClientFacts.responseDestinationAuthenticated] is true. */
    val boundResponseDestination: String? = null,
    /** Earliest registration or signing-certificate expiry established during resolution. */
    val registrationExpiresAt: Instant? = null,
    /** Refresh authenticated status evidence when its freshness window has elapsed. */
    val recheckRegistrationStatus: (suspend () -> Unit)? = null,
) {
    /** Preserve the published constructor, including Kotlin default-argument calls. */
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        effectiveClientMetadata: ClientMetadata? = null,
        responseDestinationAuthenticated: Boolean = false,
        boundResponseDestination: String? = null,
    ) : this(effectiveClientMetadata, responseDestinationAuthenticated, boundResponseDestination, null, null)

    /** Older callers may copy identity facts without discarding the verified registration evidence. */
    @Deprecated("Retained for binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        effectiveClientMetadata: ClientMetadata? = this.effectiveClientMetadata,
        responseDestinationAuthenticated: Boolean = this.responseDestinationAuthenticated,
        boundResponseDestination: String? = this.boundResponseDestination,
    ): AuthenticatedClientFacts = copy(
        effectiveClientMetadata, responseDestinationAuthenticated, boundResponseDestination,
        registrationExpiresAt, recheckRegistrationStatus,
    )

    companion object {
        val None = AuthenticatedClientFacts()

        fun redirectUriBound(request: AuthorizationRequest): AuthenticatedClientFacts =
            bound(request.clientMetadata, request)

        fun registered(metadata: ClientMetadata, request: AuthorizationRequest): AuthenticatedClientFacts =
            bound(metadata, request)

        fun signed(metadata: ClientMetadata?, request: AuthorizationRequest): AuthenticatedClientFacts =
            bound(metadata ?: request.clientMetadata, request)

        fun unsignedRequestObject(
            metadata: ClientMetadata?,
            request: AuthorizationRequest,
        ): AuthenticatedClientFacts = bound(metadata ?: request.clientMetadata, request)

        private fun bound(metadata: ClientMetadata?, request: AuthorizationRequest): AuthenticatedClientFacts {
            // Preserve the authenticated response_uri for reporting invalid_request, never the extra redirect.
            val destination = if (request.hasForbiddenDirectPostRedirect()) request.responseUri else request.httpDestination()
            return AuthenticatedClientFacts(
                effectiveClientMetadata = metadata,
                responseDestinationAuthenticated = !destination.isNullOrBlank(),
                boundResponseDestination = destination,
            )
        }
    }
}

sealed class ResolvedAuthorizationRequest {
    abstract val authorizationRequest: AuthorizationRequest
    abstract val client: AuthenticatedClientFacts

    /** Effective metadata for encryption and format negotiation. Never re-emitted as in-band `client_metadata`. */
    val effectiveClientMetadata: ClientMetadata?
        get() = client.effectiveClientMetadata ?: authorizationRequest.clientMetadata

    /**
     * Local input for consent, signing and encryption, including registered verifier metadata.
     * Use [authorizationRequest] whenever the original wire fields are needed.
     */
    val requestWithEffectiveMetadata: AuthorizationRequest
        get() = authorizationRequest.presentingWith(effectiveClientMetadata)

    data class Plain(
        override val authorizationRequest: AuthorizationRequest,
        override val client: AuthenticatedClientFacts = AuthenticatedClientFacts.None,
    ) : ResolvedAuthorizationRequest()

    data class UnsignedRequestObject(
        override val authorizationRequest: AuthorizationRequest,
        val requestObject: String,
        override val client: AuthenticatedClientFacts = AuthenticatedClientFacts.unsignedRequestObject(
            metadata = null,
            request = authorizationRequest,
        ),
    ) : ResolvedAuthorizationRequest()

    data class AuthenticatedRequestObject(
        override val authorizationRequest: AuthorizationRequest,
        val requestObject: String,
        /** Authentication facts established by [AuthorizationRequestResolver]. */
        val authentication: RequestObjectAuthentication,
        override val client: AuthenticatedClientFacts = AuthenticatedClientFacts.signed(
            metadata = null,
            request = authorizationRequest,
        ),
    ) : ResolvedAuthorizationRequest()
}
