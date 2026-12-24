package id.walt.scim.store.memory

import id.walt.scim.context.ProvisioningScope
import id.walt.scim.context.ScimRequestContext
import id.walt.scim.document.Projection
import id.walt.scim.document.ScimDocument
import id.walt.scim.filter.FilterEvaluator
import id.walt.scim.json.getIgnoreCase
import id.walt.scim.json.withIgnoreCase
import id.walt.scim.json.withoutIgnoreCase
import id.walt.scim.lifecycle.ScimLifecycleEvent
import id.walt.scim.schema.AttributeType
import id.walt.scim.schema.CommonAttributes
import id.walt.scim.schema.ResourceTypeDefinition
import id.walt.scim.schema.ScimSchemaRegistry
import id.walt.scim.schema.Uniqueness
import id.walt.scim.store.AffectedGroup
import id.walt.scim.store.DeleteResult
import id.walt.scim.store.MemberRef
import id.walt.scim.store.MembersRead
import id.walt.scim.store.MembershipDelta
import id.walt.scim.store.MembershipResult
import id.walt.scim.store.PendingEvents
import id.walt.scim.store.ScimMembershipStore
import id.walt.scim.store.ScimResourceStore
import id.walt.scim.store.ScimStoreException
import id.walt.scim.store.StoreCapabilities
import id.walt.scim.store.StoreQuery
import id.walt.scim.store.StoreSearchResult
import id.walt.scim.store.StoredResource
import id.walt.scim.util.Ids
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * A complete, thread-safe in-memory store for tests, development and the store contract kit. It honours the full
 * store contract: scope isolation, uniqueness, conditional writes, monotonic revisions, Group membership rules, the
 * computed User `groups` attribute, the optional membership SPI, and a transactional outbox ([outbox]).
 *
 * Not intended for production: nothing is persisted.
 *
 * @param membershipStore declare and serve the membership-delta path (design §4.4).
 * @param nestedGroups allow Groups as members of Groups.
 */
class InMemoryScimStore(
    private val registry: ScimSchemaRegistry,
    override val capabilities: StoreCapabilities = defaultCapabilities(),
    private val idGenerator: () -> String = { Ids.randomUuid() },
) : ScimResourceStore, ScimMembershipStore {

    constructor(
        registry: ScimSchemaRegistry,
        membershipStore: Boolean,
        nestedGroups: Boolean = false,
    ) : this(registry, defaultCapabilities().copy(membershipStore = membershipStore, nestedGroups = nestedGroups))

    private data class Key(val scope: ProvisioningScope, val resourceType: String, val id: String)

    private data class Row(val version: String, val revision: Long, val json: JsonObject)

    private val mutex = Mutex()
    private val rows = LinkedHashMap<Key, Row>()
    private val outboxRows = ArrayList<ScimLifecycleEvent>()
    private var versionCounter = 0L
    private val evaluator = FilterEvaluator(registry)

    /** Number of stored resources across all scopes; for tests. */
    suspend fun size(): Int = mutex.withLock { rows.size }

    /** Events written in the same transaction as the change they describe, in commit order. */
    suspend fun outbox(): List<ScimLifecycleEvent> = mutex.withLock { outboxRows.toList() }

    // ------------------------------------------------------------------ ScimResourceStore

    override suspend fun create(
        ctx: ScimRequestContext,
        resourceType: String,
        document: ScimDocument,
        events: PendingEvents,
    ): StoredResource = mutex.withLock {
        val type = document.resourceType
        checkUnique(ctx.scope, type, null, document.json)
        val id = idGenerator()
        val json = JsonObject(LinkedHashMap<String, JsonElement>().apply {
            put(CommonAttributes.ID, JsonPrimitive(id))
            putAll(storedForm(type, document.json).filterKeys { it != CommonAttributes.ID })
        })
        if (isGroup(type)) checkMembers(ctx.scope, memberRefs(json))
        val row = Row(nextVersion(), 1, json)
        rows[key(ctx.scope, type, id)] = row
        outboxRows += events.finalize(id, row.version, row.revision, membersAdded = memberIds(json))
        toStored(ctx.scope, type, id, row)
    }

    override suspend fun get(
        ctx: ScimRequestContext,
        resourceType: String,
        id: String,
        projection: Projection,
    ): StoredResource? = mutex.withLock {
        val type = typeOf(resourceType)
        rows[key(ctx.scope, type, id)]?.let { toStored(ctx.scope, type, id, it) }
    }

    override suspend fun search(ctx: ScimRequestContext, resourceType: String, query: StoreQuery): StoreSearchResult =
        mutex.withLock {
            val type = typeOf(resourceType)
            var matches = rows.entries
                .filter { (key, _) -> key.scope == ctx.scope && key.resourceType == type.id.lowercase() }
                .map { (key, row) -> toStored(ctx.scope, type, key.id, row) }
                .filter { query.filter == null || evaluator.matches(type, it.document.json, query.filter) }
                .sortedBy { it.id }

            query.sortBy?.let { sortBy ->
                val comparator = compareBy<StoredResource, String?>(nullsLast<String>()) { stored ->
                    (stored.document[sortBy] as? JsonPrimitive)?.content?.lowercase()
                }
                matches = matches.sortedWith(if (query.descending) comparator.reversed() else comparator)
            }

            val from = (query.startIndex - 1).coerceIn(0, matches.size)
            val to = (from + query.count).coerceAtMost(matches.size)
            StoreSearchResult(matches.size.toLong(), matches.subList(from, to))
        }

    override suspend fun replace(
        ctx: ScimRequestContext,
        resourceType: String,
        id: String,
        document: ScimDocument,
        expectedVersion: String,
        events: PendingEvents,
    ): StoredResource = mutex.withLock {
        val type = document.resourceType
        val key = key(ctx.scope, type, id)
        val current = rows[key] ?: throw ScimStoreException.NotFound(resourceType, id)
        if (current.version != expectedVersion) throw ScimStoreException.VersionConflict(resourceType, id)
        checkUnique(ctx.scope, type, id, document.json)
        val json = storedForm(type, document.json).withIgnoreCase(CommonAttributes.ID, JsonPrimitive(id))
        if (isGroup(type)) checkMembers(ctx.scope, memberRefs(json))
        val row = Row(nextVersion(), current.revision + 1, json)
        rows[key] = row
        val before = memberIds(current.json)
        val after = memberIds(json)
        outboxRows += events.finalize(id, row.version, row.revision, after - before, before - after)
        toStored(ctx.scope, type, id, row)
    }

    override suspend fun delete(
        ctx: ScimRequestContext,
        resourceType: String,
        id: String,
        expectedVersion: String?,
        events: PendingEvents,
    ): DeleteResult = mutex.withLock {
        val type = typeOf(resourceType)
        val key = key(ctx.scope, type, id)
        val current = rows[key] ?: throw ScimStoreException.NotFound(resourceType, id)
        if (expectedVersion != null && current.version != expectedVersion) {
            throw ScimStoreException.VersionConflict(resourceType, id)
        }
        rows.remove(key)
        outboxRows += events.finalize(id, current.version, current.revision + 1)

        // Memberships of the deleted resource go in the same transaction (design §4.6).
        val affected = ArrayList<AffectedGroup>()
        for ((groupKey, group) in rows.entries.toList()) {
            if (groupKey.scope != ctx.scope || groupKey.resourceType != GROUP) continue
            val members = memberRefs(group.json)
            if (members.none { it.value == id }) continue
            val updated = Row(nextVersion(), group.revision + 1, withMembers(group.json, members.filter { it.value != id }))
            rows[groupKey] = updated
            affected += AffectedGroup(groupKey.id, updated.version, updated.revision)
            events.forAffectedGroup(groupKey.id, updated.version, updated.revision, id)?.let { outboxRows += it }
        }
        DeleteResult(current.revision + 1, affected)
    }

    // ------------------------------------------------------------------ ScimMembershipStore

    override suspend fun patchGroup(
        ctx: ScimRequestContext,
        groupId: String,
        groupDocument: ScimDocument?,
        deltas: List<MembershipDelta>,
        expectedVersion: String?,
        events: PendingEvents,
    ): MembershipResult = mutex.withLock {
        val type = typeOf("Group")
        val key = key(ctx.scope, type, groupId)
        val current = rows[key] ?: throw ScimStoreException.NotFound("Group", groupId)
        if (expectedVersion != null && current.version != expectedVersion) {
            throw ScimStoreException.VersionConflict("Group", groupId)
        }

        val before = memberRefs(current.json)
        var members = before
        for (delta in deltas) {
            members = when (delta) {
                is MembershipDelta.Add -> {
                    checkMembers(ctx.scope, delta.members)
                    members + delta.members.filter { ref -> members.none { it.value == ref.value } }
                }
                is MembershipDelta.Remove -> members.filter { it.value !in delta.ids }
                is MembershipDelta.ReplaceAll -> {
                    checkMembers(ctx.scope, delta.members)
                    delta.members.distinctBy { it.value }
                }
            }
        }
        val beforeIds = before.map { it.value }.toSet()
        val afterIds = members.map { it.value }.toSet()
        val added = afterIds - beforeIds
        val removed = beforeIds - afterIds

        val base = groupDocument?.json?.withIgnoreCase(CommonAttributes.ID, JsonPrimitive(groupId)) ?: current.json
        val docChanged = withoutVolatile(base) != withoutVolatile(current.json)
        if (!docChanged && added.isEmpty() && removed.isEmpty()) {
            return@withLock MembershipResult(toStored(ctx.scope, type, groupId, current), emptySet(), emptySet())
        }
        val row = Row(nextVersion(), current.revision + 1, withMembers(base, members))
        rows[key] = row
        outboxRows += events.finalize(groupId, row.version, row.revision, added, removed)
        MembershipResult(toStored(ctx.scope, type, groupId, row), added, removed)
    }

    override suspend fun readMembers(ctx: ScimRequestContext, groupId: String, limit: Int): MembersRead =
        mutex.withLock {
            val row = rows[key(ctx.scope, typeOf("Group"), groupId)] ?: throw ScimStoreException.NotFound("Group", groupId)
            val members = memberRefs(row.json)
            if (members.size > limit) MembersRead.TooMany(members.size.toLong())
            else MembersRead.Complete(members, row.version)
        }

    override suspend fun isMember(ctx: ScimRequestContext, groupId: String, memberId: String): Boolean =
        mutex.withLock {
            val row = rows[key(ctx.scope, typeOf("Group"), groupId)] ?: return@withLock false
            memberRefs(row.json).any { it.value == memberId }
        }

    // ------------------------------------------------------------------ internals

    private fun nextVersion(): String = (++versionCounter).toString()

    private fun typeOf(resourceType: String): ResourceTypeDefinition =
        registry.resourceType(resourceType) ?: throw ScimStoreException.NotFound(resourceType, "")

    private fun key(scope: ProvisioningScope, type: ResourceTypeDefinition, id: String) =
        Key(scope, type.id.lowercase(), id)

    private fun isGroup(type: ResourceTypeDefinition) = type.id.equals("Group", ignoreCase = true)

    private fun isUser(type: ResourceTypeDefinition) = type.id.equals("User", ignoreCase = true)

    /** `groups` on a User is derived from membership; it is never stored. */
    private fun storedForm(type: ResourceTypeDefinition, json: JsonObject): JsonObject =
        if (isUser(type)) json.withoutIgnoreCase(GROUPS) else json

    private fun toStored(scope: ProvisioningScope, type: ResourceTypeDefinition, id: String, row: Row): StoredResource {
        val json = if (isUser(type)) withComputedGroups(scope, id, row.json) else row.json
        return StoredResource(id, row.version, row.revision, scope, ScimDocument.fromStore(registry, type, json))
    }

    private fun withComputedGroups(scope: ProvisioningScope, userId: String, json: JsonObject): JsonObject {
        val groups = rows.entries
            .filter { (key, row) -> key.scope == scope && key.resourceType == GROUP && memberRefs(row.json).any { it.value == userId } }
            .sortedBy { it.key.id }
            .map { (key, row) ->
                buildJsonObject {
                    put("value", key.id)
                    (row.json.getIgnoreCase("displayName") as? JsonPrimitive)?.content?.let { put("display", it) }
                    put("type", "direct")
                }
            }
        return if (groups.isEmpty()) json else json.withIgnoreCase(GROUPS, JsonArray(groups))
    }

    private fun memberRefs(json: JsonObject): List<MemberRef> =
        (json.getIgnoreCase(MEMBERS) as? JsonArray).orEmpty().mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val value = (obj.getIgnoreCase("value") as? JsonPrimitive)?.content ?: return@mapNotNull null
            MemberRef(value, (obj.getIgnoreCase("type") as? JsonPrimitive)?.content, (obj.getIgnoreCase("display") as? JsonPrimitive)?.content)
        }

    private fun memberIds(json: JsonObject): Set<String> = memberRefs(json).map { it.value }.toSet()

    private fun withMembers(json: JsonObject, members: List<MemberRef>): JsonObject =
        if (members.isEmpty()) json.withoutIgnoreCase(MEMBERS)
        else json.withIgnoreCase(MEMBERS, JsonArray(members.map { ref ->
            buildJsonObject {
                put("value", ref.value)
                ref.type?.let { put("type", it) }
            }
        }))

    private fun withoutVolatile(json: JsonObject) =
        JsonObject(json.filterKeys { !it.equals(CommonAttributes.META, true) && !it.equals(MEMBERS, true) })

    /** Every member must exist in the same scope, as a User or (when nested groups are declared) a Group. */
    private fun checkMembers(scope: ProvisioningScope, members: List<MemberRef>) {
        val missing = members.filter { ref ->
            val asGroup = ref.type.equals("Group", ignoreCase = true)
            val wanted = if (asGroup) GROUP else USER
            Key(scope, wanted, ref.value) !in rows
        }.map { it.value }
        if (missing.isNotEmpty()) throw ScimStoreException.InvalidReference(missing)
    }

    /** Enforces `uniqueness: server` on simple top-level attributes within the scope. */
    private fun checkUnique(scope: ProvisioningScope, type: ResourceTypeDefinition, selfId: String?, json: JsonObject) {
        val unique = registry.coreSchema(type).attributes.filter {
            it.uniqueness != Uniqueness.NONE && !it.multiValued && it.type != AttributeType.COMPLEX
        }
        for (attribute in unique) {
            val value = (json.getIgnoreCase(attribute.name) as? JsonPrimitive)?.content ?: continue
            val clash = rows.any { (key, row) ->
                key.scope == scope && key.resourceType == type.id.lowercase() && key.id != selfId &&
                    (row.json.getIgnoreCase(attribute.name) as? JsonPrimitive)?.content
                        ?.equals(value, ignoreCase = !attribute.caseExact) == true
            }
            if (clash) throw ScimStoreException.Uniqueness(attribute.name)
        }
    }

    companion object {
        private const val USER = "user"
        private const val GROUP = "group"
        private const val MEMBERS = "members"
        private const val GROUPS = "groups"

        /** Users and Groups, every filter operator on any attribute, sorting on the common lookup attributes. */
        fun defaultCapabilities() = StoreCapabilities(
            resourceTypes = setOf("User", "Group"),
            filterOperators = StoreCapabilities.ALL_OPERATORS,
            filterableAttributes = null,
            sortableAttributes = StoreCapabilities.MINIMUM_FILTERABLE,
        )
    }
}
