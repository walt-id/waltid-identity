package id.walt.openid4vci.repository.refresh

import id.walt.openid4vci.Session
import id.walt.openid4vci.requests.token.AccessTokenRequest
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import kotlin.time.Instant

interface RefreshTokenRecord {
    val authorizationGrantId: String? get() = null
    val tokenSignature: String
    val active: Boolean
    val accessTokenRequest: AccessTokenRequest
    val accessTokenSignature: String
    val clientId: String?
    val grantedScopes: Set<String>
    val grantedAudience: Set<String>
    val session: Session
    val expiresAt: Instant
    /** Verified binding for refresh tokens issued to public clients. */
    val dpopJwkThumbprint: String?
        get() = null
    val grantedAuthorizationDetails: List<AuthorizationDetail>?
        get() = null
}

data class DefaultRefreshTokenRecord(
    override val tokenSignature: String,
    override val active: Boolean = true,
    override val accessTokenRequest: AccessTokenRequest,
    override val accessTokenSignature: String,
    override val clientId: String?,
    override val grantedScopes: Set<String>,
    override val grantedAudience: Set<String>,
    override val session: Session,
    override val expiresAt: Instant,
    override val grantedAuthorizationDetails: List<AuthorizationDetail>? = null,
    override val dpopJwkThumbprint: String? = null,
    override val authorizationGrantId: String? = null,
) : RefreshTokenRecord
