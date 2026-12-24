package id.walt.issuer2.repository

import id.walt.commons.persistence.ConfiguredPersistence
import id.walt.commons.persistence.Persistence
import id.walt.issuer2.domain.IssuanceSession
import id.walt.crypto2.serialization.StoredKeyCodec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

class ConfiguredIssuanceSessionRepository(
    private val sessions: Persistence<IssuanceSession> = ConfiguredPersistence(
        "issuer2_issuance_sessions",
        defaultExpiration = 5.minutes,
        encoding = { Json.encodeToString(IssuanceSession.serializer(), it) },
        decoding = IssuanceSessionStorageCodec::decode,
    ),
    private val crypto2Keys: Persistence<String> = ConfiguredPersistence(
        "issuer2_issuance_session_crypto2_keys",
        defaultExpiration = 5.minutes,
        encoding = { it },
        decoding = { it },
    ),
) : IssuanceSessionRepository {
    override suspend fun compareAndSet(expected: IssuanceSession, replacement: IssuanceSession): Boolean {
        require(expected.sessionId == replacement.sessionId)
        // The session document is authoritative. A rotated key is reconstructed on read.
        val current = sessions[expected.sessionId] ?: return false
        if (Json.encodeToString(current) != Json.encodeToString(expected)) return false
        val ttl = ttlUntil(replacement.expiresAt)
        if (replacement.expiresAt > current.expiresAt && crypto2Keys[expected.sessionId] != null) {
            check(crypto2Keys.retainForAtLeast(expected.sessionId, ttl)) { "Credential key retention expired" }
        }
        return sessions.compareAndSet(expected.sessionId, current, replacement, ttl)
    }

    override suspend fun insertProfileSession(session: IssuanceSession): Boolean {
        require(session.issuanceRequests.all { it.crypto2IssuerStoredKey == null })
        // Profile requests retain the source key, so the existing read path can rebuild its sidecar.
        return sessions.compareAndSet(session.sessionId, null, session, ttlUntil(session.expiresAt))
    }

    override suspend fun save(session: IssuanceSession): IssuanceSession {
        val ttl = ttlUntil(session.expiresAt)
        val existingSidecar = crypto2Keys[session.sessionId]
        val sidecars = IssuanceSessionCrypto2Keys.migrateLegacyKeys(session)
        IssuanceSessionCrypto2Keys.validateStoredKeys(session, sidecars)
        persistSidecars(session.sessionId, sidecars, ttl)
        try {
            sessions.set(session.sessionId, session, ttl)
        } catch (cause: Exception) {
            if (existingSidecar == null) {
                crypto2Keys.remove(session.sessionId)
            } else {
                crypto2Keys.set(session.sessionId, existingSidecar, ttl)
            }
            throw cause
        }
        return IssuanceSessionCrypto2Keys.attachStoredKeys(session, sidecars)
    }

    override suspend fun get(sessionId: String): IssuanceSession? = sessions[sessionId]?.let { attachCrypto2Key(it, backfill = true) }

    // Claiming hands the crypto2 key material to the caller and drops the sidecar with the session,
    // the way remove() does. Backfilling would write a sidecar for a session that no longer exists,
    // and callers that restore a claimed session save it again, which rewrites the sidecar.
    override suspend fun take(sessionId: String): IssuanceSession? =
        sessions.getAndRemove(sessionId)?.let { session ->
            attachCrypto2Key(session, backfill = false).also { crypto2Keys.remove(sessionId) }
        }

    override suspend fun list(): List<IssuanceSession> {
        val result = mutableListOf<IssuanceSession>()
        for (session in sessions.getAll()) result += attachCrypto2Key(session, backfill = true)
        return result
    }

    override suspend fun remove(sessionId: String) {
        sessions.remove(sessionId)
        crypto2Keys.remove(sessionId)
    }

    private suspend fun attachCrypto2Key(session: IssuanceSession, backfill: Boolean): IssuanceSession {
        val persisted = crypto2Keys[session.sessionId]
        if (persisted != null) {
            val objectValue = Json.parseToJsonElement(persisted).jsonObject
            val legacySidecar = objectValue.values.any { it !is JsonPrimitive || !it.isString }
            val storedKeys = if (legacySidecar) {
                StoredKeyCodec.decodeFromString(persisted)
                mapOf(session.issuanceRequests.single().credentialIdentifier to persisted)
            } else {
                Json.decodeFromString<Map<String, String>>(persisted)
            }
            val rotated = session.deferredCompletion?.resolve(session.issuanceRequests).orEmpty()
                .filterValues { it["issuerKey"] is JsonObject }.keys
            val attached = IssuanceSessionCrypto2Keys.attachStoredKeys(session, storedKeys - rotated)
            if (backfill && rotated.isEmpty()) {
                val normalizedKeys = IssuanceSessionCrypto2Keys.migrateLegacyKeys(attached)
                if (legacySidecar || normalizedKeys != storedKeys) {
                    persistSidecars(session.sessionId, normalizedKeys, ttlUntil(session.expiresAt))
                }
            }
            return attached
        }
        val migrated = IssuanceSessionCrypto2Keys.migrateLegacyKeys(session)
        if (backfill) persistSidecars(session.sessionId, migrated, ttlUntil(session.expiresAt))
        return IssuanceSessionCrypto2Keys.attachStoredKeys(session, migrated)
    }

    private fun persistSidecars(sessionId: String, sidecars: Map<String, String>, ttl: Duration) {
        if (sidecars.isEmpty()) {
            crypto2Keys.remove(sessionId)
        } else {
            crypto2Keys.set(sessionId, Json.encodeToString(sidecars), ttl)
        }
    }
}

private fun ttlUntil(expiresAt: Instant): Duration =
    (expiresAt - Clock.System.now()).coerceAtLeast(Duration.ZERO)
