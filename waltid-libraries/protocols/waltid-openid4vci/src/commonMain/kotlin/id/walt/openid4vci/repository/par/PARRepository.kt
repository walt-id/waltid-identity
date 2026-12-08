package id.walt.openid4vci.repository.par

import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Instant

/**
 * Storage abstraction for pushed authorization request records.
 *
 * Implementations must enforce single-use semantics in [consume].
 */
interface PARRepository {
    @Throws(DuplicatePARRecordException::class, CancellationException::class)
    suspend fun save(record: PARRecord)
    /** Look up the pushed request while its advertised URI is valid, without consuming it. */
    suspend fun find(requestId: String, now: Instant): PARRecord?

    /** Keep an accepted login redeemable until its deadline; never renew the public URI. */
    suspend fun retainForLogin(requestId: String, now: Instant, until: Instant): Boolean

    /** Atomically take the request for authorization or terminal policy rejection. */
    suspend fun consume(requestId: String, now: Instant): PARRecord?
}

class DuplicatePARRecordException :
    IllegalStateException("Pushed authorization request collision detected")
