package id.walt.openid4vci.repository.par

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/**
 * Storage abstraction for pushed authorization request records.
 *
 * [get] enforces the advertised URI expiry. Stores supporting external login keep the
 * record until URI expiry plus the maximum login lifetime. [consume] takes it at most once.
 */
interface PARRepository {
    @Throws(DuplicatePARRecordException::class, CancellationException::class)
    suspend fun save(record: PARRecord)

    /** Look up the pushed request while its advertised URI is valid, without consuming it. */
    suspend fun get(requestId: String, now: Instant): PARRecord?

    /** Atomically take the request for authorization or terminal policy rejection. */
    suspend fun consume(requestId: String, now: Instant): PARRecord?
}

class DuplicatePARRecordException :
    IllegalStateException("Pushed authorization request collision detected")
