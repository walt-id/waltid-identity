package id.walt.openid4vci.core

import id.walt.openid4vci.attestation.AttestationStatusResolver
import id.walt.trust.decision.TrustDecisionEvaluator

import id.walt.openid4vci.clientauth.ClientAuthenticationServiceConfig
import id.walt.openid4vci.clientauth.ClientAuthenticationServiceResolver
import id.walt.openid4vci.clientauth.attestation.ClientAttestationConfig
import id.walt.openid4vci.dpop.DPoPProofVerifier
import id.walt.openid4vci.handlers.endpoints.authorization.AuthorizationEndpointHandlers
import id.walt.openid4vci.handlers.endpoints.credential.CredentialEndpointHandlers
import id.walt.openid4vci.handlers.endpoints.par.PushedAuthorizationEndpointHandlers
import id.walt.openid4vci.handlers.endpoints.token.TokenEndpointHandlers
import id.walt.openid4vci.pkce.PkceServiceConfig
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeConfig
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeIssuer
import id.walt.openid4vci.proofs.CredentialProofVerifier
import id.walt.openid4vci.proofs.DefaultCredentialProofVerifier
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRepository
import id.walt.openid4vci.repository.par.PARRepository
import id.walt.openid4vci.resolvers.RegisteredRedirectUriResolver
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRepository
import id.walt.openid4vci.repository.refresh.RefreshTokenRepository
import id.walt.openid4vci.requests.credential.encryption.CredentialRequestDecryptor
import id.walt.openid4vci.tokens.access.AccessTokenIssuer
import id.walt.openid4vci.tokens.access.AccessTokenVerifier
import id.walt.openid4vci.tokens.refresh.RefreshTokenIssuer
import id.walt.openid4vci.tokens.refresh.RefreshTokenVerifier
import id.walt.openid4vci.responses.par.PushedAuthorizationResponse
import id.walt.openid4vci.responses.credential.encryption.CredentialResponseEncryptor
import id.walt.openid4vci.responses.credential.encryption.Crypto2JweCredentialResponseEncryptor
import id.walt.openid4vci.validation.AccessTokenRequestValidator
import id.walt.openid4vci.validation.AuthorizationRequestValidator
import id.walt.openid4vci.validation.CredentialRequestValidator
import id.walt.openid4vci.validation.IssuerStateValidator
import id.walt.openid4vci.validation.NotificationRequestValidator
import id.walt.openid4vci.validation.DefaultNotificationRequestValidator

/**
 * Configuration holds handler registries and injectable objects used by the provider.
 *
 * Roadmap (mirrors the bullets in Builder.kt):
 * - authorizationRequestValidator → parse/validate authorize endpoint input
 * - accessTokenRequestValidator → parse/validate token endpoint input
 * - authorizationEndpointHandlers / tokenEndpointHandlers → the handlers
 * - repository → placeholder storage until implementation
 * - builder adaptability → expose knobs so advanced callers can replace validators or strategies
 *
 * All dependencies are supplied explicitly when building the config. The bundled in-memory
 * repositories stay internal to the DI layer so applications pass in their own implementations.
 */
data class OAuth2ProviderConfig(
    val authorizationServerIssuer: String? = null,

    val authorizationRequestValidator: AuthorizationRequestValidator,
    val issuerStateValidator: IssuerStateValidator? = null,
    val authorizationEndpointHandlers: AuthorizationEndpointHandlers,
    val authorizationCodeRepository: AuthorizationCodeRepository,

    val pushedAuthorizationEndpointHandlers: PushedAuthorizationEndpointHandlers = PushedAuthorizationEndpointHandlers(),
    val pushedAuthorizationConfig: PushedAuthorizationConfig? = null,

    // Static client-auth setup for providers with one fixed runtime configuration.
    val clientAuthenticationServiceConfig: ClientAuthenticationServiceConfig = ClientAuthenticationServiceConfig(),
    // Dynamic client-auth setup for singleton providers that resolve configuration from request context.
    // If present, it owns client-auth policy for the request. Static config is used only when this is null.
    val clientAuthenticationServiceResolver: ClientAuthenticationServiceResolver? = null,
    val clientAttestationConfig: ClientAttestationConfig? = null,

    val accessTokenRequestValidator: AccessTokenRequestValidator,
    val tokenEndpointHandlers: TokenEndpointHandlers,
    val accessTokenIssuer: AccessTokenIssuer,
    val accessTokenVerifier: AccessTokenVerifier? = null,
    val dpopProofVerifier: DPoPProofVerifier? = null,
    val refreshTokenIssuer: RefreshTokenIssuer,
    val refreshTokenVerifier: RefreshTokenVerifier,
    val refreshTokenRepository: RefreshTokenRepository,

    val preAuthorizedCodeRepository: PreAuthorizedCodeRepository,

    val credentialRequestValidator: CredentialRequestValidator,
    val credentialRequestDecryptor: CredentialRequestDecryptor? = null,
    val credentialProofVerifier: CredentialProofVerifier = DefaultCredentialProofVerifier(),
    val credentialEndpointHandlers: CredentialEndpointHandlers,
    val credentialResponseEncryptor: CredentialResponseEncryptor = Crypto2JweCredentialResponseEncryptor,
    val pkceServiceConfig: PkceServiceConfig = PkceServiceConfig(),
    val attestationStatusResolver: AttestationStatusResolver? = null,

    val notificationRequestValidator: NotificationRequestValidator = DefaultNotificationRequestValidator(),
    /** Token endpoint proof policy for the issuer serving this request. */
    val requireDpop: suspend () -> Boolean = { false },
    val authorizationCodeConfig: AuthorizationCodeConfig = AuthorizationCodeConfig(),
    val preAuthorizedCodeConfig: PreAuthorizedCodeConfig = PreAuthorizedCodeConfig(),
    /** Anonymous access setting for the default issuer. A custom issuer supplies its own setting. */
    val preAuthorizedCodeAnonymousAccessSupported: Boolean = true,
    /** Resolve issuer-specific settings in the current request context, if supplied. */
    val preAuthorizedCodeConfigResolver: (suspend () -> PreAuthorizedCodeConfig)? = null,
    /** Optional issuer factory. Use the supplied repository and resolver to share redemption configuration. */
    val preAuthorizedCodeIssuerFactory: ((PreAuthorizedCodeRepository, suspend () -> PreAuthorizedCodeConfig) -> PreAuthorizedCodeIssuer)? = null,
    /** Decides on status lists signed by a wallet provider's revocation service, when an attestation's policy accepts them. */
    val attestationTrustEvaluator: TrustDecisionEvaluator? = null,
) {
    internal suspend fun resolvePreAuthorizedCodeConfig(): PreAuthorizedCodeConfig =
        preAuthorizedCodeConfigResolver?.invoke() ?: preAuthorizedCodeConfig
}

data class PushedAuthorizationConfig(
    val repository: PARRepository,
    val requestUriPrefix: String = PushedAuthorizationResponse.DEFAULT_REQUEST_URI_PREFIX,
    val lifetimeSeconds: Int = 90,
    /** Evaluated for each authorization request, including providers shared by multiple issuers. */
    val enforcePushedAuthorizationRequests: suspend () -> Boolean = { false },
    /** Optional issuer-managed callbacks for PAR errors. Unregistered callbacks always fail locally. */
    val registeredRedirectUriResolver: RegisteredRedirectUriResolver?,
) {
    // Keep the published signatures and trailing lambdas bound to the enforcement policy.
    constructor(
        repository: PARRepository,
        requestUriPrefix: String = PushedAuthorizationResponse.DEFAULT_REQUEST_URI_PREFIX,
        lifetimeSeconds: Int = 90,
        enforcePushedAuthorizationRequests: suspend () -> Boolean = { false },
    ) : this(repository, requestUriPrefix, lifetimeSeconds, enforcePushedAuthorizationRequests, null)

    fun copy(
        repository: PARRepository = this.repository,
        requestUriPrefix: String = this.requestUriPrefix,
        lifetimeSeconds: Int = this.lifetimeSeconds,
        enforcePushedAuthorizationRequests: suspend () -> Boolean = this.enforcePushedAuthorizationRequests,
    ): PushedAuthorizationConfig =
        copy(repository, requestUriPrefix, lifetimeSeconds, enforcePushedAuthorizationRequests, registeredRedirectUriResolver)

    init {
        require(requestUriPrefix.isNotBlank()) { "PAR requestUriPrefix must not be blank" }
        require(lifetimeSeconds > 0) { "PAR lifetimeSeconds must be positive" }
    }
}
