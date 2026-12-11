package id.walt.issuer2.repository

import id.walt.issuer2.domain.IssuanceSession

interface IssuanceSessionRepository {
    suspend fun compareAndSet(expected: IssuanceSession, replacement: IssuanceSession): Boolean =
        throw UnsupportedOperationException("Atomic issuance session update is not implemented")
    /** Inserts a new profile-derived session without replacing a session created by another visit. */
    suspend fun insertProfileSession(session: IssuanceSession): Boolean =
        throw UnsupportedOperationException("Atomic profile session insert is not implemented")

    suspend fun save(session: IssuanceSession): IssuanceSession
    suspend fun get(sessionId: String): IssuanceSession?
    suspend fun list(): List<IssuanceSession>
    suspend fun remove(sessionId: String)

    /** Atomically removes and returns the session. Issuance repository implementations must override this method. */
    suspend fun take(sessionId: String): IssuanceSession? =
        throw UnsupportedOperationException("Atomic issuance session take is not implemented")
}
