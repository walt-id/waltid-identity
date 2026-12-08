package id.walt.issuer2.repository.openid4vci

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.Persistence
import id.walt.openid4vci.repository.par.DefaultPARRecord
import id.walt.openid4vci.repository.par.DuplicatePARRecordException
import id.walt.openid4vci.repository.par.PARRecord
import id.walt.openid4vci.repository.par.PARRepository
import id.walt.openid4vci.requests.authorization.toDefaultAuthorizationRequest
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.serialization.json.*

class ConfiguredPARRepository(
    private val records: Persistence<String> = ConfiguredPersistence(
        "issuer2_pushed_authorization_requests", defaultExpiration = 90.seconds,
        encoding = { value: String -> value },
        decoding = { it },
    ),
) : PARRepository {
    override suspend fun save(record: PARRecord) {
        val encoded = Json.encodeToString(record.toDefaultRecord())
        if (!records.compareAndSet(record.requestId, null, encoded, ttlUntil(record.expiresAt))) {
            throw DuplicatePARRecordException()
        }
    }

    override suspend fun find(requestId: String, now: Instant): PARRecord? =
        records[requestId]?.let(::decode)?.takeIf { now < it.expiresAt }

    override suspend fun retainForLogin(requestId: String, now: Instant, until: Instant): Boolean {
        while (true) {
            val stored = records[requestId] ?: return false
            val record = decode(stored) ?: return false
            if (now >= record.expiresAt) return false
            if (record.retainUntil >= until) return true
            val replacement = Json.encodeToString(record.copy(retainUntil = until))
            if (records.compareAndSet(requestId, stored, replacement, ttlUntil(until))) return true
        }
    }

    override suspend fun consume(requestId: String, now: Instant): PARRecord? =
        records.getAndRemove(requestId)?.let(::decode)?.takeIf { now < it.retainUntil }

    private fun decode(stored: String): DefaultPARRecord? {
        val document = Json.parseToJsonElement(stored).jsonObject
        if ((document["authorizationRequest"] as? JsonObject)?.get("client") !is JsonObject) return null
        return Json.decodeFromJsonElement<DefaultPARRecord>(document)
    }
}

private fun PARRecord.toDefaultRecord() = DefaultPARRecord(
    requestId = requestId,
    authorizationRequest = authorizationRequest.toDefaultAuthorizationRequest(),
    createdAt = createdAt,
    expiresAt = expiresAt,
    clientMetadata = clientMetadata
)