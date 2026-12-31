package id.walt.scim.view

import id.walt.scim.ScimUrns
import id.walt.scim.compat.CompatProfile
import id.walt.scim.document.CompatMode
import id.walt.scim.document.DocumentParser
import id.walt.scim.document.ScimDocument
import id.walt.scim.document.UnknownAttributePolicy
import id.walt.scim.json.getIgnoreCase
import id.walt.scim.patch.PatchApplier
import id.walt.scim.patch.PatchOperation
import id.walt.scim.schema.ScimSchemaRegistry
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Typed read access to a User document (design §3.4). A thin view, not a second model: every value is read from the
 * document, and absent values stay null. Opaque data is not reachable through it.
 */
class ScimUserView(val document: ScimDocument) {
    init {
        require(document.resourceType.schemaUrn.equals(ScimUrns.CORE_USER, ignoreCase = true)) {
            "Not a User document: ${document.resourceType.id}"
        }
    }

    val id: String? get() = document.id
    val externalId: String? get() = document.externalId
    val userName: String? get() = document.string("userName")
    val displayName: String? get() = document.string("displayName")

    /** Absent stays null; the view does not assume `true`. */
    val active: Boolean? get() = (document.json.getIgnoreCase("active") as? JsonPrimitive)?.content?.toBooleanStrictOrNull()

    val givenName: String? get() = nameField("givenName")
    val familyName: String? get() = nameField("familyName")

    val emails: List<String> get() = values("emails")

    /** The email marked `primary`, if any (`emails[primary eq true]`). */
    val primaryEmail: String? get() = primaryValue("emails")

    /** The Enterprise User extension, if present. */
    val enterprise: EnterpriseView? get() = document.extension(ScimUrns.ENTERPRISE_USER)?.let(::EnterpriseView)

    class EnterpriseView internal constructor(private val json: JsonObject) {
        val employeeNumber: String? get() = string("employeeNumber")
        val department: String? get() = string("department")
        val organization: String? get() = string("organization")
        val division: String? get() = string("division")
        val costCenter: String? get() = string("costCenter")

        /** `urn:…:enterprise:2.0:User:manager.value`. */
        val managerId: String? get() = ((json.getIgnoreCase("manager") as? JsonObject)?.getIgnoreCase("value") as? JsonPrimitive)?.content

        private fun string(name: String) = (json.getIgnoreCase(name) as? JsonPrimitive)?.takeIf { it.isString }?.content
    }

    private fun nameField(sub: String) =
        ((document.json.getIgnoreCase("name") as? JsonObject)?.getIgnoreCase(sub) as? JsonPrimitive)?.content

    private fun items(name: String): List<JsonObject> =
        (document.json.getIgnoreCase(name) as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

    private fun values(name: String) = items(name).mapNotNull { (it.getIgnoreCase("value") as? JsonPrimitive)?.content }

    private fun primaryValue(name: String) = items(name)
        .firstOrNull { DocumentParser.isPrimary(it) }
        ?.let { (it.getIgnoreCase("value") as? JsonPrimitive)?.content }
}

/** Typed read access to a Group document. */
class ScimGroupView(val document: ScimDocument) {
    init {
        require(document.resourceType.schemaUrn.equals(ScimUrns.CORE_GROUP, ignoreCase = true)) {
            "Not a Group document: ${document.resourceType.id}"
        }
    }

    val id: String? get() = document.id
    val externalId: String? get() = document.externalId
    val displayName: String? get() = document.string("displayName")

    /** Member ids, if the document carries `members`. A membership-store host may load them separately. */
    val memberIds: List<String>
        get() = (document.json.getIgnoreCase("members") as? JsonArray).orEmpty().mapNotNull { DocumentParser.memberKey(it) }
}

/**
 * Edits a document through the same validation as client input (design §3.4): each change is a PATCH operation
 * applied by the library, so `mutability`, types and `primary` rules hold for host code too.
 *
 * ```kotlin
 * val edited = document.edit(registry) { replace("active", JsonPrimitive(false)) }
 * ```
 */
fun ScimDocument.edit(registry: ScimSchemaRegistry, block: DocumentEditor.() -> Unit): ScimDocument {
    val editor = DocumentEditor().apply(block)
    if (editor.operations.isEmpty()) return this
    val profile = CompatProfile(mode = CompatMode.RFC, unknownAttributes = UnknownAttributePolicy.REJECT)
    val parser = DocumentParser(registry, CompatMode.LENIENT, UnknownAttributePolicy.PRESERVE_OPAQUE)
    val applied = PatchApplier(registry, profile, DocumentParser(registry, CompatMode.RFC, UnknownAttributePolicy.REJECT))
        .apply(resourceType, json, editor.operations, id)
    return ScimDocument.fromStore(registry, resourceType, parser.parse(resourceType, applied).json)
}

/** Collects changes for [edit]. Paths use the PATCH grammar, for example `name.givenName` or `emails[type eq "work"].value`. */
class DocumentEditor internal constructor() {
    internal val operations = ArrayList<PatchOperation>()

    fun set(path: String, value: JsonElement) {
        operations += PatchOperation(PatchOperation.Op.REPLACE, path, value)
    }

    fun set(path: String, value: String) = set(path, JsonPrimitive(value))
    fun set(path: String, value: Boolean) = set(path, JsonPrimitive(value))

    fun replace(path: String, value: JsonElement) = set(path, value)

    fun add(path: String, value: JsonElement) {
        operations += PatchOperation(PatchOperation.Op.ADD, path, value)
    }

    fun remove(path: String) {
        operations += PatchOperation(PatchOperation.Op.REMOVE, path, null)
    }
}
