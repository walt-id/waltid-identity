package id.walt.openid4vci.repository.authorization

import kotlin.coroutines.cancellation.CancellationException

/**
 * Storage abstraction for authorization code sessions.
 */
interface AuthorizationCodeRepository {
    @Throws(DuplicateCodeException::class, CancellationException::class)
    suspend fun save(record: AuthorizationCodeRecord)

    /** Atomically consumes and returns the pending code at most once. An expired or unknown code may return null. */
    suspend fun consume(code: String): AuthorizationCodeRecord?
}

class DuplicateCodeException : IllegalStateException("Code collision detected")
