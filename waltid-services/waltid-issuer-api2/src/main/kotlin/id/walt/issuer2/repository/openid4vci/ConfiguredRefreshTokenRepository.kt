package id.walt.issuer2.repository.openid4vci

import id.walt.issuer2.repository.IssuerStorageJson
import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.openid4vci.Client
import id.walt.openid4vci.DefaultClient
import id.walt.openid4vci.DefaultSession
import id.walt.openid4vci.Session
import id.walt.openid4vci.TokenType
import id.walt.openid4vci.repository.authorization.DuplicateCodeException
import id.walt.openid4vci.repository.refresh.DefaultRefreshTokenRecord
import id.walt.openid4vci.repository.refresh.RefreshTokenRecord
import id.walt.openid4vci.repository.refresh.RefreshTokenRepository
import id.walt.openid4vci.requests.authorization.AuthorizationDetail
import id.walt.openid4vci.requests.token.AccessTokenRequest
import id.walt.openid4vci.requests.token.DefaultAccessTokenRequest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class ConfiguredRefreshTokenRepository internal constructor(
    config: PersistenceConfiguration,
) : RefreshTokenRepository, AutoCloseable {
    constructor() : this(ConfiguredPersistence.configuredBackend)

    private val records = ConfiguredPersistence(
        "issuer2_refresh_tokens", defaultExpiration = 1.days,
        encoding = { Json.encodeToString(StoredRefreshTokenRecord.serializer(), it) },
        decoding = { IssuerStorageJson.decodeFromString(StoredRefreshTokenRecord.serializer(), it) },
        config = config,
    )

    override fun close() = records.close()

    override suspend fun save(record: RefreshTokenRecord) {
        if (!records.compareAndSet(record.tokenSignature, null, record.toStoredRecord(), refreshTokenTtlUntil(record.expiresAt))) {
            throw DuplicateCodeException()
        }
    }

    override suspend fun get(tokenSignature: String): RefreshTokenRecord? =
        records[tokenSignature]?.toLibraryRecord()

    override suspend fun rotate(
        tokenSignature: String,
        replacement: RefreshTokenRecord,
    ): RefreshTokenRecord? {
        val current = records[tokenSignature] ?: return null
        if (!current.active) return null
        val expiresAt = Instant.fromEpochMilliseconds(current.expiresAt)
        val expired = Clock.System.now() >= expiresAt
        if (!expired && records.contains(replacement.tokenSignature)) throw DuplicateCodeException()

        // Consume first so a failed successor write cannot allow a second rotation on another replica.
        val consumed = records.compareAndSet(
            tokenSignature, current, current.copy(active = false), refreshTokenTtlUntil(expiresAt),
        )
        if (!consumed || expired || Clock.System.now() >= expiresAt) return null
        save(replacement)
        return current.toLibraryRecord()
    }
}

@Serializable
private data class StoredRefreshTokenRecord(
    val tokenSignature: String,
    val active: Boolean,
    val accessTokenRequest: StoredAccessTokenRequest,
    val accessTokenSignature: String,
    val clientId: String?,
    val grantedScopes: Set<String>,
    val grantedAudience: Set<String>,
    val session: StoredSession,
    val expiresAt: Long,
    val grantedAuthorizationDetails: List<AuthorizationDetail>? = null,
    val dpopJwkThumbprint: String? = null,
    val authorizationGrantId: String? = null,
)

@Serializable
private data class StoredAccessTokenRequest(
    val id: String,
    val requestedAt: Long,
    val client: StoredClient,
    val grantTypes: Set<String>,
    val handledGrantTypes: Set<String>,
    val requestedScopes: Set<String>,
    val grantedScopes: Set<String>,
    val requestedAudience: Set<String>,
    val grantedAudience: Set<String>,
    val authorizationDetails: List<AuthorizationDetail> = emptyList(),
    val requestForm: Map<String, List<String>>,
    val session: StoredSession?,
    val issClaim: String?,
)

@Serializable
private data class StoredClient(
    val id: String,
    val redirectUris: List<String>,
    val grantTypes: Set<String>,
    val responseTypes: Set<String>,
    val scopes: Set<String>,
    val audience: Set<String>,
)

@Serializable
private data class StoredSession(
    val subject: String?,
    val expiresAt: Map<String, Long>,
    val customAttributes: Map<String, String> = emptyMap(),
)

private fun RefreshTokenRecord.toStoredRecord(): StoredRefreshTokenRecord =
    StoredRefreshTokenRecord(
        tokenSignature = tokenSignature,
        active = active,
        accessTokenRequest = accessTokenRequest.toStoredRequest(),
        accessTokenSignature = accessTokenSignature,
        clientId = clientId,
        grantedScopes = grantedScopes,
        grantedAudience = grantedAudience,
        session = session.toStoredSession(),
        expiresAt = expiresAt.toEpochMilliseconds(),
        grantedAuthorizationDetails = grantedAuthorizationDetails,
        dpopJwkThumbprint = dpopJwkThumbprint,
        authorizationGrantId = authorizationGrantId,
    )

private fun StoredRefreshTokenRecord.toLibraryRecord(): DefaultRefreshTokenRecord =
    DefaultRefreshTokenRecord(
        tokenSignature = tokenSignature,
        active = active,
        accessTokenRequest = accessTokenRequest.toAccessTokenRequest(),
        accessTokenSignature = accessTokenSignature,
        clientId = clientId,
        grantedScopes = grantedScopes,
        grantedAudience = grantedAudience,
        session = session.toSession(),
        expiresAt = Instant.fromEpochMilliseconds(expiresAt),
        grantedAuthorizationDetails = grantedAuthorizationDetails,
        dpopJwkThumbprint = dpopJwkThumbprint,
        authorizationGrantId = authorizationGrantId,
    )

private fun AccessTokenRequest.toStoredRequest(): StoredAccessTokenRequest =
    StoredAccessTokenRequest(
        id = id,
        requestedAt = requestedAt.toEpochMilliseconds(),
        client = client.toStoredClient(),
        grantTypes = grantTypes,
        handledGrantTypes = handledGrantTypes,
        requestedScopes = requestedScopes,
        grantedScopes = grantedScopes,
        requestedAudience = requestedAudience,
        grantedAudience = grantedAudience,
        authorizationDetails = authorizationDetails,
        requestForm = requestForm,
        session = session?.toStoredSession(),
        issClaim = issClaim,
    )

private fun StoredAccessTokenRequest.toAccessTokenRequest(): DefaultAccessTokenRequest =
    DefaultAccessTokenRequest(
        id = id,
        requestedAt = Instant.fromEpochMilliseconds(requestedAt),
        client = client.toClient(),
        grantTypes = grantTypes,
        handledGrantTypes = handledGrantTypes,
        requestedScopes = requestedScopes,
        grantedScopes = grantedScopes,
        requestedAudience = requestedAudience,
        grantedAudience = grantedAudience,
        authorizationDetails = authorizationDetails,
        requestForm = requestForm,
        session = session?.toSession(),
        issClaim = issClaim,
    )

private fun Client.toStoredClient(): StoredClient =
    StoredClient(
        id = id,
        redirectUris = redirectUris,
        grantTypes = grantTypes,
        responseTypes = responseTypes,
        scopes = scopes,
        audience = audience,
    )

private fun StoredClient.toClient(): DefaultClient =
    DefaultClient(
        id = id,
        redirectUris = redirectUris,
        grantTypes = grantTypes,
        responseTypes = responseTypes,
        scopes = scopes,
        audience = audience,
    )

private fun Session.toStoredSession(): StoredSession =
    StoredSession(
        subject = subject,
        expiresAt = expiresAt.mapKeys { it.key.name }.mapValues { it.value.toEpochMilliseconds() },
        customAttributes = customAttributes,
    )

private fun StoredSession.toSession(): DefaultSession =
    DefaultSession(
        subject = subject,
        expiresAt = expiresAt.mapKeys { TokenType.valueOf(it.key) }
            .mapValues { Instant.fromEpochMilliseconds(it.value) },
        customAttributes = customAttributes,
    )

private fun refreshTokenTtlUntil(expiresAt: Instant) =
    ttlUntil(expiresAt).coerceAtLeast(1.seconds)
