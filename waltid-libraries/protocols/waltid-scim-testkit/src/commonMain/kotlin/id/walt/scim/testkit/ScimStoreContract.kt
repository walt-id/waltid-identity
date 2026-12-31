package id.walt.scim.testkit

import id.walt.scim.ScimUrns
import id.walt.scim.context.Preconditions
import id.walt.scim.context.ProvisioningScope
import id.walt.scim.context.ScimPermission
import id.walt.scim.context.ScimPrincipal
import id.walt.scim.context.ScimRequestContext
import id.walt.scim.document.Projection
import id.walt.scim.document.ScimDocument
import id.walt.scim.engine.ScimEngine
import id.walt.scim.engine.ScimEngineConfig
import id.walt.scim.engine.ScimResponse
import id.walt.scim.engine.SearchParams
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.filter.FilterOp
import id.walt.scim.lifecycle.ScimLifecycleEvent
import id.walt.scim.schema.ScimSchemaRegistry
import id.walt.scim.store.MembersRead
import id.walt.scim.store.MembershipDelta
import id.walt.scim.store.MembershipResult
import id.walt.scim.store.PendingEvents
import id.walt.scim.store.ScimMembershipStore
import id.walt.scim.store.ScimResourceStore
import id.walt.scim.store.StoreCapabilities
import id.walt.scim.store.StoreQuery
import id.walt.scim.store.StoreSearchResult
import id.walt.scim.store.StoredResource
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * The store contract kit (design §5.3, §13). Every store adapter runs it before review:
 *
 * ```kotlin
 * class MyStoreContractTest {
 *     private val kit = ScimStoreContract(newStore = { MyStore(testDatabase()) })
 *     @Test fun contract() = runTest { kit.runAll() }
 * }
 * ```
 *
 * Scenarios cover cross-connection and cross-tenant isolation, identity correlation, Group membership rules, atomic
 * rollback, conditional delete, parallel PATCHes with no lost updates, non-commuting membership changes, monotonic
 * revisions, consistent member snapshots and declared capabilities. Scenarios that need Groups or the membership SPI
 * are skipped when the store does not declare them, and listed as skipped.
 *
 * The kit has no test-framework dependency. Failures are reported as one [AssertionError] naming every failed
 * scenario; [ContractReport.warnings] lists what the store declares below what Entra and Okta need.
 *
 * @param newStore a fresh, empty store per scenario.
 * @param outbox reads the store's transactional outbox, if it has one; enables the outbox checks.
 */
class ScimStoreContract(
    private val newStore: suspend (ScimSchemaRegistry) -> ScimResourceStore,
    val registry: ScimSchemaRegistry = ScimSchemaRegistry.default(),
    private val outbox: (suspend (ScimResourceStore) -> List<ScimLifecycleEvent>)? = null,
) {
    class Scenario internal constructor(
        val name: String,
        internal val needsGroups: Boolean,
        internal val needsMembershipStore: Boolean,
        internal val body: suspend Fixture.() -> Unit,
    )

    data class ContractReport(
        val passed: List<String>,
        val skipped: List<String>,
        val failed: Map<String, Throwable>,
        val warnings: List<String>,
    )

    /** One scenario's world: a fresh store, an engine over it, and helpers. */
    class Fixture internal constructor(
        val registry: ScimSchemaRegistry,
        val store: ScimResourceStore,
        private val outboxReader: (suspend (ScimResourceStore) -> List<ScimLifecycleEvent>)?,
    ) {
        val capabilities: StoreCapabilities get() = store.capabilities

        val engine = ScimEngine(registry, store, ScimEngineConfig(singleWriter = true, maxWriteAttempts = 50, retryBackoffMillis = 1))

        /** An engine over a store wrapper that yields around every call, so concurrent requests interleave. */
        val interleavingEngine = ScimEngine(
            registry, InterleavingStore(store),
            ScimEngineConfig(singleWriter = true, maxWriteAttempts = 50, retryBackoffMillis = 1),
        )

        val hasOutbox: Boolean get() = outboxReader != null
        suspend fun outbox(): List<ScimLifecycleEvent> = outboxReader?.invoke(store).orEmpty()

        fun context(
            tenant: String = "tenant-a",
            connection: String = "entra-prod",
            scope: ProvisioningScope = ProvisioningScope.perConnection(tenant, connection),
            permissions: Set<ScimPermission> = ScimPermission.all("User", "Group"),
            ifMatch: String? = null,
        ) = ScimRequestContext(
            tenantId = tenant,
            connectionId = connection,
            scope = scope,
            principal = ScimPrincipal("client-$connection"),
            permissions = permissions,
            requestId = "contract",
            baseUri = "https://scim.example.com/$tenant/$connection/scim/v2",
            preconditions = Preconditions(ifMatch = ifMatch),
        )

        fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

        fun user(userName: String, extra: String = ""): JsonObject =
            json("""{"schemas":["${ScimUrns.CORE_USER}"],"userName":${JsonPrimitive(userName)}${if (extra.isEmpty()) "" else ",$extra"}}""")

        fun group(displayName: String, memberIds: List<String> = emptyList()): JsonObject = json(
            """{"schemas":["${ScimUrns.CORE_GROUP}"],"displayName":${JsonPrimitive(displayName)},"members":[${
                memberIds.joinToString(",") { """{"value":${JsonPrimitive(it)}}""" }
            }]}""",
        )

        fun patch(vararg operations: String): JsonObject =
            json("""{"schemas":["${ScimUrns.PATCH_OP}"],"Operations":[${operations.joinToString(",")}]}""")

        suspend fun createUser(ctx: ScimRequestContext, userName: String, extra: String = ""): String =
            engine.create(ctx, "User", user(userName, extra)).id

        suspend fun createGroup(ctx: ScimRequestContext, name: String, members: List<String> = emptyList()): String =
            engine.create(ctx, "Group", group(name, members)).id

        suspend fun count(ctx: ScimRequestContext, type: String, filter: String? = null): Long =
            (engine.search(ctx, type, SearchParams(filter = filter)).body!!["totalResults"] as JsonPrimitive).content.toLong()

        suspend fun members(ctx: ScimRequestContext, groupId: String): Set<String> =
            ((engine.get(ctx, "Group", groupId).body!!["members"] as? JsonArray).orEmpty())
                .mapNotNull { ((it as JsonObject)["value"] as? JsonPrimitive)?.content }.toSet()

        suspend fun groupsOf(ctx: ScimRequestContext, userId: String): Set<String> =
            ((engine.get(ctx, "User", userId).body!!["groups"] as? JsonArray).orEmpty())
                .mapNotNull { ((it as JsonObject)["value"] as? JsonPrimitive)?.content }.toSet()

        suspend fun expectError(status: Int, scimType: ScimType? = null, what: String, block: suspend () -> Unit): ScimException {
            val error = try {
                block()
                null
            } catch (e: ScimException) {
                e
            } ?: fail("$what: expected HTTP $status, but the request succeeded")
            expect(error.status == status, "$what: expected HTTP $status, got ${error.status} (${error.detail})")
            if (scimType != null) expect(error.scimType == scimType, "$what: expected scimType ${scimType.value}, got ${error.scimType?.value}")
            return error
        }

        fun expect(condition: Boolean, message: String) {
            if (!condition) fail(message)
        }

        fun fail(message: String): Nothing = throw AssertionError(message)
    }

    val scenarios: List<Scenario> = ContractScenarios.all

    /** Runs one scenario by name; throws [AssertionError] on failure. */
    suspend fun run(name: String) {
        val scenario = scenarios.firstOrNull { it.name == name } ?: throw IllegalArgumentException("No scenario '$name'")
        val store = newStore(registry)
        if (!applicable(scenario, store.capabilities)) return
        scenario.body(Fixture(registry, store, outbox))
    }

    /** Runs every applicable scenario; throws one [AssertionError] listing all failures. */
    suspend fun runAll(): ContractReport {
        val passed = ArrayList<String>()
        val skipped = ArrayList<String>()
        val failed = LinkedHashMap<String, Throwable>()
        var warnings: List<String> = emptyList()
        for (scenario in scenarios) {
            val store = newStore(registry)
            warnings = capabilityWarnings(store.capabilities)
            if (!applicable(scenario, store.capabilities)) {
                skipped += scenario.name
                continue
            }
            try {
                scenario.body(Fixture(registry, store, outbox))
                passed += scenario.name
            } catch (e: Throwable) {
                failed[scenario.name] = e
            }
        }
        val report = ContractReport(passed, skipped, failed, warnings)
        if (failed.isNotEmpty()) {
            throw AssertionError(
                "Store contract failed in ${failed.size} scenario(s):\n" +
                    failed.entries.joinToString("\n") { (name, e) -> "  - $name: ${e.message ?: e}" },
            )
        }
        return report
    }

    private fun applicable(scenario: Scenario, capabilities: StoreCapabilities): Boolean {
        val groups = capabilities.resourceTypes.any { it.equals("Group", ignoreCase = true) }
        return (!scenario.needsGroups || groups) && (!scenario.needsMembershipStore || capabilities.membershipStore)
    }

    /** What Entra and Okta need (design §7.5). The kit warns, it does not fail. */
    private fun capabilityWarnings(capabilities: StoreCapabilities): List<String> {
        val warnings = ArrayList<String>()
        if (FilterOp.EQ !in capabilities.filterOperators) warnings += "eq is not declared; Entra and Okta filter with eq"
        if (FilterOp.AND !in capabilities.filterOperators) warnings += "and is not declared; Entra combines filters with and"
        val filterable = capabilities.filterableAttributes
        if (filterable != null) {
            for (path in StoreCapabilities.MINIMUM_FILTERABLE) {
                if (filterable.none { it.sameAs(path) }) warnings += "$path is not filterable; Entra and Okta look it up"
            }
        }
        return warnings
    }

    companion object {
        internal fun scenario(
            name: String,
            needsGroups: Boolean = false,
            needsMembershipStore: Boolean = false,
            body: suspend Fixture.() -> Unit,
        ) = Scenario(name, needsGroups, needsMembershipStore, body)
    }
}

internal val ScimResponse.id: String get() = (body!!["id"] as JsonPrimitive).content

/** Yields before and after every store call, so coroutines that share one thread really interleave. */
internal class InterleavingStore(private val inner: ScimResourceStore) : ScimResourceStore, ScimMembershipStore {
    override val capabilities get() = inner.capabilities
    override val concurrency get() = inner.concurrency
    private val members get() = inner as ScimMembershipStore

    private suspend fun <T> around(block: suspend () -> T): T {
        yield()
        val result = block()
        yield()
        return result
    }

    override suspend fun create(ctx: ScimRequestContext, resourceType: String, document: ScimDocument, events: PendingEvents) =
        around { inner.create(ctx, resourceType, document, events) }

    override suspend fun get(ctx: ScimRequestContext, resourceType: String, id: String, projection: Projection) =
        around { inner.get(ctx, resourceType, id, projection) }

    override suspend fun search(ctx: ScimRequestContext, resourceType: String, query: StoreQuery): StoreSearchResult =
        around { inner.search(ctx, resourceType, query) }

    override suspend fun replace(
        ctx: ScimRequestContext, resourceType: String, id: String, document: ScimDocument,
        expectedVersion: String, events: PendingEvents,
    ): StoredResource = around { inner.replace(ctx, resourceType, id, document, expectedVersion, events) }

    override suspend fun delete(
        ctx: ScimRequestContext, resourceType: String, id: String, expectedVersion: String?, events: PendingEvents,
    ) = around { inner.delete(ctx, resourceType, id, expectedVersion, events) }

    override suspend fun patchGroup(
        ctx: ScimRequestContext, groupId: String, groupDocument: ScimDocument?, deltas: List<MembershipDelta>,
        expectedVersion: String?, events: PendingEvents,
    ): MembershipResult = around { members.patchGroup(ctx, groupId, groupDocument, deltas, expectedVersion, events) }

    override suspend fun readMembers(ctx: ScimRequestContext, groupId: String, limit: Int): MembersRead =
        around { members.readMembers(ctx, groupId, limit) }

    override suspend fun isMember(ctx: ScimRequestContext, groupId: String, memberId: String): Boolean =
        around { members.isMember(ctx, groupId, memberId) }
}

/** Runs [count] copies of [block] concurrently and waits for all of them. */
internal suspend fun concurrently(count: Int, block: suspend (Int) -> Unit) = coroutineScope {
    repeat(count) { index -> launch { block(index) } }
}
