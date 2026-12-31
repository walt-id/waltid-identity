package id.walt.scim.patch

import id.walt.scim.ScimUrns
import id.walt.scim.compat.CompatProfile
import id.walt.scim.errors.ScimException
import id.walt.scim.errors.ScimType
import id.walt.scim.json.getIgnoreCase
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One operation of a PatchOp request (RFC 7644 §3.5.2). */
data class PatchOperation(val op: Op, val path: String?, val value: JsonElement?) {
    enum class Op(val value: String) { ADD("add"), REMOVE("remove"), REPLACE("replace") }
}

/** Parses the PatchOp message body. */
object PatchRequestParser {

    /** Operations allowed in one PATCH (design §7.7). */
    const val DEFAULT_MAX_OPERATIONS = 1000

    /**
     * Operation names are matched case-insensitively in every mode: Entra sends `"Replace"`, and the difference is
     * structural, not semantic (design §9.2 row 1). RFC and interop-profile modes require the PatchOp schema.
     */
    fun parse(
        body: JsonObject,
        profile: CompatProfile = CompatProfile.LENIENT,
        maxOperations: Int = DEFAULT_MAX_OPERATIONS,
    ): List<PatchOperation> {
        val schemas = body.getIgnoreCase("schemas") as? JsonArray
        val declaresPatchOp = schemas?.any { (it as? JsonPrimitive)?.content.equals(ScimUrns.PATCH_OP, true) } == true

        val operationsElement = body.getIgnoreCase("Operations")
        if (operationsElement == null && profile.oneLoginGroupPatch) return oneLoginOperations(body)

        if (!declaresPatchOp && !profile.lenient) {
            throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "\"schemas\" must contain ${ScimUrns.PATCH_OP}")
        }
        val operations = operationsElement as? JsonArray
            ?: throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "\"Operations\" must be an array")
        if (operations.isEmpty()) {
            throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "\"Operations\" must not be empty")
        }
        if (operations.size > maxOperations) {
            throw ScimException.badRequest(ScimType.INVALID_VALUE, "A PATCH may contain at most $maxOperations operations")
        }

        return operations.mapIndexed { index, element ->
            val operation = element as? JsonObject
                ?: throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "Operation $index must be an object")
            val opText = (operation.getIgnoreCase("op") as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "Operation $index has no \"op\"")
            val op = PatchOperation.Op.entries.firstOrNull { it.value.equals(opText, ignoreCase = true) }
                ?: throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "Operation $index has unknown op '$opText'")
            val pathElement = operation.getIgnoreCase("path")
            val path = when {
                pathElement == null || pathElement == JsonNull -> null
                pathElement is JsonPrimitive && pathElement.isString -> pathElement.content.takeIf { it.isNotBlank() }
                else -> throw ScimException.badRequest(ScimType.INVALID_PATH, "Operation $index has a non-string path")
            }
            val value = operation.getIgnoreCase("value")
            if (op != PatchOperation.Op.REMOVE && value == null) {
                throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "Operation $index (${op.value}) needs a value")
            }
            PatchOperation(op, path, value)
        }
    }

    /**
     * OneLogin's group PATCH (design §9.2 row 19): no `Operations`, members carry their own `operation`, other
     * attributes are replacements. Only accepted under the OneLogin profile.
     */
    private fun oneLoginOperations(body: JsonObject): List<PatchOperation> {
        val out = ArrayList<PatchOperation>()
        for ((key, value) in body) {
            when {
                key.equals("schemas", ignoreCase = true) -> Unit
                key.equals("members", ignoreCase = true) -> {
                    val members = value as? JsonArray
                        ?: throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "\"members\" must be an array")
                    for (member in members) {
                        val obj = member as? JsonObject
                            ?: throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "Each member must be an object")
                        val id = (obj.getIgnoreCase("value") as? JsonPrimitive)?.content
                            ?: throw ScimException.badRequest(ScimType.INVALID_VALUE, "Each member needs a value")
                        val operation = (obj.getIgnoreCase("operation") as? JsonPrimitive)?.content
                        if (operation.equals("remove", ignoreCase = true) || operation.equals("delete", ignoreCase = true)) {
                            out += PatchOperation(PatchOperation.Op.REMOVE, "members[value eq ${JsonPrimitive(id)}]", null)
                        } else {
                            out += PatchOperation(
                                PatchOperation.Op.ADD, "members",
                                JsonArray(listOf(buildJsonObject { put("value", id) })),
                            )
                        }
                    }
                }
                else -> out += PatchOperation(PatchOperation.Op.REPLACE, null, JsonObject(mapOf(key to value)))
            }
        }
        if (out.isEmpty()) throw ScimException.badRequest(ScimType.INVALID_SYNTAX, "The PATCH body contains no changes")
        return out
    }
}
