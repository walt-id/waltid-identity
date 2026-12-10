package id.walt.openid4vci.repository.authorization

import kotlin.coroutines.cancellation.CancellationException

/** Storage for grants belonging to one authorization server. */
interface AuthorizationCodeRepository {
    /** Insert a pending grant under [AuthorizationGrant.idFor]. A duplicate raises [DuplicateCodeException]. */
    @Throws(DuplicateCodeException::class, CancellationException::class)
    suspend fun save(record: AuthorizationCodeRecord)

    /** Read a snapshot by grant ID, including spent codes retained for replay detection. */
    suspend fun get(id: String): AuthorizationGrant?

    /**
     * Write the next revision only if the stored grant still matches [expected].
     * Update its expiry to [AuthorizationGrant.retainUntil] in the same operation.
     * Return false if the grant is missing or another writer has changed it.
     */
    suspend fun updateIfCurrent(id: String, expected: AuthorizationGrant, replacement: AuthorizationGrant): Boolean
}

class DuplicateCodeException : IllegalStateException("Code collision detected")
