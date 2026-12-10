package id.walt.issuer2.repository.openid4vci

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.PersistenceConfiguration
import id.walt.crypto.utils.ShaUtils
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRecord
import id.walt.openid4vci.repository.authorization.AuthorizationCodeRepository
import id.walt.openid4vci.repository.authorization.AuthorizationGrant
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
        decoding = { Json.decodeFromString(AuthorizationGrant.serializer(), it) },
        config = config,
    )

    override suspend fun save(record: AuthorizationCodeRecord) {
        val grant = AuthorizationGrant(record)
        if (!records.compareAndSet(AuthorizationGrant.idFor(record.code), null, grant, ttlUntil(grant.retainUntil))) {
            throw DuplicateCodeException()
        }
    }

    override suspend fun get(id: String): AuthorizationGrant? = records[id]

    override suspend fun updateIfCurrent(id: String, expected: AuthorizationGrant, replacement: AuthorizationGrant): Boolean =
        records.compareAndSet(id, expected, replacement, ttlUntil(replacement.retainUntil))

    override fun close() = records.close()
}
