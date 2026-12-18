package id.walt.scim

import id.walt.scim.audit.ScimAuditRecord
import id.walt.scim.audit.ScimAuditSink
import id.walt.scim.compat.CompatProfile
import id.walt.scim.context.Preconditions
import id.walt.scim.context.ProvisioningScope
import id.walt.scim.context.ScimPermission
import id.walt.scim.context.ScimPrincipal
import id.walt.scim.context.ScimRequestContext
import id.walt.scim.engine.ScimEngine
import id.walt.scim.engine.ScimEngineConfig
import id.walt.scim.engine.ScimResponse
import id.walt.scim.lifecycle.ScimLifecycleEvent
import id.walt.scim.lifecycle.ScimLifecycleListener
import id.walt.scim.schema.ScimSchemaRegistry
import id.walt.scim.store.ScimResourceStore
import id.walt.scim.store.memory.InMemoryScimStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal val registry = ScimSchemaRegistry.default()

internal fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

internal fun context(
    tenant: String = "tenant-a",
    connection: String = "entra-prod",
    permissions: Set<ScimPermission> = ScimPermission.all("User", "Group"),
    ifMatch: String? = null,
    ifNoneMatch: String? = null,
    compat: CompatProfile = CompatProfile.LENIENT,
    scope: ProvisioningScope = ProvisioningScope.perConnection(tenant, connection),
) = ScimRequestContext(
    tenantId = tenant,
    connectionId = connection,
    scope = scope,
    principal = ScimPrincipal("client-$connection"),
    permissions = permissions,
    requestId = "req-1",
    baseUri = "https://scim.example.com/$tenant/$connection/scim/v2",
    preconditions = Preconditions(ifMatch, ifNoneMatch),
    compat = compat,
)

/** Collects lifecycle events and audit records for assertions. */
internal class Recorder : ScimLifecycleListener, ScimAuditSink {
    val events = ArrayList<ScimLifecycleEvent>()
    val audit = ArrayList<ScimAuditRecord>()
    override suspend fun onCommitted(event: ScimLifecycleEvent) {
        events += event
    }

    override fun record(record: ScimAuditRecord) {
        audit += record
    }

    fun kinds() = events.map { it.kind }
}

internal fun newEngine(
    store: ScimResourceStore = InMemoryScimStore(registry),
    config: ScimEngineConfig = ScimEngineConfig(),
    recorder: Recorder? = null,
) = ScimEngine(registry, store, config, listener = recorder, audit = recorder ?: ScimAuditSink.NONE)

internal val ScimResponse.id: String get() = (body!!["id"] as JsonPrimitive).content

internal fun ScimResponse.string(key: String): String? = (body?.get(key) as? JsonPrimitive)?.content

internal fun ScimResponse.array(key: String): JsonArray? = body?.get(key) as? JsonArray

internal fun ScimResponse.obj(key: String): JsonObject? = body?.get(key) as? JsonObject

internal fun userBody(userName: String, extra: String = "") =
    json("""{"schemas":["${ScimUrns.CORE_USER}"],"userName":"$userName"${if (extra.isEmpty()) "" else ",$extra"}}""")

internal fun groupBody(displayName: String, vararg memberIds: String) = json(
    """{"schemas":["${ScimUrns.CORE_GROUP}"],"displayName":"$displayName","members":[${
        memberIds.joinToString(",") { """{"value":"$it"}""" }
    }]}""",
)

internal fun patchBody(vararg operations: String) =
    json("""{"schemas":["${ScimUrns.PATCH_OP}"],"Operations":[${operations.joinToString(",")}]}""")

/** The `value` of every element of a multi-valued attribute. */
internal fun ScimResponse.values(key: String): List<String> =
    array(key).orEmpty().mapNotNull { ((it as? JsonObject)?.get("value") as? JsonPrimitive)?.content }
