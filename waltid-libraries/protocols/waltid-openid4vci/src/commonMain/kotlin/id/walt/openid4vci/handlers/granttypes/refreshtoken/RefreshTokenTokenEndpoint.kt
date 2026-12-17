package id.walt.openid4vci.handlers.granttypes.refreshtoken

import id.walt.openid4vci.clientauth.attestation.clientAuthenticationClaims
import id.walt.openid4vci.clientauth.attestation.readSessionClientAttestation
import id.walt.openid4vci.DEFAULT_ACCESS_TOKEN_LIFETIME_SECONDS
import id.walt.openid4vci.DefaultClient
import id.walt.openid4vci.GrantType
import id.walt.openid4vci.TokenType
import id.walt.openid4vci.tokens.access.accessTokenType
import id.walt.openid4vci.tokens.access.dpopAccessTokenClaims
import id.walt.openid4vci.tokens.access.refreshTokenDpopBinding
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.handlers.endpoints.token.TokenEndpointHandler
import kotlin.coroutines.cancellation.CancellationException
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRepository
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.DuplicateCodeException
import id.walt.openid4vci.repository.refresh.DefaultRefreshTokenRecord
import id.walt.openid4vci.repository.refresh.RefreshTokenRepository
import id.walt.openid4vci.requests.token.AccessTokenRequest
import id.walt.openid4vci.requests.token.sanitizeForStorage
import id.walt.openid4vci.responses.token.AccessTokenResponse
import id.walt.openid4vci.responses.token.TokenResponseOptions
import id.walt.openid4vci.responses.token.InvalidTokenCredentialAuthorization
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.tokens.access.AccessTokenIssuer
import id.walt.openid4vci.tokens.jwt.defaultAccessTokenClaims
import id.walt.openid4vci.tokens.refresh.RefreshTokenGenerationRequest
import id.walt.openid4vci.tokens.refresh.RefreshTokenIssuer
import id.walt.openid4vci.tokens.refresh.RefreshTokenVerifier
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private const val REFRESH_TOKEN_ATTESTATION_KEY_THUMBPRINT = "walt_refresh_token_attestation_key_thumbprint"

/**
 * [ensureGrantActive] checks current grant activity on every call. When a deadline is supplied,
 * it also retains the active grant through that deadline. Return false for a missing, expired
 * or revoked grant, and propagate storage failures.
 */
class RefreshTokenTokenEndpoint internal constructor(
    private val refreshTokenRepository: RefreshTokenRepository,
    private val accessTokenIssuer: AccessTokenIssuer,
    private val refreshTokenIssuer: RefreshTokenIssuer,
    private val refreshTokenVerifier: RefreshTokenVerifier,
    private val ensureGrantActive: suspend (id: String, retainThrough: Instant?) -> Boolean,
    private val clock: Clock,
) : TokenEndpointHandler {
    constructor(
        refreshTokenRepository: RefreshTokenRepository,
        accessTokenIssuer: AccessTokenIssuer,
        refreshTokenIssuer: RefreshTokenIssuer,
        refreshTokenVerifier: RefreshTokenVerifier,
        ensureGrantActive: suspend (id: String, retainThrough: Instant?) -> Boolean,
    ) : this(refreshTokenRepository, accessTokenIssuer, refreshTokenIssuer, refreshTokenVerifier, ensureGrantActive, Clock.System)

    override fun canHandleTokenEndpointRequest(request: AccessTokenRequest): Boolean =
        request.grantTypes.contains(GrantType.RefreshToken.value)

    override suspend fun handleTokenEndpointRequest(request: AccessTokenRequest, options: TokenResponseOptions): AccessTokenResponseResult {
        val unresolvedRequest = request.withSession(null)

        if (!canHandleTokenEndpointRequest(request)) {
            return AccessTokenResponseResult.Failure(
                request = unresolvedRequest,
                error = OAuthError(OAuthErrorCodes.UNSUPPORTED_GRANT_TYPE, "refresh_token grant not requested"),
            )
        }

        val rawRefreshToken = request.requestForm["refresh_token"]?.firstOrNull()
            ?: return AccessTokenResponseResult.Failure(
                unresolvedRequest,
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Missing refresh_token"),
            )
        val clientId = request.client.id.takeIf { it.isNotBlank() }
        val verifiedRefreshToken = try {
            refreshTokenVerifier.verify(
                token = rawRefreshToken,
                expectedIssuer = request.issClaim,
                expectedClientId = clientId,
            )
        } catch (_: IllegalArgumentException) {
            return AccessTokenResponseResult.Failure(
                unresolvedRequest,
                OAuthError(OAuthErrorCodes.INVALID_GRANT, "Refresh token is invalid"),
            )
        }
        val refreshTokenSignature = try {
            refreshTokenIssuer.signature(rawRefreshToken)
        } catch (_: IllegalArgumentException) {
            return AccessTokenResponseResult.Failure(
                unresolvedRequest,
                OAuthError(OAuthErrorCodes.INVALID_GRANT, "Refresh token is invalid"),
            )
        }
        val record = try {
            refreshTokenRepository.get(refreshTokenSignature)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return AccessTokenResponseResult.Failure(unresolvedRequest,
                OAuthError(OAuthErrorCodes.SERVER_ERROR, "Refresh token lookup failed"))
        } ?: return AccessTokenResponseResult.Failure(
            unresolvedRequest,
            OAuthError(OAuthErrorCodes.INVALID_GRANT, "Refresh token is invalid"),
        )

        val resolvedRequest = unresolvedRequest.withSession(record.session.copy())

        return try {
            val session = requireNotNull(resolvedRequest.session)
            val grantId = record.authorizationGrantId
            if (!record.active || clock.now() >= record.expiresAt ||
                grantId != verifiedRefreshToken.authorizationGrantId ||
                (grantId != null && !ensureGrantActive(grantId, null))
            ) {
                return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_GRANT, "Refresh token is invalid"),
                )
            }

            val tokenClientId = verifiedRefreshToken.issuedFor?.takeIf { it.isNotBlank() }
            if (record.clientId != null) {
                if (tokenClientId != record.clientId) {
                    return AccessTokenResponseResult.Failure(
                        resolvedRequest,
                        OAuthError(OAuthErrorCodes.INVALID_GRANT, "Client mismatch for refresh token"),
                    )
                }
                if (clientId != null && clientId != record.clientId) {
                    return AccessTokenResponseResult.Failure(
                        resolvedRequest,
                        OAuthError(OAuthErrorCodes.INVALID_GRANT, "Client mismatch for refresh token"),
                    )
                }
            } else if (tokenClientId != null) {
                return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_GRANT, "Client mismatch for refresh token"),
                )
            }

            if (record.dpopJwkThumbprint != null) {
                if (request.dpopJwkThumbprint == null) {
                    return AccessTokenResponseResult.Failure(
                        resolvedRequest, OAuthError(OAuthErrorCodes.INVALID_DPOP_PROOF, "DPoP proof is required for this refresh token"),
                    )
                }
                if (request.dpopJwkThumbprint != record.dpopJwkThumbprint) {
                    return AccessTokenResponseResult.Failure(
                        resolvedRequest, OAuthError(OAuthErrorCodes.INVALID_GRANT, "DPoP key does not match refresh token"),
                    )
                }
            }

            val storedAttestationKey = readSessionClientAttestation(session)?.confirmationKeyThumbprint()
                ?: session.customAttributes[REFRESH_TOKEN_ATTESTATION_KEY_THUMBPRINT]
            val currentAttestationKey = request.authenticatedClient?.attestation?.confirmationKeyThumbprint()
            if (record.dpopJwkThumbprint != null && storedAttestationKey == null && currentAttestationKey != null) {
                return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_GRANT, "A new grant is required to add client attestation to a DPoP-bound refresh token"),
                )
            }
            if (storedAttestationKey != null) {
                if (currentAttestationKey == null) {
                    return AccessTokenResponseResult.Failure(
                        resolvedRequest,
                        OAuthError(OAuthErrorCodes.INVALID_CLIENT, "Client attestation is required for this refresh token"),
                    )
                }
                if (currentAttestationKey != storedAttestationKey) {
                    return AccessTokenResponseResult.Failure(
                        resolvedRequest,
                        OAuthError(OAuthErrorCodes.INVALID_GRANT, "Client attestation key mismatch for refresh token"),
                    )
                }
            }

            val requestedScope = request.requestedScopes.ifEmpty { record.grantedScopes }
            if (!record.grantedScopes.containsAll(requestedScope)) {
                return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_SCOPE, "Requested scopes exceed the authorized scope"),
                )
            }

            val subject = session.subject?.takeIf { it.isNotBlank() }
                ?: return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_REQUEST, "subject is required in session"),
                )

            val grantedScopes = requestedScope.toSet()
            val effectiveClientId = clientId ?: record.clientId ?: tokenClientId
            val updatedClient = if (request.client.grantTypes.contains(GrantType.RefreshToken.value)) {
                request.client.takeIf { it.id == effectiveClientId.orEmpty() }
                    ?: DefaultClient(
                        id = effectiveClientId.orEmpty(),
                        redirectUris = request.client.redirectUris,
                        grantTypes = request.client.grantTypes,
                        responseTypes = request.client.responseTypes,
                        scopes = request.client.scopes,
                        audience = request.client.audience,
                    )
            } else {
                DefaultClient(
                    id = effectiveClientId.orEmpty(),
                    redirectUris = request.client.redirectUris,
                    grantTypes = request.client.grantTypes + GrantType.RefreshToken.value,
                    responseTypes = request.client.responseTypes,
                    scopes = request.client.scopes,
                    audience = request.client.audience,
                )
            }
            val updatedRequest = resolvedRequest
                .withClient(updatedClient)
                .markGrantTypeHandled(GrantType.RefreshToken.value)
                .withGrantedScopes(grantedScopes)
                .withGrantedAudience(record.grantedAudience)

            val credentialAuthorization = options.credentialAuthorizationResolver?.invoke(updatedRequest, record.grantedAuthorizationDetails)

            val now = clock.now()
            val sessionExpiresAt = session.expiresAt[TokenType.ACCESS_TOKEN]?.takeIf { it > now }
            val defaultAccessTokenExpiry = now + DEFAULT_ACCESS_TOKEN_LIFETIME_SECONDS.seconds
            val configuredAccessTokenExpiry = sessionExpiresAt ?: defaultAccessTokenExpiry
            val accessTokenExpiresAt = credentialAuthorization?.issuanceDeadline?.let { minOf(it, defaultAccessTokenExpiry) }
                ?: credentialAuthorization?.accessTokenDeadline?.let { minOf(it, configuredAccessTokenExpiry) }
                ?: configuredAccessTokenExpiry
            // JWT exp is exclusive and encoded in whole seconds. Check before signing or rotating.
            if (accessTokenExpiresAt.epochSeconds <= clock.now().epochSeconds) {
                val description = if (credentialAuthorization?.issuanceDeadline != null) {
                    "Issuance deadline has expired"
                } else {
                    "Access token deadline has expired"
                }
                return AccessTokenResponseResult.Failure(
                    resolvedRequest, OAuthError(OAuthErrorCodes.INVALID_GRANT, description),
                )
            }
            val activeAtMint = grantId == null || ensureGrantActive(grantId, accessTokenExpiresAt)
            if (!activeAtMint || clock.now() >= minOf(record.expiresAt, verifiedRefreshToken.expiresAt)) {
                return AccessTokenResponseResult.Failure(resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_GRANT, "Refresh grant is inactive"))
            }
            val issuer = updatedRequest.issClaim ?: verifiedRefreshToken.issuer
            val accessToken = accessTokenIssuer.issue(
                defaultAccessTokenClaims(
                    subject = subject,
                    issuer = issuer,
                    audience = record.grantedAudience.firstOrNull(),
                    scopes = grantedScopes,
                    issuedAt = now,
                    expiresAt = accessTokenExpiresAt,
                    additional = buildMap {
                        putAll(session.clientAuthenticationClaims())
                        putAll(updatedRequest.dpopAccessTokenClaims())
                        credentialAuthorization?.let { putAll(it.tokenClaims()) }
                        grantId?.let { put(AuthorizationGrant.TOKEN_CLAIM, it) }
                        effectiveClientId?.let { put("client_id", it) }
                        session.customAttributes["issuance_session_id"]?.let {
                            put("issuance_session_id", it)
                        }
                    },
                ),
            )

            val refreshToken = if (record.dpopJwkThumbprint != null || storedAttestationKey != null) {
                rawRefreshToken
            } else {
                val newRefreshToken = refreshTokenIssuer.issue(
                    RefreshTokenGenerationRequest(
                        authorizationGrantId = grantId,
                        issuer = issuer,
                        subject = subject,
                        clientId = record.clientId,
                        scopes = record.grantedScopes,
                        expiresAt = record.expiresAt,
                        sessionId = session.customAttributes["issuance_session_id"],
                        issuedAt = now,
                    )
                )
                // Keep the original credential evidence and store the new refresh binding separately.
                val replacementSession = currentAttestationKey?.let {
                    session.withCustomAttribute(REFRESH_TOKEN_ATTESTATION_KEY_THUMBPRINT, it)
                } ?: session
                val newRecord = DefaultRefreshTokenRecord(
                    tokenSignature = refreshTokenIssuer.signature(newRefreshToken),
                    accessTokenRequest = updatedRequest.withSession(replacementSession).sanitizeForStorage(),
                    accessTokenSignature = accessTokenIssuer.signature(accessToken),
                    clientId = record.clientId,
                    grantedScopes = record.grantedScopes,
                    grantedAudience = record.grantedAudience,
                    session = replacementSession,
                    expiresAt = record.expiresAt,
                    grantedAuthorizationDetails = record.grantedAuthorizationDetails,
                    dpopJwkThumbprint = updatedRequest.refreshTokenDpopBinding(),
                    authorizationGrantId = grantId,
                )
                if (refreshTokenRepository.rotate(refreshTokenSignature, newRecord) == null) {
                    return AccessTokenResponseResult.Failure(
                        resolvedRequest,
                        OAuthError(OAuthErrorCodes.INVALID_GRANT, "Refresh token is invalid"),
                    )
                }
                newRefreshToken
            }

            val expiresIn = computeRemainingSeconds(accessTokenExpiresAt)
            val scope = grantedScopes.takeIf { it.isNotEmpty() }?.joinToString(" ")

            AccessTokenResponseResult.Success(
                request = updatedRequest,
                credentialAuthorization = credentialAuthorization,
                clientAttestation = readSessionClientAttestation(session),
                response = AccessTokenResponse(
                    accessToken = accessToken,
                    tokenType = updatedRequest.accessTokenType(),
                    expiresIn = expiresIn,
                    refreshToken = refreshToken,
                    scope = scope,
                ),
            )
        } catch (e: DuplicateCodeException) {
            AccessTokenResponseResult.Failure(
                resolvedRequest,
                OAuthError(OAuthErrorCodes.SERVER_ERROR, e.message),
            )
        } catch (e: InvalidTokenCredentialAuthorization) {
            // The provider maps selection errors to invalid_request. The refresh
            // token is still valid and has not been rotated at this point.
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AccessTokenResponseResult.Failure(
                resolvedRequest,
                OAuthError(OAuthErrorCodes.SERVER_ERROR, "Refresh token processing failed"),
            )
        }
    }

    private fun computeRemainingSeconds(expiresAt: Instant): Long =
        (expiresAt.epochSeconds - clock.now().epochSeconds).coerceAtLeast(0)

}

internal suspend fun ensureGrantActive(repository: AuthorizationCodeRepository, clock: Clock, id: String, retainThrough: Instant?): Boolean {
    var grant = repository.get(id) ?: return false
    while (true) {
        if (!grant.isActiveAt(clock.now())) return false
        if (retainThrough == null || retainThrough <= grant.retainUntil) return true
        val extended = grant.copy(retainUntil = retainThrough, revision = grant.revision + 1)
        if (repository.save(extended, grant)) return true
        val latest = repository.get(id) ?: return false
        if (latest.revision == grant.revision) return false
        grant = latest
    }
}
