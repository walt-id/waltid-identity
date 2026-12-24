package id.walt.openid4vci.handlers.granttypes.authorizationcode

import id.walt.openid4vci.repository.authorization.AuthorizationGrantState
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRecord
import id.walt.openid4vci.core.AuthorizationCodeConfig
import id.walt.openid4vci.clientauth.attestation.withClientAuthentication
import id.walt.openid4vci.clientauth.attestation.clientAuthenticationClaims
import id.walt.openid4vci.clientauth.attestation.readSessionClientAttestation
import id.walt.openid4vci.DEFAULT_ACCESS_TOKEN_LIFETIME_SECONDS
import id.walt.openid4vci.DEFAULT_REFRESH_TOKEN_LIFETIME_SECONDS
import id.walt.openid4vci.GrantType
import id.walt.openid4vci.Session
import id.walt.openid4vci.TokenType
import id.walt.openid4vci.dpop.DPoPBinding
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.pkce.PkceService
import id.walt.openid4vci.pkce.PkceVerificationResult
import id.walt.openid4vci.handlers.endpoints.token.TokenEndpointHandler
import id.walt.openid4vci.responses.token.InvalidTokenCredentialAuthorization
import id.walt.openid4vci.repository.refresh.DefaultRefreshTokenRecord
import id.walt.openid4vci.repository.refresh.RefreshTokenRepository
import id.walt.openid4vci.requests.token.AccessTokenRequest
import id.walt.openid4vci.requests.token.sanitizeForStorage
import id.walt.openid4vci.responses.token.AccessTokenResponse
import id.walt.openid4vci.responses.token.TokenResponseOptions
import id.walt.openid4vci.responses.token.TokenCredentialAuthorization
import id.walt.openid4vci.responses.token.AccessTokenResponseResult
import id.walt.openid4vci.tokens.access.AccessTokenIssuer
import id.walt.openid4vci.tokens.access.accessTokenType
import id.walt.openid4vci.tokens.access.refreshTokenDpopBinding
import id.walt.openid4vci.tokens.access.dpopAccessTokenClaims
import id.walt.openid4vci.tokens.refresh.RefreshTokenGenerationRequest
import id.walt.openid4vci.tokens.refresh.RefreshTokenIssuer
import id.walt.openid4vci.tokens.jwt.defaultAccessTokenClaims
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRepository
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.AuthorizationGrantBinding
import id.walt.openid4vci.pkce.Pkce
import kotlinx.serialization.SerializationException
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Token endpoint handler for the authorization-code code grant.
 */
class AuthorizationCodeTokenEndpoint(
    private val codeRepository: AuthorizationCodeRepository,
    private val accessTokenIssuer: AccessTokenIssuer,
    private val refreshTokenRepository: RefreshTokenRepository,
    private val refreshTokenIssuer: RefreshTokenIssuer,
    private val refreshTokenLifetimeSeconds: Long = DEFAULT_REFRESH_TOKEN_LIFETIME_SECONDS,
    private val pkceService: PkceService = PkceService(),
    private val codeConfig: AuthorizationCodeConfig = AuthorizationCodeConfig(),
) : TokenEndpointHandler {

    override fun canHandleTokenEndpointRequest(request: AccessTokenRequest): Boolean =
        request.grantTypes.contains(GrantType.AuthorizationCode.value)

    override suspend fun handleTokenEndpointRequest(
        request: AccessTokenRequest,
        options: TokenResponseOptions
    ): AccessTokenResponseResult {
        val unresolvedRequest = request.withSession(null)

        if (!canHandleTokenEndpointRequest(request)) {
            return AccessTokenResponseResult.Failure(
                unresolvedRequest,
                OAuthError(OAuthErrorCodes.UNSUPPORTED_GRANT_TYPE, "authorization_code grant not requested"),
            )
        }

        val form = request.requestForm
        val code = form["code"]?.singleOrNull()
            ?: return AccessTokenResponseResult.Failure(
                unresolvedRequest,
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Expected exactly one authorization code"),
            )
        val grantId = AuthorizationGrant.idFor(code)
        val redirects = form["redirect_uri"]
        val verifiers = form["code_verifier"]
        val redirectUri = redirects?.singleOrNull()
        val record = try {
            if (verifiers != null && verifiers.size != 1) {
                val pending = consumeCode(grantId, binding = null)
                return AccessTokenResponseResult.Failure(
                    unresolvedRequest.withSession(pending?.session?.copy()),
                    OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Expected exactly one code_verifier"),
                )
            }
            if (redirects != null && redirectUri == null) {
                return AccessTokenResponseResult.Failure(
                    unresolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Expected exactly one redirect_uri"),
                )
            }
            val binding = AuthorizationGrantBinding(
                clientId = request.client.id,
                redirectUri = redirectUri,
                verifierDigest = verifiers?.single()?.takeIf(String::isNotEmpty)?.let(Pkce::generateS256CodeChallenge),
                dpopThumbprint = request.dpopJwkThumbprint,
                attestationThumbprint = request.authenticatedClient?.attestation?.confirmationKeyThumbprint(),
            )
            consumeCode(grantId, binding)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SerializationException) {
            val error = OAuthError(OAuthErrorCodes.INVALID_GRANT, "Authorization code record is invalid")
            return AccessTokenResponseResult.Failure(unresolvedRequest, error)
        } catch (e: Exception) {
            return AccessTokenResponseResult.Failure(
                unresolvedRequest,
                OAuthError(OAuthErrorCodes.SERVER_ERROR, "Authorization grant lookup failed")
            )
        } ?: return AccessTokenResponseResult.Failure(
            unresolvedRequest,
            OAuthError(OAuthErrorCodes.INVALID_GRANT, "Authorization code is invalid or has already been used"),
        )

        val resolvedRequest = unresolvedRequest.withSession(record.session.copy())

        return try {
            val session = requireNotNull(resolvedRequest.session).withClientAuthentication(request.authenticatedClient)
            val client = request.client
            if (client.id != record.clientId) {
                return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_GRANT, "Client mismatch for authorization code"),
                )
            }

            // RFC6749 §4.1.3: If redirect_uri was present in the authorize request, it MUST be present here and match exactly.
            record.redirectUri?.let { authorizedRedirect ->
                if (redirectUri.isNullOrBlank() || authorizedRedirect != redirectUri) {
                    return AccessTokenResponseResult.Failure(
                        resolvedRequest,
                        OAuthError(OAuthErrorCodes.INVALID_GRANT, "redirect_uri does not match authorization request"),
                    )
                }
            }

            when (val pkce = pkceService.verifyTokenRequest(form, record.pkceBinding)) {
                is PkceVerificationResult.Failure -> return AccessTokenResponseResult.Failure(resolvedRequest, pkce.error)
                PkceVerificationResult.Success -> Unit
            }

            val updatedRequest = resolvedRequest.withSession(session)
                .grantScopes(record.grantedScopes)
                .grantAudience(record.grantedAudience)

            // RFC6749 §5.1 and §3.3: If requested scope exceeds granted scope, reject; otherwise cap to granted.
            val requestedScope = updatedRequest.requestedScopes.ifEmpty { record.grantedScopes }
            if (!record.grantedScopes.containsAll(requestedScope)) {
                return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_SCOPE, "Requested scopes exceed the authorized scope"),
                )
            }
            val scopedRequest = updatedRequest.withGrantedScopes(requestedScope.toSet())

            val subject = session.subject?.takeIf { it.isNotBlank() }
                ?: return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_REQUEST, "subject is required in session"),
                )

            val dpopError = when (val binding = record.dpopBinding) {
                DPoPBinding.Unbound -> null
                is DPoPBinding.Bound -> when (request.dpopJwkThumbprint) {
                    binding.jwkThumbprint -> null
                    null -> OAuthError(OAuthErrorCodes.INVALID_DPOP_PROOF, "DPoP proof is required for this authorization code")
                    else -> OAuthError(OAuthErrorCodes.INVALID_GRANT, "DPoP proof key does not match the authorization code")
                }
                null -> OAuthError(OAuthErrorCodes.INVALID_GRANT, "Restart authorization for this code")
            }
            if (dpopError != null) return AccessTokenResponseResult.Failure(resolvedRequest, dpopError)

            val credentialAuthorization = options.credentialAuthorizationResolver?.invoke(scopedRequest, null)
            val deadline = credentialAuthorization?.issuanceDeadline
            val sessionExpiresAt = deadline?.let { minOf(it, Clock.System.now() + DEFAULT_ACCESS_TOKEN_LIFETIME_SECONDS.seconds) } ?: session.expiresAt[TokenType.ACCESS_TOKEN]
            val expiresAt = sessionExpiresAt ?: (Clock.System.now() + DEFAULT_ACCESS_TOKEN_LIFETIME_SECONDS.seconds)

            val claims = defaultAccessTokenClaims(
                subject = subject,
                issuer = scopedRequest.issClaim ?: client.id,
                audience = record.grantedAudience.firstOrNull(),
                scopes = scopedRequest.grantedScopes,
                expiresAt = expiresAt,
                additional = buildMap {
                    credentialAuthorization?.let { putAll(it.tokenClaims()) }
                    put(AuthorizationGrant.TOKEN_CLAIM, grantId)
                    put("client_id", client.id)
                    session.customAttributes["issuance_session_id"]?.let {
                        put("issuance_session_id", it)
                    }
                    putAll(session.clientAuthenticationClaims())
                    putAll(scopedRequest.dpopAccessTokenClaims())
                },
            )

            val accessToken = accessTokenIssuer.issue(claims)

            val refreshExpiresAt = deadline ?: session.expiresAt[TokenType.REFRESH_TOKEN]
                ?: (Clock.System.now() + refreshTokenLifetimeSeconds.seconds)
            val refreshToken = issueRefreshToken(
                grantId = grantId,
                refreshTokenExpiresAt = refreshExpiresAt,
                request = scopedRequest,
                credentialAuthorization = credentialAuthorization,
                accessToken = accessToken,
                session = deadline?.let { session.withExpiresAt(TokenType.REFRESH_TOKEN, it).withExpiresAt(TokenType.ACCESS_TOKEN, expiresAt) } ?: session,
                subject = subject,
                issuer = scopedRequest.issClaim ?: client.id,
                clientId = client.id,
                grantedScopes = scopedRequest.grantedScopes,
                grantedAudience = record.grantedAudience,
            )

            if (!activate(grantId, maxOf(expiresAt, refreshExpiresAt))) {
                return AccessTokenResponseResult.Failure(unresolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_GRANT, "Authorization grant is inactive"))
            }

            // If no explicit session expiry is configured, return the default lifetime exactly.
            // If an explicit expiry exists, return the real remaining lifetime from now.
            val expiresIn = if (sessionExpiresAt == null) {
                DEFAULT_ACCESS_TOKEN_LIFETIME_SECONDS
            } else {
                computeRemainingSeconds(expiresAt)
            }

            return AccessTokenResponseResult.Success(
                request = scopedRequest,
                credentialAuthorization = credentialAuthorization,
                clientAttestation = readSessionClientAttestation(session),
                response = AccessTokenResponse(
                    accessToken = accessToken,
                    tokenType = scopedRequest.accessTokenType(),
                    expiresIn = expiresIn,
                    refreshToken = refreshToken,
                ),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: InvalidTokenCredentialAuthorization) {
            throw e
        } catch (e: Exception) {
            AccessTokenResponseResult.Failure(resolvedRequest, OAuthError(OAuthErrorCodes.SERVER_ERROR, "Authorization grant processing failed"))
        }
    }

    private suspend fun consumeCode(id: String, binding: AuthorizationGrantBinding?): AuthorizationCodeRecord? {
        var current = codeRepository.get(id) ?: return null
        while (true) {
            when (current.state) {
                AuthorizationGrantState.PENDING -> {
                    if (current.retainUntil <= codeConfig.clock.now()) return null
                    val codeDeadline = binding?.let { codeConfig.claimDeadline(current.record) }
                    if (codeDeadline != null && codeDeadline < current.retainUntil) {
                        // A shorter issuer policy must be visible to the store before a claim can win.
                        val shortened = current.copy(retainUntil = codeDeadline, revision = current.revision + 1)
                        codeRepository.save(shortened, current)
                    } else {
                        val claim = binding.takeIf { codeDeadline != null }
                        val deadline = if (claim == null) current.retainUntil else codeConfig.clock.now() + 5.minutes
                        if (codeRepository.consume(current, claim, deadline)) {
                            return current.record.takeIf { binding == null || claim != null }
                        }
                    }
                }
                AuthorizationGrantState.CLAIMED, AuthorizationGrantState.ACTIVE -> {
                    if (binding == null || current.binding?.matches(binding) != true) return null
                    val revoked = current.copy(state = AuthorizationGrantState.REVOKED, revision = current.revision + 1)
                    if (codeRepository.save(revoked, current)) return null
                }
                AuthorizationGrantState.REVOKED -> return null
            }
            // Retry a competing transition. A store can also reject an expired row before cleanup removes it.
            val latest = codeRepository.get(id) ?: return null
            if (latest.revision == current.revision) return null
            current = latest
        }
    }

    private suspend fun activate(id: String, retainUntil: Instant): Boolean {
        val claimed = codeRepository.get(id) ?: return false
        if (claimed.state != AuthorizationGrantState.CLAIMED || claimed.retainUntil <= codeConfig.clock.now()) return false
        val active = claimed.copy(state = AuthorizationGrantState.ACTIVE, retainUntil = retainUntil, revision = claimed.revision + 1)
        return codeRepository.save(active, claimed)
    }

    private suspend fun issueRefreshToken(
        grantId: String,
        refreshTokenExpiresAt: Instant,
        credentialAuthorization: TokenCredentialAuthorization?,
        request: AccessTokenRequest,
        accessToken: String,
        session: Session,
        subject: String,
        issuer: String,
        clientId: String,
        grantedScopes: Set<String>,
        grantedAudience: Set<String>,
    ): String {
        val refreshSession = session.copy().withExpiresAt(TokenType.REFRESH_TOKEN, refreshTokenExpiresAt)
        val refreshToken = refreshTokenIssuer.issue(
            RefreshTokenGenerationRequest(
                authorizationGrantId = grantId,
                issuer = issuer,
                subject = subject,
                clientId = clientId,
                scopes = grantedScopes,
                expiresAt = refreshTokenExpiresAt,
                sessionId = refreshSession.customAttributes["issuance_session_id"],
            )
        )

        refreshTokenRepository.save(
            DefaultRefreshTokenRecord(
                tokenSignature = refreshTokenIssuer.signature(refreshToken),
                accessTokenRequest = request.sanitizeForStorage(),
                accessTokenSignature = accessTokenIssuer.signature(accessToken),
                clientId = clientId,
                grantedScopes = grantedScopes,
                grantedAudience = grantedAudience,
                session = refreshSession,
                expiresAt = refreshTokenExpiresAt,
                grantedAuthorizationDetails = credentialAuthorization?.authorizationDetails,
                dpopJwkThumbprint = request.refreshTokenDpopBinding(),
                authorizationGrantId = grantId,
            ),
        )

        return refreshToken
    }

    private fun computeRemainingSeconds(expiresAt: Instant): Long {
        val remaining = expiresAt - Clock.System.now()
        return if (remaining.isNegative()) 0 else remaining.inWholeSeconds
    }
}
