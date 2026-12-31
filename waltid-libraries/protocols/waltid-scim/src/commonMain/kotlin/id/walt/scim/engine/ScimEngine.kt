package id.walt.scim.engine

import id.walt.scim.ScimUrns
import id.walt.scim.audit.ScimAuditRecord
import id.walt.scim.audit.ScimAuditSink
import id.walt.scim.compat.CompatProfile
import id.walt.scim.context.ScimPermission.Action
import id.walt.scim.context.ScimRequestContext
import id.walt.scim.document.CompatMode
import id.walt.scim.document.DocumentParser
import id.walt.scim.document.DocumentRenderer
import id.walt.scim.document.Projection
import id.walt.scim.document.ScimDocument
import id.walt.scim.document.UnknownAttributePolicy
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.filter.CompareOp
import id.walt.scim.filter.Filter
import id.walt.scim.filter.FilterEvaluator
import id.walt.scim.filter.FilterParser
import id.walt.scim.filter.attributePaths
import id.walt.scim.filter.operators
import id.walt.scim.json.getIgnoreCase
import id.walt.scim.json.withoutIgnoreCase
import id.walt.scim.lifecycle.ScimLifecycleEvent
import id.walt.scim.lifecycle.ScimLifecycleEvent.Kind
import id.walt.scim.lifecycle.ScimLifecycleListener
import id.walt.scim.path.AttributePath
import id.walt.scim.patch.MembershipSplitter
import id.walt.scim.patch.PatchApplier
import id.walt.scim.patch.PatchRequestParser
import id.walt.scim.schema.CommonAttributes
import id.walt.scim.schema.Mutability
import id.walt.scim.schema.ResourceTypeDefinition
import id.walt.scim.schema.Returned
import id.walt.scim.schema.ScimSchemaRegistry
import id.walt.scim.store.ConcurrencyMode
import id.walt.scim.store.MemberRef
import id.walt.scim.store.MembersRead
import id.walt.scim.store.MembershipDelta
import id.walt.scim.store.PendingEvents
import id.walt.scim.store.ScimMembershipStore
import id.walt.scim.store.ScimResourceStore
import id.walt.scim.store.ScimStoreException
import id.walt.scim.store.StoreQuery
import id.walt.scim.store.StoredResource
import id.walt.scim.util.Ids
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.time.Clock

private val log = KotlinLogging.logger {}

/**
 * The SCIM protocol engine, and the seam between HTTP and storage. It owns the protocol work: parsing and validating
 * documents, applying PATCH and PUT, `mutability` and `returned` rules, `meta`, ETags, paging, filtering limits,
 * Group membership, lifecycle events, audit records, discovery and the error body. The host's [ScimResourceStore] only
 * assigns ids and stores documents.
 *
 * Every operation checks the caller's permission first, then verifies that everything the store returns belongs to
 * the caller's provisioning scope (a mismatch fails closed with 500). Only [ScimException] leaves the engine: any
 * other failure becomes a 500 with a generic `detail`, and the cause goes to the log.
 *
 * @param listener post-commit hook (design §10.2). It runs on [eventScope] when given, otherwise inline after the
 *   commit. Either way its failures are logged and never affect the response.
 * @param audit receives one record per mutating request (design §7.7).
 */
class ScimEngine(
    private val registry: ScimSchemaRegistry,
    private val store: ScimResourceStore,
    private val config: ScimEngineConfig = ScimEngineConfig(),
    private val clock: Clock = Clock.System,
    private val listener: ScimLifecycleListener? = null,
    private val eventScope: CoroutineScope? = null,
    private val audit: ScimAuditSink = ScimAuditSink.LOG,
) {
    private val renderer = DocumentRenderer(registry)
    private val mutability = MutabilityRules(registry)
    private val evaluator = FilterEvaluator(registry)
    private val filterParser = FilterParser(registry.schemaUrns, config.filterLimits)

    /** Re-parses documents the engine assembled itself; client input is parsed with the connection's profile. */
    private val canonicalParser =
        DocumentParser(registry, CompatMode.LENIENT, UnknownAttributePolicy.PRESERVE_OPAQUE, config.maxMultiValued)

    /** Only used for stores without conditional writes, which are restricted to a single server instance. */
    private val singleWriterLock: Mutex? =
        if (store.concurrency == ConcurrencyMode.SINGLE_WRITER_ONLY) Mutex() else null

    private val membershipStore: ScimMembershipStore?

    /** The resource types this server exposes: registered, declared by the store, and not narrowed away by config. */
    val exposedResourceTypes: List<ResourceTypeDefinition>

    init {
        check(store.concurrency == ConcurrencyMode.CONDITIONAL || config.singleWriter) {
            "The store has no conditional writes (ConcurrencyMode.SINGLE_WRITER_ONLY). This is only safe with a single " +
                "server instance; set ScimEngineConfig.singleWriter = true to confirm the deployment is single-writer."
        }
        val capabilities = store.capabilities
        membershipStore = if (capabilities.membershipStore) {
            store as? ScimMembershipStore
                ?: error("The store declares membershipStore but does not implement ScimMembershipStore")
        } else {
            null
        }
        val declared = capabilities.resourceTypes
        config.exposedResourceTypes?.let { narrowed ->
            val undeclared = narrowed.filter { name -> declared.none { it.equals(name, ignoreCase = true) } }
            check(undeclared.isEmpty()) { "Configuration exposes resource types the store does not declare: $undeclared" }
        }
        exposedResourceTypes = registry.resourceTypes.filter { type ->
            declared.any { it.equals(type.id, ignoreCase = true) } &&
                (config.exposedResourceTypes?.any { it.equals(type.id, ignoreCase = true) } ?: true)
        }
        check(exposedResourceTypes.isNotEmpty()) { "No resource type is both registered and declared by the store" }
    }

    /** Parsers and appliers for one request, built from the connection's compatibility profile. */
    private inner class Request(val ctx: ScimRequestContext) {
        val profile: CompatProfile = ctx.compat
        val parser = DocumentParser(registry, profile.mode, profile.unknownAttributes, config.maxMultiValued)
        val patcher = PatchApplier(registry, profile, parser, config.maxMultiValued)
        val splitter = MembershipSplitter(patcher, profile, store.capabilities.nestedGroups)
    }

    // ================================================================== resources

    suspend fun create(
        ctx: ScimRequestContext,
        resourceTypeId: String,
        body: JsonObject,
        projection: Projection = Projection.DEFAULT,
    ): ScimResponse {
        val type = resourceType(resourceTypeId)
        authorize(ctx, type, Action.CREATE)
        return audited(ctx, ScimAuditRecord.Operation.CREATE, type, null) { info ->
            val request = Request(ctx)
            val parsed = request.parser.parse(type, body)
            val json = JsonObject(mutability.stripReadOnly(type, parsed.json).filterKeys { it != CommonAttributes.ID })
            mutability.checkRequired(type, json)
            checkMemberTypes(request, type, json)

            val now = clock.now().toString()
            val document = parsed.withJson(withMeta(json, type, created = now, lastModified = now))
            val members = memberIds(document.json)
            val kinds = if (isGroup(type) && members.isNotEmpty()) listOf(Kind.CREATED, Kind.MEMBERSHIP_CHANGED)
            else listOf(Kind.CREATED)
            val events = pending(ctx, type, document, kinds, membersAdded = members)

            val stored = storeCall(type, null) { store.create(ctx, type.id, document, events) }
            checkScope(ctx, stored)
            info.resourceId = stored.id
            info.changed = json.keys.filterNot { it == CommonAttributes.SCHEMAS }.map { AttributePath(null, it) }.toSet()
            dispatch(events.finalize(stored.id, stored.version, stored.revision))
            respond(ctx, type, stored, 201, writeProjection(type, projection), includeLocation = true)
        }
    }

    suspend fun get(
        ctx: ScimRequestContext,
        resourceTypeId: String,
        id: String,
        projection: Projection = Projection.DEFAULT,
    ): ScimResponse = guarded {
        val type = resourceType(resourceTypeId)
        authorize(ctx, type, Action.READ)
        val stored = load(ctx, type, id, projection)
        val ifNoneMatch = ctx.preconditions.ifNoneMatch
        if (ifNoneMatch != null && store.capabilities.etag && etagMatches(ifNoneMatch, stored.version)) {
            ScimResponse(304, null, mapOf("ETag" to etag(stored.version)))
        } else {
            respond(ctx, type, withMembersForRead(ctx, type, stored, projection), 200, projection)
        }
    }

    suspend fun search(ctx: ScimRequestContext, resourceTypeId: String, params: SearchParams): ScimResponse = guarded {
        val type = resourceType(resourceTypeId)
        authorize(ctx, type, Action.READ)

        val filter = params.filter?.takeIf { it.isNotBlank() }?.let { filterParser.parse(it) }
        filter?.let {
            if (!params.viaPost) checkNotSensitive(type, it)
            checkFilterSupported(type, it)
        }
        val projection = projection(params.attributes, params.excludedAttributes)
        val startIndex = (params.startIndex ?: 1).coerceAtLeast(1)
        val count = (params.count ?: config.defaultPageSize).coerceIn(0, config.maxPageSize)
        val sortBy = params.sortBy?.let { parsePath(it, ScimType.INVALID_VALUE) }?.let { normalize(type, it) }
            ?.takeIf { path -> store.capabilities.sortableAttributes.any { it.sameAs(path) } }
        val descending = params.sortOrder?.equals("descending", ignoreCase = true) == true

        val (total, page) = membershipCheck(ctx, type, filter)?.let { fast ->
            val found = fast.group
            val resources = if (found == null || startIndex > 1 || count == 0) emptyList() else listOf(found)
            (if (found == null) 0L else 1L) to resources
        } ?: run {
            val result = storeCall(type, null) {
                store.search(ctx, type.id, StoreQuery(filter, startIndex, count, sortBy, descending, projection))
            }
            result.totalResults to result.resources.take(count)
        }
        val resources = page.map { stored ->
            checkScope(ctx, stored)
            render(ctx, type, withMembersForRead(ctx, type, stored, projection), projection)
        }
        ScimResponse(200, buildJsonObject {
            put("schemas", JsonArray(listOf(JsonPrimitive(ScimUrns.LIST_RESPONSE))))
            put("totalResults", total)
            put("startIndex", startIndex)
            put("itemsPerPage", resources.size)
            put("Resources", JsonArray(resources))
        })
    }

    /** PUT (RFC 7644 §3.5.1). Without `If-Match`, a full replacement is last-writer-wins by definition. */
    suspend fun replace(
        ctx: ScimRequestContext,
        resourceTypeId: String,
        id: String,
        body: JsonObject,
        projection: Projection = Projection.DEFAULT,
    ): ScimResponse {
        val type = resourceType(resourceTypeId)
        authorize(ctx, type, Action.UPDATE)
        return audited(ctx, ScimAuditRecord.Operation.REPLACE, type, id) { info ->
            val request = Request(ctx)
            if (request.profile.interop) throw ScimException.notImplemented("PUT is not available under the interop profile")
            requireIfMatchIfConfigured(ctx)
            val incoming = request.parser.parse(type, body)
            incoming.id?.let { bodyId ->
                if (bodyId != id) throw ScimException.badRequest(ScimType.INVALID_VALUE, "The id in the body does not match the URL")
            }
            checkMemberTypes(request, type, incoming.json)

            val members = membershipStore
            if (isGroup(type) && members != null) {
                val refs = request.splitter.memberRefs(incoming.json.getIgnoreCase(MEMBERS))
                val incomingDoc = incoming.json.withoutIgnoreCase(MEMBERS)
                membershipWrite(request, type, id, projection, info, members,
                    { stored -> mutability.mergeForReplace(type, stored, incomingDoc) },
                    listOf(MembershipSplitter.Step.Delta(MembershipDelta.ReplaceAll(refs))),
                    patch = false,
                )
            } else {
                write(request, type, id, projection, info, patch = false) { stored ->
                    mutability.mergeForReplace(type, stored.document.json, incoming.json)
                }
            }
        }
    }

    /**
     * PATCH (RFC 7644 §3.5.2). Operations apply in order on a copy; nothing is written unless all succeed. A Group
     * PATCH answers 204 under a profile that asks for it (Entra), unless the request names `attributes`.
     */
    suspend fun patch(
        ctx: ScimRequestContext,
        resourceTypeId: String,
        id: String,
        body: JsonObject,
        projection: Projection = Projection.DEFAULT,
    ): ScimResponse {
        val type = resourceType(resourceTypeId)
        authorize(ctx, type, Action.UPDATE)
        return audited(ctx, ScimAuditRecord.Operation.PATCH, type, id) { info ->
            val request = Request(ctx)
            requireIfMatchIfConfigured(ctx)
            val operations = PatchRequestParser.parse(body, request.profile, config.maxOperations)
            val members = membershipStore
            if (isGroup(type) && members != null) {
                val split = request.splitter.split(type, operations)
                membershipWrite(request, type, id, projection, info, members,
                    { stored ->
                        if (split.groupOperations.isEmpty()) stored
                        else request.patcher.apply(type, stored, split.groupOperations, id)
                    },
                    split.steps,
                    patch = true,
                )
            } else {
                write(request, type, id, projection, info, patch = true) { stored ->
                    request.patcher.apply(type, stored.document.json, operations, id)
                }
            }
        }
    }

    suspend fun delete(ctx: ScimRequestContext, resourceTypeId: String, id: String): ScimResponse {
        val type = resourceType(resourceTypeId)
        authorize(ctx, type, Action.DELETE)
        return audited(ctx, ScimAuditRecord.Operation.DELETE, type, id) {
            requireIfMatchIfConfigured(ctx)
            withWriteLock {
                val stored = load(ctx, type, id, EXCLUDE_MEMBERS)
                val ifMatch = ctx.preconditions.ifMatch
                val expected = if (ifMatch != null) {
                    if (!etagMatches(ifMatch, stored.version)) throw ScimException.preconditionFailed("The resource has changed")
                    stored.version
                } else {
                    null
                }
                val events = pending(ctx, type, stored.document, listOf(Kind.DELETED))
                val result = try {
                    storeCall(type, id) { store.delete(ctx, type.id, id, expected, events) }
                } catch (e: ScimStoreException.VersionConflict) {
                    throw ScimException.preconditionFailed("The resource has changed")
                }
                dispatch(events.finalize(id, stored.version, result.revision))
                dispatch(result.affectedGroups.mapNotNull { events.forAffectedGroup(it.groupId, it.version, it.revision, id) })
                ScimResponse(204, null)
            }
        }
    }

    // ================================================================== discovery

    /** `/ServiceProviderConfig`, rendered from the store's capabilities and this configuration (design §7.2). */
    fun serviceProviderConfig(ctx: ScimRequestContext): ScimResponse {
        val capabilities = store.capabilities
        val body = buildJsonObject {
            put("schemas", JsonArray(listOf(JsonPrimitive(ScimUrns.SERVICE_PROVIDER_CONFIG))))
            config.documentationUri?.let { put("documentationUri", it) }
            put("patch", supported(true))
            put("bulk", buildJsonObject {
                put("supported", false)
                put("maxOperations", 0)
                put("maxPayloadSize", 0)
            })
            put("filter", buildJsonObject {
                put("supported", true)
                put("maxResults", config.maxPageSize)
            })
            put("changePassword", supported(capabilities.changePassword))
            put("sort", supported(capabilities.sortableAttributes.isNotEmpty()))
            put("etag", supported(capabilities.etag))
            put("authenticationSchemes", JsonArray(config.authenticationSchemes))
            put("meta", buildJsonObject {
                put("resourceType", "ServiceProviderConfig")
                put("location", "${ctx.baseUri}/ServiceProviderConfig")
            })
        }
        return ScimResponse(200, body)
    }

    /** `/ResourceTypes`. Discovery ignores paging and refuses filters with 403 (RFC 7644 §4). */
    fun resourceTypes(ctx: ScimRequestContext, filter: String? = null): ScimResponse {
        refuseDiscoveryFilter(filter)
        return listResponse(exposedResourceTypes.map { it.toJson("${ctx.baseUri}/ResourceTypes/${it.id}") })
    }

    fun resourceTypeById(ctx: ScimRequestContext, id: String): ScimResponse {
        val type = exposedResourceTypes.firstOrNull { it.id.equals(id, ignoreCase = true) }
            ?: throw ScimException.notFound("Resource type $id not found")
        return ScimResponse(200, type.toJson("${ctx.baseUri}/ResourceTypes/${type.id}"))
    }

    /** `/Schemas`: every schema referenced from `/ResourceTypes`, and nothing else. */
    fun schemas(ctx: ScimRequestContext, filter: String? = null): ScimResponse {
        refuseDiscoveryFilter(filter)
        return listResponse(exposedSchemas().map { it.toJson("${ctx.baseUri}/Schemas/${it.id}") })
    }

    fun schemaById(ctx: ScimRequestContext, urn: String): ScimResponse {
        val schema = exposedSchemas().firstOrNull { it.id.equals(urn, ignoreCase = true) }
            ?: throw ScimException.notFound("Schema $urn not found")
        return ScimResponse(200, schema.toJson("${ctx.baseUri}/Schemas/${schema.id}"))
    }

    /** Parses the `attributes` and `excludedAttributes` parameters; 400 `invalidValue` if they are malformed. */
    fun parseProjection(attributes: String?, excludedAttributes: String?): Projection = projection(attributes, excludedAttributes)

    /** True if this server exposes [resourceTypeId]; the HTTP layer registers routes only for these. */
    fun exposes(resourceTypeId: String): Boolean = exposedResourceTypes.any { it.id.equals(resourceTypeId, true) }

    // ================================================================== writes

    private class AuditInfo(var resourceId: String?, var changed: Set<AttributePath> = emptySet())

    /**
     * Load, change and conditionally write, retrying on a storage conflict when the client sent no `If-Match`
     * (Entra and Okta generally don't, and Entra sends requests in parallel). A client that did send `If-Match`
     * gets 412 instead. Repeated conflicts end in 503 with `Retry-After`.
     */
    private suspend fun write(
        request: Request,
        type: ResourceTypeDefinition,
        id: String,
        projection: Projection,
        info: AuditInfo,
        patch: Boolean,
        change: (StoredResource) -> JsonObject,
    ): ScimResponse = withWriteLock {
        val ctx = request.ctx
        val ifMatch = ctx.preconditions.ifMatch
        var backoff = config.retryBackoffMillis
        for (attempt in 1..config.maxWriteAttempts) {
            val stored = load(ctx, type, id)
            if (ifMatch != null && !etagMatches(ifMatch, stored.version)) {
                throw ScimException.preconditionFailed("The resource has changed")
            }
            val changed = change(stored)
            val candidateJson = canonical(type, changed, id)
            checkMemberTypes(request, type, candidateJson)

            if (withoutMeta(candidateJson) == withoutMeta(stored.document.json)) {
                // An effective no-op: nothing is written, the version stays, and no event is raised.
                return@withWriteLock writeResponse(request, type, stored, projection, patch)
            }

            val created = (stored.document.json[CommonAttributes.META] as? JsonObject)
                ?.getIgnoreCase("created")?.let { (it as? JsonPrimitive)?.content }
            val document = ScimDocument.fromStore(
                registry, type, withMeta(candidateJson, type, created = created, lastModified = clock.now().toString()),
            )
            val events = diffEvents(ctx, type, stored.document, document)
            info.changed = events.changedAttributes

            try {
                val written = storeCall(type, id) { store.replace(ctx, type.id, id, document, stored.version, events) }
                checkScope(ctx, written)
                dispatch(events.finalize(id, written.version, written.revision))
                return@withWriteLock writeResponse(request, type, written, projection, patch)
            } catch (e: ScimStoreException.VersionConflict) {
                if (ifMatch != null) throw ScimException.preconditionFailed("The resource has changed")
                log.debug { "Write conflict on ${type.id} $id (request ${ctx.requestId}), attempt $attempt" }
                if (attempt < config.maxWriteAttempts) {
                    delay(Random.nextLong(backoff / 2, backoff + 1))
                    backoff *= 2
                }
            }
        }
        throw ScimException.unavailable("The resource is being modified concurrently; retry", config.retryAfterSeconds)
    }

    /**
     * The membership-delta path for Groups (design §4.4): non-member changes apply to the group document loaded
     * without members, member changes go to the store as ordered deltas, and the store commits both together.
     */
    private suspend fun membershipWrite(
        request: Request,
        type: ResourceTypeDefinition,
        id: String,
        projection: Projection,
        info: AuditInfo,
        members: ScimMembershipStore,
        groupChange: (JsonObject) -> JsonObject,
        steps: List<MembershipSplitter.Step>,
        patch: Boolean,
    ): ScimResponse = withWriteLock {
        val ctx = request.ctx
        val ifMatch = ctx.preconditions.ifMatch
        var backoff = config.retryBackoffMillis
        for (attempt in 1..config.maxWriteAttempts) {
            val stored = load(ctx, type, id, EXCLUDE_MEMBERS)
            if (ifMatch != null && !etagMatches(ifMatch, stored.version)) {
                throw ScimException.preconditionFailed("The resource has changed")
            }
            val base = stored.document.json.withoutIgnoreCase(MEMBERS)
            val candidateJson = canonical(type, groupChange(base), id).withoutIgnoreCase(MEMBERS)
            val docChanged = withoutMeta(candidateJson) != withoutMeta(base)
            val (deltas, readSnapshot) = resolveSteps(ctx, id, steps, members)

            val created = (stored.document.json[CommonAttributes.META] as? JsonObject)
                ?.getIgnoreCase("created")?.let { (it as? JsonPrimitive)?.content }
            val document = ScimDocument.fromStore(
                registry, type, withMeta(candidateJson, type, created = created, lastModified = clock.now().toString()),
            )
            val docEvents = diffEvents(ctx, type, ScimDocument.fromStore(registry, type, base), document)
            val kinds = docEvents.kinds + Kind.MEMBERSHIP_CHANGED
            val events = pending(ctx, type, document, kinds, docEvents.changedAttributes)
            info.changed = docEvents.changedAttributes + AttributePath(null, MEMBERS)

            // Adds and removes of different members commute; anything else is written against the version read.
            val ordered = docChanged || readSnapshot || deltas.any { it is MembershipDelta.ReplaceAll }
            val expected = if (ifMatch != null || ordered) stored.version else null
            try {
                val result = storeCall(type, id) { members.patchGroup(ctx, id, document, deltas, expected, events) }
                checkScope(ctx, result.stored)
                if (docChanged || result.added.isNotEmpty() || result.removed.isNotEmpty()) {
                    dispatch(events.finalize(id, result.stored.version, result.stored.revision, result.added, result.removed))
                }
                return@withWriteLock writeResponse(request, type, result.stored, projection, patch)
            } catch (e: ScimStoreException.VersionConflict) {
                if (ifMatch != null) throw ScimException.preconditionFailed("The resource has changed")
                log.debug { "Membership conflict on Group $id (request ${ctx.requestId}), attempt $attempt" }
                if (attempt < config.maxWriteAttempts) {
                    delay(Random.nextLong(backoff / 2, backoff + 1))
                    backoff *= 2
                }
            }
        }
        throw ScimException.unavailable("The group is being modified concurrently; retry", config.retryAfterSeconds)
    }

    /**
     * Turns splitter steps into store deltas. A member filter other than `value eq` needs the member list, which is
     * read once and simulated through the earlier steps so the filter sees the state it would see in order.
     */
    private suspend fun resolveSteps(
        ctx: ScimRequestContext,
        groupId: String,
        steps: List<MembershipSplitter.Step>,
        members: ScimMembershipStore,
    ): Pair<List<MembershipDelta>, Boolean> {
        if (steps.none { it is MembershipSplitter.Step.RemoveMatching }) {
            return steps.map { (it as MembershipSplitter.Step.Delta).delta } to false
        }
        val groupType = resourceType(GROUP)
        val membersDefinition = registry.coreSchema(groupType).attribute(MEMBERS)!!
        var current: List<MemberRef> = when (val read = members.readMembers(ctx, groupId, config.maxInlineMembers)) {
            is MembersRead.Complete -> read.members
            is MembersRead.TooMany -> throw ScimException.tooMany(
                "The group has ${read.count} members; filter member removals by value instead",
            )
        }
        val deltas = steps.map { step ->
            val delta = when (step) {
                is MembershipSplitter.Step.Delta -> step.delta
                is MembershipSplitter.Step.RemoveMatching -> MembershipDelta.Remove(
                    current.filter { ref -> evaluator.matchesValue(groupType, membersDefinition, memberJson(ref), step.filter) }
                        .map { it.value },
                )
            }
            current = when (delta) {
                is MembershipDelta.Add -> current + delta.members.filter { ref -> current.none { it.value == ref.value } }
                is MembershipDelta.Remove -> current.filter { it.value !in delta.ids }
                is MembershipDelta.ReplaceAll -> delta.members
            }
            delta
        }
        return deltas to true
    }

    private fun writeResponse(
        request: Request,
        type: ResourceTypeDefinition,
        stored: StoredResource,
        projection: Projection,
        patch: Boolean,
    ): ScimResponse {
        if (patch && isGroup(type) && request.profile.groupPatchNoContent && projection.attributes.isEmpty()) {
            val headers = if (store.capabilities.etag) mapOf("ETag" to etag(stored.version)) else emptyMap()
            return ScimResponse(204, null, headers)
        }
        return respond(request.ctx, type, stored, 200, writeProjection(type, projection))
    }

    /** Re-parses a document the engine assembled, puts the id back and checks required attributes. */
    private fun canonical(type: ResourceTypeDefinition, json: JsonObject, id: String): JsonObject {
        val candidate = canonicalParser.parse(type, JsonObject(json.filterKeys { it != CommonAttributes.META }))
        val withId = JsonObject(LinkedHashMap(candidate.json).apply { put(CommonAttributes.ID, JsonPrimitive(id)) })
        mutability.checkRequired(type, withId)
        return withId
    }

    private suspend fun <T> withWriteLock(block: suspend () -> T): T {
        val lock = singleWriterLock ?: return block()
        return lock.withLock { block() }
    }

    private fun requireIfMatchIfConfigured(ctx: ScimRequestContext) {
        if (ctx.compat.requireIfMatch && ctx.preconditions.ifMatch == null) {
            throw ScimException.preconditionRequired("This connection requires If-Match on writes")
        }
    }

    // ================================================================== reads and members

    private suspend fun load(
        ctx: ScimRequestContext,
        type: ResourceTypeDefinition,
        id: String,
        projection: Projection = Projection.DEFAULT,
    ): StoredResource {
        val stored = storeCall(type, id) { store.get(ctx, type.id, id, projection) } ?: throw notFound(type, id)
        checkScope(ctx, stored)
        return stored
    }

    /**
     * Fills in a Group's members for a response that includes them (design §4.7): from one consistent snapshot of
     * the membership store, or inline from the document. Never a partial list: above [ScimEngineConfig.maxInlineMembers]
     * the answer is 400 `tooMany`.
     */
    private suspend fun withMembersForRead(
        ctx: ScimRequestContext,
        type: ResourceTypeDefinition,
        stored: StoredResource,
        projection: Projection,
    ): StoredResource {
        if (!isGroup(type) || !includesMembers(projection)) return stored
        val members = membershipStore ?: return stored.also { checkInlineMembers(it) }

        var group = stored
        repeat(2) {
            when (val read = storeCall(type, group.id) { members.readMembers(ctx, group.id, config.maxInlineMembers) }) {
                is MembersRead.TooMany -> throw ScimException.tooMany(
                    "Group ${group.id} has ${read.count} members; request it with excludedAttributes=members",
                )
                is MembersRead.Complete -> if (read.version == group.version) {
                    val json = group.document.json.withoutIgnoreCase(MEMBERS).let { doc ->
                        if (read.members.isEmpty()) doc
                        else JsonObject(LinkedHashMap(doc).apply { put(MEMBERS, JsonArray(read.members.map(::memberJson))) })
                    }
                    return group.copy(document = ScimDocument.fromStore(registry, type, json))
                } else {
                    // The group changed between the two reads; take a fresh pair once.
                    group = load(ctx, type, group.id, EXCLUDE_MEMBERS)
                }
            }
        }
        throw ScimException.unavailable("Group ${stored.id} is changing; retry", config.retryAfterSeconds)
    }

    private fun checkInlineMembers(stored: StoredResource) {
        val size = (stored.document.json.getIgnoreCase(MEMBERS) as? JsonArray)?.size ?: 0
        if (size > config.maxInlineMembers) {
            throw ScimException.tooMany("Group ${stored.id} has $size members; request it with excludedAttributes=members")
        }
    }

    /** The result of the membership-check fast path: the group if it matches, null if it does not. */
    private class FastPath(val group: StoredResource?)

    /**
     * `id eq "g" and members[value eq "u"]` answered with [ScimMembershipStore.isMember] instead of a member list
     * (design §4.7). Returns null when the filter has another shape.
     */
    private suspend fun membershipCheck(
        ctx: ScimRequestContext,
        type: ResourceTypeDefinition,
        filter: Filter?,
    ): FastPath? {
        val members = membershipStore ?: return null
        if (!isGroup(type) || filter !is Filter.And) return null
        fun idOf(f: Filter) = (f as? Filter.Compare)?.takeIf {
            it.op == CompareOp.EQ && it.path.schemaUrn == null && it.path.subAttribute == null &&
                it.path.name.equals(CommonAttributes.ID, true) && it.value.isString
        }?.value?.content
        fun memberOf(f: Filter) = (f as? Filter.ValuePath)?.takeIf { it.attribute.name.equals(MEMBERS, true) }
            ?.let { (it.filter as? Filter.Compare) }
            ?.takeIf { it.op == CompareOp.EQ && it.path.name.equals("value", true) && it.value.isString }
            ?.value?.content
        val groupId = idOf(filter.left) ?: idOf(filter.right) ?: return null
        val memberId = memberOf(filter.right) ?: memberOf(filter.left) ?: return null

        val group = storeCall(type, groupId) { store.get(ctx, type.id, groupId, EXCLUDE_MEMBERS) }
            ?: return FastPath(null)
        checkScope(ctx, group)
        val isMember = storeCall(type, groupId) { members.isMember(ctx, groupId, memberId) }
        return FastPath(if (isMember) group else null)
    }

    // ================================================================== events

    private fun pending(
        ctx: ScimRequestContext,
        type: ResourceTypeDefinition,
        document: ScimDocument,
        kinds: List<Kind>,
        changed: Set<AttributePath> = emptySet(),
        membersAdded: Set<String> = emptySet(),
        membersRemoved: Set<String> = emptySet(),
    ): PendingEvents = PendingEvents.of(
        PendingEvents.EventContext(
            tenantId = ctx.tenantId,
            connectionId = ctx.connectionId,
            requestId = ctx.requestId,
            resourceType = type.id,
            externalId = document.externalId,
            occurredAt = clock.now(),
            newEventId = { Ids.randomUuid() },
        ),
        kinds, changed, membersAdded, membersRemoved,
    )

    /** Events derived from the before/after diff of a write (design §10.1). */
    private fun diffEvents(
        ctx: ScimRequestContext,
        type: ResourceTypeDefinition,
        before: ScimDocument,
        after: ScimDocument,
    ): PendingEvents {
        val kinds = ArrayList<Kind>()
        if (!isGroup(type)) {
            if (before.active && !after.active) kinds += Kind.DEACTIVATED
            if (!before.active && after.active) kinds += Kind.ACTIVATED
        }
        val beforeMembers = memberIds(before.json)
        val afterMembers = memberIds(after.json)
        val added = afterMembers - beforeMembers
        val removed = beforeMembers - afterMembers
        if (added.isNotEmpty() || removed.isNotEmpty()) kinds += Kind.MEMBERSHIP_CHANGED

        val keys = (before.json.keys + after.json.keys) - CommonAttributes.META - CommonAttributes.SCHEMAS
        val changedPaths = keys.filter { before.json[it] != after.json[it] }.flatMap { key ->
            val beforeValue = before.json[key]
            val afterValue = after.json[key]
            val isExtension = type.extensions.any { it.schemaUrn.equals(key, ignoreCase = true) }
            if (isExtension && (beforeValue is JsonObject || afterValue is JsonObject)) {
                val a = beforeValue as? JsonObject ?: JsonObject(emptyMap())
                val b = afterValue as? JsonObject ?: JsonObject(emptyMap())
                (a.keys + b.keys).filter { a[it] != b[it] }.map { AttributePath(key, it) }
            } else {
                listOf(AttributePath(null, key))
            }
        }.toSet()
        val other = changedPaths.filterNot {
            it.schemaUrn == null && (it.name.equals("active", true) || (isGroup(type) && it.name.equals(MEMBERS, true)))
        }
        if (other.isNotEmpty()) kinds += Kind.UPDATED
        return pending(ctx, type, after, kinds, changedPaths, added, removed)
    }

    private suspend fun dispatch(events: List<ScimLifecycleEvent>) {
        val target = listener ?: return
        for (event in events) {
            val deliver: suspend () -> Unit = {
                try {
                    target.onCommitted(event)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    log.warn(e) { "Lifecycle listener failed for event ${event.eventId} (${event.kind}); the write stays committed" }
                }
            }
            val scope = eventScope
            if (scope != null) scope.launch { deliver() } else deliver()
        }
    }

    // ================================================================== guards

    /** Runs a mutating operation and emits its audit record, whatever the outcome. */
    private suspend fun audited(
        ctx: ScimRequestContext,
        operation: ScimAuditRecord.Operation,
        type: ResourceTypeDefinition,
        id: String?,
        block: suspend (AuditInfo) -> ScimResponse,
    ): ScimResponse {
        val info = AuditInfo(id)
        var status = 500
        try {
            val response = guarded { block(info) }
            status = response.status
            return response
        } catch (e: ScimException) {
            status = e.status
            throw e
        } finally {
            try {
                audit.record(
                    ScimAuditRecord(
                        requestId = ctx.requestId,
                        tenantId = ctx.tenantId,
                        connectionId = ctx.connectionId,
                        principal = ctx.principal.subject,
                        credentialId = ctx.principal.credentialId,
                        operation = operation,
                        resourceType = type.id,
                        resourceId = info.resourceId,
                        status = status,
                        changedAttributes = if (status in 200..299) info.changed else emptySet(),
                    ),
                )
            } catch (e: Exception) {
                log.warn(e) { "Audit sink failed for request ${ctx.requestId}" }
            }
        }
    }

    /** Only [ScimException] leaves the engine. Anything else is logged and becomes a generic 500. */
    private suspend fun <T> guarded(block: suspend () -> T): T = try {
        block()
    } catch (e: ScimException) {
        throw e
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error(e) { "Unexpected error in the SCIM engine" }
        throw ScimException.internal("Internal error", e)
    }

    /** Maps the store's expected failures to SCIM errors. */
    private suspend fun <T> storeCall(type: ResourceTypeDefinition, id: String?, block: suspend () -> T): T = try {
        block()
    } catch (e: ScimStoreException.NotFound) {
        throw notFound(type, id ?: "")
    } catch (e: ScimStoreException.Uniqueness) {
        throw ScimException.uniqueness("${e.attribute} is already in use")
    } catch (e: ScimStoreException.InvalidReference) {
        throw ScimException.badRequest(ScimType.INVALID_VALUE, "Unknown member reference(s): ${e.ids.joinToString()}")
    } catch (e: ScimStoreException.TooMany) {
        throw ScimException.tooMany(e.message ?: "Too many results")
    }

    /** Defence in depth: a store bug must never leak another scope's resource into a response. */
    private fun checkScope(ctx: ScimRequestContext, stored: StoredResource) {
        if (stored.scope != ctx.scope) {
            log.error {
                "Store returned a resource from another provisioning scope (request ${ctx.requestId}); failing closed"
            }
            throw ScimException.internal("Internal error")
        }
    }

    private fun resourceType(id: String): ResourceTypeDefinition =
        exposedResourceTypes.firstOrNull { it.id.equals(id, ignoreCase = true) }
            ?: throw ScimException.notFound("Resource type $id not found")

    private fun authorize(ctx: ScimRequestContext, type: ResourceTypeDefinition, action: Action) {
        if (!ctx.can(type.id, action)) {
            throw ScimException.forbidden("Not permitted to ${action.name.lowercase()} ${type.id} resources")
        }
    }

    private fun notFound(type: ResourceTypeDefinition, id: String) =
        ScimException.notFound("${type.id} $id not found")

    /** Members of `type: Group` need [id.walt.scim.store.StoreCapabilities.nestedGroups] (design §4.6). */
    private fun checkMemberTypes(request: Request, type: ResourceTypeDefinition, json: JsonObject) {
        if (!isGroup(type)) return
        (json.getIgnoreCase(MEMBERS) as? JsonArray)?.forEach { member ->
            val memberType = ((member as? JsonObject)?.getIgnoreCase("type") as? JsonPrimitive)?.content
            request.splitter.checkMemberType(memberType)
        }
    }

    /** RFC 7644 §7.5.2: a GET filter on a `returned: never` attribute puts sensitive data in the URI. */
    private fun checkNotSensitive(type: ResourceTypeDefinition, filter: Filter) {
        val sensitive = filter.attributePaths().mapNotNull { registry.resolve(type, it.parent)?.attribute }
            .filter { it.returned == Returned.NEVER || it.mutability == Mutability.WRITE_ONLY }
        if (sensitive.isNotEmpty()) {
            throw ScimException.sensitive("Use POST /.search to filter on ${sensitive.joinToString { it.name }}")
        }
    }

    private fun checkFilterSupported(type: ResourceTypeDefinition, filter: Filter) {
        val capabilities = store.capabilities
        val unsupportedOps = filter.operators() - capabilities.filterOperators
        if (unsupportedOps.isNotEmpty()) {
            throw ScimException.badRequest(
                ScimType.INVALID_FILTER,
                "Filter operators not supported by this server: ${unsupportedOps.joinToString { it.name.lowercase() }}",
            )
        }
        val filterable = capabilities.filterableAttributes ?: return
        val unsupported = filter.attributePaths().map { normalize(type, it) }
            .filter { path -> filterable.none { it.sameAs(path) } && filterable.none { it.sameAs(path.parent) } }
        if (unsupported.isNotEmpty()) {
            throw ScimException.badRequest(
                ScimType.INVALID_FILTER,
                "Filtering on these attributes is not supported by this server: ${unsupported.joinToString()}",
            )
        }
    }

    private fun refuseDiscoveryFilter(filter: String?) {
        if (!filter.isNullOrBlank()) throw ScimException.forbidden("Discovery endpoints do not support filtering")
    }

    // ================================================================== rendering

    private fun respond(
        ctx: ScimRequestContext,
        type: ResourceTypeDefinition,
        stored: StoredResource,
        status: Int,
        projection: Projection,
        includeLocation: Boolean = false,
    ): ScimResponse {
        val headers = LinkedHashMap<String, String>()
        if (store.capabilities.etag) headers["ETag"] = etag(stored.version)
        val location = location(ctx, type, stored.id)
        if (includeLocation) headers["Location"] = location else headers["Content-Location"] = location
        return ScimResponse(status, render(ctx, type, stored, projection), headers)
    }

    private fun render(
        ctx: ScimRequestContext,
        type: ResourceTypeDefinition,
        stored: StoredResource,
        projection: Projection,
    ): JsonObject {
        val storedMeta = stored.document.json[CommonAttributes.META] as? JsonObject ?: JsonObject(emptyMap())
        val meta = buildJsonObject {
            put("resourceType", type.id)
            storedMeta.getIgnoreCase("created")?.let { put("created", it) }
            storedMeta.getIgnoreCase("lastModified")?.let { put("lastModified", it) }
            put("location", location(ctx, type, stored.id))
            if (store.capabilities.etag) put("version", etag(stored.version))
        }
        val document = stored.document.withJson(
            JsonObject(LinkedHashMap(stored.document.json).apply { put(CommonAttributes.ID, JsonPrimitive(stored.id)) }),
        )
        return renderer.render(document, meta, projection)
    }

    /** Write responses from a membership store leave out `members` unless the client asked for them (design §4.2). */
    private fun writeProjection(type: ResourceTypeDefinition, projection: Projection): Projection =
        if (isGroup(type) && membershipStore != null && projection.attributes.none { it.name.equals(MEMBERS, true) }) {
            projection.copy(excludedAttributes = projection.excludedAttributes + MEMBERS_PATH)
        } else {
            projection
        }

    private fun includesMembers(projection: Projection): Boolean =
        if (projection.attributes.isNotEmpty()) projection.attributes.any { it.parent.sameAs(MEMBERS_PATH) }
        else projection.excludedAttributes.none { it.sameAs(MEMBERS_PATH) }

    private fun location(ctx: ScimRequestContext, type: ResourceTypeDefinition, id: String) =
        "${ctx.baseUri}${type.endpoint}/$id"

    private fun withMeta(json: JsonObject, type: ResourceTypeDefinition, created: String?, lastModified: String): JsonObject =
        JsonObject(LinkedHashMap(json).apply {
            put(CommonAttributes.META, buildJsonObject {
                put("resourceType", type.id)
                created?.let { put("created", it) }
                put("lastModified", lastModified)
            })
        })

    private fun withoutMeta(json: JsonObject) = JsonObject(json.filterKeys { it != CommonAttributes.META })

    /** Paths into the core schema are compared without their URN. */
    private fun normalize(type: ResourceTypeDefinition, path: AttributePath): AttributePath =
        if (path.schemaUrn != null && path.schemaUrn.equals(type.schemaUrn, ignoreCase = true)) path.copy(schemaUrn = null)
        else path

    private fun parsePath(raw: String, errorType: ScimType): AttributePath = try {
        AttributePath.parse(raw, registry.schemaUrns)
    } catch (e: IllegalArgumentException) {
        throw ScimException.badRequest(errorType, "Invalid attribute path: $raw")
    }

    private fun projection(attributes: String?, excluded: String?): Projection = try {
        Projection.parse(attributes, excluded, registry.schemaUrns)
    } catch (e: IllegalArgumentException) {
        throw ScimException.badRequest(ScimType.INVALID_VALUE, "Invalid attributes or excludedAttributes: ${e.message}")
    }

    private fun exposedSchemas() = exposedResourceTypes
        .flatMap { it.allSchemaUrns }
        .distinctBy { it.lowercase() }
        .mapNotNull { registry.schema(it) }

    private fun listResponse(resources: List<JsonElement>) = ScimResponse(200, buildJsonObject {
        put("schemas", JsonArray(listOf(JsonPrimitive(ScimUrns.LIST_RESPONSE))))
        put("totalResults", resources.size)
        put("startIndex", 1)
        put("itemsPerPage", resources.size)
        put("Resources", JsonArray(resources))
    })

    private fun supported(value: Boolean) = buildJsonObject { put("supported", value) }

    private fun isGroup(type: ResourceTypeDefinition) = type.id.equals(GROUP, ignoreCase = true)

    private fun memberIds(json: JsonObject): Set<String> =
        (json.getIgnoreCase(MEMBERS) as? JsonArray).orEmpty().mapNotNull { DocumentParser.memberKey(it) }.toSet()

    private fun memberJson(ref: MemberRef): JsonObject = buildJsonObject {
        put("value", ref.value)
        ref.type?.let { put("type", it) }
        ref.display?.let { put("display", it) }
    }

    companion object {
        private const val GROUP = "Group"
        private const val MEMBERS = "members"
        private val MEMBERS_PATH = AttributePath(null, MEMBERS)
        private val EXCLUDE_MEMBERS = Projection(excludedAttributes = listOf(MEMBERS_PATH))

        /** Weak ETags are a documented SCIM exception to RFC 9110 (design §4.5). */
        fun etag(version: String): String = "W/\"$version\""

        /**
         * Compares a client's `If-Match` / `If-None-Match` header with the current version. The comparison is weak:
         * `W/` prefixes are ignored, as SCIM's own examples send `If-Match: W/"…"` (RFC 7644 §3.14).
         */
        fun etagMatches(header: String, version: String): Boolean =
            header.split(',').map { it.trim() }.any { tag ->
                tag == "*" || tag.removePrefix("W/").removePrefix("w/").trim('"') == version
            }
    }
}
