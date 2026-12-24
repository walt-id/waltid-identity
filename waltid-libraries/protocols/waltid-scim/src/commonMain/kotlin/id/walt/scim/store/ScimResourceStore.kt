package id.walt.scim.store

import id.walt.scim.context.ProvisioningScope
import id.walt.scim.context.ScimRequestContext
import id.walt.scim.document.Projection
import id.walt.scim.document.ScimDocument
import id.walt.scim.filter.Filter
import id.walt.scim.filter.FilterOp
import id.walt.scim.path.AttributePath

/**
 * The host's persistence. It assigns ids and stores documents the library has already validated and completed.
 * It never interprets PATCH, filters on its own terms or renders responses.
 *
 * Contract (checked by the store contract kit in `waltid-scim-testkit`):
 * - **Isolation.** Every method scopes by the full `ctx.scope`. A resource outside it must look exactly like a
 *   missing one: `get` returns null, `replace` and `delete` throw [ScimStoreException.NotFound], and `search`
 *   neither returns nor counts it. The scope is recorded on create and never changes through SCIM.
 * - **Uniqueness.** Attributes with `uniqueness: server`, such as `userName`, are unique within `ctx.scope`,
 *   compared case-insensitively unless the attribute is `caseExact`. Violations throw
 *   [ScimStoreException.Uniqueness]. The library cannot check uniqueness race-free itself.
 * - **Conditional writes.** `replace` and `delete` with an expected version are atomic compare-and-set operations and
 *   throw [ScimStoreException.VersionConflict] on a mismatch. Required for any deployment with more than one server
 *   instance (see [ConcurrencyMode]).
 * - **Versions.** `version` is an opaque token that changes on every committed write. `revision` increases by at
 *   least one on every committed write to the resource and orders events.
 * - **Stable order.** `search` orders deterministically, for example by `id`, when no sort is requested.
 * - **Groups.** Member references resolve in the same scope; a member that does not exist there makes the write fail
 *   with [ScimStoreException.InvalidReference] and nothing is written. Deleting a User removes its memberships in the
 *   same transaction. The User `groups` attribute is computed from membership at read time.
 * - **Events.** Stores that need durable delivery write `events.finalize(...)` to an outbox in the same transaction.
 */
interface ScimResourceStore {

    /** What this store can really do. Drives route registration and discovery. */
    val capabilities: StoreCapabilities

    val concurrency: ConcurrencyMode get() = ConcurrencyMode.CONDITIONAL

    /** Creates the resource. The store assigns `id`; [document] has no `id` and already carries `meta`. */
    suspend fun create(
        ctx: ScimRequestContext,
        resourceType: String,
        document: ScimDocument,
        events: PendingEvents,
    ): StoredResource

    /** [projection] lets a store skip expensive attributes, such as a large group's `members`. */
    suspend fun get(
        ctx: ScimRequestContext,
        resourceType: String,
        id: String,
        projection: Projection = Projection.DEFAULT,
    ): StoredResource?

    /**
     * Returns the matching resources in a stable order. [StoreQuery.filter] only uses operators and attributes the
     * store declared in [capabilities]; the library rejects anything else before calling. A search the store cannot
     * bound may throw [ScimStoreException.TooMany].
     */
    suspend fun search(ctx: ScimRequestContext, resourceType: String, query: StoreQuery): StoreSearchResult

    /** Replaces the stored document if its version is still [expectedVersion]. */
    suspend fun replace(
        ctx: ScimRequestContext,
        resourceType: String,
        id: String,
        document: ScimDocument,
        expectedVersion: String,
        events: PendingEvents,
    ): StoredResource

    /**
     * Deletes the resource; with [expectedVersion], only if the version still matches. Deleting a User removes its
     * Group memberships in the same transaction and reports the affected groups.
     */
    suspend fun delete(
        ctx: ScimRequestContext,
        resourceType: String,
        id: String,
        expectedVersion: String?,
        events: PendingEvents,
    ): DeleteResult
}

/**
 * Optional: large-group membership without materialising `members` (design §4.4, §4.7). Declare it with
 * [StoreCapabilities.membershipStore]. The engine then sends membership changes as ordered deltas, and reads members
 * only when a client asks for them.
 */
interface ScimMembershipStore {

    /**
     * Applies non-member changes ([groupDocument], if any) and [deltas] in one transaction. Re-adding an existing
     * member or removing an absent one is a no-op, not an error. `ReplaceAll`, adds and removes of the same member and
     * group deletes do not commute, so the store serialises them against other changes to the group. With
     * [expectedVersion], the write is conditional.
     */
    suspend fun patchGroup(
        ctx: ScimRequestContext,
        groupId: String,
        groupDocument: ScimDocument?,
        deltas: List<MembershipDelta>,
        expectedVersion: String?,
        events: PendingEvents,
    ): MembershipResult

    /** The complete member list from one consistent snapshot, or [MembersRead.TooMany]. Never pages stitched together. */
    suspend fun readMembers(ctx: ScimRequestContext, groupId: String, limit: Int): MembersRead

    suspend fun isMember(ctx: ScimRequestContext, groupId: String, memberId: String): Boolean
}

/** A member reference as stored. [type] is "User" or "Group". */
data class MemberRef(val value: String, val type: String? = null, val display: String? = null)

sealed interface MembersRead {
    /** [version] is the group version the list belongs to. */
    data class Complete(val members: List<MemberRef>, val version: String) : MembersRead
    data class TooMany(val count: Long) : MembersRead
}

sealed interface MembershipDelta {
    data class Add(val members: List<MemberRef>) : MembershipDelta
    data class Remove(val ids: List<String>) : MembershipDelta
    data class ReplaceAll(val members: List<MemberRef>) : MembershipDelta
}

/** The committed result. [added] and [removed] are the effective changes. */
data class MembershipResult(
    val stored: StoredResource,
    val added: Set<String>,
    val removed: Set<String>,
)

/**
 * A stored resource as the store returns it.
 *
 * @property version opaque compare-and-set token; the library derives the ETag and `meta.version` from it.
 * @property revision increases by at least one on every committed change to this resource; orders events.
 * @property scope checked by the library against `ctx.scope` before use. A mismatch fails the request closed.
 */
data class StoredResource(
    val id: String,
    val version: String,
    val revision: Long,
    val scope: ProvisioningScope,
    val document: ScimDocument,
)

/** A Group whose membership changed because a deleted User was removed from it. */
data class AffectedGroup(val groupId: String, val version: String, val revision: Long)

data class DeleteResult(val revision: Long, val affectedGroups: List<AffectedGroup> = emptyList())

data class StoreQuery(
    val filter: Filter?,
    /** 1-based, as in SCIM. Already clamped by the library. */
    val startIndex: Int,
    val count: Int,
    val sortBy: AttributePath? = null,
    val descending: Boolean = false,
    val projection: Projection = Projection.DEFAULT,
)

data class StoreSearchResult(val totalResults: Long, val resources: List<StoredResource>)

/** Whether a store's writes are safe across several server instances. */
enum class ConcurrencyMode {
    /** Atomic conditional writes. Required for production. */
    CONDITIONAL,

    /**
     * No compare-and-set. The engine serialises writes with an in-process lock, which is only correct for one
     * server instance. The engine refuses to start with such a store unless the deployment sets `singleWriter`.
     */
    SINGLE_WRITER_ONLY,
}

/** Declared capabilities of a store (design §7.5). Configuration may narrow them, never widen them. */
data class StoreCapabilities(
    val resourceTypes: Set<String>,
    val filterOperators: Set<FilterOp> = setOf(FilterOp.EQ, FilterOp.AND),
    /**
     * Paths the store can query efficiently. The default covers what Entra and Okta send. `null` means any
     * attribute, for stores that evaluate filters fully in memory.
     */
    val filterableAttributes: Set<AttributePath>? = MINIMUM_FILTERABLE,
    /** Empty means sorting is not supported. */
    val sortableAttributes: Set<AttributePath> = emptySet(),
    val etag: Boolean = true,
    /** The store implements [ScimMembershipStore]. */
    val membershipStore: Boolean = false,
    /** Groups may contain Groups. Direct membership only otherwise (design §4.6). */
    val nestedGroups: Boolean = false,
    val changePassword: Boolean = false,
) {
    companion object {
        /** `eq` + `and` on these is the minimum Entra and Okta need (design §7.5). */
        val MINIMUM_FILTERABLE: Set<AttributePath> = setOf(
            AttributePath(null, "id"),
            AttributePath(null, "externalId"),
            AttributePath(null, "userName"),
            AttributePath(null, "displayName"),
        )

        /** Every filter operator, for stores that evaluate filters in memory. */
        val ALL_OPERATORS: Set<FilterOp> = FilterOp.entries.toSet()
    }
}

/** Expected failures a store reports. Anything else is treated as an internal error. */
sealed class ScimStoreException(message: String) : RuntimeException(message) {
    class NotFound(resourceType: String, id: String) : ScimStoreException("$resourceType $id not found")
    class VersionConflict(resourceType: String, id: String) : ScimStoreException("$resourceType $id was modified")
    class Uniqueness(val attribute: String) : ScimStoreException("$attribute is already in use")

    /** A Group member that does not exist in the caller's scope. */
    class InvalidReference(val ids: Collection<String>) :
        ScimStoreException("Unknown member reference(s): ${ids.joinToString()}")

    /** The store cannot bound this search. */
    class TooMany(detail: String) : ScimStoreException(detail)
}
