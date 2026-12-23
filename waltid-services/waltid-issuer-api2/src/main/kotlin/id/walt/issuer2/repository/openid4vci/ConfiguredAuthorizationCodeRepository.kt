package id.walt.issuer2.repository.openid4vci

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.issuer2.repository.IssuerStorageJson
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.commons.util.ShaUtils
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRepository
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
import id.walt.openid4vci.repository.authorization.AuthorizationGrantState
import id.walt.openid4vci.repository.authorization.DuplicateCodeException
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.minutes

class ConfiguredAuthorizationCodeRepository internal constructor(
    issuer: String,
    config: PersistenceConfiguration,
) : AuthorizationCodeRepository, AutoCloseable {
    constructor(issuer: String = "") : this(issuer, ConfiguredPersistence.configuredBackend)

    private val records = ConfiguredPersistence(
        "issuer2_authorization_grants:" + ShaUtils.calculateSha256Base64Url(issuer),
        defaultExpiration = 5.minutes,
        encoding = { Json.encodeToString(AuthorizationGrant.serializer(), it) },
        decoding = { IssuerStorageJson.decodeFromString(AuthorizationGrant.serializer(), it) },
        config = config,
    )

    override suspend fun save(grant: AuthorizationGrant, expected: AuthorizationGrant?): Boolean {
        require(grant.isNextRevisionOf(expected))
        val writeDeadline = if (grant.state == AuthorizationGrantState.REVOKED) null else expected?.retainUntil
        val saved = records.compareAndSetUntil(grant.id, expected, grant, writeDeadline, grant.retainUntil)
        if (!saved && expected == null) throw DuplicateCodeException()
        return saved
    }

    override suspend fun get(id: String): AuthorizationGrant? = records[id]

    override fun close() = records.close()
}
