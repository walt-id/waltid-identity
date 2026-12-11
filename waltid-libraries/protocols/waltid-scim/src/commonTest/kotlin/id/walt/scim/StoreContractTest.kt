package id.walt.scim

import id.walt.scim.context.ProvisioningScope
import id.walt.scim.context.ScimPermission
import id.walt.scim.context.ScimRequestContext
import id.walt.scim.document.Projection
import id.walt.scim.document.ScimDocument
import id.walt.scim.engine.ScimEngine
import id.walt.scim.engine.ScimEngineConfig
import id.walt.scim.engine.SearchParams
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.path.AttributePath
import id.walt.scim.store.ConcurrencyMode
import id.walt.scim.store.PendingEvents
import id.walt.scim.store.ScimResourceStore
import id.walt.scim.store.ScimStoreException
import id.walt.scim.store.StoreCapabilities
import id.walt.scim.store.StoredResource
import id.walt.scim.store.memory.InMemoryScimStore
import id.walt.scim.testkit.ScimStoreContract
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The store contract kit against the in-memory store, in both Group modes. */
class StoreContractTest {

    @Test
    fun inMemoryStorePassesTheContract() = runTest {
        val report = ScimStoreContract(
            newStore = { InMemoryScimStore(it) },
            outbox = { (it as InMemoryScimStore).outbox() },
        ).runAll()
        assertTrue(report.skipped.size == 1, "only the membership-SPI scenario is skipped: ${report.skipped}")
        assertTrue(report.warnings.isEmpty(), "unexpected warnings: ${report.warnings}")
    }

    @Test
    fun inMemoryMembershipStorePassesTheContract() = runTest {
        val report = ScimStoreContract(
            newStore = { InMemoryScimStore(it, membershipStore = true) },
            outbox = { (it as InMemoryScimStore).outbox() },
        ).runAll()
        assertTrue(report.skipped.isEmpty(), "nothing is skipped: ${report.skipped}")
    }

    @Test
    fun inMemoryStoreWithNestedGroupsPassesTheContract() = runTest {
        ScimStoreContract(newStore = { InMemoryScimStore(it, membershipStore = false, nestedGroups = true) }).runAll()
    }

    @Test
    fun aUserOnlyStoreSkipsGroupScenariosAndWarnsAboutMinimumFilters() = runTest {
        val report = ScimStoreContract(newStore = {
            val filterable = setOf("id", "userName", "externalId").map { name -> AttributePath(null, name) }.toSet()
            InMemoryScimStore(it, StoreCapabilities(resourceTypes = setOf("User"), filterableAttributes = filterable))
        }).runAll()
        assertTrue(report.skipped.size > 5, "group scenarios are skipped")
        assertTrue(report.warnings.any { "displayName" in it }, "the kit warns that displayName is not filterable")
    }
}

/** Engine behaviour that does not depend on the store implementation. */
class EngineContractTest {

    @Test
    fun aStoreThatLeaksAnotherScopeFailsClosed() = runTest {
        val inner = InMemoryScimStore(registry)
        val leaky = object : ScimResourceStore by inner {
            override suspend fun get(ctx: ScimRequestContext, resourceType: String, id: String, projection: Projection): StoredResource? =
                inner.get(ctx, resourceType, id, projection)?.copy(scope = ProvisioningScope("tenant-x", "elsewhere"))
        }
        val engine = newEngine(store = leaky)
        val id = engine.create(context(), "User", userBody("bjensen")).id
        assertEquals(500, assertFailsWith<ScimException> { engine.get(context(), "User", id) }.status)
    }

    @Test
    fun unexpectedStoreFailuresBecomeAGeneric500() = runTest {
        val inner = InMemoryScimStore(registry)
        val broken = object : ScimResourceStore by inner {
            override suspend fun get(ctx: ScimRequestContext, resourceType: String, id: String, projection: Projection): StoredResource? =
                throw IllegalStateException("database password is hunter2")
        }
        val error = assertFailsWith<ScimException> { newEngine(store = broken).get(context(), "User", "x") }
        assertEquals(500, error.status)
        assertTrue("hunter2" !in error.detail, "internal details never reach the client")
    }

    @Test
    fun singleWriterStoresNeedExplicitConfirmation() {
        val store = object : ScimResourceStore by InMemoryScimStore(registry) {
            override val concurrency = ConcurrencyMode.SINGLE_WRITER_ONLY
        }
        assertFailsWith<IllegalStateException> { ScimEngine(registry, store) }
        ScimEngine(registry, store, ScimEngineConfig(singleWriter = true))
    }

    @Test
    fun conflictsAreRetriedThenReportedAs503() = runTest {
        val inner = InMemoryScimStore(registry)
        var conflictsToInject = 2
        val flaky = object : ScimResourceStore by inner {
            override suspend fun replace(
                ctx: ScimRequestContext, resourceType: String, id: String, document: ScimDocument,
                expectedVersion: String, events: PendingEvents,
            ): StoredResource {
                if (conflictsToInject-- > 0) throw ScimStoreException.VersionConflict(resourceType, id)
                return inner.replace(ctx, resourceType, id, document, expectedVersion, events)
            }
        }
        val engine = newEngine(store = flaky)
        val userId = engine.create(context(), "User", userBody("bjensen")).id

        // Two conflicts, third attempt succeeds.
        assertEquals(200, engine.patch(context(), "User", userId, patchBody("""{"op":"add","path":"title","value":"a"}""")).status)

        conflictsToInject = 10
        val error = assertFailsWith<ScimException> {
            engine.patch(context(), "User", userId, patchBody("""{"op":"replace","path":"title","value":"b"}"""))
        }
        assertEquals(503, error.status)
        assertEquals(1, error.retryAfterSeconds)

        // A client that sent If-Match gets 412 on the first conflict instead of a retry.
        conflictsToInject = 1
        val etag = engine.get(context(), "User", userId).headers["ETag"]
        assertEquals(412, assertFailsWith<ScimException> {
            engine.patch(context(ifMatch = etag), "User", userId, patchBody("""{"op":"replace","path":"title","value":"c"}"""))
        }.status)
    }

    @Test
    fun ifMatchMismatchIsRejectedAndWeakTagsMatch() = runTest {
        val engine = newEngine()
        val created = engine.create(context(), "User", userBody("bjensen"))
        val etag = created.headers["ETag"]!!

        val stale = context(ifMatch = "W/\"does-not-exist\"")
        assertEquals(412, assertFailsWith<ScimException> {
            engine.replace(stale, "User", created.id, userBody("bjensen", """"title":"x""""))
        }.status)
        assertEquals(412, assertFailsWith<ScimException> { engine.delete(stale, "User", created.id) }.status)

        // SCIM sends If-Match with weak tags (RFC 7644 §3.14); the engine compares them weakly.
        val ok = engine.replace(context(ifMatch = etag), "User", created.id, userBody("bjensen", """"title":"x""""))
        assertEquals(200, ok.status)
        assertEquals(204, engine.delete(context(ifMatch = ok.headers["ETag"]), "User", created.id).status)
    }

    @Test
    fun aConnectionCanRequireIfMatch() = runTest {
        val engine = newEngine()
        val strict = id.walt.scim.compat.CompatProfile(requireIfMatch = true)
        val id = engine.create(context(), "User", userBody("bjensen")).id
        assertEquals(428, assertFailsWith<ScimException> {
            engine.patch(context(compat = strict), "User", id, patchBody("""{"op":"replace","path":"title","value":"x"}"""))
        }.status)
    }

    @Test
    fun missingPermissionIsForbiddenBeforeAnyRead() = runTest {
        val engine = newEngine()
        val id = engine.create(context(), "User", userBody("bjensen")).id
        val readOnly = context(permissions = ScimPermission.readOnly("User"))

        assertEquals(200, engine.get(readOnly, "User", id).status)
        assertEquals(403, assertFailsWith<ScimException> { engine.delete(readOnly, "User", id) }.status)
        assertEquals(403, assertFailsWith<ScimException> { engine.create(readOnly, "User", userBody("x")) }.status)
        assertEquals(403, assertFailsWith<ScimException> { engine.delete(readOnly, "User", "no-such-id") }.status)
    }

    @Test
    fun discoveryReflectsTheStore() = runTest {
        val userOnly = InMemoryScimStore(registry, InMemoryScimStore.defaultCapabilities().copy(resourceTypes = setOf("User")))
        val engine = newEngine(store = userOnly)
        val types = engine.resourceTypes(context()).body!!["Resources"] as JsonArray
        assertEquals(listOf("User"), types.map { ((it as JsonObject)["id"] as JsonPrimitive).content })

        val schemas = engine.schemas(context()).body!!["Resources"] as JsonArray
        val ids = schemas.map { ((it as JsonObject)["id"] as JsonPrimitive).content }
        assertTrue(ScimUrns.CORE_GROUP !in ids, "Group is not advertised when the store does not declare it")
        assertTrue(ScimUrns.ENTERPRISE_USER in ids)

        val spc = engine.serviceProviderConfig(context()).body!!
        assertEquals("true", ((spc["patch"] as JsonObject)["supported"] as JsonPrimitive).content)
        assertEquals("false", ((spc["bulk"] as JsonObject)["supported"] as JsonPrimitive).content)
        assertEquals("true", ((spc["sort"] as JsonObject)["supported"] as JsonPrimitive).content)

        assertEquals(404, assertFailsWith<ScimException> { engine.get(context(), "Group", "x") }.status)
        assertEquals(403, assertFailsWith<ScimException> { engine.schemas(context(), filter = "id pr") }.status)
    }

    @Test
    fun configurationCanNarrowButNotWidenResourceTypes() {
        val store = InMemoryScimStore(registry, StoreCapabilities(resourceTypes = setOf("User")))
        assertFailsWith<IllegalStateException> {
            ScimEngine(registry, store, ScimEngineConfig(exposedResourceTypes = setOf("User", "Group")))
        }
        val narrowed = ScimEngine(registry, InMemoryScimStore(registry), ScimEngineConfig(exposedResourceTypes = setOf("User")))
        assertTrue(!narrowed.exposes("Group"))
    }

    @Test
    fun undeclaredFilterAttributesAndOperatorsAreRejected() = runTest {
        val store = InMemoryScimStore(registry, StoreCapabilities(resourceTypes = setOf("User")))
        val engine = newEngine(store = store)
        engine.create(context(), "User", userBody("bjensen", """"title":"Engineer""""))

        assertEquals(200, engine.search(context(), "User", SearchParams(filter = "userName eq \"bjensen\"")).status)
        val error = assertFailsWith<ScimException> {
            engine.search(context(), "User", SearchParams(filter = "title eq \"Engineer\""))
        }
        assertEquals(ScimType.INVALID_FILTER, error.scimType)
        assertEquals(ScimType.INVALID_FILTER, assertFailsWith<ScimException> {
            engine.search(context(), "User", SearchParams(filter = "userName co \"bj\""))
        }.scimType)
    }

    @Test
    fun aGetFilterOnPasswordIsSensitive() = runTest {
        val engine = newEngine()
        val error = assertFailsWith<ScimException> {
            engine.search(context(), "User", SearchParams(filter = "password eq \"x\""))
        }
        assertEquals(403, error.status)
        assertEquals(ScimType.SENSITIVE, error.scimType)
        // The same filter in a POST body is allowed.
        assertEquals(200, engine.search(context(), "User", SearchParams(filter = "password eq \"x\"", viaPost = true)).status)
    }

    @Test
    fun pagingFollowsRfc7644() = runTest {
        val engine = newEngine()
        repeat(7) { engine.create(context(), "User", userBody("user$it")) }
        val zero = engine.search(context(), "User", SearchParams(count = 0))
        assertEquals("7", zero.string("totalResults"))
        assertEquals(0, zero.array("Resources")!!.size)
        val clamped = engine.search(context(), "User", SearchParams(startIndex = -3, count = 5))
        assertEquals("1", clamped.string("startIndex"))
        assertEquals("5", clamped.string("itemsPerPage"))
        val second = engine.search(context(), "User", SearchParams(startIndex = 6, count = 5))
        assertEquals("2", second.string("itemsPerPage"))
        val big = newEngine(config = ScimEngineConfig(defaultPageSize = 2, maxPageSize = 3))
        repeat(4) { big.create(context(), "User", userBody("u$it")) }
        assertEquals("3", big.search(context(), "User", SearchParams(count = 1000)).string("itemsPerPage"))
    }
}
