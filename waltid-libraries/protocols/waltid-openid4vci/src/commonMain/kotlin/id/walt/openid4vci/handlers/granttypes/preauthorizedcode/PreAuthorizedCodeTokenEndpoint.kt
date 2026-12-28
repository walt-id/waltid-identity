package id.walt.openid4vci.handlers.granttypes.preauthorizedcode

import id.walt.openid4vci.clientauth.attestation.withClientAuthentication
import id.walt.openid4vci.clientauth.attestation.clientAuthenticationClaims
import id.walt.openid4vci.clientauth.attestation.readSessionClientAttestation
import id.walt.openid4vci.DEFAULT_ACCESS_TOKEN_LIFETIME_SECONDS
import id.walt.openid4vci.DEFAULT_REFRESH_TOKEN_LIFETIME_SECONDS
import id.walt.openid4vci.DefaultClient
import id.walt.openid4vci.GrantType
import id.walt.openid4vci.Session
import id.walt.openid4vci.TokenType
import id.walt.openid4vci.errors.OAuthError
import id.walt.openid4vci.errors.OAuthErrorCodes
import id.walt.openid4vci.handlers.endpoints.token.TokenEndpointHandler
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeConfig
import id.walt.openid4vci.preauthorized.PreAuthorizedCodeFailure
import id.walt.openid4vci.preauthorized.hashTxCode
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRepository
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRecord
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeRedemptionState
import id.walt.openid4vci.repository.preauthorized.PreAuthorizedCodeStatus
import id.walt.openid4vci.repository.preauthorized.isRedeemableAt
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
import id.walt.openid4vci.tokens.jwt.defaultAccessTokenClaims
import id.walt.openid4vci.tokens.refresh.RefreshTokenGenerationRequest
import id.walt.openid4vci.tokens.refresh.RefreshTokenIssuer
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Token endpoint handler for the OpenID4VCI pre-authorized code grant.
 *
 * Redeems a stored pre-authorized code at most once.
 */
class PreAuthorizedCodeTokenEndpoint(
    private val codeRepository: PreAuthorizedCodeRepository,
    private val accessTokenIssuer: AccessTokenIssuer,
    private val refreshTokenRepository: RefreshTokenRepository,
    private val refreshTokenIssuer: RefreshTokenIssuer,
    private val refreshTokenLifetimeSeconds: Long = DEFAULT_REFRESH_TOKEN_LIFETIME_SECONDS,
    private val resolveConfig: suspend () -> PreAuthorizedCodeConfig = { PreAuthorizedCodeConfig() },
) : TokenEndpointHandler {

    override fun canHandleTokenEndpointRequest(request: AccessTokenRequest): Boolean =
        request.grantTypes.contains(GrantType.PreAuthorizedCode.value)

    override suspend fun handleTokenEndpointRequest(request: AccessTokenRequest, options: TokenResponseOptions): AccessTokenResponseResult {
        val unresolvedRequest = request.withSession(null)

        if (!canHandleTokenEndpointRequest(request)) {
            return AccessTokenResponseResult.Failure(
                request = unresolvedRequest,
                error = OAuthError(
                    error = OAuthErrorCodes.UNSUPPORTED_GRANT_TYPE,
                    description = "${GrantType.PreAuthorizedCode.value} grant not requested",
                ),
            )
        }

        val code = request.requestForm["pre-authorized_code"]?.firstOrNull()
            ?: return AccessTokenResponseResult.Failure(
                unresolvedRequest,
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "Missing pre-authorized_code"),
            )

        val record = codeRepository.getForRedemption(code)?.takeIf { Clock.System.now() < it.expiresAt }
            ?: return AccessTokenResponseResult.Failure(
                request = unresolvedRequest,
                error = OAuthError(
                    error = OAuthErrorCodes.INVALID_GRANT,
                    description = INVALID_CODE_DESCRIPTION,
                ),
        )
        val resolvedRequest = unresolvedRequest.withSession(record.session.copy())

        record.clientId?.let { boundClientId ->
            val authenticatedClient = request.authenticatedClient
                ?: return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_CLIENT, "Client authentication is required for this pre-authorized code"),
                )

            if (authenticatedClient.id != boundClientId) {
                return AccessTokenResponseResult.Failure(
                    resolvedRequest,
                    OAuthError(OAuthErrorCodes.INVALID_GRANT, "Client mismatch for pre-authorized code"),
                )
            }
        }

        if (record.redemptionState?.status == PreAuthorizedCodeStatus.LOCKED) {
            return AccessTokenResponseResult.Failure(
                resolvedRequest,
                OAuthError(OAuthErrorCodes.INVALID_GRANT, INVALID_CODE_DESCRIPTION),
                PreAuthorizedCodeFailure.Locked(record.issuanceSessionId),
            )
        }

        // OpenID4VCI 1.0 section 6.3: missing or unexpected is invalid_request, wrong is invalid_grant.
        val providedTxCode = request.requestForm["tx_code"]?.firstOrNull()?.takeIf { it.isNotBlank() }
        if (record.txCode != null && providedTxCode == null) {
            return AccessTokenResponseResult.Failure(
                resolvedRequest,
                OAuthError(
                    error = OAuthErrorCodes.INVALID_REQUEST,
                    description = "tx_code is required for this pre-authorized code",
                ),
            )
        }

        if (record.txCode == null && providedTxCode != null) {
            return AccessTokenResponseResult.Failure(
                resolvedRequest,
                OAuthError(
                    error = OAuthErrorCodes.INVALID_REQUEST,
                    description = "tx_code was provided but is not expected for this pre-authorized code",
                ),
            )
        }

        val consumed = when (val redemption = redeem(
            record, providedTxCode?.let(::hashTxCode), resolveConfig().maxFailedTxCodeAttempts,
        )) {
            is PreAuthorizedCodeRedemption.Redeemed -> redemption.record
            PreAuthorizedCodeRedemption.WrongTxCode -> return AccessTokenResponseResult.Failure(
                resolvedRequest,
                OAuthError(OAuthErrorCodes.INVALID_GRANT, "tx_code is invalid"),
                PreAuthorizedCodeFailure.WrongTxCode,
            )
            PreAuthorizedCodeRedemption.Locked -> return AccessTokenResponseResult.Failure(
                resolvedRequest,
                OAuthError(OAuthErrorCodes.INVALID_GRANT, "Too many incorrect tx_code attempts"),
                PreAuthorizedCodeFailure.Locked(record.issuanceSessionId),
            )
            PreAuthorizedCodeRedemption.Invalid -> return AccessTokenResponseResult.Failure(
                resolvedRequest,
                OAuthError(
                    error = OAuthErrorCodes.INVALID_GRANT,
                    description = INVALID_CODE_DESCRIPTION,
                ),
            )
        }

        val session = consumed.session.copy()
        val updatedRequest = resolvedRequest
            .withSession(session)
            .markGrantTypeHandled(GrantType.PreAuthorizedCode.value)
            .grantScopes(consumed.grantedScopes)
            .grantAudience(consumed.grantedAudience)

        val existingClient = updatedRequest.client
        val clientId = consumed.clientId ?: existingClient.id
        val clientToUse = if (existingClient.id != clientId) {
            DefaultClient(
                id = clientId,
                redirectUris = emptyList(),
                grantTypes = setOf(GrantType.PreAuthorizedCode.value),
                responseTypes = emptySet(),
            )
        } else {
            existingClient
        }
        val authenticatedSession = session.withClientAuthentication(
            request.authenticatedClient, anonymousPreAuthorizedAccess = clientId.isBlank(),
        )
        val clientRequest = updatedRequest.withClient(clientToUse).withSession(authenticatedSession)

        val credentialAuthorization = options.credentialAuthorizationResolver?.invoke(clientRequest, null)
        val deadline = credentialAuthorization?.issuanceDeadline
        val defaultExpiry = Clock.System.now() + DEFAULT_ACCESS_TOKEN_LIFETIME_SECONDS.seconds
        // Deferred sessions establish their own deadline at token exchange. Earlier grants could
        // carry the offer deadline in the stored access-token slot.
        val configuredExpiry = session.expiresAt[TokenType.ACCESS_TOKEN].takeIf { deadline == null }
        val tokenDeadline = deadline ?: credentialAuthorization?.accessTokenDeadline
        val tokenExpiry = configuredExpiry ?: defaultExpiry
        val expiresAt = tokenDeadline?.let { minOf(tokenExpiry, it) } ?: tokenExpiry

        val subject = session.subject?.takeIf { it.isNotBlank() }
            ?: return AccessTokenResponseResult.Failure(
                resolvedRequest,
                OAuthError(OAuthErrorCodes.INVALID_REQUEST, "subject is required in session"),
            )


        val claims = defaultAccessTokenClaims(
            subject = subject,
            issuer = clientRequest.issClaim ?: clientId,
            audience = consumed.grantedAudience.firstOrNull(),
            scopes = clientRequest.grantedScopes,
            expiresAt = expiresAt,
            additional = buildMap {
                credentialAuthorization?.let { putAll(it.tokenClaims()) }
                clientId.takeIf { it.isNotBlank() }?.let { put("client_id", it) }
                put("pre_authorized_code", code)
                consumed.issuanceSessionId?.let { put("issuance_session_id", it) }
                putAll(authenticatedSession.clientAuthenticationClaims())
                putAll(clientRequest.dpopAccessTokenClaims())
            },
        )

        if (expiresAt.epochSeconds <= Clock.System.now().epochSeconds) {
            return AccessTokenResponseResult.Failure(
                clientRequest,
                OAuthError(OAuthErrorCodes.INVALID_GRANT, "Access token deadline has elapsed"),
            )
        }
        val accessToken = accessTokenIssuer.issue(claims)
        val refreshIssuer = clientRequest.issClaim ?: clientId.takeIf { it.isNotBlank() }
        val refreshToken = refreshIssuer?.let { issuer ->
            issueRefreshToken(
                request = clientRequest,
                credentialAuthorization = credentialAuthorization,
                accessToken = accessToken,
                session = deadline?.let { authenticatedSession.withExpiresAt(TokenType.REFRESH_TOKEN, it).withExpiresAt(TokenType.ACCESS_TOKEN, expiresAt) } ?: authenticatedSession,
                subject = subject,
                issuer = issuer,
                clientId = clientId.takeIf { it.isNotBlank() },
                grantedScopes = clientRequest.grantedScopes,
                grantedAudience = consumed.grantedAudience,
                sessionId = consumed.issuanceSessionId,
            )
        }

        val scope = clientRequest.grantedScopes.takeIf { it.isNotEmpty() }?.joinToString(" ")
        // If no explicit session expiry is configured, return the default lifetime exactly.
        // If an explicit expiry exists, return the real remaining lifetime from now.
        val expiresIn = if (configuredExpiry == null && tokenDeadline == null) {
            DEFAULT_ACCESS_TOKEN_LIFETIME_SECONDS
        } else {
            computeRemainingSeconds(expiresAt)
        }

        return AccessTokenResponseResult.Success(
            request = clientRequest,
            credentialAuthorization = credentialAuthorization,
            clientAttestation = readSessionClientAttestation(authenticatedSession),
            response = AccessTokenResponse(
                accessToken = accessToken,
                tokenType = clientRequest.accessTokenType(),
                expiresIn = expiresIn,
                refreshToken = refreshToken,
                scope = scope,
            ),
        )
    }

    private sealed interface PreAuthorizedCodeRedemption {
        data class Redeemed(val record: PreAuthorizedCodeRecord) : PreAuthorizedCodeRedemption
        data object WrongTxCode : PreAuthorizedCodeRedemption
        data object Locked : PreAuthorizedCodeRedemption
        data object Invalid : PreAuthorizedCodeRedemption
    }

    private suspend fun redeem(
        record: PreAuthorizedCodeRecord,
        providedTxCodeHash: String?,
        maxFailedAttempts: Int,
    ): PreAuthorizedCodeRedemption {
        var current = record
        while (current.isRedeemableAt(Clock.System.now())) {
            val expectedHash = current.txCodeValue
            val requiresTxCode = current.txCode != null
            val hasStoredVerifier = !expectedHash.isNullOrBlank()
            // Fail closed on an incomplete stored grant or a submission that does not match its shape.
            if (requiresTxCode != hasStoredVerifier || requiresTxCode != (providedTxCodeHash != null)) {
                return PreAuthorizedCodeRedemption.Invalid
            }
            val failures = current.redemptionState?.failedAttempts ?: 0
            val matches = expectedHash == providedTxCodeHash
            val next = when {
                failures >= maxFailedAttempts -> PreAuthorizedCodeRedemptionState(failures, PreAuthorizedCodeStatus.LOCKED)
                matches -> PreAuthorizedCodeRedemptionState(failures, PreAuthorizedCodeStatus.REDEEMED)
                failures + 1 >= maxFailedAttempts ->
                    PreAuthorizedCodeRedemptionState(failures + 1, PreAuthorizedCodeStatus.LOCKED)
                else -> PreAuthorizedCodeRedemptionState(failures + 1, PreAuthorizedCodeStatus.ACTIVE)
            }
            if (codeRepository.compareAndSetRedemptionState(current, next)) {
                return when {
                    !current.isRedeemableAt(Clock.System.now()) -> PreAuthorizedCodeRedemption.Invalid
                    next.status == PreAuthorizedCodeStatus.REDEEMED -> PreAuthorizedCodeRedemption.Redeemed(current)
                    next.status == PreAuthorizedCodeStatus.LOCKED -> PreAuthorizedCodeRedemption.Locked
                    else -> PreAuthorizedCodeRedemption.WrongTxCode
                }
            }
            current = codeRepository.get(record.code)?.takeIf { it.expiresAt == record.expiresAt }
                ?: return PreAuthorizedCodeRedemption.Invalid
        }
        return PreAuthorizedCodeRedemption.Invalid
    }

    private suspend fun issueRefreshToken(
        credentialAuthorization: TokenCredentialAuthorization?,
        request: AccessTokenRequest,
        accessToken: String,
        session: Session,
        subject: String,
        issuer: String,
        clientId: String?,
        grantedScopes: Set<String>,
        grantedAudience: Set<String>,
        sessionId: String?,
    ): String {
        val refreshTokenExpiresAt = session.expiresAt[TokenType.REFRESH_TOKEN]
            ?: (Clock.System.now() + refreshTokenLifetimeSeconds.seconds)
        val refreshSession = session.copy().withExpiresAt(TokenType.REFRESH_TOKEN, refreshTokenExpiresAt)
        val refreshToken = refreshTokenIssuer.issue(
            RefreshTokenGenerationRequest(
                issuer = issuer,
                subject = subject,
                clientId = clientId,
                scopes = grantedScopes,
                expiresAt = refreshTokenExpiresAt,
                sessionId = sessionId ?: refreshSession.customAttributes["issuance_session_id"],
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
            ),
        )

        return refreshToken
    }

    private fun computeRemainingSeconds(expiresAt: Instant): Long {
        val remaining = expiresAt - Clock.System.now()
        return if (remaining.isNegative()) 0 else remaining.inWholeSeconds
    }
}

private const val INVALID_CODE_DESCRIPTION = "Pre-authorized code is invalid or has already been used"
