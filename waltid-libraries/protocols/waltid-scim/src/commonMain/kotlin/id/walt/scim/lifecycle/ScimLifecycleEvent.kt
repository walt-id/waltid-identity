package id.walt.scim.lifecycle

import id.walt.scim.path.AttributePath
import kotlin.time.Instant

/**
 * A committed change to a resource, derived by the library from the before/after diff (design §10.1).
 * The kinds line up with RFC 9967 (`prov:create`, `prov:activate`, `prov:deactivate`, `prov:delete`, `prov:patch`),
 * so a later Security Event Token emitter can map them one to one.
 *
 * @property eventId generated once and reused on redelivery; consumers dedupe on it.
 * @property version the post-commit compare-and-set token, which is also the ETag source. Not an ordering key.
 * @property revision monotonic per resource: the ordering key. A consumer that sees revision 12 after 14 for the same
 *   resource drops it as stale.
 * @property membersAdded effective additions to a Group's members, not what the client requested.
 */
data class ScimLifecycleEvent(
    val eventId: String,
    val kind: Kind,
    val tenantId: String,
    val connectionId: String,
    val requestId: String,
    val resourceType: String,
    val resourceId: String,
    val externalId: String?,
    val version: String,
    val revision: Long,
    val occurredAt: Instant,
    val changedAttributes: Set<AttributePath> = emptySet(),
    val membersAdded: Set<String> = emptySet(),
    val membersRemoved: Set<String> = emptySet(),
) {
    enum class Kind { CREATED, ACTIVATED, DEACTIVATED, DELETED, MEMBERSHIP_CHANGED, UPDATED }
}

/**
 * Post-commit hook (design §10.2). It runs after the write committed, on the coroutine scope the host gave the
 * engine. Exceptions and timeouts are caught and logged; they never change the SCIM response and never roll back the
 * write. Delivery is at-most-once: hosts that must not lose events (session revocation, credential status) consume the
 * transactional outbox their store writes from [id.walt.scim.store.PendingEvents] instead.
 */
fun interface ScimLifecycleListener {
    suspend fun onCommitted(event: ScimLifecycleEvent)
}
