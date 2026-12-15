package id.walt.openid4vci.core

import id.walt.openid4vci.deferred.DeferredCredentialResponseContext
import id.walt.certificate.x509.X509Certificate
import id.walt.openid4vci.Session
import id.walt.openid4vci.errors.CredentialError
import id.walt.openid4vci.errors.NotificationError
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.metadata.issuer.CredentialConfiguration
import id.walt.mdoc.dataelement.json.JsonObjectToCborMappingConfig as LegacyMdocJsonObjectToCborMappingConfig
import id.walt.openid4vci.requests.authorization.AuthorizationRequest
import id.walt.openid4vci.requests.authorization.AuthorizationRequestResult
import id.walt.openid4vci.requests.token.AccessTokenRequest
import id.walt.openid4vci.requests.token.AccessTokenRequestResult
import id.walt.openid4vci.requests.credential.CredentialRequest
import id.walt.openid4vci.requests.credential.CredentialRequestResult
import id.walt.openid4vci.requests.notification.IssuedCredentialNotification
import id.walt.openid4vci.requests.notification.NotificationRequest
import id.walt.openid4vci.requests.notification.NotificationRequestResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponse
import id.walt.openid4vci.responses.authorization.AuthorizationResponseResult
import id.walt.openid4vci.responses.authorization.AuthorizationResponseHttp
import id.walt.openid4vci.responses.authorization.authorizationErrorRedirect
import id.walt.openid4vci.responses.OpenId4VciResponseHeaders
import id.walt.openid4vci.responses.par.PushedAuthorizationResponse
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseHttp
import id.walt.openid4vci.responses.par.PushedAuthorizationResponseResult
import id.walt.openid4vci.responses.token.AccessTokenResponse
import id.walt.openid4vci.responses.token.AccessTokenResponseHttp
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.responses.token.TokenResponseOptions
import id.walt.openid4vci.responses.credential.CredentialResponseResult
import id.walt.openid4vci.responses.credential.CredentialResponse
import id.walt.openid4vci.responses.credential.CredentialResponseHttp
import id.walt.openid4vci.responses.notification.NotificationResponseHttp
import id.walt.openid4vci.responses.notification.NotificationResponseResult
import id.walt.openid4vci.tokens.access.AccessTokenAuthorizationScheme
import id.walt.openid4vci.tokens.access.ProtectedResourceAccessTokenContext
import id.walt.openid4vci.handlers.endpoints.credential.Crypto2CredentialSigningKey
import id.walt.openid4vci.handlers.endpoints.credential.CredentialIssuanceInputProvider
import id.walt.crypto.keys.Key
import id.walt.openid4vci.proofs.CredentialProofValidationContext
import id.walt.openid4vci.metadata.issuer.CredentialDisplay
import id.walt.sdjwt.SDMap
import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant

/**
 * Minimal OAuth2 provider contract scoped to the authorization-code/pre-authorized code grants.
 *
 * Methods follow the structure commonly used by established OAuth servers:
 * - `createAuthorizationRequest`/`createAuthorizationResponse` replace helpers by returning domain
 *   DTOs instead of writing to HTTP primitives.
 * - `writeAuthorizationError`/`writeAuthorizationResponse` encapsulate response-mode formatting for tests
 *   and framework integration.
 * - `createAccessTokenRequest`/`createAccessTokenResponse` cover the token endpoint, and the `write*` variants
 *   produce RFC6749-compliant bodies.
 *
 * Parameters will be changed. However, we have to keep the implementation framework-agnostic (Ktor, Spring).
 */
interface OAuth2Provider {
    // OAuth2.0 - Authorization Endpoint
    suspend fun createAuthorizationRequest(parameters: Map<String, List<String>>): AuthorizationRequestResult

    suspend fun createAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
        session: Session
    ): AuthorizationResponseResult

    fun writeAuthorizationError(error: OAuthError): AuthorizationResponseHttp

    /** A rejected request can redirect only to a verified callback and never carries browser state. */
    fun writeAuthorizationError(failure: AuthorizationRequestResult.Failure): AuthorizationResponseHttp {
        val redirect = failure.redirect ?: return writeAuthorizationError(failure.error)
        return authorizationErrorRedirect(
            redirectUri = redirect.uri,
            error = failure.error,
            state = null,
            issuer = redirect.issuer,
            headers = OpenId4VciResponseHeaders.NO_STORE_WITH_PRAGMA,
        )
    }

    fun writeAuthorizationError(
        authorizationRequest: AuthorizationRequest,
        error: OAuthError
    ): AuthorizationResponseHttp

    fun writeAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
        response: AuthorizationResponse
    ): AuthorizationResponseHttp

    // OAuth2.0 - Pushed Authorization Request Endpoint
    /** Supply the trusted public [parEndpointUri] when verifying a DPoP proof. */
    suspend fun createPushedAuthorizationRequest(
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>> = emptyMap(),
        parEndpointUri: String? = null,
    ): AuthorizationRequestResult

    suspend fun createPushedAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
    ): PushedAuthorizationResponseResult

    fun writePushedAuthorizationError(error: OAuthError): PushedAuthorizationResponseHttp

    fun writePushedAuthorizationError(
        authorizationRequest: AuthorizationRequest,
        error: OAuthError,
    ): PushedAuthorizationResponseHttp

    fun writePushedAuthorizationResponse(
        authorizationRequest: AuthorizationRequest,
        response: PushedAuthorizationResponse,
    ): PushedAuthorizationResponseHttp

    // OAuth2.0 - Token Endpoint
    suspend fun createAccessTokenRequest(
        parameters: Map<String, List<String>>,
        session: Session? = null
    ): AccessTokenRequestResult =
        createAccessTokenRequest(parameters, emptyMap(), session)

    suspend fun createAccessTokenRequest(
        parameters: Map<String, List<String>>,
        headers: Map<String, List<String>>,
        session: Session? = null,
        tokenEndpointUri: String? = null,
    ): AccessTokenRequestResult

    suspend fun createAccessTokenResponse(
        request: AccessTokenRequest,
        options: TokenResponseOptions = TokenResponseOptions(),
    ): AccessTokenResponseResult

    fun writeAccessTokenError(error: OAuthError): AccessTokenResponseHttp

    fun writeAccessTokenError(request: AccessTokenRequest, error: OAuthError): AccessTokenResponseHttp

    fun writeAccessTokenResponse(request: AccessTokenRequest, response: AccessTokenResponse): AccessTokenResponseHttp

    /**
     * Capture verified authentication, proofs and bindings for a deferred transaction.
     * Temporary status failures may remain pending. Delivery must use the deferred
     * response pipeline to revalidate status and lifetimes against the saved evidence.
     */
    suspend fun acceptCredentialRequest(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        credentialIdentifier: String,
        credentialConfigurationId: String,
        proofValidationContext: CredentialProofValidationContext,
    ): id.walt.openid4vci.requests.credential.AcceptedCredentialRequest

    suspend fun createDeferredCredentialRequest(
        parameters: Map<String, List<String>>,
        accessTokenContext: ProtectedResourceAccessTokenContext,
    ): id.walt.openid4vci.deferred.DeferredCredentialRequestResult

    suspend fun createDeferredCredentialRequest(
        encryptedRequest: String,
        accessTokenContext: ProtectedResourceAccessTokenContext,
    ): id.walt.openid4vci.deferred.DeferredCredentialRequestResult

    /** Validate persisted acceptance and prepare fresh or checkpointed credentials for delivery. */
    suspend fun createDeferredCredentialResponse(
        request: id.walt.openid4vci.deferred.DeferredCredentialRequest,
        response: CredentialResponse,
        context: DeferredCredentialResponseContext? = null,
    ): CredentialResponseResult

    suspend fun writeDeferredCredentialResponse(
        request: id.walt.openid4vci.deferred.DeferredCredentialRequest,
        response: CredentialResponse,
    ): CredentialResponseHttp

    fun writeDeferredCredentialError(error: CredentialError): CredentialResponseHttp = writeCredentialError(error)
    fun writeDeferredCredentialError(error: OAuthError): CredentialResponseHttp = writeCredentialError(error)

    // Issuer API - Credential Endpoint
    suspend fun createCredentialRequest(
        parameters: Map<String, List<String>>,
        session: Session? = null,
        accessTokenContext: ProtectedResourceAccessTokenContext? = null,
    ): CredentialRequestResult

    suspend fun createCredentialRequest(
        encryptedCredentialRequest: String,
        session: Session? = null,
        accessTokenContext: ProtectedResourceAccessTokenContext? = null,
    ): CredentialRequestResult

    suspend fun createCredentialResponse(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        issuerKey: Key,
        issuerId: String,
        issuanceInputData: CredentialIssuanceInputProvider,
        dataMapping: JsonObject? = null,
        selectiveDisclosure: SDMap? = null,
        x5Chain: List<X509Certificate>? = null,
        display: List<CredentialDisplay>? = null,
        w3cVersion: String? = null,
        mDocNameSpacesDataMappingConfig: Map<String, LegacyMdocJsonObjectToCborMappingConfig>? = null,
        authorizedTransactionDataTypes: List<String>? = null,
        validFrom: Instant? = null,
        validUntil: Instant? = null,
        expectedUpdate: Instant? = null,
        proofValidationContext: CredentialProofValidationContext? = null,
        notificationId: String? = null,
    ): CredentialResponseResult

    suspend fun createCredentialResponse(
        request: CredentialRequest,
        configuration: CredentialConfiguration,
        issuerKey: Crypto2CredentialSigningKey,
        issuerId: String,
        issuanceInputData: CredentialIssuanceInputProvider,
        dataMapping: JsonObject? = null,
        selectiveDisclosure: SDMap? = null,
        x5Chain: List<X509Certificate>? = null,
        display: List<CredentialDisplay>? = null,
        w3cVersion: String? = null,
        mDocNameSpacesDataMappingConfig: Map<String, LegacyMdocJsonObjectToCborMappingConfig>? = null,
        authorizedTransactionDataTypes: List<String>? = null,
        validFrom: Instant? = null,
        validUntil: Instant? = null,
        expectedUpdate: Instant? = null,
        proofValidationContext: CredentialProofValidationContext? = null,
        notificationId: String? = null,
    ): CredentialResponseResult

    fun writeCredentialError(error: CredentialError): CredentialResponseHttp

    fun writeCredentialError(request: CredentialRequest, error: CredentialError): CredentialResponseHttp

    fun writeCredentialError(error: OAuthError): CredentialResponseHttp

    fun writeCredentialError(request: CredentialRequest, error: OAuthError): CredentialResponseHttp

    /** Suspending because response encryption performs key agreement, which is asynchronous on every crypto2 target. */
    suspend fun writeCredentialResponse(
        request: CredentialRequest,
        response: CredentialResponse
    ): CredentialResponseHttp

    // Issuer API - Notification Endpoint
    /**
     * Verifies the access token and DPoP binding before validating [parameters].
     * A missing verifier or invalid token is an OAuth failure, before notification parameter validation.
     */
    suspend fun createNotificationRequest(
        parameters: Map<String, List<String>>,
        accessTokenContext: ProtectedResourceAccessTokenContext,
    ): NotificationRequestResult

    /** Resolves a verified request against authorized stored records without persisting changes. */
    fun createNotificationResponse(
        request: NotificationRequest,
        storedNotifications: List<IssuedCredentialNotification>,
        authorizedCredentialIdentifiers: Set<String>,
    ): NotificationResponseResult

    fun writeNotificationError(error: NotificationError): NotificationResponseHttp

    fun writeNotificationError(
        error: OAuthError,
        scheme: AccessTokenAuthorizationScheme,
    ): NotificationResponseHttp

    fun writeNotificationResponse(result: NotificationResponseResult): NotificationResponseHttp
}
